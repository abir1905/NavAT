package com.example.navat.navigation

enum class RecoveryMode {
    ON_ROUTE,
    OFF_ROUTE_GRACE_PERIOD,
    REROUTING_ONLINE,
    OFFLINE_POINT_TO_NEAREST_ROAD
}

data class RecoveryDecision(
    val mode: RecoveryMode,
    val shouldTriggerOnlineReroute: Boolean,
    val shouldPointToNearestRoad: Boolean,
    val offRouteDurationMs: Long
)

/**
 * Tracks off-route deviations (> 40 m for > 4 seconds) and coordinates hybrid recovery:
 * - Online: triggers silent background reroute (throttled by cooldown)
 * - Offline: instructs the HUD to point the top arrow straight toward the nearest saved road
 */
class OffRouteRecoveryTracker(
    private val offRouteThresholdMeters: Double = 40.0,
    private val offRouteGraceDurationMs: Long = 4_000L,
    private val rerouteCooldownMs: Long = 12_000L
) {
    private var offRouteStartedAtMs: Long? = null
    private var lastRerouteTriggeredAtMs: Long = -rerouteCooldownMs

    fun reset() {
        offRouteStartedAtMs = null
    }

    fun evaluate(
        distanceToRouteMeters: Double,
        nowMs: Long,
        isOnline: Boolean
    ): RecoveryDecision {
        if (distanceToRouteMeters <= offRouteThresholdMeters) {
            offRouteStartedAtMs = null
            return RecoveryDecision(
                mode = RecoveryMode.ON_ROUTE,
                shouldTriggerOnlineReroute = false,
                shouldPointToNearestRoad = false,
                offRouteDurationMs = 0L
            )
        }

        val startedAt = offRouteStartedAtMs ?: nowMs.also { offRouteStartedAtMs = it }
        val elapsedMs = (nowMs - startedAt).coerceAtLeast(0L)

        if (elapsedMs < offRouteGraceDurationMs) {
            return RecoveryDecision(
                mode = RecoveryMode.OFF_ROUTE_GRACE_PERIOD,
                shouldTriggerOnlineReroute = false,
                shouldPointToNearestRoad = false,
                offRouteDurationMs = elapsedMs
            )
        }

        if (isOnline) {
            val canTriggerReroute = (nowMs - lastRerouteTriggeredAtMs) >= rerouteCooldownMs
            if (canTriggerReroute) {
                lastRerouteTriggeredAtMs = nowMs
            }
            return RecoveryDecision(
                mode = RecoveryMode.REROUTING_ONLINE,
                shouldTriggerOnlineReroute = canTriggerReroute,
                shouldPointToNearestRoad = true,
                offRouteDurationMs = elapsedMs
            )
        }

        return RecoveryDecision(
            mode = RecoveryMode.OFFLINE_POINT_TO_NEAREST_ROAD,
            shouldTriggerOnlineReroute = false,
            shouldPointToNearestRoad = true,
            offRouteDurationMs = elapsedMs
        )
    }
}
