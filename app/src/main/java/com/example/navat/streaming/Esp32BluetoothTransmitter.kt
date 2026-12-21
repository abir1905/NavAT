package com.example.navat.streaming

import android.Manifest
import android.annotation.SuppressLint
import android.bluetooth.BluetoothAdapter
import android.bluetooth.BluetoothDevice
import android.bluetooth.BluetoothManager
import android.bluetooth.BluetoothSocket
import android.content.Context
import android.content.pm.PackageManager
import android.os.Build
import android.os.SystemClock
import androidx.core.content.ContextCompat
import androidx.core.content.edit
import com.example.navat.MapPacket
import com.example.navat.navigation.BtLinkStatus
import com.example.navat.navigation.HudRepository
import com.example.navat.navigation.HudTransportMode
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import java.io.IOException
import java.io.OutputStream
import java.util.UUID
import java.util.concurrent.atomic.AtomicInteger

data class PairedBluetoothDevice(
    val name: String,
    val address: String
)

/**
 * Classic Bluetooth SPP (RFCOMM) transmitter to the ESP32 HUD ("DisplayESP").
 * - Uses standard SPP UUID `00001101-0000-1000-8000-00805F9B34FB`.
 * - Runs RFCOMM connection/reconnect (every 2 s) and writes on [Dispatchers.IO].
 * - Throttles writes to 20 Hz (50 ms) using a conflated latest-frame channel so slow RFCOMM
 *   never queues stale frames.
 * - Prepends a 4-byte little-endian sync header `[0xAA, 0x55, lenLo, lenHi]` before each
 *   serialized `MP` payload from [UdpMapSerializer].
 */
object Esp32BluetoothTransmitter {

    val SPP_UUID: UUID = UUID.fromString("00001101-0000-1000-8000-00805F9B34FB")
    const val DEFAULT_DEVICE_NAME = "DisplayESP"
    const val STREAM_HEADER_BYTE_0: Byte = 0xAA.toByte()
    const val STREAM_HEADER_BYTE_1: Byte = 0x55.toByte()
    const val BT_FRAME_INTERVAL_MS = 50L // 20 Hz max
    const val BT_RECONNECT_DELAY_MS = 2_000L

    const val STATE_CONNECTED_PREFIX = "BT Connected: "
    const val STATE_CONNECTING = "BT Connecting..."
    const val STATE_DISCONNECTED = "BT Disconnected"

    private const val PREFS_NAME = "navat_prefs"
    private const val KEY_TRANSPORT_MODE = "hud_transport_mode"
    private const val KEY_BT_DEVICE_NAME = "esp32_bt_device_name"
    private const val KEY_BT_DEVICE_ADDRESS = "esp32_bt_device_address"
    private const val STREAM_ACTIVE_WINDOW_MS = 900L

    private val ioScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val frameChannel = Channel<MapPacket>(Channel.CONFLATED)

    private val socketLock = Any()
    private var appContext: Context? = null
    private var uiClientActive = false
    private var navClientActive = false
    private var udpCoordinatorAcquired = false

    private var connectionJob: Job? = null
    private var writerJob: Job? = null
    private var activeSocket: BluetoothSocket? = null
    private var activeOutputStream: OutputStream? = null
    private var pendingConnectSocket: BluetoothSocket? = null

    @Volatile
    private var targetDeviceName: String = DEFAULT_DEVICE_NAME

    @Volatile
    private var targetDeviceAddress: String = ""

    @Volatile
    private var connectedDeviceName: String = DEFAULT_DEVICE_NAME

    @Volatile
    private var connectedDeviceAddress: String = ""

    @Volatile
    private var lastTxAttemptElapsedMs: Long = 0L

    @Volatile
    private var lastDisconnectElapsedMs: Long = 0L

    @Volatile
    private var lastSentElapsedMs: Long = 0L

    @Volatile
    private var lastPacketBytes: Int = 0

    private val sequenceCounter = AtomicInteger(0)
    private val sendTimestampsMs = ArrayDeque<Long>(32)

    /**
     * Wraps a serialized `MP` [payload] with the 4-byte little-endian RFCOMM stream sync header:
     * `[0xAA, 0x55, (len & 0xFF), ((len shr 8) & 0xFF)]`.
     */
    fun framePayload(payload: ByteArray): ByteArray {
        val len = payload.size
        val framed = ByteArray(4 + len)
        framed[0] = STREAM_HEADER_BYTE_0
        framed[1] = STREAM_HEADER_BYTE_1
        framed[2] = (len and 0xFF).toByte()
        framed[3] = ((len shr 8) and 0xFF).toByte()
        System.arraycopy(payload, 0, framed, 4, len)
        return framed
    }

    fun initConfig(context: Context) {
        val appCtx = context.applicationContext
        synchronized(socketLock) {
            appContext = appCtx
        }
        val prefs = appCtx.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
        val savedMode = HudTransportMode.fromPref(prefs.getString(KEY_TRANSPORT_MODE, null))
        val savedName = prefs.getString(KEY_BT_DEVICE_NAME, DEFAULT_DEVICE_NAME)
            ?.trim()
            ?.takeIf { it.isNotEmpty() }
            ?: DEFAULT_DEVICE_NAME
        val savedAddress = prefs.getString(KEY_BT_DEVICE_ADDRESS, "").orEmpty().trim()

        targetDeviceName = savedName
        targetDeviceAddress = savedAddress
        HudRepository.transportMode.value = savedMode

        if (savedAddress.isEmpty() && hasBluetoothConnectPermission(appCtx)) {
            val autoMatched = getPairedDevices(appCtx)
                .firstOrNull { it.name.equals(savedName, ignoreCase = true) }
            if (autoMatched != null) {
                targetDeviceName = autoMatched.name
                targetDeviceAddress = autoMatched.address
                prefs.edit {
                    putString(KEY_BT_DEVICE_NAME, autoMatched.name)
                    putString(KEY_BT_DEVICE_ADDRESS, autoMatched.address)
                }
            }
        }

        val currentConnected = synchronized(socketLock) { activeOutputStream != null }
        if (!currentConnected) {
            publishStatus(
                connectionState = STATE_DISCONNECTED,
                deviceName = targetDeviceName,
                deviceAddress = targetDeviceAddress
            )
        }
    }

    fun setTransportMode(context: Context, mode: HudTransportMode) {
        val appCtx = context.applicationContext
        initConfig(appCtx)
        appCtx.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE).edit {
            putString(KEY_TRANSPORT_MODE, mode.prefValue)
        }
        val currentMode = HudRepository.transportMode.value
        val changed = currentMode != mode
        HudRepository.transportMode.value = mode

        if (mode == HudTransportMode.WIFI_UDP) {
            stopAndCloseBluetooth()
            syncUdpCoordinator(appCtx)
        } else {
            if (changed) {
                syncUdpCoordinator(appCtx)
            }
            ensureWriterStarted()
            syncConnectionLifecycle(appCtx)
        }
    }

    fun setUiActive(context: Context, active: Boolean) {
        val appCtx = context.applicationContext
        initConfig(appCtx)
        synchronized(socketLock) {
            appContext = appCtx
            uiClientActive = active
        }
        syncAllTransports(appCtx)
    }

    fun setNavigationActive(context: Context, active: Boolean) {
        val appCtx = context.applicationContext
        initConfig(appCtx)
        synchronized(socketLock) {
            appContext = appCtx
            navClientActive = active
        }
        syncAllTransports(appCtx)
    }

    fun selectDevice(context: Context, name: String, address: String) {
        val appCtx = context.applicationContext
        initConfig(appCtx)
        val cleanName = name.trim().ifEmpty { DEFAULT_DEVICE_NAME }
        val cleanAddress = address.trim()

        targetDeviceName = cleanName
        targetDeviceAddress = cleanAddress

        appCtx.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE).edit {
            putString(KEY_BT_DEVICE_NAME, cleanName)
            putString(KEY_BT_DEVICE_ADDRESS, cleanAddress)
        }

        reconnectNow(appCtx)
    }

    fun reconnectNow(context: Context) {
        val appCtx = context.applicationContext
        initConfig(appCtx)
        stopAndCloseBluetooth()
        lastDisconnectElapsedMs = 0L
        syncConnectionLifecycle(appCtx)
    }

    fun sendFrame(packet: MapPacket) {
        if (HudRepository.transportMode.value != HudTransportMode.BLUETOOTH_SPP) return
        ensureWriterStarted()
        frameChannel.trySend(packet)
    }

    /**
     * Routes outgoing 50 Hz navigation/preview telemetry to whichever transport is selected.
     */
    fun sendHudFrame(packet: MapPacket) {
        when (HudRepository.transportMode.value) {
            HudTransportMode.BLUETOOTH_SPP -> sendFrame(packet)
            HudTransportMode.WIFI_UDP -> Esp32UdpTransmitter.sendFrame(packet)
        }
    }

    fun getStatus(): BtLinkStatus {
        refreshRateMetrics()
        return HudRepository.btStats.value
    }

    fun hasBluetoothConnectPermission(context: Context): Boolean {
        return if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            ContextCompat.checkSelfPermission(
                context,
                Manifest.permission.BLUETOOTH_CONNECT
            ) == PackageManager.PERMISSION_GRANTED
        } else {
            ContextCompat.checkSelfPermission(
                context,
                Manifest.permission.BLUETOOTH
            ) == PackageManager.PERMISSION_GRANTED
        }
    }

    private fun hasBluetoothScanPermission(context: Context): Boolean {
        return if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            ContextCompat.checkSelfPermission(
                context,
                Manifest.permission.BLUETOOTH_SCAN
            ) == PackageManager.PERMISSION_GRANTED
        } else {
            ContextCompat.checkSelfPermission(
                context,
                Manifest.permission.BLUETOOTH_ADMIN
            ) == PackageManager.PERMISSION_GRANTED
        }
    }

    @SuppressLint("MissingPermission")
    fun getPairedDevices(context: Context): List<PairedBluetoothDevice> {
        if (!hasBluetoothConnectPermission(context)) return emptyList()
        val adapter = getBluetoothAdapter(context) ?: return emptyList()
        val bonded = runCatching { adapter.bondedDevices }.getOrNull().orEmpty()
        return bonded
            .map { dev ->
                PairedBluetoothDevice(
                    name = runCatching { dev.name }.getOrNull()?.takeIf { it.isNotBlank() }
                        ?: dev.address.orEmpty(),
                    address = dev.address.orEmpty()
                )
            }
            .sortedWith(
                compareByDescending<PairedBluetoothDevice> {
                    it.name.equals(DEFAULT_DEVICE_NAME, ignoreCase = true)
                }.thenBy { it.name.lowercase() }
            )
    }

    private fun syncAllTransports(appCtx: Context) {
        syncUdpCoordinator(appCtx)
        if (HudRepository.transportMode.value == HudTransportMode.BLUETOOTH_SPP) {
            syncConnectionLifecycle(appCtx)
        } else {
            stopAndCloseBluetooth()
        }
    }

    private fun syncUdpCoordinator(appCtx: Context) {
        val shouldUdpRun = HudRepository.transportMode.value == HudTransportMode.WIFI_UDP &&
            synchronized(socketLock) { uiClientActive || navClientActive }
        var action = 0 // 1 = acquire, -1 = release
        synchronized(socketLock) {
            if (shouldUdpRun && !udpCoordinatorAcquired) {
                udpCoordinatorAcquired = true
                action = 1
            } else if (!shouldUdpRun && udpCoordinatorAcquired) {
                udpCoordinatorAcquired = false
                action = -1
            }
        }
        when (action) {
            1 -> Esp32UdpTransmitter.acquire(appCtx)
            -1 -> Esp32UdpTransmitter.release()
        }
    }

    private fun syncConnectionLifecycle(appCtx: Context) {
        val shouldConnect = shouldMaintainConnection()
        if (!shouldConnect) {
            stopAndCloseBluetooth()
            return
        }
        ensureWriterStarted()
        synchronized(socketLock) {
            appContext = appCtx
            if (connectionJob?.isActive == true) return
            connectionJob = ioScope.launch {
                runConnectionLoop()
            }
        }
    }

    private fun shouldMaintainConnection(): Boolean {
        if (HudRepository.transportMode.value != HudTransportMode.BLUETOOTH_SPP) return false
        return synchronized(socketLock) { uiClientActive || navClientActive }
    }

    private fun stopAndCloseBluetooth() {
        synchronized(socketLock) {
            connectionJob?.cancel()
            connectionJob = null
            runCatching { pendingConnectSocket?.close() }
            pendingConnectSocket = null
            closeActiveSocketLocked()
        }
        synchronized(sendTimestampsMs) {
            sendTimestampsMs.clear()
        }
        publishStatus(
            connectionState = STATE_DISCONNECTED,
            deviceName = targetDeviceName,
            deviceAddress = targetDeviceAddress
        )
    }

    private fun ensureWriterStarted() {
        synchronized(socketLock) {
            if (writerJob?.isActive == true) return
            writerJob = ioScope.launch {
                for (packet in frameChannel) {
                    if (!shouldMaintainConnection()) continue
                    val nowMs = SystemClock.elapsedRealtime()
                    val elapsedSinceLast = nowMs - lastTxAttemptElapsedMs
                    if (elapsedSinceLast in 0L until BT_FRAME_INTERVAL_MS) {
                        delay(BT_FRAME_INTERVAL_MS - elapsedSinceLast)
                    }
                    val freshestPacket = drainLatestPacket(packet)
                    if (!shouldMaintainConnection()) continue
                    lastTxAttemptElapsedMs = SystemClock.elapsedRealtime()
                    transmitOnIo(freshestPacket)
                }
            }
        }
    }

    private fun drainLatestPacket(initial: MapPacket): MapPacket {
        var latest = initial
        while (true) {
            val next = frameChannel.tryReceive().getOrNull() ?: break
            latest = next
        }
        return latest
    }

    @SuppressLint("MissingPermission")
    private suspend fun runConnectionLoop() {
        while (currentCoroutineContext().isActive && shouldMaintainConnection()) {
            val alreadyConnected = synchronized(socketLock) {
                activeSocket?.isConnected == true && activeOutputStream != null
            }
            if (alreadyConnected) {
                delay(400L)
                continue
            }

            val sinceDisconnect = SystemClock.elapsedRealtime() - lastDisconnectElapsedMs
            if (lastDisconnectElapsedMs > 0L && sinceDisconnect in 0L until BT_RECONNECT_DELAY_MS) {
                delay(BT_RECONNECT_DELAY_MS - sinceDisconnect)
                continue
            }

            val ctx = synchronized(socketLock) { appContext } ?: break
            if (!hasBluetoothConnectPermission(ctx)) {
                publishStatus(
                    connectionState = STATE_DISCONNECTED,
                    deviceName = targetDeviceName,
                    deviceAddress = targetDeviceAddress,
                    detailMessage = "Grant Nearby Devices permission"
                )
                delay(BT_RECONNECT_DELAY_MS)
                continue
            }

            val adapter = getBluetoothAdapter(ctx)
            if (adapter == null || !adapter.isEnabled) {
                publishStatus(
                    connectionState = STATE_DISCONNECTED,
                    deviceName = targetDeviceName,
                    deviceAddress = targetDeviceAddress,
                    detailMessage = "Bluetooth is turned off"
                )
                delay(BT_RECONNECT_DELAY_MS)
                continue
            }

            val device = resolveTargetDevice(ctx, adapter)
            if (device == null) {
                publishStatus(
                    connectionState = STATE_DISCONNECTED,
                    deviceName = targetDeviceName,
                    deviceAddress = targetDeviceAddress,
                    detailMessage = "Pair \"$targetDeviceName\" in Bluetooth settings"
                )
                delay(BT_RECONNECT_DELAY_MS)
                continue
            }

            val resolvedName = safeDeviceName(ctx, device) ?: targetDeviceName
            val resolvedAddress = device.address.orEmpty()
            publishStatus(
                connectionState = STATE_CONNECTING,
                deviceName = resolvedName,
                deviceAddress = resolvedAddress,
                detailMessage = "Connecting RFCOMM SPP..."
            )

            var activeCandidate: BluetoothSocket? = null
            try {
                if (hasBluetoothScanPermission(ctx)) {
                    runCatching { adapter.cancelDiscovery() }
                }
                val createdSocket = device.createRfcommSocketToServiceRecord(SPP_UUID)
                activeCandidate = createdSocket
                synchronized(socketLock) {
                    if (!shouldMaintainConnection()) {
                        runCatching { createdSocket.close() }
                        return
                    }
                    pendingConnectSocket = createdSocket
                }
                createdSocket.connect()
                val stream = createdSocket.outputStream

                var accepted = false
                synchronized(socketLock) {
                    pendingConnectSocket = null
                    if (!shouldMaintainConnection()) {
                        runCatching { stream.close() }
                        runCatching { createdSocket.close() }
                    } else {
                        closeActiveSocketLocked()
                        activeSocket = createdSocket
                        activeOutputStream = stream
                        connectedDeviceName = resolvedName
                        connectedDeviceAddress = resolvedAddress
                        accepted = true
                    }
                }

                if (accepted) {
                    publishStatus(
                        connectionState = "$STATE_CONNECTED_PREFIX$resolvedName",
                        deviceName = resolvedName,
                        deviceAddress = resolvedAddress,
                        isConnected = true,
                        detailMessage = "Streaming 20 Hz SPP"
                    )
                }
            } catch (_: SecurityException) {
                synchronized(socketLock) { pendingConnectSocket = null }
                runCatching { activeCandidate?.close() }
                lastDisconnectElapsedMs = SystemClock.elapsedRealtime()
                publishStatus(
                    connectionState = STATE_DISCONNECTED,
                    deviceName = targetDeviceName,
                    deviceAddress = targetDeviceAddress,
                    detailMessage = "Bluetooth permission missing"
                )
            } catch (_: IOException) {
                synchronized(socketLock) { pendingConnectSocket = null }
                runCatching { activeCandidate?.close() }
                lastDisconnectElapsedMs = SystemClock.elapsedRealtime()
                if (shouldMaintainConnection()) {
                    publishStatus(
                        connectionState = STATE_DISCONNECTED,
                        deviceName = resolvedName,
                        deviceAddress = resolvedAddress,
                        detailMessage = "Retrying $resolvedName in 2s..."
                    )
                }
            }

            if (!shouldMaintainConnection()) break
            val connectedNow = synchronized(socketLock) { activeOutputStream != null }
            if (!connectedNow) {
                delay(BT_RECONNECT_DELAY_MS)
            }
        }
    }

    private fun transmitOnIo(packet: MapPacket) {
        val stream = synchronized(socketLock) { activeOutputStream }
        if (stream == null) {
            refreshRateMetrics()
            return
        }

        val seq = sequenceCounter.getAndIncrement() and 0xFFFF
        val payload = UdpMapSerializer.serialize(
            packet = packet,
            sequenceNumber = seq,
            callState = HudRepository.callState.value
        )
        val framed = framePayload(payload)

        try {
            stream.write(framed)
            stream.flush()

            val nowMs = SystemClock.elapsedRealtime()
            synchronized(sendTimestampsMs) {
                sendTimestampsMs.addLast(nowMs)
                pruneOldTimestampsLocked(nowMs)
            }
            lastPacketBytes = framed.size
            lastSentElapsedMs = nowMs
            publishStatus(
                connectionState = "$STATE_CONNECTED_PREFIX$connectedDeviceName",
                deviceName = connectedDeviceName,
                deviceAddress = connectedDeviceAddress,
                isConnected = true
            )
        } catch (_: IOException) {
            synchronized(socketLock) {
                closeActiveSocketLocked()
            }
            lastDisconnectElapsedMs = SystemClock.elapsedRealtime()
            publishStatus(
                connectionState = STATE_DISCONNECTED,
                deviceName = targetDeviceName,
                deviceAddress = targetDeviceAddress,
                detailMessage = "Connection dropped • Reconnecting..."
            )
        } catch (_: Exception) {
            synchronized(socketLock) {
                closeActiveSocketLocked()
            }
            lastDisconnectElapsedMs = SystemClock.elapsedRealtime()
            publishStatus(
                connectionState = STATE_DISCONNECTED,
                deviceName = targetDeviceName,
                deviceAddress = targetDeviceAddress
            )
        }
    }

    @SuppressLint("MissingPermission")
    private fun resolveTargetDevice(context: Context, adapter: BluetoothAdapter): BluetoothDevice? {
        if (!hasBluetoothConnectPermission(context)) return null
        val bonded = runCatching { adapter.bondedDevices }.getOrNull().orEmpty()
        if (bonded.isEmpty()) return null

        val savedAddress = targetDeviceAddress
        if (savedAddress.isNotEmpty()) {
            bonded.firstOrNull { it.address.equals(savedAddress, ignoreCase = true) }?.let {
                return it
            }
        }

        val savedName = targetDeviceName
        bonded.firstOrNull {
            safeDeviceName(context, it)?.equals(savedName, ignoreCase = true) == true
        }?.let { return it }

        if (!savedName.equals(DEFAULT_DEVICE_NAME, ignoreCase = true)) {
            bonded.firstOrNull {
                safeDeviceName(context, it)?.equals(DEFAULT_DEVICE_NAME, ignoreCase = true) == true
            }?.let { return it }
        }
        return null
    }

    @SuppressLint("MissingPermission")
    private fun safeDeviceName(context: Context, device: BluetoothDevice): String? {
        if (!hasBluetoothConnectPermission(context)) return null
        return runCatching { device.name }.getOrNull()?.trim()?.takeIf { it.isNotEmpty() }
    }

    private fun getBluetoothAdapter(context: Context): BluetoothAdapter? {
        val manager = context.applicationContext
            .getSystemService(Context.BLUETOOTH_SERVICE) as? BluetoothManager
        return manager?.adapter
    }

    private fun closeActiveSocketLocked() {
        runCatching { activeOutputStream?.close() }
        runCatching { activeSocket?.close() }
        activeOutputStream = null
        activeSocket = null
    }

    private fun refreshRateMetrics(): Pair<Int, Boolean> {
        val nowMs = SystemClock.elapsedRealtime()
        val rate = synchronized(sendTimestampsMs) {
            pruneOldTimestampsLocked(nowMs)
            sendTimestampsMs.size
        }
        val active = (nowMs - lastSentElapsedMs) <= STREAM_ACTIVE_WINDOW_MS && rate > 0
        val current = HudRepository.btStats.value
        if (current.packetsPerSec != rate) {
            HudRepository.btStats.value = current.copy(packetsPerSec = rate)
        }
        return rate to active
    }

    private fun pruneOldTimestampsLocked(nowMs: Long) {
        while (sendTimestampsMs.isNotEmpty() && (nowMs - sendTimestampsMs.first()) > 1_000L) {
            sendTimestampsMs.removeFirst()
        }
    }

    private fun publishStatus(
        connectionState: String,
        deviceName: String,
        deviceAddress: String,
        isConnected: Boolean = false,
        detailMessage: String = ""
    ) {
        val (rate, _) = refreshRateMetrics()
        HudRepository.btConnectionState.value = connectionState
        HudRepository.btStats.value = BtLinkStatus(
            connectionState = connectionState,
            deviceName = deviceName,
            deviceAddress = deviceAddress,
            isConnected = isConnected,
            packetsPerSec = rate,
            lastPacketBytes = lastPacketBytes,
            detailMessage = detailMessage
        )
    }
}
