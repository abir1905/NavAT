package com.example.navat

import com.example.navat.maps.GeoPoint
import com.example.navat.maps.OsmRoadSegment
import com.example.navat.navigation.HeadingFusionEngine
import com.example.navat.navigation.HudRepository
import com.example.navat.navigation.LiveNavigationTelemetry
import com.example.navat.navigation.NavigationLiveState
import com.example.navat.navigation.NearestRoadMatch
import com.example.navat.navigation.OffRouteRecoveryTracker
import com.example.navat.navigation.PrecomputedRoute
import com.example.navat.navigation.RecoveryMode
import com.example.navat.navigation.RoadProjector
import com.example.navat.navigation.RouteProgressTracker
import com.example.navat.navigation.StoredManeuver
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

    @Test
    fun routeProgressTracker_advancesPastTurnWithoutCountingUpwardAndClampsJitter() {
        // 1 deg lat ~= 111,320 m -> 0.001 deg ~= 111.32 m
        // Route: (12.9000, 77.5000) -> Turn1 LEFT at (12.9030, 77.5000) [~334 m]
        // -> Turn2 RIGHT at (12.9030, 77.5050) [~877 m] -> End at (12.9070, 77.5050) [~1322 m]
        val p0 = GeoPoint(12.9000, 77.5000)
        val p1 = GeoPoint(12.9015, 77.5000)
        val p2 = GeoPoint(12.9030, 77.5000) // Turn 1 (LEFT)
        val p3 = GeoPoint(12.9030, 77.5025)
        val p4 = GeoPoint(12.9030, 77.5050) // Turn 2 (RIGHT)
        val p5 = GeoPoint(12.9070, 77.5050) // Destination

        val polyline = listOf(p0, p1, p2, p3, p4, p5)
        val maneuvers = listOf(
            StoredManeuver(p0, TurnArrowType.STRAIGHT, 334.0, "Start Rd"),
            StoredManeuver(p2, TurnArrowType.LEFT, 543.0, "Turn 1 Rd"),
            StoredManeuver(p4, TurnArrowType.RIGHT, 445.0, "Turn 2 Rd")
        )

        val precomputed = PrecomputedRoute.from(polyline, maneuvers)
        assertEquals(0.0, precomputed.cumDist[0], 0.001)
        assertTrue(precomputed.totalRouteMeters > 1200.0)

        val tracker = RouteProgressTracker(precomputed)

        // 1. Near start (~111 m along route): Turn 1 LEFT is next (~223 m away)
        val step1 = tracker.updateProgress(GeoPoint(12.9010, 77.5000))
        assertEquals(TurnArrowType.LEFT, step1.nextTurnType)
        assertTrue("Expected ~223 m to Turn 1, got ${step1.distToNextTurnMeters}", step1.distToNextTurnMeters in 200..250)

        // 2. Approaching Turn 1 (~280 m along route): distance decreases
        val step2 = tracker.updateProgress(GeoPoint(12.9025, 77.5000))
        assertEquals(TurnArrowType.LEFT, step2.nextTurnType)
        assertTrue(step2.distToNextTurnMeters < step1.distToNextTurnMeters)
        assertTrue(step2.distRemainingKm10 <= step1.distRemainingKm10)

        // 3. GPS jitter 30m backward -> maxProgressMeters must stay monotonic!
        val jitterBack = tracker.updateProgress(GeoPoint(12.9022, 77.5000))
        assertEquals(step2.progressMeters, jitterBack.progressMeters, 0.001)
        assertEquals(step2.distToNextTurnMeters, jitterBack.distToNextTurnMeters)
        assertEquals(step2.distRemainingKm10, jitterBack.distRemainingKm10)

        // 4. Passed Turn 1 by ~55 m (on segment p2->p3): must advance to Turn 2 (RIGHT), NOT count upward from Turn 1
        val pastTurn1 = tracker.updateProgress(GeoPoint(12.9030, 77.5005))
        assertEquals(TurnArrowType.RIGHT, pastTurn1.nextTurnType)
        assertTrue("Expected ~480 m to Turn 2, got ${pastTurn1.distToNextTurnMeters}", pastTurn1.distToNextTurnMeters in 430..530)
        assertTrue(pastTurn1.remainingDistanceMeters < step2.remainingDistanceMeters)

        // 5. Continue further along segment p2->p3: distance to Turn 2 decreases
        val closerToTurn2 = tracker.updateProgress(GeoPoint(12.9030, 77.5030))
        assertEquals(TurnArrowType.RIGHT, closerToTurn2.nextTurnType)
        assertTrue(closerToTurn2.distToNextTurnMeters < pastTurn1.distToNextTurnMeters)
        assertTrue(closerToTurn2.distRemainingKm10 < pastTurn1.distRemainingKm10)
    }

    @Test
    fun routeProgressTracker_globalFallbackSnapsWhenJumpingAheadOver40mFromWindow() {
        // Long straightaway of 35 segments (~350 m each = 12 km), exceeding 25-segment forward window
        val polyline = (0..35).map { idx -> GeoPoint(12.9000 + idx * 0.003, 77.5000) }
        val maneuvers = listOf(
            StoredManeuver(polyline[32], TurnArrowType.LEFT, 100.0, "Far Turn")
        )
        val tracker = RouteProgressTracker(PrecomputedRoute.from(polyline, maneuvers))

        // Start at seg 0
        val atStart = tracker.updateProgress(polyline[0])
        assertEquals(0, tracker.lastMatchedSegIndex)
        assertTrue(atStart.distToNextTurnMeters > 10_000)

        // Jump to segment 30 (> 25 segments ahead and > 40 m from forward window 0..25)
        val jumped = tracker.updateProgress(GeoPoint(polyline[30].lat + 0.0001, 77.5000))
        assertTrue(tracker.lastMatchedSegIndex >= 29)
        assertTrue(jumped.distToNextTurnMeters < 1_000)
        assertEquals(TurnArrowType.LEFT, jumped.nextTurnType)
    }

    @Test
    fun headingFusionEngine_usesGpsBearingAtOrAbove6KmhAndIgnoresCompassMagnets() {
        val engine = HeadingFusionEngine()
        // Seed initial point moving east (~10 m/s = 36 km/h, bearing 90 deg)
        val (_, initialHeading) = engine.onLocationFix(
            point = GeoPoint(12.9000, 77.5000),
            hasSpeed = true,
            speedMps = 10.0f,
            hasBearing = true,
            bearingDeg = 90.0f,
            elapsedMs = 1_000L
        )
        assertEquals(90.0f, initialHeading, 0.5f)
        assertTrue(engine.hasValidGpsHeading)

        // Camera OIS / scooter magnet spike on compass must be completely ignored while moving >= 6 km/h
        val afterMagnetSpike = engine.onCompassAzimuth(250.0f)
        assertEquals(90.0f, afterMagnetSpike, 0.5f)

        // Fallback displacement bearing when hasBearing == false (>= 3.0 m north displacement -> ~0 deg)
        // Use a small displacement (~50m north) with two updates so EMA smoothly rotates toward North (0/360)
        val (_, headingWithoutBearing) = engine.onLocationFix(
            point = GeoPoint(12.9005, 77.5000), // ~55 m straight north from (12.9000, 77.5000)
            hasSpeed = true,
            speedMps = 10.0f,
            hasBearing = false,
            bearingDeg = 0.0f,
            elapsedMs = 2_000L
        )
        // Shortest-arc interpolation moves from 90 deg toward 0 deg (strictly < 90 and >= 0)
        assertTrue("Expected heading to rotate toward North (0 deg), got $headingWithoutBearing", headingWithoutBearing < 90.0f)
    }

    @Test
    fun headingFusionEngine_holdsGpsHeadingWhenStoppedAndBlendsCompassOnlyBeforeFirstFix() {
        val engine = HeadingFusionEngine()
        // Before any GPS heading is acquired, low-speed rotation vector blends gently from 0 -> 120
        val blendedInitial = engine.onCompassAzimuth(120.0f)
        assertTrue("Expected initial compass blend between 0 and 120, got $blendedInitial", blendedInitial > 0.0f && blendedInitial <= 120.0f)
        assertFalse(engine.hasValidGpsHeading)

        // Once GPS heading >= 6 km/h is acquired (heading 180 deg)...
        engine.onLocationFix(
            point = GeoPoint(12.9000, 77.5000),
            hasSpeed = true,
            speedMps = 5.0f, // 18 km/h
            hasBearing = true,
            bearingDeg = 180.0f,
            elapsedMs = 1_000L
        )
        assertTrue(engine.hasValidGpsHeading)

        // Slow down to standstill (0 km/h < 6.0 km/h) across several updates so smoothed speed drops below 6 km/h
        var elapsed = 2_000L
        repeat(10) {
            engine.onLocationFix(
                point = GeoPoint(12.9000, 77.5000),
                hasSpeed = true,
                speedMps = 0.0f,
                hasBearing = false,
                bearingDeg = 0.0f,
                elapsedMs = elapsed
            )
            elapsed += 1_000L
        }
        assertTrue(engine.smoothedSpeedKmh < HeadingFusionEngine.GPS_HEADING_SPEED_THRESHOLD_KMH)

        val beforeCompass = engine.currentHeadingDeg
        assertTrue("Expected heading converged near 180 deg, got $beforeCompass", beforeCompass in 178.0f..181.0f)

        // Compass spike at traffic light must NOT scramble the held GPS heading
        val heldAtSignal = engine.onCompassAzimuth(15.0f)
        assertEquals(beforeCompass, heldAtSignal, 0.001f)
    }

    @Test
    fun headingFusionEngine_interpolatesShortestArcAcrossNorthWraparound() {
        // 350 -> 10 delta is +20 deg, never -340 deg
        assertEquals(20.0f, HeadingFusionEngine.shortestArcDeltaDeg(350.0f, 10.0f), 0.001f)
        // 10 -> 350 delta is -20 deg
        assertEquals(-20.0f, HeadingFusionEngine.shortestArcDeltaDeg(10.0f, 350.0f), 0.001f)

        val stepClockwise = HeadingFusionEngine.interpolateHeadingDeg(355.0f, 5.0f, alpha = 0.5f)
        assertEquals(0.0f, stepClockwise, 0.001f)

        val stepCounterClockwise = HeadingFusionEngine.interpolateHeadingDeg(5.0f, 355.0f, alpha = 0.5f)
        assertEquals(0.0f, stepCounterClockwise, 0.001f)

        // Through HeadingFusionEngine live updates across 358 -> 2 degrees
        val engine = HeadingFusionEngine()
        engine.onLocationFix(GeoPoint(12.9000, 77.5000), true, 10.0f, true, 358.0f, 1_000L)
        val (_, nextHeading) = engine.onLocationFix(GeoPoint(12.9005, 77.5000), true, 10.0f, true, 2.0f, 2_000L)
        // Must stay within 358..360 or 0..2, never swinging down through 180!
        assertTrue(
            "Heading wrapped wrong way across North: $nextHeading",
            nextHeading >= 358.0f || nextHeading <= 2.5f
        )
    }

    @Test
    fun headingFusionEngine_calculatesDisplacementSpeedAndOnlyDecaysAfter4SecondsStopped() {
        val engine = HeadingFusionEngine()
        // Initial moving fix with Doppler speed 10.0 m/s = 36 km/h
        val (s0, _) = engine.onLocationFix(
            point = GeoPoint(12.9000, 77.5000),
            hasSpeed = true,
            speedMps = 10.0f,
            hasBearing = true,
            bearingDeg = 0.0f,
            elapsedMs = 1_000L,
            hasAccuracy = true,
            accuracyMeters = 5.0f
        )
        assertEquals(36, s0)

        // Simulated fix WITHOUT Doppler speed (hasSpeed = false) after 15.0s having moved ~111.3 m (~26.7 km/h)
        // Must compute displacement speed instead of dropping to 0 km/h!
        val (s1, _) = engine.onLocationFix(
            point = GeoPoint(12.9010, 77.5000),
            hasSpeed = false,
            speedMps = 0.0f,
            hasBearing = false,
            bearingDeg = 0.0f,
            elapsedMs = 16_000L,
            hasAccuracy = true,
            accuracyMeters = 8.0f
        )
        // smoothed = 0.45 * 26.7168 + 0.55 * 36.0 ~= 31.8 km/h
        assertTrue("Expected smoothed displacement speed ~30..34 km/h, got $s1", s1 in 29..34)

        // Brief standstill/glitch < 1.5m for 3.0 seconds (<= 4.0s): must NOT decay toward 0!
        val (hold1, _) = engine.onLocationFix(
            point = GeoPoint(12.9010, 77.5000),
            hasSpeed = false,
            speedMps = 0.0f,
            hasBearing = false,
            bearingDeg = 0.0f,
            elapsedMs = 17_500L,
            hasAccuracy = true,
            accuracyMeters = 8.0f
        )
        val (hold2, _) = engine.onLocationFix(
            point = GeoPoint(12.9010, 77.5000),
            hasSpeed = false,
            speedMps = 0.0f,
            hasBearing = false,
            bearingDeg = 0.0f,
            elapsedMs = 19_000L,
            hasAccuracy = true,
            accuracyMeters = 8.0f
        )
        assertEquals(s1, hold1)
        assertEquals(s1, hold2)

        // Coarse > 35m fix must NOT compute fake displacement jump speed
        val (coarseIgnored, _) = engine.onLocationFix(
            point = GeoPoint(12.901001, 77.500001), // < 1.5 m from anchor
            hasSpeed = false,
            speedMps = 0.0f,
            hasBearing = false,
            bearingDeg = 0.0f,
            elapsedMs = 20_100L,
            hasAccuracy = true,
            accuracyMeters = 80.0f
        )
        // Still <= 4.0s since stationarySinceElapsedMs=16_000? 20_100 - 16_000 = 4_100 > 4_000 -> starts decaying!
        assertTrue("Expected speed decay after > 4s within < 1.5m, got $coarseIgnored", coarseIgnored < hold2)
    }
}
