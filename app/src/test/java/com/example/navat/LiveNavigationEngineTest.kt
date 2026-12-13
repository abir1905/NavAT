package com.example.navat

import com.example.navat.maps.GeoPoint
import com.example.navat.maps.OsmRoadSegment
import com.example.navat.navigation.HudRepository
import com.example.navat.navigation.LiveNavigationTelemetry
import com.example.navat.navigation.NavigationLiveState
import com.example.navat.navigation.NearestRoadMatch
import com.example.navat.navigation.OffRouteRecoveryTracker
import com.example.navat.navigation.RecoveryMode
import com.example.navat.navigation.RoadProjector
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class LiveNavigationEngineTest {

    @Test
    fun hudRepository_replaysLatestPacketAcrossReopenedObservers() {
        val samplePacket = MapPacket(
            currentSpeedKmh = 42,
            distanceToNextTurnMeters = 150,
            totalRemainingDistanceKm = 6.4f,
            turnArrowType = TurnArrowType.LEFT
        )

        NavigationLiveState.publish(
            LiveNavigationTelemetry(
                isRunning = true,
                tripId = 7L,
                speedKmh = 42,
                statusText = "50Hz Pocket Nav active",
                latestPacket = samplePacket
            )
        )

        assertTrue(HudRepository.isNavigating.value)
        assertEquals(samplePacket, HudRepository.latestPacket.value)
        assertEquals("50Hz Pocket Nav active", HudRepository.statusText.value)

        NavigationLiveState.markStopped("Stopped")
        assertFalse(HudRepository.isNavigating.value)
        assertEquals(samplePacket, HudRepository.latestPacket.value)
    }

    @Test
    fun roadProjector_filtersTo300mAndRotatesHeadingUp() {
        val rider = GeoPoint(12.9700, 77.5900)
        // ~100 m East of rider (~0.00092 deg lng at lat 13)
        val roadEastNear = OsmRoadSegment(
            osmWayId = 1L,
            highwayType = "residential",
            startLat = 12.9700,
            startLng = 77.5909,
            endLat = 12.9705,
            endLng = 77.5909
        )
        // ~500 m East of rider (~0.0046 deg lng) -> should be filtered out (> 300 m)
        val roadEastFar = OsmRoadSegment(
            osmWayId = 2L,
            highwayType = "residential",
            startLat = 12.9700,
            startLng = 77.5946,
            endLat = 12.9705,
            endLng = 77.5946
        )

        val route = listOf(rider, GeoPoint(12.9710, 77.5900))

        // Facing East (90 deg): the 100 m East road must appear UP (y < RIDER_ANCHOR_Y_PX)
        val (packetEast, _) = RoadProjector.projectFrame(
            riderPosition = rider,
            compassHeadingDeg = 90f,
            speedKmh = 30,
            routePolyline = route,
            routeManeuvers = emptyList(),
            nearbyRoadSegments = listOf(roadEastNear, roadEastFar)
        )

        assertEquals(1, packetEast.backgroundStreetLines.size)
        val projectedEast = packetEast.backgroundStreetLines.first()
        assertTrue(
            "Expected road ahead to project UP (< ${HardwareDisplayPreviewView.RIDER_ANCHOR_Y_PX}), got ${projectedEast.startY}",
            projectedEast.startY < HardwareDisplayPreviewView.RIDER_ANCHOR_Y_PX
        )
    }

    @Test
    fun roadProjector_offlineRecoveryPointsArrowTowardNearestSavedRoad() {
        val rider = GeoPoint(12.9700, 77.5900)
        // Road directly to the East (90 deg true bearing)
        val targetRoad = GeoPoint(12.9700, 77.5908)
        val route = listOf(GeoPoint(12.9700, 77.5908), GeoPoint(12.9710, 77.5908))

        // Rider facing North (0 deg): East road is +90 deg to the right
        val (packet, _) = RoadProjector.projectFrame(
            riderPosition = rider,
            compassHeadingDeg = 0f,
            speedKmh = 20,
            routePolyline = route,
            routeManeuvers = emptyList(),
            nearbyRoadSegments = emptyList(),
            recoveryMatch = NearestRoadMatch(targetRoad, 85.0),
            isOfflineRecoveryActive = true
        )

        assertNotNull(packet.recoveryBearingDeg)
        assertEquals(90f, packet.recoveryBearingDeg!!, 2.0f)
        assertEquals("REJOIN ROAD", packet.bannerLabelOverride)
        assertEquals(85, packet.distanceToNextTurnMeters)
    }

    @Test
    fun offRouteTracker_handlesGracePeriodOnlineRerouteOfflineRecoveryAndRejoin() {
        val tracker = OffRouteRecoveryTracker(
            offRouteThresholdMeters = 40.0,
            offRouteGraceDurationMs = 4_000L,
            rerouteCooldownMs = 12_000L
        )

        // On route
        val onRoute = tracker.evaluate(15.0, nowMs = 1_000L, isOnline = true)
        assertEquals(RecoveryMode.ON_ROUTE, onRoute.mode)
        assertNull(null)

        // Off route > 40m but under 4s -> grace period
        val grace = tracker.evaluate(55.0, nowMs = 2_000L, isOnline = false)
        assertEquals(RecoveryMode.OFF_ROUTE_GRACE_PERIOD, grace.mode)
        assertFalse(grace.shouldPointToNearestRoad)

        val stillGrace = tracker.evaluate(55.0, nowMs = 5_500L, isOnline = false)
        assertEquals(RecoveryMode.OFF_ROUTE_GRACE_PERIOD, stillGrace.mode)

        // Past 4s while offline -> point to nearest saved road
        val offlineRec = tracker.evaluate(60.0, nowMs = 6_100L, isOnline = false)
        assertEquals(RecoveryMode.OFFLINE_POINT_TO_NEAREST_ROAD, offlineRec.mode)
        assertTrue(offlineRec.shouldPointToNearestRoad)
        assertFalse(offlineRec.shouldTriggerOnlineReroute)

        // Signal returns -> triggers silent online reroute
        val onlineRec = tracker.evaluate(60.0, nowMs = 7_000L, isOnline = true)
        assertEquals(RecoveryMode.REROUTING_ONLINE, onlineRec.mode)
        assertTrue(onlineRec.shouldTriggerOnlineReroute)

        // Cooldown prevents duplicate immediate reroute
        val onlineCooldown = tracker.evaluate(60.0, nowMs = 9_000L, isOnline = true)
        assertEquals(RecoveryMode.REROUTING_ONLINE, onlineCooldown.mode)
        assertFalse(onlineCooldown.shouldTriggerOnlineReroute)

        // Rider rejoins route within 40m -> back to ON_ROUTE
        val rejoined = tracker.evaluate(25.0, nowMs = 10_000L, isOnline = false)
        assertEquals(RecoveryMode.ON_ROUTE, rejoined.mode)
        assertFalse(rejoined.shouldPointToNearestRoad)
    }
}
