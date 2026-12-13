package com.example.navat.navigation

import com.example.navat.FakeRouteSimulator
import com.example.navat.MapPacket
import java.util.concurrent.CopyOnWriteArraySet
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicReference

data class LiveNavigationTelemetry(
    val isRunning: Boolean = false,
    val tripId: Long = -1L,
    val legLabel: String = "",
    val compassHeadingDeg: Float = 0f,
    val speedKmh: Int = 0,
    val distanceToRouteMeters: Double = 0.0,
    val recoveryMode: RecoveryMode = RecoveryMode.ON_ROUTE,
    val statusText: String = "",
    val latestPacket: MapPacket = MapPacket()
)

/**
 * Thread-safe live state hub bridging [NavigationForegroundService] updates into [HudRepository].
 */
object NavigationLiveState {

    fun interface Listener {
        fun onTelemetryUpdated(telemetry: LiveNavigationTelemetry)
    }

    private val running = AtomicBoolean(false)
    private val currentTelemetry = AtomicReference(LiveNavigationTelemetry())
    private val listeners = CopyOnWriteArraySet<Listener>()
    private val liveSimulatorSink = FakeRouteSimulator()

    fun isRunning(): Boolean = running.get()

    fun getTelemetry(): LiveNavigationTelemetry = currentTelemetry.get()

    fun addListener(listener: Listener) {
        listeners += listener
        listener.onTelemetryUpdated(currentTelemetry.get())
    }

    fun removeListener(listener: Listener) {
        listeners -= listener
    }

    fun publish(telemetry: LiveNavigationTelemetry) {
        running.set(telemetry.isRunning)
        liveSimulatorSink.feedLivePacket(telemetry.latestPacket)
        currentTelemetry.set(telemetry)

        HudRepository.isNavigating.value = telemetry.isRunning
        HudRepository.latestPacket.value = telemetry.latestPacket
        if (telemetry.statusText.isNotBlank()) {
            HudRepository.statusText.value = telemetry.statusText
        }

        for (listener in listeners) {
            listener.onTelemetryUpdated(telemetry)
        }
    }

    fun markStopped(statusText: String = "50Hz Pocket Nav stopped.") {
        running.set(false)
        val prev = currentTelemetry.get()
        val stopped = prev.copy(
            isRunning = false,
            recoveryMode = RecoveryMode.ON_ROUTE,
            statusText = statusText
        )
        currentTelemetry.set(stopped)

        HudRepository.isNavigating.value = false
        HudRepository.statusText.value = statusText

        for (listener in listeners) {
            listener.onTelemetryUpdated(stopped)
        }
    }
}
