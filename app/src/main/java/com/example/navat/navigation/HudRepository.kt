package com.example.navat.navigation

import com.example.navat.MapPacket
import kotlinx.coroutines.flow.MutableStateFlow

/**
 * Ringing-only call alert state projected onto the 240 x 320 HUD while a call is ringing.
 */
data class CallAlertState(
    val isRinging: Boolean = false,
    val callerLabel: String = "Incoming Call"
)

/**
 * Process-wide singleton state holder shared between [com.example.navat.service.NavigationForegroundService],
 * [com.example.navat.streaming.Esp32UdpTransmitter], and UI components without holding any
 * Activity or Dialog references.
 */
object HudRepository {
    val isNavigating = MutableStateFlow(false)
    val latestPacket = MutableStateFlow<MapPacket?>(null)
    val udpStats = MutableStateFlow("Idle")
    val statusText = MutableStateFlow("")
    val callState = MutableStateFlow(CallAlertState())
}
