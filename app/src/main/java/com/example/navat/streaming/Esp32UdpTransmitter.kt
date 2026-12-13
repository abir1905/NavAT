package com.example.navat.streaming

import android.content.Context
import android.net.ConnectivityManager
import android.net.Network
import android.net.NetworkCapabilities
import android.net.NetworkRequest
import android.os.SystemClock
import androidx.core.content.edit
import com.example.navat.MapPacket
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.launch
import java.net.DatagramPacket
import java.net.DatagramSocket
import java.net.InetAddress
import java.util.concurrent.CopyOnWriteArraySet
import java.util.concurrent.atomic.AtomicInteger

data class UdpLinkStatus(
    val isWifiBound: Boolean = false,
    val isStreaming: Boolean = false,
    val packetsPerSec: Int = 0,
    val lastPacketBytes: Int = 0,
    val targetIp: String = Esp32UdpTransmitter.DEFAULT_ESP32_IP,
    val targetPort: Int = Esp32UdpTransmitter.DEFAULT_UDP_PORT,
    val allowAnyWifi: Boolean = false
) {
    fun connectionHeadline(): String {
        if (allowAnyWifi) {
            return when {
                isWifiBound && isStreaming -> "Hotspot / Any Wi-Fi • Streaming 50 Hz"
                isWifiBound -> "Hotspot / Any Wi-Fi • Ready"
                else -> "Waiting for Socket"
            }
        }
        return when {
            isWifiBound && isStreaming -> "Wi-Fi Bound • Streaming 50 Hz"
            isWifiBound -> "Wi-Fi Bound • Ready"
            else -> "Waiting for ESP32 Wi-Fi"
        }
    }
}

/**
 * Dual-network Wi-Fi UDP transmitter:
 * - When [allowAnyWifi] is OFF (ESP32 SoftAP mode): binds a [DatagramSocket] strictly to the
 *   offline ESP32 Wi-Fi SoftAP via `wifiNetwork.bindSocket(socket)` so cellular data stays active.
 * - When [allowAnyWifi] is ON (Laptop / Mobile Hotspot Test mode): opens a standard unbound
 *   [DatagramSocket] without calling `bindSocket()` so packets route directly over Mobile Hotspot
 *   tethering (`192.168.x.x`) or home Wi-Fi.
 */
object Esp32UdpTransmitter {

    const val DEFAULT_ESP32_IP = "192.168.4.1"
    const val DEFAULT_UDP_PORT = 4210

    private const val PREFS_NAME = "navat_prefs"
    private const val KEY_ESP32_IP = "esp32_ip"
    private const val KEY_UDP_PORT = "esp32_port"
    private const val KEY_ALLOW_ANY_WIFI = "esp32_allow_any_wifi"
    private const val STREAM_ACTIVE_WINDOW_MS = 900L

    fun interface Listener {
        fun onUdpStatusChanged(status: UdpLinkStatus)
    }

    private val ioScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val frameChannel = Channel<MapPacket>(Channel.CONFLATED)
    private val listeners = CopyOnWriteArraySet<Listener>()

    private val socketLock = Any()
    private var boundNetwork: Network? = null
    private var boundSocket: DatagramSocket? = null

    private var connectivityManager: ConnectivityManager? = null
    private var registeredCallback: ConnectivityManager.NetworkCallback? = null
    private var activeClients = 0
    private var workerStarted = false

    @Volatile
    private var targetIp: String = DEFAULT_ESP32_IP

    @Volatile
    private var targetPort: Int = DEFAULT_UDP_PORT

    @Volatile
    private var allowAnyWifi: Boolean = false

    @Volatile
    private var cachedTargetAddress: InetAddress? = null

    @Volatile
    private var cachedAddressIp: String? = null

    private val sequenceCounter = AtomicInteger(0)
    private val sendTimestampsMs = ArrayDeque<Long>(64)

    @Volatile
    private var lastPacketBytes: Int = 0

    @Volatile
    private var lastSentElapsedMs: Long = 0L

    @Volatile
    private var currentStatus = UdpLinkStatus()

    fun initConfig(context: Context) {
        val prefs = context.applicationContext.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
        val savedIp = prefs.getString(KEY_ESP32_IP, DEFAULT_ESP32_IP)
            ?.trim()
            ?.takeIf { it.isNotEmpty() }
            ?: DEFAULT_ESP32_IP
        val savedPort = prefs.getInt(KEY_UDP_PORT, DEFAULT_UDP_PORT).coerceIn(1, 65535)
        val savedAllowAny = prefs.getBoolean(KEY_ALLOW_ANY_WIFI, false)

        targetIp = savedIp
        targetPort = savedPort
        allowAnyWifi = savedAllowAny
        cachedTargetAddress = null
        cachedAddressIp = null
        publishStatus()
    }

    fun updateConfig(context: Context, ip: String, port: Int, allowAnyWifiMode: Boolean) {
        val cleanIp = ip.trim().ifEmpty { DEFAULT_ESP32_IP }
        val cleanPort = port.coerceIn(1, 65535)
        val modeChanged = allowAnyWifi != allowAnyWifiMode

        targetIp = cleanIp
        targetPort = cleanPort
        allowAnyWifi = allowAnyWifiMode
        cachedTargetAddress = null
        cachedAddressIp = null

        context.applicationContext.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE).edit {
            putString(KEY_ESP32_IP, cleanIp)
            putInt(KEY_UDP_PORT, cleanPort)
            putBoolean(KEY_ALLOW_ANY_WIFI, allowAnyWifiMode)
        }

        if (modeChanged) {
            reconfigureTransportMode()
        } else {
            publishStatus()
        }
    }

    fun acquire(context: Context) {
        initConfig(context)
        ensureWorkerStarted()
        synchronized(socketLock) {
            activeClients++
            if (connectivityManager == null) {
                connectivityManager = context.applicationContext
                    .getSystemService(Context.CONNECTIVITY_SERVICE) as ConnectivityManager
            }
            applyTransportModeLocked()
        }
        publishStatus()
    }

    fun release() {
        synchronized(socketLock) {
            activeClients = (activeClients - 1).coerceAtLeast(0)
            if (activeClients > 0) return
            unregisterWifiCallbackLocked()
            unbindAndCloseLocked()
        }
        publishStatus()
    }

    fun addListener(listener: Listener) {
        listeners += listener
        listener.onUdpStatusChanged(getStatus())
    }

    fun removeListener(listener: Listener) {
        listeners -= listener
    }

    fun getStatus(): UdpLinkStatus {
        refreshRateMetrics()
        return currentStatus
    }

    /**
     * Enqueues [packet] for non-blocking serialization and UDP transmission on [Dispatchers.IO].
     */
    fun sendFrame(packet: MapPacket) {
        ensureWorkerStarted()
        frameChannel.trySend(packet)
    }

    private fun ensureWorkerStarted() {
        synchronized(socketLock) {
            if (workerStarted) return
            workerStarted = true
        }
        ioScope.launch {
            for (packet in frameChannel) {
                transmitOnIo(packet)
            }
        }
    }

    private fun transmitOnIo(packet: MapPacket) {
        val socket = synchronized(socketLock) { boundSocket }
        if (socket == null || socket.isClosed) {
            refreshRateMetrics()
            publishStatus()
            return
        }

        val ip = targetIp
        val port = targetPort
        val addr = resolveAddress(ip) ?: return

        val seq = sequenceCounter.getAndIncrement() and 0xFFFF
        val bytes = UdpMapSerializer.serialize(
            packet = packet,
            sequenceNumber = seq,
            callState = com.example.navat.navigation.HudRepository.callState.value
        )

        try {
            val datagram = DatagramPacket(bytes, bytes.size, addr, port)
            socket.send(datagram)
            val nowMs = SystemClock.elapsedRealtime()
            synchronized(sendTimestampsMs) {
                sendTimestampsMs.addLast(nowMs)
                pruneOldTimestampsLocked(nowMs)
            }
            lastPacketBytes = bytes.size
            lastSentElapsedMs = nowMs
            publishStatus()
        } catch (_: Exception) {
            // Network unreachable or socket closed mid-send; never block or crash 50 Hz loop.
            publishStatus()
        }
    }

    private fun resolveAddress(ip: String): InetAddress? {
        val cached = cachedTargetAddress
        if (cached != null && cachedAddressIp == ip) return cached
        return runCatching {
            InetAddress.getByName(ip).also {
                cachedTargetAddress = it
                cachedAddressIp = ip
            }
        }.getOrNull()
    }

    private fun reconfigureTransportMode() {
        synchronized(socketLock) {
            if (activeClients <= 0) {
                publishStatus()
                return
            }
            unregisterWifiCallbackLocked()
            unbindAndCloseLocked()
            applyTransportModeLocked()
        }
        publishStatus()
    }

    private fun applyTransportModeLocked() {
        if (allowAnyWifi) {
            // Laptop / Mobile Hotspot testing: use a standard unbound DatagramSocket
            // (never call wifiNetwork.bindSocket) so OS routing reaches hotspot clients.
            unregisterWifiCallbackLocked()
            if (boundSocket == null || boundSocket!!.isClosed || boundNetwork != null) {
                unbindAndCloseLocked()
                runCatching {
                    boundSocket = DatagramSocket()
                    boundNetwork = null
                }
            }
            return
        }

        // ESP32 SoftAP mode: strictly request offline Wi-Fi and bind socket via bindSocket().
        if (registeredCallback != null) return
        val cm = connectivityManager ?: return

        val request = NetworkRequest.Builder()
            .addTransportType(NetworkCapabilities.TRANSPORT_WIFI)
            .removeCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET)
            .build()

        val callback = object : ConnectivityManager.NetworkCallback() {
            override fun onAvailable(network: Network) {
                val caps = cm.getNetworkCapabilities(network)
                if (isEsp32SoftApWifi(caps)) {
                    bindToNetwork(network)
                }
            }

            override fun onCapabilitiesChanged(
                network: Network,
                networkCapabilities: NetworkCapabilities
            ) {
                if (isEsp32SoftApWifi(networkCapabilities)) {
                    if (boundNetwork != network || boundSocket == null) {
                        bindToNetwork(network)
                    }
                } else if (boundNetwork == network) {
                    synchronized(socketLock) {
                        unbindAndCloseLocked()
                    }
                    publishStatus()
                }
            }

            override fun onLost(network: Network) {
                synchronized(socketLock) {
                    if (boundNetwork == network) {
                        unbindAndCloseLocked()
                    }
                }
                publishStatus()
            }
        }

        registeredCallback = callback
        runCatching {
            cm.requestNetwork(request, callback)
        }
    }

    private fun unregisterWifiCallbackLocked() {
        registeredCallback?.let { cb ->
            runCatching { connectivityManager?.unregisterNetworkCallback(cb) }
        }
        registeredCallback = null
    }

    private fun isEsp32SoftApWifi(caps: NetworkCapabilities?): Boolean {
        if (caps == null) return false
        if (!caps.hasTransport(NetworkCapabilities.TRANSPORT_WIFI)) return false
        // Strictly offline Wi-Fi SoftAP (e.g. ESP32 at 192.168.4.1 without internet)
        return !caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET)
    }

    private fun bindToNetwork(network: Network) {
        synchronized(socketLock) {
            if (allowAnyWifi) return
            if (boundNetwork == network && boundSocket != null && !boundSocket!!.isClosed) {
                return
            }
            unbindAndCloseLocked()
            runCatching {
                val socket = DatagramSocket()
                network.bindSocket(socket)
                boundNetwork = network
                boundSocket = socket
            }.onFailure {
                unbindAndCloseLocked()
            }
        }
        publishStatus()
    }

    private fun unbindAndCloseLocked() {
        runCatching { boundSocket?.close() }
        boundSocket = null
        boundNetwork = null
    }

    private fun refreshRateMetrics(): Pair<Int, Boolean> {
        val nowMs = SystemClock.elapsedRealtime()
        val rate = synchronized(sendTimestampsMs) {
            pruneOldTimestampsLocked(nowMs)
            sendTimestampsMs.size
        }
        val streaming = (nowMs - lastSentElapsedMs) <= STREAM_ACTIVE_WINDOW_MS && rate > 0
        return rate to streaming
    }

    private fun pruneOldTimestampsLocked(nowMs: Long) {
        while (sendTimestampsMs.isNotEmpty() && (nowMs - sendTimestampsMs.first()) > 1_000L) {
            sendTimestampsMs.removeFirst()
        }
    }

    private fun publishStatus() {
        val isBoundOrOpen = synchronized(socketLock) { boundSocket != null && !boundSocket!!.isClosed }
        val (rate, streaming) = refreshRateMetrics()
        val updated = UdpLinkStatus(
            isWifiBound = isBoundOrOpen,
            isStreaming = isBoundOrOpen && streaming,
            packetsPerSec = rate,
            lastPacketBytes = lastPacketBytes,
            targetIp = targetIp,
            targetPort = targetPort,
            allowAnyWifi = allowAnyWifi
        )
        currentStatus = updated
        com.example.navat.navigation.HudRepository.udpStats.value = String.format(
            java.util.Locale.US,
            "%s • %d pkt/s (%d B)",
            updated.connectionHeadline(),
            updated.packetsPerSec,
            updated.lastPacketBytes
        )
        for (listener in listeners) {
            listener.onUdpStatusChanged(updated)
        }
    }
}
