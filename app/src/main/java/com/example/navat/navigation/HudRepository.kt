package com.example.navat.navigation

import com.example.navat.MapPacket
import com.example.navat.maps.GeoPoint
import kotlinx.coroutines.flow.MutableStateFlow

/**
 * Ringing-only call alert state projected onto the 240 x 320 HUD while a call is ringing.
 */
data class CallAlertState(
    val isRinging: Boolean = false,
    val callerLabel: String = "Incoming Call"
)

/**
 * One-shot Home GPS fix status emitted by [com.example.navat.service.NavigationForegroundService]
 * so [com.example.navat.MainActivity] never hosts any location or sensor listeners directly.
 */
data class HomeFixResult(
    val requestId: Long = 0L,
    val point: GeoPoint? = null,
    val errorMessage: String? = null
)

/**
 * Active telemetry transport target to the ESP32 HUD or desktop visualizer.
 */
enum class HudTransportMode(val prefValue: String) {
    BLUETOOTH_SPP("BLUETOOTH_SPP"),
    WIFI_UDP("WIFI_UDP");

    companion object {
        fun fromPref(value: String?): HudTransportMode {
            return entries.firstOrNull { it.prefValue == value } ?: BLUETOOTH_SPP
        }
    }
}

/**
 * Snapshot of Classic Bluetooth SPP streaming status and metrics.
 */
data class BtLinkStatus(
    val connectionState: String = "BT Disconnected",
    val deviceName: String = "DisplayESP",
    val deviceAddress: String = "",
    val isConnected: Boolean = false,
    val packetsPerSec: Int = 0,
    val lastPacketBytes: Int = 0,
    val detailMessage: String = ""
)

/**
 * Process-wide singleton state holder shared between [com.example.navat.service.NavigationForegroundService],
 * [com.example.navat.streaming.Esp32BluetoothTransmitter],
 * [com.example.navat.streaming.Esp32UdpTransmitter], and UI components without holding any
 * Activity or Dialog references.
 */
object HudRepository {
    val isNavigating = MutableStateFlow(false)
    val latestPacket = MutableStateFlow<MapPacket?>(null)
    val udpStats = MutableStateFlow("Idle")
    val transportMode = MutableStateFlow(HudTransportMode.BLUETOOTH_SPP)
    val btConnectionState = MutableStateFlow("BT Disconnected")
    val btStats = MutableStateFlow(BtLinkStatus())
    val statusText = MutableStateFlow("")
    val callState = MutableStateFlow(CallAlertState())
    val homeFixResult = MutableStateFlow(HomeFixResult())
}
