package com.example.navat.navigation

import com.example.navat.FakeRouteSimulator
import com.example.navat.HardwareDisplayPreviewView
import com.example.navat.MapLine
import com.example.navat.MapPacket
import com.example.navat.TurnArrowType
import com.example.navat.maps.GeoPoint
import com.example.navat.maps.OsmRoadSegment
import com.example.navat.maps.OverpassRoadClient
import kotlin.math.PI
import kotlin.math.atan2
import kotlin.math.cos
import kotlin.math.max
import kotlin.math.min
import kotlin.math.sin
import kotlin.math.sqrt

data class StoredManeuver(
    val location: GeoPoint,
    val turnType: TurnArrowType,
    val distanceMeters: Double,
    val streetName: String
)

data class RouteProgressMatch(
    val nearestSegmentIndex: Int,
    val nearestPointOnRoute: GeoPoint,
    val distanceToRouteMeters: Double,
    val remainingDistanceMeters: Double,
    val progressMeters: Double = 0.0,
    val distToNextTurnMeters: Int = 0,
    val nextTurnType: TurnArrowType = TurnArrowType.STRAIGHT,
    val distRemainingKm10: Int = 0
)

data class NearestRoadMatch(
    val nearestPoint: GeoPoint,
    val distanceMeters: Double
)

/**
 * Maximum background road segments packed into a single 30 Hz live UDP HUD frame
 * (matches ESP32's current 40/25 clamps and 600-byte UDP buffer; single knob to bump to 50 later).
 */
const val LIVE_MAX_BG_SEGS = 40

/** Maximum active cyan route segments packed into a single 30 Hz live UDP HUD frame. */
const val LIVE_MAX_RT_SEGS = 25

/**
 * Pure 30 Hz lock-free projection engine that transforms world coordinates around the rider's
 * GPS position and compass heading into clipped `240 x 220` (`y = 55..275`) [MapPacket] lines.
 */
object RoadProjector {

    const val NEARBY_ROAD_RADIUS_METERS = 300.0
    const val LIVE_VIEWPORT_MIN_X = 0f
    const val LIVE_VIEWPORT_MAX_X = 240f
    const val LIVE_VIEWPORT_MIN_Y = 55f
    const val LIVE_VIEWPORT_MAX_Y = 275f
    const val MIN_CLIPPED_SEGMENT_PX = 2.0f

    private const val EARTH_METERS_PER_LAT_DEG = 111_320.0
    private const val ACTIVE_ROUTE_TRAIL_METERS = 50.0
    private const val ACTIVE_ROUTE_LOOKAHEAD_METERS = 360.0
    private const val MIN_CLIPPED_SEGMENT_SQ = MIN_CLIPPED_SEGMENT_PX * MIN_CLIPPED_SEGMENT_PX
    private const val INTERSECTION_SENTINEL = Long.MIN_VALUE
    private const val COHEN_INSIDE = 0
    private const val COHEN_LEFT = 1
    private const val COHEN_RIGHT = 2
    private const val COHEN_BOTTOM = 4
    private const val COHEN_TOP = 8

    private data class ClippedBgCandidate(
        val line: MapLine,
        val riderDistSqPx: Double,
        val wayId: Long,
        val startVertexKey: Long,
        val endVertexKey: Long
    )

    /**
     * Lock-free 30 Hz live frame projection consuming immutable [RoadPolyline] snapshots
     * directly from `roadSnapshotRef.get()`, Cohen-Sutherland clipping both background and route
     * polylines to `(0..240, 55..275)`, dropping sub-2-px stubs, and prioritizing closest +
     * connected-intersection segments within [LIVE_MAX_BG_SEGS] / [LIVE_MAX_RT_SEGS].
     */
    fun projectLiveFrame(
        riderPosition: GeoPoint,
        compassHeadingDeg: Float,
        speedKmh: Int,
        routePolyline: List<GeoPoint>,
        routeManeuvers: List<StoredManeuver>,
        roadPolylines: List<RoadPolyline>,
        recoveryMatch: NearestRoadMatch? = null,
        isOfflineRecoveryActive: Boolean = false,
        precomputedProgress: RouteProgressMatch? = null,
        mapZoom: Float = 1.0f
    ): Pair<MapPacket, RouteProgressMatch> {
        return projectCore(
            riderPosition = riderPosition,
            compassHeadingDeg = compassHeadingDeg,
            speedKmh = speedKmh,
            routePolyline = routePolyline,
            routeManeuvers = routeManeuvers,
            roadPolylines = roadPolylines,
            legacySegments = emptyList(),
            clipRouteToViewport = true,
            recoveryMatch = recoveryMatch,
            isOfflineRecoveryActive = isOfflineRecoveryActive,
            precomputedProgress = precomputedProgress,
            mapZoom = mapZoom
        )
    }

    /**
     * Legacy projection entry point accepting flat [OsmRoadSegment]s (used by offline preview
     * packet builder, simulators, and existing projection unit tests).
     */
    fun projectFrame(
        riderPosition: GeoPoint,
        compassHeadingDeg: Float,
        speedKmh: Int,
        routePolyline: List<GeoPoint>,
        routeManeuvers: List<StoredManeuver>,
        nearbyRoadSegments: List<OsmRoadSegment>,
        recoveryMatch: NearestRoadMatch? = null,
        isOfflineRecoveryActive: Boolean = false,
        precomputedProgress: RouteProgressMatch? = null,
        mapZoom: Float = 1.0f
    ): Pair<MapPacket, RouteProgressMatch> {
        return projectCore(
            riderPosition = riderPosition,
            compassHeadingDeg = compassHeadingDeg,
            speedKmh = speedKmh,
            routePolyline = routePolyline,
            routeManeuvers = routeManeuvers,
            roadPolylines = emptyList(),
            legacySegments = nearbyRoadSegments,
            clipRouteToViewport = false,
            recoveryMatch = recoveryMatch,
            isOfflineRecoveryActive = isOfflineRecoveryActive,
            precomputedProgress = precomputedProgress,
            mapZoom = mapZoom
        )
    }

    private fun projectCore(
        riderPosition: GeoPoint,
        compassHeadingDeg: Float,
        speedKmh: Int,
        routePolyline: List<GeoPoint>,
        routeManeuvers: List<StoredManeuver>,
        roadPolylines: List<RoadPolyline>,
        legacySegments: List<OsmRoadSegment>,
        clipRouteToViewport: Boolean,
        recoveryMatch: NearestRoadMatch?,
        isOfflineRecoveryActive: Boolean,
        precomputedProgress: RouteProgressMatch?,
        mapZoom: Float
    ): Pair<MapPacket, RouteProgressMatch> {
        val safeZoom = mapZoom.coerceIn(0.4f, 3.0f)
        val zoomOutCompensation = (1.0f / safeZoom).coerceAtLeast(1.0f)
        val metersPerLngDeg =
            EARTH_METERS_PER_LAT_DEG * cos(Math.toRadians(riderPosition.lat)).coerceAtLeast(0.1)

        val thetaRad = Math.toRadians(compassHeadingDeg.toDouble())
        val sinTheta = sin(thetaRad)
        val cosTheta = cos(thetaRad)

        val greyLines = projectAndSelectBackgroundStreets(
            riderPosition = riderPosition,
            roadPolylines = roadPolylines,
            legacySegments = legacySegments,
            sinTheta = sinTheta,
            cosTheta = cosTheta,
            metersPerLngDeg = metersPerLngDeg,
            mapZoom = safeZoom,
            zoomOutCompensation = zoomOutCompensation
        )

        val routeMatch = precomputedProgress
            ?: RouteProgressTracker(PrecomputedRoute.from(routePolyline, routeManeuvers))
                .updateProgress(riderPosition)
        val cyanLines = projectRouteWindow(
            riderPosition = riderPosition,
            routePolyline = routePolyline,
            anchorSegmentIndex = routeMatch.nearestSegmentIndex,
            sinTheta = sinTheta,
            cosTheta = cosTheta,
            metersPerLngDeg = metersPerLngDeg,
            mapZoom = safeZoom,
            clipToViewport = clipRouteToViewport
        )

        val (turnDistanceMeters, turnArrowType, recoveryBearing, bannerOverride) =
            if (isOfflineRecoveryActive && recoveryMatch != null) {
                val relBearing = computeRelativeBearingDeg(
                    from = riderPosition,
                    to = recoveryMatch.nearestPoint,
                    compassHeadingDeg = compassHeadingDeg,
                    metersPerLngDeg = metersPerLngDeg
                )
                Quad(
                    recoveryMatch.distanceMeters.toInt().coerceAtLeast(1),
                    TurnArrowType.STRAIGHT,
                    relBearing,
                    "REJOIN ROAD"
                )
            } else {
                Quad(
                    routeMatch.distToNextTurnMeters.coerceAtLeast(0),
                    routeMatch.nextTurnType,
                    null,
                    null
                )
            }

        val packet = MapPacket(
            currentSpeedKmh = speedKmh.coerceAtLeast(0),
            distanceToNextTurnMeters = turnDistanceMeters,
            totalRemainingDistanceKm = (routeMatch.distRemainingKm10 / 10.0f).coerceAtLeast(0.0f),
            turnArrowType = turnArrowType,
            backgroundStreetLines = greyLines,
            activeRouteLines = cyanLines,
            recoveryBearingDeg = recoveryBearing,
            bannerLabelOverride = bannerOverride,
            bakedZoom = safeZoom
        )

        return packet to routeMatch
    }

    private fun projectAndSelectBackgroundStreets(
        riderPosition: GeoPoint,
        roadPolylines: List<RoadPolyline>,
        legacySegments: List<OsmRoadSegment>,
        sinTheta: Double,
        cosTheta: Double,
        metersPerLngDeg: Double,
        mapZoom: Float,
        zoomOutCompensation: Float
    ): List<MapLine> {
        val cullRadiusMeters = max(
            NEARBY_ROAD_RADIUS_METERS * zoomOutCompensation,
            240.0 / (FakeRouteSimulator.PIXELS_PER_METER * mapZoom) + 120.0
        )
        val dLat = cullRadiusMeters / EARTH_METERS_PER_LAT_DEG
        val dLng = cullRadiusMeters / metersPerLngDeg
        val viewMinLat = riderPosition.lat - dLat
        val viewMaxLat = riderPosition.lat + dLat
        val viewMinLng = riderPosition.lng - dLng
        val viewMaxLng = riderPosition.lng + dLng

        val candidates = ArrayList<ClippedBgCandidate>(min(roadPolylines.size * 2 + legacySegments.size, 256))

        fun tryAddEdge(
            aLat: Double,
            aLng: Double,
            bLat: Double,
            bLng: Double,
            wayId: Long
        ) {
            val edgeMinLat = min(aLat, bLat)
            val edgeMaxLat = max(aLat, bLat)
            val edgeMinLng = min(aLng, bLng)
            val edgeMaxLng = max(aLng, bLng)
            if (edgeMaxLat < viewMinLat || edgeMinLat > viewMaxLat ||
                edgeMaxLng < viewMinLng || edgeMinLng > viewMaxLng
            ) {
                return
            }

            val ax = (aLng - riderPosition.lng) * metersPerLngDeg
            val ay = (aLat - riderPosition.lat) * EARTH_METERS_PER_LAT_DEG
            val bx = (bLng - riderPosition.lng) * metersPerLngDeg
            val by = (bLat - riderPosition.lat) * EARTH_METERS_PER_LAT_DEG

            val p1 = metersToScreen(ax, ay, sinTheta, cosTheta, mapZoom)
            val p2 = metersToScreen(bx, by, sinTheta, cosTheta, mapZoom)
            val clipped = clipLineCohenSutherland(p1.first, p1.second, p2.first, p2.second) ?: return
            if (isSubTwoPixelStub(clipped)) return

            candidates += ClippedBgCandidate(
                line = clipped,
                riderDistSqPx = screenSegmentDistanceSqToRider(clipped),
                wayId = wayId,
                startVertexKey = quantizeGeoVertex(aLat, aLng),
                endVertexKey = quantizeGeoVertex(bLat, bLng)
            )
        }

        for (poly in roadPolylines) {
            if (poly.points.size < 2) continue
            if (poly.maxLat < viewMinLat || poly.minLat > viewMaxLat ||
                poly.maxLng < viewMinLng || poly.minLng > viewMaxLng
            ) {
                continue
            }
            val pts = poly.points
            for (i in 1 until pts.size) {
                val prev = pts[i - 1]
                val curr = pts[i]
                tryAddEdge(prev.lat, prev.lng, curr.lat, curr.lng, poly.osmWayId)
            }
        }

        for (seg in legacySegments) {
            tryAddEdge(seg.startLat, seg.startLng, seg.endLat, seg.endLng, seg.osmWayId)
        }

        if (candidates.size <= LIVE_MAX_BG_SEGS) {
            return candidates.map { it.line }
        }

        // Mark geo vertices shared across distinct ways as connected intersections.
        val vertexWayMap = HashMap<Long, Long>(candidates.size * 2)
        fun markVertex(vKey: Long, wayId: Long) {
            val prev = vertexWayMap[vKey]
            when {
                prev == null -> vertexWayMap[vKey] = wayId
                prev == INTERSECTION_SENTINEL -> Unit
                wayId > 0L && prev > 0L && prev != wayId -> vertexWayMap[vKey] = INTERSECTION_SENTINEL
                wayId <= 0L -> vertexWayMap[vKey] = INTERSECTION_SENTINEL
            }
        }
        for (c in candidates) {
            markVertex(c.startVertexKey, c.wayId)
            markVertex(c.endVertexKey, c.wayId)
        }

        return candidates
            .sortedBy { c ->
                val isIntersection =
                    vertexWayMap[c.startVertexKey] == INTERSECTION_SENTINEL ||
                        vertexWayMap[c.endVertexKey] == INTERSECTION_SENTINEL
                if (isIntersection) c.riderDistSqPx * 0.55 else c.riderDistSqPx
            }
            .take(LIVE_MAX_BG_SEGS)
            .map { it.line }
    }

    /**
     * Exact Cohen-Sutherland 2D line clip against `[minX..maxX] x [minY..maxY]` (defaults to
     * `240 x 220` live map viewport `y = 55..275`). Returns `null` if wholly outside.
     */
    fun clipLineCohenSutherland(
        x0: Float,
        y0: Float,
        x1: Float,
        y1: Float,
        minX: Float = LIVE_VIEWPORT_MIN_X,
        minY: Float = LIVE_VIEWPORT_MIN_Y,
        maxX: Float = LIVE_VIEWPORT_MAX_X,
        maxY: Float = LIVE_VIEWPORT_MAX_Y
    ): MapLine? {
        if (!x0.isFinite() || !y0.isFinite() || !x1.isFinite() || !y1.isFinite()) return null

        var cx0 = x0
        var cy0 = y0
        var cx1 = x1
        var cy1 = y1
        var out0 = cohenOutcode(cx0, cy0, minX, minY, maxX, maxY)
        var out1 = cohenOutcode(cx1, cy1, minX, minY, maxX, maxY)

        repeat(8) {
            if ((out0 or out1) == 0) {
                return MapLine(cx0, cy0, cx1, cy1)
            }
            if ((out0 and out1) != 0) {
                return null
            }

            val outOut = if (out0 != 0) out0 else out1
            val dx = cx1 - cx0
            val dy = cy1 - cy0
            val nx: Float
            val ny: Float

            when {
                (outOut and COHEN_TOP) != 0 -> {
                    ny = minY
                    nx = if (kotlin.math.abs(dy) > 1e-6f) cx0 + dx * (minY - cy0) / dy else cx0
                }
                (outOut and COHEN_BOTTOM) != 0 -> {
                    ny = maxY
                    nx = if (kotlin.math.abs(dy) > 1e-6f) cx0 + dx * (maxY - cy0) / dy else cx0
                }
                (outOut and COHEN_RIGHT) != 0 -> {
                    nx = maxX
                    ny = if (kotlin.math.abs(dx) > 1e-6f) cy0 + dy * (maxX - cx0) / dx else cy0
                }
                else -> {
                    nx = minX
                    ny = if (kotlin.math.abs(dx) > 1e-6f) cy0 + dy * (minX - cx0) / dx else cy0
                }
            }

            if (outOut == out0) {
                cx0 = nx.coerceIn(minX, maxX)
                cy0 = ny.coerceIn(minY, maxY)
                out0 = cohenOutcode(cx0, cy0, minX, minY, maxX, maxY)
            } else {
                cx1 = nx.coerceIn(minX, maxX)
                cy1 = ny.coerceIn(minY, maxY)
                out1 = cohenOutcode(cx1, cy1, minX, minY, maxX, maxY)
            }
        }
        return if ((out0 or out1) == 0) MapLine(cx0, cy0, cx1, cy1) else null
    }

    private fun cohenOutcode(
        x: Float,
        y: Float,
        minX: Float,
        minY: Float,
        maxX: Float,
        maxY: Float
    ): Int {
        var code = COHEN_INSIDE
        if (x < minX) code = code or COHEN_LEFT else if (x > maxX) code = code or COHEN_RIGHT
        if (y < minY) code = code or COHEN_TOP else if (y > maxY) code = code or COHEN_BOTTOM
        return code
    }

    private fun isSubTwoPixelStub(line: MapLine): Boolean {
        val dx = line.endX - line.startX
        val dy = line.endY - line.startY
        return (dx * dx + dy * dy) < MIN_CLIPPED_SEGMENT_SQ
    }

    private fun screenSegmentDistanceSqToRider(line: MapLine): Double {
        val ax = (line.startX - HardwareDisplayPreviewView.RIDER_ANCHOR_X_PX).toDouble()
        val ay = (line.startY - HardwareDisplayPreviewView.RIDER_ANCHOR_Y_PX).toDouble()
        val bx = (line.endX - HardwareDisplayPreviewView.RIDER_ANCHOR_X_PX).toDouble()
        val by = (line.endY - HardwareDisplayPreviewView.RIDER_ANCHOR_Y_PX).toDouble()
        return pointToSegmentDistanceSq(ax, ay, bx, by)
    }

    private fun quantizeGeoVertex(lat: Double, lng: Double): Long {
        val qLat = kotlin.math.round(lat * 100_000.0).toInt().toLong()
        val qLng = kotlin.math.round(lng * 100_000.0).toInt().toLong()
        return (qLat shl 32) or (qLng and 0xFFFF_FFFFL)
    }

    /** Finds the nearest point across immutable [RoadPolyline]s lock-free. */
    fun findNearestRoadPointFromPolylines(
        riderPosition: GeoPoint,
        roadPolylines: List<RoadPolyline>,
        fallbackRoutePolyline: List<GeoPoint>
    ): NearestRoadMatch? {
        val metersPerLngDeg =
            EARTH_METERS_PER_LAT_DEG * cos(Math.toRadians(riderPosition.lat)).coerceAtLeast(0.1)

        var bestDistSq = Double.MAX_VALUE
        var bestLat = 0.0
        var bestLng = 0.0

        for (poly in roadPolylines) {
            val pts = poly.points
            if (pts.size < 2) continue
            for (i in 1 until pts.size) {
                val a = pts[i - 1]
                val b = pts[i]
                val ax = (a.lng - riderPosition.lng) * metersPerLngDeg
                val ay = (a.lat - riderPosition.lat) * EARTH_METERS_PER_LAT_DEG
                val bx = (b.lng - riderPosition.lng) * metersPerLngDeg
                val by = (b.lat - riderPosition.lat) * EARTH_METERS_PER_LAT_DEG

                val t = projectParameter(ax, ay, bx, by)
                val px = ax + (bx - ax) * t
                val py = ay + (by - ay) * t
                val dSq = px * px + py * py
                if (dSq < bestDistSq) {
                    bestDistSq = dSq
                    bestLat = a.lat + (b.lat - a.lat) * t
                    bestLng = a.lng + (b.lng - a.lng) * t
                }
            }
        }

        if (bestDistSq < Double.MAX_VALUE) {
            return NearestRoadMatch(
                nearestPoint = GeoPoint(bestLat, bestLng),
                distanceMeters = sqrt(bestDistSq)
            )
        }

        if (fallbackRoutePolyline.size >= 2) {
            val routeMatch = computeRouteProgress(riderPosition, fallbackRoutePolyline, metersPerLngDeg)
            return NearestRoadMatch(
                nearestPoint = routeMatch.nearestPointOnRoute,
                distanceMeters = routeMatch.distanceToRouteMeters
            )
        }

        return null
    }

    fun findNearestRoadPoint(
        riderPosition: GeoPoint,
        roadSegments: List<OsmRoadSegment>,
        fallbackRoutePolyline: List<GeoPoint>
    ): NearestRoadMatch? {
        val metersPerLngDeg =
            EARTH_METERS_PER_LAT_DEG * cos(Math.toRadians(riderPosition.lat)).coerceAtLeast(0.1)

        var bestDistSq = Double.MAX_VALUE
        var bestLat = 0.0
        var bestLng = 0.0

        for (seg in roadSegments) {
            val ax = (seg.startLng - riderPosition.lng) * metersPerLngDeg
            val ay = (seg.startLat - riderPosition.lat) * EARTH_METERS_PER_LAT_DEG
            val bx = (seg.endLng - riderPosition.lng) * metersPerLngDeg
            val by = (seg.endLat - riderPosition.lat) * EARTH_METERS_PER_LAT_DEG

            val t = projectParameter(ax, ay, bx, by)
            val px = ax + (bx - ax) * t
            val py = ay + (by - ay) * t
            val dSq = px * px + py * py
            if (dSq < bestDistSq) {
                bestDistSq = dSq
                bestLat = seg.startLat + (seg.endLat - seg.startLat) * t
                bestLng = seg.startLng + (seg.endLng - seg.startLng) * t
            }
        }

        if (bestDistSq < Double.MAX_VALUE) {
            return NearestRoadMatch(
                nearestPoint = GeoPoint(bestLat, bestLng),
                distanceMeters = sqrt(bestDistSq)
            )
        }

        if (fallbackRoutePolyline.size >= 2) {
            val routeMatch = computeRouteProgress(riderPosition, fallbackRoutePolyline, metersPerLngDeg)
            return NearestRoadMatch(
                nearestPoint = routeMatch.nearestPointOnRoute,
                distanceMeters = routeMatch.distanceToRouteMeters
            )
        }

        return null
    }

    fun computeRelativeBearingDeg(
        from: GeoPoint,
        to: GeoPoint,
        compassHeadingDeg: Float,
        metersPerLngDeg: Double = EARTH_METERS_PER_LAT_DEG * cos(Math.toRadians(from.lat)).coerceAtLeast(0.1)
    ): Float {
        val east = (to.lng - from.lng) * metersPerLngDeg
        val north = (to.lat - from.lat) * EARTH_METERS_PER_LAT_DEG
        val targetBearingDeg = (atan2(east, north) * 180.0 / PI).toFloat()
        var relative = (targetBearingDeg - compassHeadingDeg) % 360f
        if (relative > 180f) relative -= 360f
        if (relative < -180f) relative += 360f
        return relative
    }

    fun computeRouteProgress(
        riderPosition: GeoPoint,
        routePolyline: List<GeoPoint>,
        @Suppress("UNUSED_PARAMETER") metersPerLngDeg: Double =
            EARTH_METERS_PER_LAT_DEG * cos(Math.toRadians(riderPosition.lat)).coerceAtLeast(0.1)
    ): RouteProgressMatch {
        return RouteProgressTracker(PrecomputedRoute.from(routePolyline, emptyList()))
            .updateProgress(riderPosition)
    }

    private fun projectRouteWindow(
        riderPosition: GeoPoint,
        routePolyline: List<GeoPoint>,
        anchorSegmentIndex: Int,
        sinTheta: Double,
        cosTheta: Double,
        metersPerLngDeg: Double,
        mapZoom: Float,
        clipToViewport: Boolean
    ): List<MapLine> {
        if (routePolyline.size < 2) return emptyList()

        val zoomOutComp = (1.0f / mapZoom).coerceAtLeast(1.0f)
        val trailLimit = ACTIVE_ROUTE_TRAIL_METERS * zoomOutComp
        val lookaheadLimit = ACTIVE_ROUTE_LOOKAHEAD_METERS * zoomOutComp

        var startIdx = anchorSegmentIndex
        var trailMeters = 0.0
        while (startIdx > 0 && trailMeters < trailLimit) {
            trailMeters += OverpassRoadClient.haversineMeters(
                routePolyline[startIdx - 1],
                routePolyline[startIdx]
            )
            startIdx--
        }

        var endIdx = (anchorSegmentIndex + 1).coerceAtMost(routePolyline.size - 1)
        var aheadMeters = 0.0
        while (endIdx < routePolyline.size - 1 && aheadMeters < lookaheadLimit) {
            aheadMeters += OverpassRoadClient.haversineMeters(
                routePolyline[endIdx],
                routePolyline[endIdx + 1]
            )
            endIdx++
        }

        if (!clipToViewport) {
            val lines = ArrayList<MapLine>((endIdx - startIdx).coerceAtLeast(1))
            for (i in startIdx until endIdx) {
                val a = routePolyline[i]
                val b = routePolyline[i + 1]
                val ax = (a.lng - riderPosition.lng) * metersPerLngDeg
                val ay = (a.lat - riderPosition.lat) * EARTH_METERS_PER_LAT_DEG
                val bx = (b.lng - riderPosition.lng) * metersPerLngDeg
                val by = (b.lat - riderPosition.lat) * EARTH_METERS_PER_LAT_DEG
                val p1 = metersToScreen(ax, ay, sinTheta, cosTheta, mapZoom)
                val p2 = metersToScreen(bx, by, sinTheta, cosTheta, mapZoom)
                lines += MapLine(p1.first, p1.second, p2.first, p2.second)
            }
            return lines.take(LIVE_MAX_RT_SEGS)
        }

        val projectedPts = ArrayList<com.example.navat.MapPoint>(endIdx - startIdx + 1)
        for (i in startIdx..endIdx) {
            val pt = routePolyline[i]
            val pxM = (pt.lng - riderPosition.lng) * metersPerLngDeg
            val pyM = (pt.lat - riderPosition.lat) * EARTH_METERS_PER_LAT_DEG
            val screen = metersToScreen(pxM, pyM, sinTheta, cosTheta, mapZoom)
            projectedPts += com.example.navat.MapPoint(screen.first, screen.second)
        }

        fun collectClipped(pts: List<com.example.navat.MapPoint>): List<MapLine> {
            val rawClipped = ArrayList<MapLine>(pts.size)
            val filtered = ArrayList<MapLine>(pts.size)
            for (i in 1 until pts.size) {
                val a = pts[i - 1]
                val b = pts[i]
                val clipped = clipLineCohenSutherland(a.x, a.y, b.x, b.y) ?: continue
                rawClipped += clipped
                if (!isSubTwoPixelStub(clipped)) {
                    filtered += clipped
                }
            }
            return if (filtered.isNotEmpty()) filtered else rawClipped
        }

        val initialClipped = collectClipped(projectedPts)
        if (initialClipped.size <= LIVE_MAX_RT_SEGS) {
            return initialClipped
        }
        val simplified = StaticRouteOverviewProjector.simplifyPolylineToMaxSegments(
            points = projectedPts,
            maxSegments = LIVE_MAX_RT_SEGS
        )
        return collectClipped(simplified).take(LIVE_MAX_RT_SEGS)
    }

    private fun metersToScreen(
        eastMeters: Double,
        northMeters: Double,
        sinTheta: Double,
        cosTheta: Double,
        mapZoom: Float
    ): Pair<Float, Float> {
        val forward = northMeters * cosTheta + eastMeters * sinTheta
        val right = eastMeters * cosTheta - northMeters * sinTheta
        val scale = FakeRouteSimulator.PIXELS_PER_METER * mapZoom

        val sx = HardwareDisplayPreviewView.RIDER_ANCHOR_X_PX +
            (right * scale).toFloat()
        val sy = HardwareDisplayPreviewView.RIDER_ANCHOR_Y_PX -
            (forward * scale).toFloat()
        return sx to sy
    }

    private fun projectParameter(
        ax: Double,
        ay: Double,
        bx: Double,
        by: Double
    ): Double {
        val abx = bx - ax
        val aby = by - ay
        val lenSq = abx * abx + aby * aby
        if (lenSq <= 1e-9) return 0.0
        val t = ((-ax) * abx + (-ay) * aby) / lenSq
        return max(0.0, min(1.0, t))
    }

    private fun pointToSegmentDistanceSq(
        ax: Double,
        ay: Double,
        bx: Double,
        by: Double
    ): Double {
        val t = projectParameter(ax, ay, bx, by)
        val cx = ax + (bx - ax) * t
        val cy = ay + (by - ay) * t
        return cx * cx + cy * cy
    }

    private data class Quad<A, B, C, D>(
        val first: A,
        val second: B,
        val third: C,
        val fourth: D
    )
}
