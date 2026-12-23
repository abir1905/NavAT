package com.example.navat

import com.example.navat.maps.GeoPoint
import com.example.navat.maps.OsmRoadSegment
import com.example.navat.navigation.HeadingFusionEngine
import com.example.navat.navigation.HudDisplayConfig
import com.example.navat.navigation.HudRepository
import com.example.navat.navigation.LIVE_MAX_BG_SEGS
import com.example.navat.navigation.LIVE_MAX_RT_SEGS
import com.example.navat.navigation.LiveNavigationTelemetry
import com.example.navat.navigation.LiveProjectionScratch
import com.example.navat.navigation.NavigationLiveState
import com.example.navat.navigation.NearestRoadMatch
import com.example.navat.navigation.OffRouteRecoveryTracker
import com.example.navat.navigation.PrecomputedRoute
import com.example.navat.navigation.RecoveryMode
import com.example.navat.navigation.RoadPolyline
import com.example.navat.navigation.RoadProjector
import com.example.navat.navigation.RouteProgressTracker
import com.example.navat.navigation.StaticRouteOverviewProjector
import com.example.navat.navigation.StoredManeuver
import com.example.navat.streaming.UdpMapSerializer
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
    fun headingFusionEngine_usesCompassBelow6KmhWithDeadbandAndGpsAbove6Kmh() {
        val engine = HeadingFusionEngine()
        // Initial stationary compass heading seeds immediately
        val initial = engine.onCompassAzimuth(120.0f)
        assertEquals(120.0f, initial, 0.001f)
        assertFalse(engine.hasValidGpsHeading)

        // Sub-0.5 deg jitter must be ignored by deadband
        val afterJitter = engine.onCompassAzimuth(120.3f)
        assertEquals(120.0f, afterJitter, 0.001f)

        // Rotation beyond deadband uses shortest-arc alpha = 0.38f (120 -> 140 => 127.6)
        val rotated = engine.onCompassAzimuth(140.0f)
        assertEquals(127.6f, rotated, 0.01f)

        // Once riding >= 6 km/h (18 km/h, bearing 180 deg), GPS bearing takes over and compass is ignored
        engine.onLocationFix(
            point = GeoPoint(12.9000, 77.5000),
            hasSpeed = true,
            speedMps = 5.0f, // 18 km/h
            hasBearing = true,
            bearingDeg = 180.0f,
            elapsedMs = 1_000L
        )
        assertTrue(engine.hasValidGpsHeading)
        val ignoredWhileRiding = engine.onCompassAzimuth(15.0f)
        assertEquals(engine.currentHeadingDeg, ignoredWhileRiding, 0.001f)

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

        // Now stationary (< 6.0 km/h): compass actively rotates map smoothly again!
        val beforeCompass = engine.currentHeadingDeg
        val rotatedStationary = engine.onCompassAzimuth(220.0f)
        assertTrue(
            "Expected stationary compass rotation toward 220 deg from $beforeCompass, got $rotatedStationary",
            rotatedStationary > beforeCompass
        )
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

    @Test
    fun roadProjector_scalesProjectedCoordinatesByMapZoomForEsp32AndTracksDownloadedRoutePlayer() {
        val poly = listOf(
            GeoPoint(12.9000, 77.5000),
            GeoPoint(12.9020, 77.5000),
            GeoPoint(12.9020, 77.5020)
        )
        val maneuvers = listOf(
            StoredManeuver(poly[0], TurnArrowType.STRAIGHT, 222.0, "Start"),
            StoredManeuver(poly[1], TurnArrowType.RIGHT, 217.0, "Right Rd")
        )

        val (packet1x, _) = RoadProjector.projectFrame(
            riderPosition = poly[0],
            compassHeadingDeg = 0f,
            speedKmh = 40,
            routePolyline = poly,
            routeManeuvers = maneuvers,
            nearbyRoadSegments = emptyList(),
            mapZoom = 1.0f
        )
        val (packet2x, _) = RoadProjector.projectFrame(
            riderPosition = poly[0],
            compassHeadingDeg = 0f,
            speedKmh = 40,
            routePolyline = poly,
            routeManeuvers = maneuvers,
            nearbyRoadSegments = emptyList(),
            mapZoom = 2.0f
        )
        assertEquals(1.0f, packet1x.bakedZoom, 0.001f)
        assertEquals(2.0f, packet2x.bakedZoom, 0.001f)

        val dy1 = kotlin.math.abs(packet1x.activeRouteLines[0].endY - HardwareDisplayPreviewView.RIDER_ANCHOR_Y_PX)
        val dy2 = kotlin.math.abs(packet2x.activeRouteLines[0].endY - HardwareDisplayPreviewView.RIDER_ANCHOR_Y_PX)
        assertEquals(dy1 * 2.0f, dy2, 1.0f)

        // Verify DownloadedRoutePreviewPlayer animates forward with decreasing distance and zoom
        val player = DownloadedRoutePreviewPlayer(poly, maneuvers)
        val frame0 = player.buildPacketAtCurrent(mapZoom = 1.5f)
        val frame1 = player.step(deltaSeconds = 1.0f, mapZoom = 1.5f)
        assertEquals(1.5f, frame1.bakedZoom, 0.001f)
        assertTrue(frame1.activeRouteLines.isNotEmpty())
        assertTrue(player.currentDistanceMeters > 0.0)
        assertTrue(frame1.distanceToNextTurnMeters < frame0.distanceToNextTurnMeters)

        // Verify the 5 RouteColorPresets exact hex codes
        assertEquals(
            listOf("#00E8FF", "#00FF88", "#FFD600", "#FF6D00", "#FF2E93"),
            HudRepository.ROUTE_COLOR_PRESETS.map { it.hex }
        )
    }

    @Test
    fun staticRouteOverviewProjector_fitsViewportCapsSegmentsAndSerializesMp() {
        val primary = (0..80).map { i ->
            GeoPoint(12.9500 + i * 0.001, 77.5500 + kotlin.math.sin(i * 0.2) * 0.01)
        }
        val alt1 = (0..30).map { i ->
            GeoPoint(12.9500 + i * 0.00266, 77.5420 + kotlin.math.cos(i * 0.1) * 0.005)
        }
        val roads = (0..60).map { i ->
            OsmRoadSegment(
                osmWayId = 1000L + i,
                highwayType = if (i % 2 == 0) "primary" else "secondary",
                startLat = 12.9500 + (i % 20) * 0.003,
                startLng = 77.5400,
                endLat = 12.9520 + (i % 20) * 0.003,
                endLng = 77.5650
            )
        }

        val packet = StaticRouteOverviewProjector.project(
            primaryPolyline = primary,
            alternativePolylines = listOf(alt1),
            surroundingRoads = roads,
            destinationName = "Nandi Hills",
            totalDistanceMeters = 18_500.0,
            totalDurationSeconds = 1_620.0
        )

        assertNotNull(packet)
        packet!!
        assertTrue(packet.isStaticOverview)
        assertEquals("ROUTE PREVIEW", packet.bannerLabelOverride)
        assertEquals("Nandi Hills", packet.overviewSubtitle)
        assertEquals("18.5 km", packet.overviewDistanceText)
        assertEquals("27 min", packet.overviewDurationText)
        assertTrue(packet.activeRouteLines.size in 1..StaticRouteOverviewProjector.MAX_RT_SEGS)
        assertTrue(packet.alternateRouteLines.isNotEmpty())
        assertTrue(
            packet.alternateRouteLines.size + packet.backgroundStreetLines.size <=
                StaticRouteOverviewProjector.MAX_BG_SEGS
        )

        // All primary & alternate vertices lie inside viewport (x: 14..226, y: 66..272)
        for (seg in packet.activeRouteLines + packet.alternateRouteLines) {
            assertTrue(seg.startX in 13.9f..226.1f && seg.endX in 13.9f..226.1f)
            assertTrue(seg.startY in 65.9f..272.1f && seg.endY in 65.9f..272.1f)
        }
        assertNotNull(packet.overviewStartPoint)
        assertNotNull(packet.overviewEndPoint)

        // Serialization packs alternate + background into bgSegs <= 40 and primary into rtSegs <= 25
        val mp = UdpMapSerializer.serialize(packet, sequenceNumber = 1)
        val bgCount = mp[10].toInt() and 0xFF
        val rtCount = mp[11].toInt() and 0xFF
        assertTrue(bgCount <= UdpMapSerializer.MAX_BG_SEGMENTS)
        assertEquals(packet.alternateRouteLines.size + packet.backgroundStreetLines.size, bgCount)
        assertEquals(packet.activeRouteLines.size, rtCount)
    }

    @Test
    fun liveViewportProjection_cohenSutherlandClipsDropsSub2PxStubsAndPrioritizes40ClosestAndIntersections() {
        assertEquals(40, LIVE_MAX_BG_SEGS)
        assertEquals(25, LIVE_MAX_RT_SEGS)

        // Direct Cohen-Sutherland bounds checks on 240 x 220 viewport (y = 55..275)
        assertNull(RoadProjector.clipLineCohenSutherland(20f, 10f, 200f, 45f)) // above top banner
        assertNull(RoadProjector.clipLineCohenSutherland(10f, 285f, 150f, 315f)) // below bottom bar
        val clippedEdge = RoadProjector.clipLineCohenSutherland(-20f, 100f, 120f, 100f)!!
        assertEquals(0f, clippedEdge.startX, 0.01f)
        assertEquals(120f, clippedEdge.endX, 0.01f)
        assertEquals(100f, clippedEdge.startY, 0.01f)

        val rider = GeoPoint(12.9000, 77.5000)
        // Dense 55-vertex route extending 500 m North -> tests viewport clip & <= 25 route segments
        val denseRoute = (0..55).map { idx ->
            GeoPoint(12.9000 + idx * 0.00008, 77.5000 + if (idx % 2 == 0) 0.0 else 0.00003)
        }

        val roadPolylines = mutableListOf<RoadPolyline>()
        // Off-screen road completely behind rider (south > 50m -> y > 275): must be clipped out
        roadPolylines += RoadPolyline(
            osmWayId = 1L,
            highwayType = "residential",
            points = listOf(GeoPoint(12.8992, 77.4995), GeoPoint(12.8992, 77.5005))
        )
        // Tiny sub-2-pixel stub right ahead (~0.5 m -> < 1 px): must be dropped
        roadPolylines += RoadPolyline(
            osmWayId = 2L,
            highwayType = "service",
            points = listOf(GeoPoint(12.900200, 77.500000), GeoPoint(12.900205, 77.500000))
        )
        // Connected intersection pair ~85 m ahead ahead-left (shares exact vertex across two ways)
        val junctionPt = GeoPoint(12.90075, 77.49980)
        roadPolylines += RoadPolyline(
            osmWayId = 3001L,
            highwayType = "secondary",
            points = listOf(GeoPoint(12.90075, 77.49950), junctionPt)
        )
        roadPolylines += RoadPolyline(
            osmWayId = 3002L,
            highwayType = "residential",
            points = listOf(junctionPt, GeoPoint(12.90095, 77.49980))
        )
        // Fill > 50 visible roads at various offsets ahead of rider (within 300 m / 240x220 viewport)
        for (i in 0..55) {
            val lat = 12.90005 + (i % 14) * 0.00007
            val lngShift = ((i / 14) - 1.5) * 0.00025
            roadPolylines += RoadPolyline(
                osmWayId = 4000L + i,
                highwayType = "residential",
                points = listOf(
                    GeoPoint(lat, 77.5000 + lngShift),
                    GeoPoint(lat + 0.00003, 77.50015 + lngShift)
                )
            )
        }

        val (livePacket, _) = RoadProjector.projectLiveFrame(
            riderPosition = rider,
            compassHeadingDeg = 0f,
            speedKmh = 25,
            routePolyline = denseRoute,
            routeManeuvers = emptyList(),
            roadPolylines = roadPolylines,
            mapZoom = 1.0f
        )

        assertTrue(livePacket.backgroundStreetLines.size <= LIVE_MAX_BG_SEGS)
        assertEquals(LIVE_MAX_BG_SEGS, livePacket.backgroundStreetLines.size)
        assertTrue(livePacket.activeRouteLines.size in 1..LIVE_MAX_RT_SEGS)

        // All packed background & route segments lie strictly within (0..240, 55..275) and are >= 2 px
        for (seg in livePacket.backgroundStreetLines) {
            assertTrue(seg.startX in 0f..240f && seg.endX in 0f..240f)
            assertTrue(seg.startY in 55f..275f && seg.endY in 55f..275f)
            val len = kotlin.math.hypot((seg.endX - seg.startX).toDouble(), (seg.endY - seg.startY).toDouble())
            assertTrue("Expected >= 2 px segment after stub filter, got $len", len >= 1.99)
        }
        for (seg in livePacket.activeRouteLines) {
            assertTrue(seg.startX in 0f..240f && seg.endX in 0f..240f)
            assertTrue(seg.startY in 55f..275f && seg.endY in 55f..275f)
        }

        // Serializes cleanly within ESP32 600-byte UDP packet limit (12 + 65 * 8 = 532 bytes)
        val udpBytes = UdpMapSerializer.serialize(livePacket, sequenceNumber = 42)
        assertTrue(udpBytes.size <= 600)
        assertEquals(LIVE_MAX_BG_SEGS, udpBytes[10].toInt() and 0xFF)
        assertTrue((udpBytes[11].toInt() and 0xFF) in 1..LIVE_MAX_RT_SEGS)

        // Explicit tie-break check: 39 closer roads + 1 isolated dead-end at ~95m + connected intersection at ~105m.
        // The 40th slot must pick the connected intersection over the isolated non-intersecting segment.
        val sparseCompeteRoads = mutableListOf<RoadPolyline>()
        for (k in 0 until 39) {
            val lat = 12.90005 + (k % 13) * 0.00004
            val lngShift = ((k / 13) - 1) * 0.00018
            sparseCompeteRoads += RoadPolyline(
                osmWayId = 5000L + k,
                highwayType = "residential",
                points = listOf(GeoPoint(lat, 77.5000 + lngShift), GeoPoint(lat + 0.00002, 77.50008 + lngShift))
            )
        }
        // Isolated non-intersecting horizontal segment ~95m East-ahead
        val isolatedSegLat = 12.90070
        sparseCompeteRoads += RoadPolyline(
            osmWayId = 6001L,
            highwayType = "service",
            points = listOf(GeoPoint(isolatedSegLat, 77.50045), GeoPoint(isolatedSegLat, 77.50055))
        )
        // Connected intersection ~105m North (y_px < isolated y_px -> smaller riderDistSq*0.55)
        val intPt = GeoPoint(12.90095, 77.50000)
        sparseCompeteRoads += RoadPolyline(
            osmWayId = 6002L,
            highwayType = "secondary",
            points = listOf(GeoPoint(12.90095, 77.49988), intPt)
        )
        sparseCompeteRoads += RoadPolyline(
            osmWayId = 6003L,
            highwayType = "residential",
            points = listOf(intPt, GeoPoint(12.90105, 77.50000))
        )
        val (priorityPacket, _) = RoadProjector.projectLiveFrame(
            riderPosition = rider,
            compassHeadingDeg = 0f,
            speedKmh = 25,
            routePolyline = denseRoute,
            routeManeuvers = emptyList(),
            roadPolylines = sparseCompeteRoads
        )
        assertEquals(LIVE_MAX_BG_SEGS, priorityPacket.backgroundStreetLines.size)
        // Intersection at (12.90095, 77.50000) has screenX ~= 120f; isolated stub is far right (screenX > 190f)
        assertTrue(
            "Expected connected intersection near center x=120 to win 40th slot",
            priorityPacket.backgroundStreetLines.any { kotlin.math.abs(it.endX - 120f) < 5f && it.endY < 75f }
        )
    }

    @Test
    fun liveNavigationMarkersAndStyleSync_projectsRotatedStartDestAndUpdatesLockFreeStyle() {
        val rider = GeoPoint(12.9000, 77.5000)
        // Start is 60m South (~0.00054 deg lat -> visible at anchor if North-up), Dest is 60m East (~0.00055 deg lng)
        val start = GeoPoint(12.9000, 77.5000)
        val mid = GeoPoint(12.9005, 77.5000)
        val nearDest = GeoPoint(12.9005, 77.50055)
        val farDest = GeoPoint(12.9100, 77.5000) // ~1.1 km North -> off-screen

        // Facing East (90 deg): nearDest lies ahead (~60m East -> UP of rider anchor y < 236)
        val (nearPacket, _) = RoadProjector.projectLiveFrame(
            riderPosition = rider,
            compassHeadingDeg = 90f,
            speedKmh = 20,
            routePolyline = listOf(start, mid, nearDest),
            routeManeuvers = emptyList(),
            roadPolylines = emptyList(),
            mapZoom = 1.0f
        )
        assertFalse(nearPacket.isStaticOverview)
        assertNotNull(nearPacket.overviewStartPoint)
        assertNotNull(nearPacket.overviewEndPoint)
        // Facing East: 60m East projects UP (< RIDER_ANCHOR_Y_PX)
        assertTrue(nearPacket.overviewEndPoint!!.y < HardwareDisplayPreviewView.RIDER_ANCHOR_Y_PX)

        // Update lock-free display style via HudRepository and confirm ST trailer reads it without locking
        val prevConfig = HudRepository.displayConfig.value
        try {
            HudRepository.publishDisplayConfig(
                HudDisplayConfig(
                    mapZoom = 1.5f,
                    routeLineWidthPx = 9f,
                    arrowScale = 1.6f,
                    routeColorHex = "#FFD600"
                )
            )
            assertEquals(9f, HudRepository.liveDisplayStyle.routeWidthPx, 0.001f)
            assertEquals(1.6f, HudRepository.liveDisplayStyle.arrowScale, 0.001f)
            assertEquals(0xFFFFD600.toInt(), HudRepository.liveDisplayStyle.routeColorArgb)

            val (farPacket, _) = RoadProjector.projectLiveFrame(
                riderPosition = rider,
                compassHeadingDeg = 0f,
                speedKmh = 30,
                routePolyline = listOf(start, mid, farDest),
                routeManeuvers = emptyList(),
                roadPolylines = emptyList(),
                mapZoom = HudRepository.liveDisplayStyle.mapZoom
            )
            val bytes = UdpMapSerializer.serialize(farPacket, sequenceNumber = 7)
            val stOffset = 12 + (farPacket.backgroundStreetLines.size + farPacket.activeRouteLines.size) * 8
            assertEquals(stOffset + 15, bytes.size)
            assertEquals('S'.code.toByte(), bytes[stOffset])
            assertEquals('T'.code.toByte(), bytes[stOffset + 1])
            assertEquals(9, bytes[stOffset + 2].toInt() and 0xFF)
            assertEquals(16, bytes[stOffset + 3].toInt() and 0xFF)
            // Start is at rider anchor (visible -> bit 0 = 1), farDest is 1.1km away (off-screen -> bit 1 = 0), isPreview = 0 -> flags = 0x01
            assertEquals(0x01, bytes[stOffset + 6].toInt() and 0xFF)
        } finally {
            HudRepository.publishDisplayConfig(prevConfig)
        }
    }

    @Test
    fun zeroAllocScratchProjection_cullsDistantWaysAndMatchesPacketOutput() {
        val rider = GeoPoint(12.9000, 77.5000)
        val route = listOf(
            GeoPoint(12.8995, 77.5000),
            GeoPoint(12.9000, 77.5000),
            GeoPoint(12.9012, 77.5000),
            GeoPoint(12.9012, 77.5010)
        )
        val maneuvers = listOf(
            StoredManeuver(
                location = GeoPoint(12.9012, 77.5000),
                turnType = TurnArrowType.RIGHT,
                distanceMeters = 133.0,
                streetName = "Cross Rd"
            )
        )
        val nearRoad = RoadPolyline(
            osmWayId = 101L,
            highwayType = "residential",
            points = listOf(GeoPoint(12.9003, 77.4995), GeoPoint(12.9003, 77.5005))
        )
        val farOutOfBoundsRoad = RoadPolyline(
            osmWayId = 202L,
            highwayType = "primary",
            points = listOf(GeoPoint(12.9300, 77.5300), GeoPoint(12.9320, 77.5320))
        )
        val roads = listOf(nearRoad, farOutOfBoundsRoad)
        val precomputed = PrecomputedRoute.from(route, maneuvers)
        val match = RouteProgressTracker(precomputed).updateProgress(rider)

        val scratch = LiveProjectionScratch()
        RoadProjector.projectLiveIntoScratch(
            riderPosition = rider,
            compassHeadingDeg = 18f,
            speedKmh = 35,
            routePolyline = route,
            roadPolylines = roads,
            precomputedProgress = match,
            mapZoom = 1.1f,
            scratch = scratch
        )
        assertEquals(2, scratch.outWaysTotal)
        assertEquals(1, scratch.outWaysCulled)
        assertTrue(scratch.outBgCount >= 1)
        assertTrue(scratch.outRtCount >= 1)

        val (framePacket, _) = RoadProjector.projectLiveFrame(
            riderPosition = rider,
            compassHeadingDeg = 18f,
            speedKmh = 35,
            routePolyline = route,
            routeManeuvers = maneuvers,
            roadPolylines = roads,
            precomputedProgress = match,
            mapZoom = 1.1f
        )
        val expectedBytes = UdpMapSerializer.serialize(framePacket, sequenceNumber = 9)
        val actualBuf = ByteArray(UdpMapSerializer.MAX_PACKET_BUFFER_BYTES)
        val written = UdpMapSerializer.serializeScratchInto(
            scratch = scratch,
            sequenceNumber = 9,
            outBuffer = actualBuf
        )
        assertEquals(expectedBytes.size, written)
        assertTrue(expectedBytes.contentEquals(actualBuf.copyOf(written)))

        val prevConfig = HudRepository.displayConfig.value
        try {
            HudRepository.publishDisplayConfig(
                HudDisplayConfig(
                    mapZoom = 1.75f,
                    routeLineWidthPx = 6f,
                    arrowScale = 1.2f,
                    routeColorHex = "#00FF88"
                )
            )
            assertEquals(1.75f, HudRepository.liveMapZoom, 0.001f)
            assertEquals(6f, HudRepository.liveRouteWidthPx, 0.001f)
            assertEquals(1.2f, HudRepository.liveArrowScale, 0.001f)
            assertEquals(HudRepository.argbToRgb565(0xFF00FF88.toInt()), HudRepository.liveRouteColor565)
        } finally {
            HudRepository.publishDisplayConfig(prevConfig)
        }
    }
}
