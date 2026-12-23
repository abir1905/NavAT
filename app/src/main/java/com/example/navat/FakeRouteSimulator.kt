package com.example.navat

import kotlin.math.PI
import kotlin.math.atan2
import kotlin.math.cos
import kotlin.math.hypot
import kotlin.math.sin

/**
 * Generates realistic simulated navigation frames ([MapPacket]) along a closed-loop
 * city route featuring straightaways, left/right turns, a roundabout, and a U-turn.
 */
class FakeRouteSimulator {

    data class WorldPoint(val x: Float, val y: Float)

    private data class RouteVertex(
        val point: WorldPoint,
        val maneuverAtVertex: TurnArrowType? = null
    )

    private data class RouteSegment(
        val start: WorldPoint,
        val end: WorldPoint,
        val lengthMeters: Float,
        val startDistanceMeters: Float
    )

    private data class ManeuverEvent(
        val distanceMeters: Float,
        val type: TurnArrowType
    )

    companion object {
        // World meters -> 240x320 pixel scale at mapZoom = 1.0
        const val PIXELS_PER_METER = 1.65f
        private const val SIM_TRAVEL_SPEED_MPS = 20f
        private const val ROUTE_LOOKAHEAD_METERS = 240f
        private const val ROUTE_TRAIL_METERS = 40f
        private const val STRAIGHT_THRESHOLD_METERS = 115f
    }

    private val vertices: List<RouteVertex> = buildLoopVertices()
    private val segments: List<RouteSegment>
    private val totalLoopLengthMeters: Float
    private val maneuverEvents: List<ManeuverEvent>
    private val backgroundWorldStreets: List<Pair<WorldPoint, WorldPoint>>

    var currentDistanceMeters: Float = 40f
        private set

    @Volatile
    var latestPacket: MapPacket = MapPacket()
        private set

    /**
     * Accepts a live 50 Hz projected [MapPacket] (from GPS + compass road projection)
     * into the simulator state so the preview display and downstream hardware pipeline
     * share a single data sink.
     */
    fun feedLivePacket(packet: MapPacket): MapPacket {
        latestPacket = packet
        return packet
    }

    init {
        val builtSegments = mutableListOf<RouteSegment>()
        val builtEvents = mutableListOf<ManeuverEvent>()
        var accumulated = 0f

        for (i in vertices.indices) {
            val current = vertices[i]
            val next = vertices[(i + 1) % vertices.size]
            val len = hypot(
                (next.point.x - current.point.x).toDouble(),
                (next.point.y - current.point.y).toDouble()
            ).toFloat()

            if (current.maneuverAtVertex != null) {
                builtEvents += ManeuverEvent(accumulated, current.maneuverAtVertex)
            }

            builtSegments += RouteSegment(
                start = current.point,
                end = next.point,
                lengthMeters = len,
                startDistanceMeters = accumulated
            )
            accumulated += len
        }

        segments = builtSegments
        totalLoopLengthMeters = accumulated
        maneuverEvents = builtEvents
        backgroundWorldStreets = buildBackgroundStreets()
    }

    /**
     * Advances the simulation by [deltaSeconds] and returns the updated [MapPacket].
     */
    fun step(deltaSeconds: Float): MapPacket {
        val dt = deltaSeconds.coerceIn(0f, 0.2f)
        currentDistanceMeters = (currentDistanceMeters + SIM_TRAVEL_SPEED_MPS * dt) % totalLoopLengthMeters
        return buildPacketAt(currentDistanceMeters)
    }

    /**
     * Resets the simulation to an initial scenic position approaching a left turn.
     */
    fun resetToInitialPreview(): MapPacket {
        currentDistanceMeters = 35f
        return buildPacketAt(currentDistanceMeters)
    }

    /**
     * Jumps to a position approaching the requested [turnType] for quick visual inspection.
     */
    fun jumpBeforeTurn(turnType: TurnArrowType): MapPacket {
        if (turnType == TurnArrowType.STRAIGHT) {
            val uTurnEvent = maneuverEvents.firstOrNull { it.type == TurnArrowType.U_TURN }
            currentDistanceMeters = if (uTurnEvent != null) {
                (uTurnEvent.distanceMeters - 180f + totalLoopLengthMeters) % totalLoopLengthMeters
            } else {
                10f
            }
            return buildPacketAt(currentDistanceMeters)
        }
        val targetEvent = maneuverEvents.firstOrNull { it.type == turnType }
        if (targetEvent != null) {
            val targetDist = (targetEvent.distanceMeters - 48f + totalLoopLengthMeters) % totalLoopLengthMeters
            currentDistanceMeters = targetDist
        }
        return buildPacketAt(currentDistanceMeters)
    }

    fun buildPacketAt(distanceMeters: Float): MapPacket {
        val wrappedDist = ((distanceMeters % totalLoopLengthMeters) + totalLoopLengthMeters) % totalLoopLengthMeters
        val riderPos = samplePointAt(wrappedDist)

        // Smooth heading over a short window around the rider so corners rotate smoothly.
        val backPos = samplePointAt((wrappedDist - 4f + totalLoopLengthMeters) % totalLoopLengthMeters)
        val aheadPos = samplePointAt((wrappedDist + 8f) % totalLoopLengthMeters)
        val headingRad = atan2(
            (aheadPos.y - backPos.y).toDouble(),
            (aheadPos.x - backPos.x).toDouble()
        ).toFloat()

        val nextManeuver = findNextManeuver(wrappedDist)
        val distToTurn = nextManeuver.first
        val arrowType = if (distToTurn > STRAIGHT_THRESHOLD_METERS) {
            TurnArrowType.STRAIGHT
        } else {
            nextManeuver.second
        }

        // Vary displayed speed realistically: slow down approaching turns.
        val speedKmh = when {
            distToTurn < 25 -> 22
            distToTurn < 55 -> 30
            distToTurn < 95 -> 39
            else -> 46
        }

        val remainingKm = ((totalLoopLengthMeters - wrappedDist) / 1000f * 2.4f).coerceAtLeast(0.1f)

        val greyLines = backgroundWorldStreets.mapNotNull { (a, b) ->
            transformAndFilterLine(a, b, riderPos, headingRad)
        }

        val cyanLines = sampleActiveRouteLines(wrappedDist, riderPos, headingRad)

        return MapPacket(
            currentSpeedKmh = speedKmh,
            distanceToNextTurnMeters = distToTurn.coerceAtLeast(5),
            totalRemainingDistanceKm = remainingKm,
            turnArrowType = arrowType,
            backgroundStreetLines = greyLines,
            activeRouteLines = cyanLines
        )
    }

    private fun findNextManeuver(distanceMeters: Float): Pair<Int, TurnArrowType> {
        var bestDelta = Float.MAX_VALUE
        var bestType = TurnArrowType.STRAIGHT
        for (event in maneuverEvents) {
            val delta = (event.distanceMeters - distanceMeters + totalLoopLengthMeters) % totalLoopLengthMeters
            val adjustedDelta = if (delta < 2f) delta + totalLoopLengthMeters else delta
            if (adjustedDelta < bestDelta) {
                bestDelta = adjustedDelta
                bestType = event.type
            }
        }
        return bestDelta.toInt() to bestType
    }

    private fun sampleActiveRouteLines(
        centerDistanceMeters: Float,
        riderPos: WorldPoint,
        headingRad: Float
    ): List<MapLine> {
        val result = mutableListOf<MapLine>()
        val stepMeters = 6f
        var offset = -ROUTE_TRAIL_METERS
        var prevWorld = samplePointAt((centerDistanceMeters + offset + totalLoopLengthMeters) % totalLoopLengthMeters)

        while (offset < ROUTE_LOOKAHEAD_METERS) {
            offset += stepMeters
            val currWorld = samplePointAt((centerDistanceMeters + offset + totalLoopLengthMeters) % totalLoopLengthMeters)
            transformAndFilterLine(prevWorld, currWorld, riderPos, headingRad)?.let {
                result += it
            }
            prevWorld = currWorld
        }
        return result
    }

    private fun transformAndFilterLine(
        worldStart: WorldPoint,
        worldEnd: WorldPoint,
        riderPos: WorldPoint,
        headingRad: Float
    ): MapLine? {
        val s1 = worldToScreen(worldStart, riderPos, headingRad)
        val s2 = worldToScreen(worldEnd, riderPos, headingRad)

        // Keep lines within a generous bounding box around 240x320 so mapZoom out still has context.
        val minBound = -260f
        val maxX = 500f
        val maxY = 580f
        if ((s1.x < minBound && s2.x < minBound) ||
            (s1.x > maxX && s2.x > maxX) ||
            (s1.y < minBound && s2.y < minBound) ||
            (s1.y > maxY && s2.y > maxY)
        ) {
            return null
        }

        return MapLine(s1.x, s1.y, s2.x, s2.y)
    }

    private fun worldToScreen(
        point: WorldPoint,
        riderPos: WorldPoint,
        headingRad: Float
    ): WorldPoint {
        val dx = point.x - riderPos.x
        val dy = point.y - riderPos.y

        // Rotate so heading points straight up (-Y on screen).
        // When headingRad = PI/2 (North, +Y), forward is (0, 1) -> screen (0, -1).
        val sinH = sin(headingRad.toDouble()).toFloat()
        val cosH = cos(headingRad.toDouble()).toFloat()

        // Forward dot = dx*cosH + dy*sinH -> maps to -screenY
        // Right dot = dx*sinH - dy*cosH -> maps to +screenX
        val forward = dx * cosH + dy * sinH
        val right = dx * sinH - dy * cosH

        val screenX = HardwareDisplayPreviewView.RIDER_ANCHOR_X_PX + right * PIXELS_PER_METER
        val screenY = HardwareDisplayPreviewView.RIDER_ANCHOR_Y_PX - forward * PIXELS_PER_METER
        return WorldPoint(screenX, screenY)
    }

    private fun samplePointAt(distanceMeters: Float): WorldPoint {
        val wrapped = ((distanceMeters % totalLoopLengthMeters) + totalLoopLengthMeters) % totalLoopLengthMeters
        for (segment in segments) {
            val endDist = segment.startDistanceMeters + segment.lengthMeters
            if (wrapped <= endDist || segment == segments.last()) {
                val t = if (segment.lengthMeters > 0f) {
                    ((wrapped - segment.startDistanceMeters) / segment.lengthMeters).coerceIn(0f, 1f)
                } else {
                    0f
                }
                return WorldPoint(
                    x = segment.start.x + (segment.end.x - segment.start.x) * t,
                    y = segment.start.y + (segment.end.y - segment.start.y) * t
                )
            }
        }
        return vertices.first().point
    }

    private fun buildLoopVertices(): List<RouteVertex> {
        val list = mutableListOf<RouteVertex>()

        // Straight North from (0, 40) to (0, 140) -> Left Turn at (0, 140)
        list += RouteVertex(WorldPoint(0f, 40f))
        list += RouteVertex(WorldPoint(0f, 140f), TurnArrowType.LEFT)

        // West to (-120, 140) -> Right Turn at (-120, 140)
        list += RouteVertex(WorldPoint(-120f, 140f), TurnArrowType.RIGHT)

        // North to (-120, 260) -> Roundabout centered at (-120, 280), radius 20m
        list += RouteVertex(WorldPoint(-120f, 260f), TurnArrowType.ROUNDABOUT)
        val rbCenterX = -120f
        val rbCenterY = 280f
        val rbRadius = 20f
        // Enter from South (-90 deg) and curve counter-clockwise to East (0 deg)
        val rbSteps = 6
        for (i in 1..rbSteps) {
            val angle = (-PI / 2.0) + (PI / 2.0) * (i.toDouble() / rbSteps)
            list += RouteVertex(
                WorldPoint(
                    x = rbCenterX + (rbRadius * cos(angle)).toFloat(),
                    y = rbCenterY + (rbRadius * sin(angle)).toFloat()
                )
            )
        }

        // East to (40, 280) -> Right Turn at (40, 280)
        list += RouteVertex(WorldPoint(40f, 280f), TurnArrowType.RIGHT)

        // South to (40, 40) -> U-Turn around (20, 40), radius 20m, back to (0, 40)
        list += RouteVertex(WorldPoint(40f, 40f), TurnArrowType.U_TURN)
        val utCenterX = 20f
        val utCenterY = 40f
        val utRadius = 20f
        val utSteps = 8
        for (i in 1 until utSteps) {
            val angle = -PI * (i.toDouble() / utSteps)
            list += RouteVertex(
                WorldPoint(
                    x = utCenterX + (utRadius * cos(angle)).toFloat(),
                    y = utCenterY + (utRadius * sin(angle)).toFloat()
                )
            )
        }

        return list
    }

    private fun buildBackgroundStreets(): List<Pair<WorldPoint, WorldPoint>> {
        val streets = mutableListOf<Pair<WorldPoint, WorldPoint>>()

        // Extended avenues & cross streets forming a realistic street grid
        streets += WorldPoint(0f, -80f) to WorldPoint(0f, 340f)
        streets += WorldPoint(40f, -80f) to WorldPoint(40f, 360f)
        streets += WorldPoint(-120f, -40f) to WorldPoint(-120f, 260f)
        streets += WorldPoint(-120f, 300f) to WorldPoint(-120f, 390f)
        streets += WorldPoint(-60f, 20f) to WorldPoint(-60f, 360f)

        streets += WorldPoint(-220f, 140f) to WorldPoint(140f, 140f)
        streets += WorldPoint(-220f, 280f) to WorldPoint(-140f, 280f)
        streets += WorldPoint(-100f, 280f) to WorldPoint(140f, 280f)
        streets += WorldPoint(-200f, 70f) to WorldPoint(140f, 70f)
        streets += WorldPoint(-180f, 210f) to WorldPoint(130f, 210f)
        streets += WorldPoint(-40f, 40f) to WorldPoint(120f, 40f)

        // Full grey roundabout ring at (-120, 280), radius 20m
        val rbCenterX = -120f
        val rbCenterY = 280f
        val rbRadius = 20f
        val ringSteps = 16
        for (i in 0 until ringSteps) {
            val a1 = 2.0 * PI * i / ringSteps
            val a2 = 2.0 * PI * (i + 1) / ringSteps
            streets += WorldPoint(
                rbCenterX + (rbRadius * cos(a1)).toFloat(),
                rbCenterY + (rbRadius * sin(a1)).toFloat()
            ) to WorldPoint(
                rbCenterX + (rbRadius * cos(a2)).toFloat(),
                rbCenterY + (rbRadius * sin(a2)).toFloat()
            )
        }

        // U-turn median loop stub
        streets += WorldPoint(20f, 20f) to WorldPoint(20f, 110f)

        return streets
    }
}

/**
 * Animates playback along a downloaded one-way [com.example.navat.data.LoadedTripLegData] route,
 * projecting smoothed heading, upcoming turn countdowns, remaining distance, and optional cached
 * surrounding streets through [com.example.navat.navigation.RoadProjector].
 */
class DownloadedRoutePreviewPlayer(
    polyline: List<com.example.navat.maps.GeoPoint>,
    private val maneuvers: List<com.example.navat.navigation.StoredManeuver>
) {
    private val precomputed =
        com.example.navat.navigation.PrecomputedRoute.from(polyline, maneuvers)
    private val progressTracker = com.example.navat.navigation.RouteProgressTracker(precomputed)
    private val totalMeters = precomputed.totalRouteMeters.coerceAtLeast(1.0)
    private val playbackSpeedMps: Double = (totalMeters / 45.0).coerceIn(18.0, 90.0)

    var currentDistanceMeters: Double = 0.0
        private set

    private var smoothedHeadingDeg: Float = 0f
    private var hasInitializedHeading = false

    val currentPosition: com.example.navat.maps.GeoPoint
        get() = sampleGeoPointAt(currentDistanceMeters)

    fun reset() {
        currentDistanceMeters = 0.0
        hasInitializedHeading = false
        progressTracker.setRoute(precomputed)
    }

    fun step(
        deltaSeconds: Float,
        mapZoom: Float,
        nearbyRoads: List<com.example.navat.maps.OsmRoadSegment> = emptyList()
    ): MapPacket {
        val dt = deltaSeconds.coerceIn(0f, 0.25f).toDouble()
        val nextDist = currentDistanceMeters + playbackSpeedMps * dt
        if (nextDist >= totalMeters) {
            currentDistanceMeters = nextDist % totalMeters
            progressTracker.setRoute(precomputed)
        } else {
            currentDistanceMeters = nextDist
        }
        return buildPacketAtCurrent(mapZoom, nearbyRoads)
    }

    fun buildPacketAtCurrent(
        mapZoom: Float,
        nearbyRoads: List<com.example.navat.maps.OsmRoadSegment> = emptyList()
    ): MapPacket {
        val polyline = precomputed.polyline
        if (polyline.size < 2) return MapPacket(bakedZoom = mapZoom.coerceIn(0.4f, 3.0f))

        val rider = sampleGeoPointAt(currentDistanceMeters)
        val lookAheadDist = (currentDistanceMeters + 22.0).coerceAtMost(totalMeters)
        val ahead = sampleGeoPointAt(lookAheadDist)
        val targetHeading = if (
            com.example.navat.maps.OverpassRoadClient.haversineMeters(rider, ahead) >= 1.0
        ) {
            com.example.navat.navigation.HeadingFusionEngine.bearingDegrees(rider, ahead)
        } else if (hasInitializedHeading) {
            smoothedHeadingDeg
        } else {
            0f
        }

        smoothedHeadingDeg = if (!hasInitializedHeading) {
            hasInitializedHeading = true
            targetHeading
        } else {
            com.example.navat.navigation.HeadingFusionEngine.interpolateHeadingDeg(
                currentDeg = smoothedHeadingDeg,
                targetDeg = targetHeading,
                alpha = 0.22f
            )
        }

        val match = progressTracker.updateProgress(rider)
        val speedKmh = when {
            match.distToNextTurnMeters < 40 -> 24
            match.distToNextTurnMeters < 110 -> 34
            else -> 44
        }

        val (packet, _) = com.example.navat.navigation.RoadProjector.projectFrame(
            riderPosition = rider,
            compassHeadingDeg = smoothedHeadingDeg,
            speedKmh = speedKmh,
            routePolyline = polyline,
            routeManeuvers = maneuvers,
            nearbyRoadSegments = nearbyRoads,
            precomputedProgress = match,
            mapZoom = mapZoom
        )
        return packet
    }

    private fun sampleGeoPointAt(distanceMeters: Double): com.example.navat.maps.GeoPoint {
        val poly = precomputed.polyline
        val cum = precomputed.cumDist
        if (poly.isEmpty()) return com.example.navat.maps.GeoPoint(0.0, 0.0)
        if (poly.size == 1) return poly.first()

        val clamped = distanceMeters.coerceIn(0.0, cum.last())
        var lo = 0
        var hi = cum.size - 2
        while (lo <= hi) {
            val mid = (lo + hi) ushr 1
            if (clamped >= cum[mid] && clamped <= cum[mid + 1]) {
                val segLen = (cum[mid + 1] - cum[mid]).coerceAtLeast(1e-6)
                val t = ((clamped - cum[mid]) / segLen).coerceIn(0.0, 1.0)
                val a = poly[mid]
                val b = poly[mid + 1]
                return com.example.navat.maps.GeoPoint(
                    lat = a.lat + (b.lat - a.lat) * t,
                    lng = a.lng + (b.lng - a.lng) * t
                )
            } else if (clamped < cum[mid]) {
                hi = mid - 1
            } else {
                lo = mid + 1
            }
        }
        return poly.last()
    }
}

