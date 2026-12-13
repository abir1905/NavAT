package com.example.navat.navigation

import com.example.navat.MapPacket
import kotlinx.coroutines.flow.MutableStateFlow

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
}
