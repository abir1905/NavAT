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
import com.example.navat.navigation.HudRepository
import com.example.navat.navigation.HybridHudPhase
import com.example.navat.navigation.HybridLinkStatus
import com.example.navat.navigation.LiveProjectionScratch
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.coroutines.yield
import java.io.ByteArrayOutputStream
import java.io.IOException
import java.io.InputStream
import java.io.OutputStream
import java.net.DatagramPacket
import java.net.DatagramSocket
import java.net.InetAddress
import java.net.InetSocketAddress
import java.nio.charset.StandardCharsets
import java.util.UUID
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong

sealed class HandshakeResponse {
    data class IpAssigned(val ip: String) : HandshakeResponse()
    data object WifiFailed : HandshakeResponse()
    data object Unknown : HandshakeResponse()
}

data class ScannedWifi(
    val ssid: String,
    val rssi: Int
)

sealed class WifiScanResult {
    data class Success(val networks: List<ScannedWifi>) : WifiScanResult()
    data class Failure(val message: String) : WifiScanResult()
}

/**
 * Hybrid Bluetooth-to-Hotspot Wi-Fi UDP transmitter to the ESP32 HUD ("DisplayESP"):
 *
 * - **Phase 1 (Bluetooth Handshake on [Dispatchers.IO]):**
 *   Connects via Classic Bluetooth SPP (`00001101-0000-1000-8000-00805F9B34FB`), sends a single
 *   UTF-8 line `"WIFI:$hotspotSsid\t$hotspotPass\n"`, and waits up to 15 seconds for `"IP:<ip>"`
 *   or `"ERR:WIFI_FAIL"`. Immediately closes the [BluetoothSocket] once answered or timed out.
 * - **Phase 2 (50 Hz Raw UDP Streaming on [Dispatchers.IO]):**
 *   Opens a standard unbound [DatagramSocket] (never binds to `TRANSPORT_WIFI` so cellular 4G/5G
 *   internet stays completely untouched and the phone routes hotspot clients natively) and streams
 *   raw little-endian `"MP"` binary packets from [UdpMapSerializer] (no 4-byte BT header) to
 *   `esp32Ip:4210` at 50 Hz (every 20 ms).
 */
object Esp32HybridTransmitter {

    val SPP_UUID: UUID = UUID.fromString("00001101-0000-1000-8000-00805F9B34FB")
    const val DEFAULT_DEVICE_NAME = "DisplayESP"
    const val DEFAULT_UDP_PORT = 4210
    const val UDP_FRAME_INTERVAL_MS = 33L // ~30 Hz steady UDP pacing
    const val HANDSHAKE_READ_TIMEOUT_MS = 15_000L
    const val SCAN_READ_TIMEOUT_MS = 10_000L
    const val BYE_REPEAT_COUNT = 3
    const val BYE_RETRY_INTERVAL_MS = 30L
    const val KEEPALIVE_INTERVAL_MS = 1_500L
    const val DISCONNECT_COOLDOWN_MS = 1_200L

    const val CMD_SCAN = "SCAN\n"
    const val CMD_BYE = "BYE"
    const val CMD_KEEPALIVE = "KA"
    const val PREFIX_IP = "IP:"
    const val RESPONSE_WIFI_FAIL = "ERR:WIFI_FAIL"
    const val PREFIX_NET = "NET:"
    const val RESPONSE_SCAN_DONE = "SCAN_DONE"

    const val STATUS_TAP_TO_CONNECT = "HUD: Tap to Connect (BT -> Hotspot)"
    const val STATUS_BT_HANDSHAKE = "BT Handshake..."
    const val STATUS_JOINING_HOTSPOT = "ESP32 Joining Hotspot..."
    const val STATUS_WIFI_FAIL = "Hotspot not found — turn on 2.4GHz Hotspot"
    const val STATUS_DISCONNECTED = "HUD Disconnected"
    const val STATUS_RESETTING_ESP32 = "Resetting ESP32..."

    private const val PREFS_NAME = "navat_prefs"
    private const val KEY_HOTSPOT_SSID = "hybrid_hotspot_ssid"
    private const val KEY_HOTSPOT_PASSWORD = "hybrid_hotspot_password"
    private const val KEY_BT_DEVICE_NAME = "esp32_bt_device_name"
    private const val KEY_BT_DEVICE_ADDRESS = "esp32_bt_device_address"

    const val UDP_DSCP_EF_TRAFFIC_CLASS = 0xB8
    private const val STATUS_PUBLISH_INTERVAL_MS = 250L
    private const val LIVE_STATUS_PUBLISH_INTERVAL_MS = 1_000L

    private val ioScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val frameChannel = Channel<MapPacket>(Channel.CONFLATED)
    private val btMutex = Mutex()

    private val stateLock = Any()
    private val udpSendLock = Any()
    private var appContext: Context? = null
    private var uiClientActive = false
    private var uiSessionAlive = false
    private var navClientActive = false

    private var handshakeJob: Job? = null
    private var disconnectJob: Job? = null
    private var udpWriterJob: Job? = null
    private var staticPreviewTickerJob: Job? = null
    private var keepaliveJob: Job? = null

    @Volatile
    private var isDisconnecting = false

    private var disconnectCooldownUntilElapsedMs = 0L

    private var pendingHandshakeSocket: BluetoothSocket? = null
    private var activeBtSocket: BluetoothSocket? = null
    private var activeBtInputStream: InputStream? = null
    private var activeBtOutputStream: OutputStream? = null
    private var activeBtDeviceAddress: String = ""
    private var activeBtDeviceName: String = ""

    @Volatile
    private var udpSocket: DatagramSocket? = null

    // Reusable zero-allocation packet buffers: liveTxBuffer owned strictly by 30 Hz IO coroutine;
    // writerTxBuffer protected by udpSendLock for preview/manual updates.
    private val liveTxBuffer = ByteArray(UdpMapSerializer.MAX_PACKET_BUFFER_BYTES)
    private val liveTxDatagram = DatagramPacket(liveTxBuffer, UdpMapSerializer.MAX_PACKET_BUFFER_BYTES)
    private val writerTxBuffer = ByteArray(UdpMapSerializer.MAX_PACKET_BUFFER_BYTES)
    private val writerTxDatagram = DatagramPacket(writerTxBuffer, UdpMapSerializer.MAX_PACKET_BUFFER_BYTES)

    @Volatile
    private var hotspotSsid: String = ""

    @Volatile
    private var hotspotPassword: String = ""

    @Volatile
    private var targetDeviceName: String = DEFAULT_DEVICE_NAME

    @Volatile
    private var targetDeviceAddress: String = ""

    @Volatile
    private var esp32Ip: String? = null

    @Volatile
    private var cachedTargetAddress: InetAddress? = null

    @Volatile
    private var cachedAddressIp: String? = null

    @Volatile
    private var staticPreviewPacket: MapPacket? = null

    @Volatile
    private var latestAnyPacket: MapPacket? = null

    @Volatile
    private var lastPacketBytes: Int = 0

    @Volatile
    private var lastStatusPublishElapsedMs: Long = 0L

    @Volatile
    private var currentPhase: HybridHudPhase = HybridHudPhase.IDLE

    @Volatile
    private var currentDetailMessage: String = ""

    private val sequenceCounter = AtomicInteger(0)
    private val udpTxCount = AtomicLong(0L)
    private val consecutiveUdpErrors = AtomicInteger(0)
    private val fpsSecondEpoch = AtomicLong(0L)
    private val fpsCurrentSecondCount = AtomicInteger(0)
    private val fpsLastSecondCount = AtomicInteger(0)

    fun buildByePacket(): ByteArray = byteArrayOf(0x42, 0x59, 0x45)

    fun buildKeepalivePacket(): ByteArray = byteArrayOf(0x4B, 0x41)

    fun formatWifiCredentialsLine(ssid: String, password: String): String {
        val cleanSsid = ssid.replace("\r", "").replace("\n", "").replace("\t", " ").trim()
        val cleanPass = password.replace("\r", "").replace("\n", "")
        return "WIFI:$cleanSsid\t$cleanPass\n"
    }

    fun parseHandshakeResponse(rawLine: String): HandshakeResponse {
        val line = rawLine.trim()
        if (line.startsWith(PREFIX_IP)) {
            val candidate = line.removePrefix(PREFIX_IP).trim()
            if (isValidIpOrHost(candidate)) {
                return HandshakeResponse.IpAssigned(candidate)
            }
            return HandshakeResponse.Unknown
        }
        if (line == RESPONSE_WIFI_FAIL) {
            return HandshakeResponse.WifiFailed
        }
        return HandshakeResponse.Unknown
    }

    fun isScanDoneLine(rawLine: String): Boolean {
        return rawLine.trim() == RESPONSE_SCAN_DONE
    }

    fun parseScannedWifiLine(rawLine: String): ScannedWifi? {
        val trimmed = rawLine.trimEnd('\r', '\n')
        if (!trimmed.startsWith(PREFIX_NET)) return null
        val body = trimmed.removePrefix(PREFIX_NET)
        val tabIndex = body.lastIndexOf('\t')
        if (tabIndex <= 0) return null
        val ssid = body.substring(0, tabIndex).replace("\r", "").replace("\n", "")
        if (ssid.isBlank()) return null
        val rssi = body.substring(tabIndex + 1).trim().toIntOrNull() ?: return null
        return ScannedWifi(ssid = ssid, rssi = rssi)
    }

    fun deduplicateAndSortScannedNetworks(items: List<ScannedWifi>): List<ScannedWifi> {
        if (items.isEmpty()) return emptyList()
        val bySsid = LinkedHashMap<String, ScannedWifi>(items.size)
        for (item in items) {
            val existing = bySsid[item.ssid]
            if (existing == null || item.rssi > existing.rssi) {
                bySsid[item.ssid] = item
            }
        }
        return bySsid.values.sortedWith(
            compareByDescending<ScannedWifi> { it.rssi }
                .thenBy { it.ssid.lowercase() }
        )
    }

    fun buildStatusPillText(status: HybridLinkStatus, hasBtPermission: Boolean): String {
        return when (status.phase) {
            HybridHudPhase.IDLE -> STATUS_TAP_TO_CONNECT
            HybridHudPhase.BT_HANDSHAKE -> STATUS_BT_HANDSHAKE
            HybridHudPhase.JOINING_HOTSPOT -> STATUS_JOINING_HOTSPOT
            HybridHudPhase.HOTSPOT_UDP_ONLY -> {
                val ip = status.esp32Ip.orEmpty().ifEmpty { "0.0.0.0" }
                "HUD Live: $ip (30Hz UDP)"
            }
            HybridHudPhase.WIFI_FAIL -> STATUS_WIFI_FAIL
            HybridHudPhase.DISCONNECTED -> {
                if (status.detailMessage == STATUS_RESETTING_ESP32) {
                    STATUS_RESETTING_ESP32
                } else if (!hasBtPermission && status.detailMessage.isBlank()) {
                    "$STATUS_DISCONNECTED • Grant Bluetooth"
                } else if (status.detailMessage.isNotBlank()) {
                    "$STATUS_DISCONNECTED • ${status.detailMessage}"
                } else {
                    STATUS_DISCONNECTED
                }
            }
        }
    }

    private fun isValidIpOrHost(value: String): Boolean {
        if (value.isEmpty() || value.any { it.isWhitespace() }) return false
        val ipv4Parts = value.split('.')
        if (ipv4Parts.size == 4 && ipv4Parts.all { part ->
                val num = part.toIntOrNull()
                num != null && num in 0..255
            }
        ) {
            return true
        }
        // Also allow valid IPv6 literals or hostnames without spaces/control chars.
        return value.contains(':') || value.all { ch ->
            ch.isLetterOrDigit() || ch == '.' || ch == '-'
        }
    }

    fun initConfig(context: Context) {
        val appCtx = context.applicationContext
        val prefs = appCtx.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
        val savedSsid = prefs.getString(KEY_HOTSPOT_SSID, "").orEmpty()
        val savedPass = prefs.getString(KEY_HOTSPOT_PASSWORD, "").orEmpty()
        val savedName = prefs.getString(KEY_BT_DEVICE_NAME, DEFAULT_DEVICE_NAME)
            ?.trim()
            ?.takeIf { it.isNotEmpty() }
            ?: DEFAULT_DEVICE_NAME
        val savedAddress = prefs.getString(KEY_BT_DEVICE_ADDRESS, "").orEmpty().trim()

        synchronized(stateLock) {
            appContext = appCtx
        }
        hotspotSsid = savedSsid
        hotspotPassword = savedPass
        targetDeviceName = savedName
        targetDeviceAddress = savedAddress

        publishStatus(force = true)
    }

    fun getHotspotSsid(context: Context): String {
        initConfigIfNeeded(context)
        return hotspotSsid
    }

    fun getHotspotPassword(context: Context): String {
        initConfigIfNeeded(context)
        return hotspotPassword
    }

    fun getSelectedDeviceName(context: Context): String {
        initConfigIfNeeded(context)
        return targetDeviceName
    }

    fun getSelectedDeviceAddress(context: Context): String {
        initConfigIfNeeded(context)
        return targetDeviceAddress
    }

    fun getStatus(): HybridLinkStatus {
        refreshRateMetrics()
        return HudRepository.hybridStatus.value
    }

    fun getEsp32Ip(): String? = esp32Ip

    fun getUdpTxCount(): Long = udpTxCount.get()

    fun isBluetoothActive(): Boolean {
        if (currentPhase == HybridHudPhase.HOTSPOT_UDP_ONLY) return false
        return synchronized(stateLock) {
            activeBtSocket?.isConnected == true ||
                pendingHandshakeSocket != null ||
                handshakeJob?.isActive == true
        }
    }

    fun saveConfigAndConnect(
        context: Context,
        ssid: String,
        password: String,
        deviceName: String,
        deviceAddress: String
    ) {
        val appCtx = context.applicationContext
        val cleanSsid = ssid.replace("\r", "").replace("\n", "").trim()
        val cleanPass = password.replace("\r", "").replace("\n", "")
        val cleanName = deviceName.trim().ifEmpty { DEFAULT_DEVICE_NAME }
        val cleanAddress = deviceAddress.trim()

        appCtx.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE).edit {
            putString(KEY_HOTSPOT_SSID, cleanSsid)
            putString(KEY_HOTSPOT_PASSWORD, cleanPass)
            putString(KEY_BT_DEVICE_NAME, cleanName)
            putString(KEY_BT_DEVICE_ADDRESS, cleanAddress)
        }

        synchronized(stateLock) {
            appContext = appCtx
        }
        hotspotSsid = cleanSsid
        hotspotPassword = cleanPass
        targetDeviceName = cleanName
        targetDeviceAddress = cleanAddress

        connectHud(appCtx)
    }

    fun connectHud(context: Context) {
        val appCtx = context.applicationContext
        initConfig(appCtx)
        synchronized(stateLock) {
            appContext = appCtx
            uiSessionAlive = true
            cancelHandshakeLocked(closeReusableSocket = false)
            stopStaticPreviewTickerLocked()
            stopKeepaliveLocked()
            stopUdpWriterAndDrainChannelLocked()
            val pendingDisconnect = isDisconnecting || disconnectJob?.isActive == true
            if (!pendingDisconnect) {
                closeUdpSocketLocked()
                esp32Ip = null
                cachedTargetAddress = null
                cachedAddressIp = null
            }
            consecutiveUdpErrors.set(0)
            resetFpsCountersLockFree()
        }
        startPhase1Handshake(appCtx)
    }

    /**
     * Connects (or reuses the open Classic Bluetooth SPP socket) to the selected paired ESP32
     * device, sends `"SCAN\n"`, and collects `"NET:<ssid>\t<rssi>"` lines until `"SCAN_DONE"`
     * (10-second timeout). Keeps the Bluetooth socket open so `"WIFI:<ssid>\t<pass>\n"` can
     * immediately follow without reconnecting.
     */
    suspend fun scanWifiNetworks(): WifiScanResult {
        val ctx = synchronized(stateLock) { appContext }
            ?: return WifiScanResult.Failure("Bluetooth context not initialized")
        return scanWifiNetworks(ctx)
    }

    @SuppressLint("MissingPermission")
    suspend fun scanWifiNetworks(
        context: Context,
        deviceName: String? = null,
        deviceAddress: String? = null
    ): WifiScanResult = withContext(Dispatchers.IO) {
        val appCtx = context.applicationContext
        initConfigIfNeeded(appCtx)

        val desiredName = deviceName?.trim()?.takeIf { it.isNotEmpty() } ?: targetDeviceName
        val desiredAddress = deviceAddress?.trim() ?: targetDeviceAddress
        targetDeviceName = desiredName
        targetDeviceAddress = desiredAddress

        if (!hasBluetoothConnectPermission(appCtx)) {
            return@withContext WifiScanResult.Failure("Grant Nearby Devices (Bluetooth) permission first.")
        }
        val adapter = getBluetoothAdapter(appCtx)
        if (adapter == null || !adapter.isEnabled) {
            return@withContext WifiScanResult.Failure("Turn on Bluetooth to scan via ESP32.")
        }
        val device = resolveTargetDevice(appCtx, adapter)
            ?: return@withContext WifiScanResult.Failure("Pair \"$desiredName\" in Bluetooth Settings first.")

        val resolvedName = safeDeviceName(appCtx, device) ?: desiredName
        val resolvedAddress = device.address.orEmpty()

        awaitDisconnectCooldownIfNeeded()

        btMutex.withLock {
            var socket: BluetoothSocket? = null
            var keepSocketOpen = false
            try {
                if (hasBluetoothScanPermission(appCtx)) {
                    runCatching { adapter.cancelDiscovery() }
                }

                val reused = acquireReusableSocketLocked(resolvedName, resolvedAddress)
                if (reused != null) {
                    try {
                        reused.outputStream.write(CMD_SCAN.toByteArray(StandardCharsets.UTF_8))
                        reused.outputStream.flush()
                        socket = reused
                    } catch (_: IOException) {
                        closeSocketQuietly(reused)
                        socket = null
                    }
                }

                if (socket == null) {
                    val fresh = connectRfcommWithFallback(device)
                    fresh.outputStream.write(CMD_SCAN.toByteArray(StandardCharsets.UTF_8))
                    fresh.outputStream.flush()
                    socket = fresh
                }

                val activeSocket = socket
                val inputStream = activeSocket.inputStream
                val outputStream = activeSocket.outputStream
                synchronized(stateLock) {
                    pendingHandshakeSocket = activeSocket
                    activeBtInputStream = inputStream
                    activeBtOutputStream = outputStream
                }

                val collected = mutableListOf<ScannedWifi>()
                val timedOut = AtomicBoolean(false)
                var scanDone = false

                coroutineScope {
                    val scopeJob = coroutineContext[Job]
                    val cancelHandle = scopeJob?.invokeOnCompletion { cause ->
                        if (cause != null) {
                            runCatching { activeSocket.close() }
                        }
                    }
                    val timeoutJob = launch {
                        delay(SCAN_READ_TIMEOUT_MS)
                        timedOut.set(true)
                        runCatching { activeSocket.close() }
                    }
                    try {
                        while (isActive) {
                            val line = readLineUtf8(inputStream) ?: break
                            if (isScanDoneLine(line)) {
                                scanDone = true
                                break
                            }
                            parseScannedWifiLine(line)?.let { collected += it }
                        }
                    } catch (_: IOException) {
                        // Timeout or socket closed.
                    } finally {
                        cancelHandle?.dispose()
                        timeoutJob.cancel()
                    }
                }

                if (scanDone || !timedOut.get()) {
                    if (activeSocket.isConnected) {
                        storeReusableSocketLocked(
                            socket = activeSocket,
                            input = inputStream,
                            output = outputStream,
                            resolvedName = resolvedName,
                            resolvedAddress = resolvedAddress
                        )
                        keepSocketOpen = true
                    }
                    WifiScanResult.Success(deduplicateAndSortScannedNetworks(collected))
                } else if (collected.isNotEmpty()) {
                    // Timeout after receiving partial results; socket was closed by timeoutJob.
                    WifiScanResult.Success(deduplicateAndSortScannedNetworks(collected))
                } else {
                    WifiScanResult.Failure("ESP32 scan timed out (10s). Ensure ESP32 is waiting on Bluetooth.")
                }
            } catch (_: SecurityException) {
                WifiScanResult.Failure("Bluetooth permission missing.")
            } catch (_: IOException) {
                WifiScanResult.Failure("Could not connect to $resolvedName over Bluetooth.")
            } finally {
                synchronized(stateLock) {
                    if (pendingHandshakeSocket === socket) {
                        pendingHandshakeSocket = null
                    }
                }
                if (!keepSocketOpen) {
                    closeSocketQuietly(socket)
                }
            }
        }
    }

    /**
     * Closes an idle Bluetooth SPP socket left open after scanning if the user cancels the dialog
     * without connecting. Does nothing if a handshake is actively running.
     */
    fun closeIdleScanSocket() {
        synchronized(stateLock) {
            if (handshakeJob?.isActive == true) return
            closeReusableSocketLocked()
        }
    }

    /**
     * Auto-recovery entry point: if `HOTSPOT_UDP_ONLY` is already active with a known `esp32Ip`,
     * never touches Bluetooth—only ensures the reusable UDP `DatagramSocket` is open.
     * Otherwise, if `esp32Ip` is unknown and Hotspot SSID is saved, starts Phase 1 handshake.
     */
    fun ensureConnectedIfConfigured(context: Context) {
        val appCtx = context.applicationContext
        initConfigIfNeeded(appCtx)
        val disconnectingNow = synchronized(stateLock) {
            isDisconnecting || disconnectJob?.isActive == true
        }
        if (disconnectingNow) return

        val ip = esp32Ip
        if (!ip.isNullOrBlank() || currentPhase == HybridHudPhase.HOTSPOT_UDP_ONLY) {
            if (!ip.isNullOrBlank()) {
                ensurePhase2SocketOpen()
            }
            return
        }
        val alreadyHandshaking = synchronized(stateLock) { handshakeJob?.isActive == true }
        if (alreadyHandshaking) return
        if (hotspotSsid.isNotBlank() && hasBluetoothConnectPermission(appCtx)) {
            startPhase1Handshake(appCtx)
        }
    }

    fun onUiSessionCreated(context: Context) {
        val appCtx = context.applicationContext
        initConfigIfNeeded(appCtx)
        synchronized(stateLock) {
            appContext = appCtx
            uiSessionAlive = true
        }
    }

    fun onUiSessionDestroyed() {
        val shouldDisconnect: Boolean
        synchronized(stateLock) {
            uiSessionAlive = false
            uiClientActive = false
            stopStaticPreviewTickerLocked()
            if (!navClientActive) {
                stopKeepaliveLocked()
                shouldDisconnect = !isDisconnecting && (
                    (currentPhase == HybridHudPhase.HOTSPOT_UDP_ONLY && !esp32Ip.isNullOrBlank()) ||
                        currentPhase == HybridHudPhase.BT_HANDSHAKE ||
                        currentPhase == HybridHudPhase.JOINING_HOTSPOT ||
                        handshakeJob?.isActive == true
                    )
                if (!shouldDisconnect && !isDisconnecting) {
                    closeUdpSocketLocked()
                }
            } else {
                shouldDisconnect = false
            }
        }
        if (shouldDisconnect) {
            disconnect()
        }
    }

    fun disconnect() {
        synchronized(stateLock) {
            cancelHandshakeLocked(closeReusableSocket = true)
            teardownBluetoothCompletelyLocked()
            stopStaticPreviewTickerLocked()
            stopKeepaliveLocked()
            stopUdpWriterAndDrainChannelLocked()

            if (isDisconnecting) {
                return
            }

            val activeIp = esp32Ip?.takeIf { it.isNotBlank() }
            if (currentPhase == HybridHudPhase.HOTSPOT_UDP_ONLY && activeIp != null) {
                isDisconnecting = true
                currentPhase = HybridHudPhase.DISCONNECTED
                currentDetailMessage = STATUS_RESETTING_ESP32
                publishStatus(force = true)
                val job = ioScope.launch(start = CoroutineStart.LAZY) {
                    runByeAndCooldownOnIo(activeIp)
                }
                disconnectJob = job
                job.start()
            } else {
                val inCooldown = disconnectJob?.isActive == true
                if (!inCooldown) {
                    closeUdpSocketLocked()
                    esp32Ip = null
                    cachedTargetAddress = null
                    cachedAddressIp = null
                    consecutiveUdpErrors.set(0)
                    lastPacketBytes = 0
                    resetFpsCountersLockFree()
                    currentPhase = HybridHudPhase.IDLE
                    currentDetailMessage = ""
                    publishStatus(force = true)
                }
            }
        }
    }

    fun setUiActive(context: Context, active: Boolean) {
        val appCtx = context.applicationContext
        initConfigIfNeeded(appCtx)
        synchronized(stateLock) {
            appContext = appCtx
            uiClientActive = active
            if (active) {
                uiSessionAlive = true
            }
        }
        if (active) {
            val hotspotReady = synchronized(stateLock) {
                !isDisconnecting &&
                    currentPhase == HybridHudPhase.HOTSPOT_UDP_ONLY &&
                    !esp32Ip.isNullOrBlank()
            }
            if (hotspotReady) {
                ensurePhase2SocketOpen()
                if (!navClientActive) {
                    ensureKeepaliveStarted()
                    if (staticPreviewPacket != null) {
                        ensureStaticPreviewTickerStarted()
                    }
                }
            }
        } else {
            synchronized(stateLock) {
                stopStaticPreviewTickerLocked()
                if (!navClientActive &&
                    !isDisconnecting &&
                    currentPhase != HybridHudPhase.HOTSPOT_UDP_ONLY
                ) {
                    closeUdpSocketLocked()
                }
            }
        }
    }

    fun setNavigationActive(context: Context, active: Boolean) {
        val appCtx = context.applicationContext
        initConfigIfNeeded(appCtx)
        synchronized(stateLock) {
            appContext = appCtx
            navClientActive = active
            if (active) {
                stopStaticPreviewTickerLocked()
                stopKeepaliveLocked()
            }
        }
        if (active) {
            val hotspotReady = synchronized(stateLock) {
                !isDisconnecting &&
                    (!esp32Ip.isNullOrBlank() || currentPhase == HybridHudPhase.HOTSPOT_UDP_ONLY)
            }
            if (hotspotReady) {
                ensurePhase2SocketOpen()
            } else {
                ensureConnectedIfConfigured(appCtx)
            }
        } else {
            val shouldDisconnectOrphanedSession: Boolean
            synchronized(stateLock) {
                val hotspotActive = !isDisconnecting &&
                    currentPhase == HybridHudPhase.HOTSPOT_UDP_ONLY &&
                    !esp32Ip.isNullOrBlank()
                if (!uiSessionAlive) {
                    stopKeepaliveLocked()
                    shouldDisconnectOrphanedSession = hotspotActive
                    if (!isDisconnecting && !hotspotActive) {
                        closeUdpSocketLocked()
                    }
                } else if (hotspotActive) {
                    shouldDisconnectOrphanedSession = false
                    ensurePhase2SocketOpen()
                    ensureKeepaliveStarted()
                    if (uiClientActive && staticPreviewPacket != null) {
                        ensureStaticPreviewTickerStarted()
                    }
                } else {
                    shouldDisconnectOrphanedSession = false
                    if (!isDisconnecting) {
                        closeUdpSocketLocked()
                    }
                }
            }
            if (shouldDisconnectOrphanedSession) {
                disconnect()
            }
        }
    }

    fun setStaticPreviewPacket(packet: MapPacket?) {
        staticPreviewPacket = packet
        if (packet != null) {
            latestAnyPacket = packet
            sendHudFrame(packet)
            if (!isDisconnecting &&
                !navClientActive &&
                currentPhase == HybridHudPhase.HOTSPOT_UDP_ONLY &&
                !esp32Ip.isNullOrBlank()
            ) {
                if (uiSessionAlive) {
                    ensureKeepaliveStarted()
                }
                if (uiClientActive) {
                    ensureStaticPreviewTickerStarted()
                }
            }
        } else {
            synchronized(stateLock) {
                stopStaticPreviewTickerLocked()
            }
        }
    }

    fun sendHudFrame(packet: MapPacket) {
        latestAnyPacket = packet
        if (isDisconnecting || currentPhase != HybridHudPhase.HOTSPOT_UDP_ONLY || esp32Ip.isNullOrBlank()) return
        ensureUdpWriterStarted()
        frameChannel.trySend(packet)
    }

    fun isUdpStreamingToEsp32(): Boolean {
        return !isDisconnecting &&
            currentPhase == HybridHudPhase.HOTSPOT_UDP_ONLY &&
            !esp32Ip.isNullOrBlank()
    }

    /**
     * Lock-free, zero-allocation 30 Hz UDP transmit invoked directly from
     * [com.example.navat.service.NavigationForegroundService]'s single IO loop.
     */
    fun sendLiveScratchOnIo(scratch: LiveProjectionScratch): Boolean {
        if (isDisconnecting) return false
        val ip = esp32Ip ?: return false
        if (currentPhase != HybridHudPhase.HOTSPOT_UDP_ONLY) return false

        val addr = resolveAddress(ip) ?: return false
        val socket = ensurePhase2SocketOpen() ?: return false
        if (socket.isClosed) return false

        val seq = sequenceCounter.getAndIncrement() and 0xFFFF
        val payloadLen = UdpMapSerializer.serializeScratchInto(
            scratch = scratch,
            sequenceNumber = seq,
            callState = HudRepository.callState.value,
            outBuffer = liveTxBuffer
        )

        return try {
            liveTxDatagram.address = addr
            liveTxDatagram.port = DEFAULT_UDP_PORT
            liveTxDatagram.setData(liveTxBuffer, 0, payloadLen)
            socket.send(liveTxDatagram)

            udpTxCount.incrementAndGet()
            consecutiveUdpErrors.set(0)
            val nowMs = SystemClock.elapsedRealtime()
            recordUdpTxTimestampLockFree(nowMs)
            lastPacketBytes = payloadLen
            if ((nowMs - lastStatusPublishElapsedMs) >= LIVE_STATUS_PUBLISH_INTERVAL_MS) {
                publishStatusLockFree(nowMs)
            }
            true
        } catch (_: IOException) {
            consecutiveUdpErrors.incrementAndGet()
            if (socket.isClosed) {
                synchronized(stateLock) {
                    if (udpSocket === socket) {
                        udpSocket = null
                    }
                }
            }
            false
        } catch (_: Exception) {
            false
        }
    }

    /**
     * Direct UDP transmit invoked on the ForegroundService's own [Dispatchers.IO] coroutine loop
     * so locked-screen 50 Hz projection + UDP transmission run inside a single service coroutine.
     */
    fun sendHudFrameOnIo(packet: MapPacket) {
        latestAnyPacket = packet
        if (isDisconnecting || currentPhase != HybridHudPhase.HOTSPOT_UDP_ONLY || esp32Ip.isNullOrBlank()) return
        transmitUdpOnIo(packet)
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

    private fun initConfigIfNeeded(context: Context) {
        val hasAppCtx = synchronized(stateLock) { appContext != null }
        if (!hasAppCtx) {
            initConfig(context)
        }
    }

    private fun startPhase1Handshake(appCtx: Context) {
        synchronized(stateLock) {
            cancelHandshakeLocked(closeReusableSocket = false)
            handshakeJob = ioScope.launch {
                runPhase1Handshake(appCtx)
            }
        }
    }

    @SuppressLint("MissingPermission")
    private suspend fun runPhase1Handshake(ctx: Context) {
        awaitDisconnectCooldownIfNeeded()
        if (!currentCoroutineContext().isActive) return

        val ssid = hotspotSsid.trim()
        val password = hotspotPassword
        if (ssid.isEmpty()) {
            currentPhase = HybridHudPhase.IDLE
            currentDetailMessage = "Set Hotspot SSID first"
            publishStatus(force = true)
            return
        }

        if (!hasBluetoothConnectPermission(ctx)) {
            currentPhase = HybridHudPhase.DISCONNECTED
            currentDetailMessage = "Grant Bluetooth permission"
            publishStatus(force = true)
            return
        }

        val adapter = getBluetoothAdapter(ctx)
        if (adapter == null || !adapter.isEnabled) {
            currentPhase = HybridHudPhase.DISCONNECTED
            currentDetailMessage = "Bluetooth is turned off"
            publishStatus(force = true)
            return
        }

        val device = resolveTargetDevice(ctx, adapter)
        if (device == null) {
            currentPhase = HybridHudPhase.DISCONNECTED
            currentDetailMessage = "Pair \"$targetDeviceName\" first"
            publishStatus(force = true)
            return
        }

        val resolvedName = safeDeviceName(ctx, device) ?: targetDeviceName
        val resolvedAddress = device.address.orEmpty()
        targetDeviceName = resolvedName
        if (resolvedAddress.isNotEmpty()) {
            targetDeviceAddress = resolvedAddress
        }

        currentPhase = HybridHudPhase.BT_HANDSHAKE
        currentDetailMessage = ""
        publishStatus(force = true)

        btMutex.withLock {
            var socket: BluetoothSocket? = null
            try {
                if (hasBluetoothScanPermission(ctx)) {
                    runCatching { adapter.cancelDiscovery() }
                }

                val credsBytes = formatWifiCredentialsLine(ssid, password)
                    .toByteArray(StandardCharsets.UTF_8)

                val reused = acquireReusableSocketLocked(resolvedName, resolvedAddress)
                if (reused != null) {
                    try {
                        reused.outputStream.write(credsBytes)
                        reused.outputStream.flush()
                        socket = reused
                    } catch (_: IOException) {
                        closeSocketQuietly(reused)
                        socket = null
                    }
                }

                if (socket == null) {
                    val fresh = connectRfcommWithFallback(device)
                    if (!currentCoroutineContext().isActive) {
                        closeSocketQuietly(fresh)
                        return
                    }
                    fresh.outputStream.write(credsBytes)
                    fresh.outputStream.flush()
                    socket = fresh
                }

                val activeSocket = socket
                val inputStream = activeSocket.inputStream
                val outputStream = activeSocket.outputStream
                synchronized(stateLock) {
                    pendingHandshakeSocket = activeSocket
                    activeBtInputStream = inputStream
                    activeBtOutputStream = outputStream
                }

                currentPhase = HybridHudPhase.JOINING_HOTSPOT
                currentDetailMessage = ""
                publishStatus(force = true)

                val timedOut = AtomicBoolean(false)
                var matchedResponse: HandshakeResponse? = null

                coroutineScope {
                    val timeoutJob = launch {
                        delay(HANDSHAKE_READ_TIMEOUT_MS)
                        timedOut.set(true)
                        runCatching { activeSocket.close() }
                    }
                    try {
                        while (isActive) {
                            val line = readLineUtf8(inputStream) ?: break
                            when (val parsed = parseHandshakeResponse(line)) {
                                is HandshakeResponse.IpAssigned -> {
                                    matchedResponse = parsed
                                    break
                                }
                                HandshakeResponse.WifiFailed -> {
                                    matchedResponse = parsed
                                    break
                                }
                                HandshakeResponse.Unknown -> continue
                            }
                        }
                    } catch (_: IOException) {
                        // Timeout or BT disconnect closed the socket.
                    } finally {
                        timeoutJob.cancel()
                    }
                }

                // Strict one-way handoff: immediately close and null BluetoothSocket, InputStream,
                // and OutputStream once Phase 1 finishes.
                synchronized(stateLock) {
                    teardownBluetoothCompletelyLocked(extraSocket = activeSocket)
                }
                socket = null

                when (val result = matchedResponse) {
                    is HandshakeResponse.IpAssigned -> {
                        esp32Ip = result.ip
                        cachedTargetAddress = null
                        cachedAddressIp = null
                        consecutiveUdpErrors.set(0)
                        ensurePhase2SocketOpen()
                        currentPhase = HybridHudPhase.HOTSPOT_UDP_ONLY
                        currentDetailMessage = ""
                        publishStatus(force = true)

                        ensureUdpWriterStarted()
                        val seedFrame = staticPreviewPacket ?: latestAnyPacket
                        if (seedFrame != null) {
                            frameChannel.trySend(seedFrame)
                        }
                        if (staticPreviewPacket != null && !navClientActive && uiClientActive) {
                            ensureStaticPreviewTickerStarted()
                        }
                        if (!navClientActive && uiSessionAlive) {
                            ensureKeepaliveStarted()
                        }
                    }
                    HandshakeResponse.WifiFailed -> {
                        if (currentPhase != HybridHudPhase.HOTSPOT_UDP_ONLY) {
                            esp32Ip = null
                            currentPhase = HybridHudPhase.WIFI_FAIL
                            currentDetailMessage = STATUS_WIFI_FAIL
                            publishStatus(force = true)
                        }
                    }
                    else -> {
                        if (currentCoroutineContext().isActive &&
                            currentPhase != HybridHudPhase.HOTSPOT_UDP_ONLY
                        ) {
                            esp32Ip = null
                            currentPhase = HybridHudPhase.DISCONNECTED
                            currentDetailMessage = if (timedOut.get()) {
                                "Timed out (15s)"
                            } else {
                                "No IP response"
                            }
                            publishStatus(force = true)
                        }
                    }
                }
            } catch (_: SecurityException) {
                if (currentPhase != HybridHudPhase.HOTSPOT_UDP_ONLY) {
                    esp32Ip = null
                    currentPhase = HybridHudPhase.DISCONNECTED
                    currentDetailMessage = "Bluetooth permission missing"
                    publishStatus(force = true)
                }
            } catch (_: IOException) {
                // Once HOTSPOT_UDP_ONLY is active, Bluetooth disconnect/IOException is expected
                // (ESP32 calls SerialBT.end()) and must never clear esp32Ip or trigger BT reconnect.
                if (currentCoroutineContext().isActive &&
                    currentPhase != HybridHudPhase.HOTSPOT_UDP_ONLY
                ) {
                    esp32Ip = null
                    currentPhase = HybridHudPhase.DISCONNECTED
                    currentDetailMessage = "Could not reach $resolvedName"
                    publishStatus(force = true)
                }
            } finally {
                synchronized(stateLock) {
                    teardownBluetoothCompletelyLocked(extraSocket = socket)
                }
            }
        }
    }

    private fun readLineUtf8(input: InputStream): String? {
        val buffer = ByteArrayOutputStream(128)
        while (true) {
            val nextByte = input.read()
            if (nextByte == -1) {
                return if (buffer.size() > 0) {
                    String(buffer.toByteArray(), StandardCharsets.UTF_8)
                } else {
                    null
                }
            }
            if (nextByte == '\n'.code) {
                return String(buffer.toByteArray(), StandardCharsets.UTF_8)
            }
            if (nextByte != '\r'.code && buffer.size() < 512) {
                buffer.write(nextByte)
            }
        }
    }

    private fun acquireReusableSocketLocked(
        resolvedName: String,
        resolvedAddress: String
    ): BluetoothSocket? {
        synchronized(stateLock) {
            val candidate = activeBtSocket ?: return null
            val sameAddress = resolvedAddress.isNotEmpty() &&
                activeBtDeviceAddress.equals(resolvedAddress, ignoreCase = true)
            val sameName = resolvedAddress.isEmpty() &&
                activeBtDeviceName.equals(resolvedName, ignoreCase = true)
            if ((sameAddress || sameName) && candidate.isConnected) {
                activeBtSocket = null
                activeBtInputStream = null
                activeBtOutputStream = null
                activeBtDeviceAddress = ""
                activeBtDeviceName = ""
                return candidate
            }
            closeReusableSocketLocked()
            return null
        }
    }

    private fun storeReusableSocketLocked(
        socket: BluetoothSocket,
        input: InputStream,
        output: OutputStream,
        resolvedName: String,
        resolvedAddress: String
    ) {
        synchronized(stateLock) {
            if (activeBtSocket !== socket) {
                closeReusableSocketLocked()
            }
            activeBtSocket = socket
            activeBtInputStream = input
            activeBtOutputStream = output
            activeBtDeviceName = resolvedName
            activeBtDeviceAddress = resolvedAddress
        }
    }

    private fun closeReusableSocketLocked() {
        runCatching { activeBtInputStream?.close() }
        runCatching { activeBtOutputStream?.close() }
        runCatching { activeBtSocket?.close() }
        activeBtInputStream = null
        activeBtOutputStream = null
        activeBtSocket = null
        activeBtDeviceAddress = ""
        activeBtDeviceName = ""
    }

    private fun teardownBluetoothCompletelyLocked(extraSocket: BluetoothSocket? = null) {
        runCatching { activeBtInputStream?.close() }
        runCatching { activeBtOutputStream?.close() }
        runCatching { activeBtSocket?.close() }
        runCatching { pendingHandshakeSocket?.close() }
        if (extraSocket != null &&
            extraSocket !== activeBtSocket &&
            extraSocket !== pendingHandshakeSocket
        ) {
            runCatching { extraSocket.close() }
        }
        activeBtInputStream = null
        activeBtOutputStream = null
        activeBtSocket = null
        pendingHandshakeSocket = null
        activeBtDeviceAddress = ""
        activeBtDeviceName = ""
    }

    private fun closeSocketQuietly(socket: BluetoothSocket?) {
        runCatching { socket?.close() }
    }

    @SuppressLint("MissingPermission")
    private fun connectRfcommWithFallback(device: BluetoothDevice): BluetoothSocket {
        val primary = device.createRfcommSocketToServiceRecord(SPP_UUID)
        synchronized(stateLock) {
            pendingHandshakeSocket = primary
        }
        return try {
            primary.connect()
            primary
        } catch (primaryErr: IOException) {
            runCatching { primary.close() }
            val fallback = runCatching {
                device.createInsecureRfcommSocketToServiceRecord(SPP_UUID)
            }.getOrNull() ?: throw primaryErr

            synchronized(stateLock) {
                pendingHandshakeSocket = fallback
            }
            try {
                fallback.connect()
                fallback
            } catch (fallbackErr: IOException) {
                runCatching { fallback.close() }
                throw fallbackErr
            }
        }
    }

    private fun cancelHandshakeLocked(closeReusableSocket: Boolean) {
        handshakeJob?.cancel()
        handshakeJob = null
        runCatching { pendingHandshakeSocket?.close() }
        pendingHandshakeSocket = null
        if (closeReusableSocket) {
            closeReusableSocketLocked()
        }
    }

    internal fun createPhase2UdpSocket(): DatagramSocket {
        // Standard unbound DatagramSocket with reuseAddress = true and DSCP Expedited Forwarding
        // (0xB8) to prioritize WMM Wi-Fi TX without binding away from cellular/Private DNS.
        return DatagramSocket(null).apply {
            reuseAddress = true
            runCatching { trafficClass = UDP_DSCP_EF_TRAFFIC_CLASS }
            bind(InetSocketAddress(0))
        }
    }

    private fun ensurePhase2SocketOpen(): DatagramSocket? {
        val fast = udpSocket
        if (fast != null && !fast.isClosed) {
            return fast
        }
        synchronized(stateLock) {
            val existing = udpSocket
            if (existing != null && !existing.isClosed) {
                return existing
            }
            return runCatching {
                createPhase2UdpSocket().also { udpSocket = it }
            }.getOrNull()
        }
    }

    private fun closeUdpSocketLocked() {
        runCatching { udpSocket?.close() }
        udpSocket = null
    }

    private fun stopStaticPreviewTickerLocked() {
        staticPreviewTickerJob?.cancel()
        staticPreviewTickerJob = null
    }

    private fun stopKeepaliveLocked() {
        keepaliveJob?.cancel()
        keepaliveJob = null
    }

    private fun stopUdpWriterAndDrainChannelLocked() {
        udpWriterJob?.cancel()
        udpWriterJob = null
        while (frameChannel.tryReceive().isSuccess) {
            // Drain stale buffered frames so they cannot outlive disconnect().
        }
    }

    private suspend fun awaitDisconnectCooldownIfNeeded() {
        val pendingDisconnect = synchronized(stateLock) { disconnectJob }
        if (pendingDisconnect != null && pendingDisconnect.isActive) {
            pendingDisconnect.join()
        }
        val remainingMs = synchronized(stateLock) {
            disconnectCooldownUntilElapsedMs - SystemClock.elapsedRealtime()
        }
        if (remainingMs > 0L) {
            delay(remainingMs.coerceAtMost(DISCONNECT_COOLDOWN_MS))
        }
    }

    private suspend fun runByeAndCooldownOnIo(targetIp: String) {
        try {
            val addr = resolveAddress(targetIp)
            val socket = synchronized(stateLock) {
                val existing = udpSocket
                if (existing != null && !existing.isClosed) {
                    existing
                } else {
                    ensurePhase2SocketOpen()
                }
            }
            if (addr != null && socket != null && !socket.isClosed) {
                sendByeDatagramsOnIo(socket, addr, DEFAULT_UDP_PORT)
            }
        } finally {
            synchronized(udpSendLock) {
                synchronized(stateLock) {
                    closeUdpSocketLocked()
                    esp32Ip = null
                    cachedTargetAddress = null
                    cachedAddressIp = null
                    consecutiveUdpErrors.set(0)
                    lastPacketBytes = 0
                    resetFpsCountersLockFree()
                    disconnectCooldownUntilElapsedMs =
                        SystemClock.elapsedRealtime() + DISCONNECT_COOLDOWN_MS
                    isDisconnecting = false
                }
            }
        }

        // Allow ESP32 to finish rebooting into DisplayESP Bluetooth mode before
        // resetting the HUD status pill to a fresh BT -> Hotspot connect state.
        delay(DISCONNECT_COOLDOWN_MS)

        val selfJob = currentCoroutineContext()[Job]
        synchronized(stateLock) {
            if (disconnectJob === selfJob) {
                disconnectJob = null
            }
            if (handshakeJob?.isActive != true &&
                currentPhase == HybridHudPhase.DISCONNECTED &&
                currentDetailMessage == STATUS_RESETTING_ESP32
            ) {
                currentPhase = HybridHudPhase.IDLE
                currentDetailMessage = ""
                publishStatus(force = true)
            }
        }
    }

    internal suspend fun sendByeDatagramsOnIo(
        socket: DatagramSocket,
        address: InetAddress,
        port: Int = DEFAULT_UDP_PORT
    ) {
        val byeBytes = buildByePacket()
        for (attempt in 0 until BYE_REPEAT_COUNT) {
            if (!currentCoroutineContext().isActive) break
            synchronized(udpSendLock) {
                if (!socket.isClosed) {
                    runCatching {
                        val datagram = DatagramPacket(byeBytes, byeBytes.size, address, port)
                        socket.send(datagram)
                    }
                }
            }
            if (attempt < BYE_REPEAT_COUNT - 1) {
                delay(BYE_RETRY_INTERVAL_MS)
            }
        }
    }

    internal fun sendKeepaliveDatagramOnIo(
        socket: DatagramSocket,
        address: InetAddress,
        port: Int = DEFAULT_UDP_PORT
    ): Boolean {
        if (socket.isClosed) return false
        val kaBytes = buildKeepalivePacket()
        val datagram = DatagramPacket(kaBytes, kaBytes.size, address, port)
        socket.send(datagram)
        return true
    }

    private fun ensureUdpWriterStarted() {
        synchronized(stateLock) {
            if (isDisconnecting || currentPhase != HybridHudPhase.HOTSPOT_UDP_ONLY) return
            if (udpWriterJob?.isActive == true) return
            udpWriterJob = ioScope.launch {
                for (packet in frameChannel) {
                    if (isDisconnecting || currentPhase != HybridHudPhase.HOTSPOT_UDP_ONLY) {
                        continue
                    }
                    val freshest = drainLatestPacket(packet)
                    transmitUdpOnIo(freshest)
                }
            }
        }
    }

    private fun ensureStaticPreviewTickerStarted() {
        synchronized(stateLock) {
            if (staticPreviewTickerJob?.isActive == true) return
            if (isDisconnecting ||
                navClientActive ||
                !uiClientActive ||
                currentPhase != HybridHudPhase.HOTSPOT_UDP_ONLY
            ) {
                return
            }
            staticPreviewTickerJob = ioScope.launch {
                var nextTickElapsedMs = SystemClock.elapsedRealtime()
                while (isActive &&
                    !isDisconnecting &&
                    !navClientActive &&
                    uiClientActive &&
                    currentPhase == HybridHudPhase.HOTSPOT_UDP_ONLY
                ) {
                    val preview = staticPreviewPacket ?: break
                    frameChannel.trySend(preview)
                    nextTickElapsedMs += UDP_FRAME_INTERVAL_MS
                    val nowMs = SystemClock.elapsedRealtime()
                    val sleepMs = nextTickElapsedMs - nowMs
                    if (sleepMs > 0L) {
                        delay(sleepMs)
                    } else {
                        if (sleepMs < -UDP_FRAME_INTERVAL_MS) {
                            nextTickElapsedMs = nowMs
                        }
                        yield()
                    }
                }
            }
        }
    }

    private fun ensureKeepaliveStarted() {
        synchronized(stateLock) {
            if (keepaliveJob?.isActive == true) return
            if (isDisconnecting ||
                navClientActive ||
                !uiSessionAlive ||
                currentPhase != HybridHudPhase.HOTSPOT_UDP_ONLY ||
                esp32Ip.isNullOrBlank()
            ) {
                return
            }
            keepaliveJob = ioScope.launch {
                while (isActive &&
                    !isDisconnecting &&
                    !navClientActive &&
                    uiSessionAlive &&
                    currentPhase == HybridHudPhase.HOTSPOT_UDP_ONLY &&
                    !esp32Ip.isNullOrBlank()
                ) {
                    transmitKeepaliveOnIo()
                    delay(KEEPALIVE_INTERVAL_MS)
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

    private fun transmitKeepaliveOnIo() {
        if (isDisconnecting || navClientActive) return
        val ip = esp32Ip ?: return
        if (currentPhase != HybridHudPhase.HOTSPOT_UDP_ONLY) return

        val addr = resolveAddress(ip) ?: return

        synchronized(udpSendLock) {
            if (isDisconnecting || navClientActive) return
            if (currentPhase != HybridHudPhase.HOTSPOT_UDP_ONLY) return
            val socket = ensurePhase2SocketOpen() ?: return
            if (socket.isClosed) return

            try {
                sendKeepaliveDatagramOnIo(socket, addr, DEFAULT_UDP_PORT)
                consecutiveUdpErrors.set(0)
            } catch (_: IOException) {
                consecutiveUdpErrors.incrementAndGet()
                if (socket.isClosed) {
                    synchronized(stateLock) {
                        if (udpSocket === socket) {
                            udpSocket = null
                        }
                    }
                }
            } catch (_: Exception) {
                // Keep keepalive loop alive on transient issues.
            }
        }
    }

    private fun transmitUdpOnIo(packet: MapPacket) {
        if (isDisconnecting) return
        val ip = esp32Ip ?: return
        if (currentPhase != HybridHudPhase.HOTSPOT_UDP_ONLY) return

        val addr = resolveAddress(ip) ?: return

        synchronized(udpSendLock) {
            if (isDisconnecting || currentPhase != HybridHudPhase.HOTSPOT_UDP_ONLY) return
            val socket = ensurePhase2SocketOpen() ?: return
            if (socket.isClosed) return

            val seq = sequenceCounter.getAndIncrement() and 0xFFFF
            val payloadLen = UdpMapSerializer.serializeInto(
                packet = packet,
                sequenceNumber = seq,
                callState = HudRepository.callState.value,
                outBuffer = writerTxBuffer
            )

            try {
                writerTxDatagram.address = addr
                writerTxDatagram.port = DEFAULT_UDP_PORT
                writerTxDatagram.setData(writerTxBuffer, 0, payloadLen)
                socket.send(writerTxDatagram)

                udpTxCount.incrementAndGet()
                consecutiveUdpErrors.set(0)
                val nowMs = SystemClock.elapsedRealtime()
                recordUdpTxTimestampLockFree(nowMs)
                lastPacketBytes = payloadLen
                if ((nowMs - lastStatusPublishElapsedMs) >= STATUS_PUBLISH_INTERVAL_MS) {
                    publishStatusLockFree(nowMs)
                }
            } catch (_: IOException) {
                // Keep HOTSPOT_UDP_ONLY and esp32Ip intact; never trigger Bluetooth reconnect.
                consecutiveUdpErrors.incrementAndGet()
                if (socket.isClosed) {
                    synchronized(stateLock) {
                        if (udpSocket === socket) {
                            udpSocket = null
                        }
                    }
                }
            } catch (_: Exception) {
                // Keep 30 Hz loop alive on transient issues.
            }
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

    private fun resetFpsCountersLockFree() {
        fpsSecondEpoch.set(0L)
        fpsCurrentSecondCount.set(0)
        fpsLastSecondCount.set(0)
    }

    private fun recordUdpTxTimestampLockFree(nowMs: Long) {
        val sec = nowMs / 1_000L
        val prevSec = fpsSecondEpoch.get()
        if (sec == prevSec) {
            fpsCurrentSecondCount.incrementAndGet()
        } else if (fpsSecondEpoch.compareAndSet(prevSec, sec)) {
            val finished = fpsCurrentSecondCount.getAndSet(1)
            fpsLastSecondCount.set(if (sec - prevSec == 1L) finished else 0)
        } else {
            fpsCurrentSecondCount.incrementAndGet()
        }
    }

    private fun refreshRateMetrics(): Int {
        val sec = SystemClock.elapsedRealtime() / 1_000L
        val epoch = fpsSecondEpoch.get()
        return when (sec - epoch) {
            0L -> maxOf(fpsCurrentSecondCount.get(), fpsLastSecondCount.get())
            1L -> fpsLastSecondCount.get()
            else -> 0
        }
    }

    private fun publishStatus(force: Boolean) {
        val nowMs = SystemClock.elapsedRealtime()
        if (!force && (nowMs - lastStatusPublishElapsedMs) < STATUS_PUBLISH_INTERVAL_MS) {
            return
        }
        publishStatusLockFree(nowMs)
    }

    private fun publishStatusLockFree(nowMs: Long) {
        lastStatusPublishElapsedMs = nowMs
        val rate = refreshRateMetrics()
        val updated = HybridLinkStatus(
            phase = currentPhase,
            esp32Ip = esp32Ip,
            deviceName = targetDeviceName,
            deviceAddress = targetDeviceAddress,
            hotspotSsid = hotspotSsid,
            packetsPerSec = rate,
            lastPacketBytes = lastPacketBytes,
            detailMessage = currentDetailMessage
        )
        HudRepository.hybridStatus.value = updated
    }
}
