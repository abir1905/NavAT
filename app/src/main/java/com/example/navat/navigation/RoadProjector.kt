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
 * Pure 50 Hz projection engine that filters nearby saved roads (~300 m), rotates them
 * so the rider's compass heading always points UP on the 240 x 320 grid, and emits
 * `(startX, startY, endX, endY)` pixel lines into [MapPacket].
 */
object RoadProjector {

    const val NEARBY_ROAD_RADIUS_METERS = 300.0
    private const val EARTH_METERS_PER_LAT_DEG = 111_320.0
    private const val ACTIVE_ROUTE_TRAIL_METERS = 50.0
    private const val ACTIVE_ROUTE_LOOKAHEAD_METERS = 360.0

    fun projectFrame(
        riderPosition: GeoPoint,
        compassHeadingDeg: Float,
        speedKmh: Int,
        routePolyline: List<GeoPoint>,
        routeManeuvers: List<StoredManeuver>,
        nearbyRoadSegments: List<OsmRoadSegment>,
        recoveryMatch: NearestRoadMatch? = null,
        isOfflineRecoveryActive: Boolean = false,
        precomputedProgress: RouteProgressMatch? = null
    ): Pair<MapPacket, RouteProgressMatch> {
        val metersPerLngDeg =
            EARTH_METERS_PER_LAT_DEG * cos(Math.toRadians(riderPosition.lat)).coerceAtLeast(0.1)

        val thetaRad = Math.toRadians(compassHeadingDeg.toDouble())
        val sinTheta = sin(thetaRad)
        val cosTheta = cos(thetaRad)

        // 1. Filter nearby saved roads within ~300 meters and project into (x1, y1, x2, y2).
        val greyLines = ArrayList<MapLine>(nearbyRoadSegments.size)
        val radiusSq = NEARBY_ROAD_RADIUS_METERS * NEARBY_ROAD_RADIUS_METERS

        for (seg in nearbyRoadSegments) {
            val ax = (seg.startLng - riderPosition.lng) * metersPerLngDeg
            val ay = (seg.startLat - riderPosition.lat) * EARTH_METERS_PER_LAT_DEG
            val bx = (seg.endLng - riderPosition.lng) * metersPerLngDeg
            val by = (seg.endLat - riderPosition.lat) * EARTH_METERS_PER_LAT_DEG

            if (pointToSegmentDistanceSq(ax, ay, bx, by) > radiusSq) {
                continue
            }

            val p1 = metersToScreen(ax, ay, sinTheta, cosTheta)
            val p2 = metersToScreen(bx, by, sinTheta, cosTheta)
            greyLines += MapLine(p1.first, p1.second, p2.first, p2.second)
        }

        // 2. Match rider position to active route polyline and project nearby route window.
        val routeMatch = precomputedProgress
            ?: RouteProgressTracker(PrecomputedRoute.from(routePolyline, routeManeuvers))
                .updateProgress(riderPosition)
        val cyanLines = projectRouteWindow(
            riderPosition = riderPosition,
            routePolyline = routePolyline,
            anchorSegmentIndex = routeMatch.nearestSegmentIndex,
            sinTheta = sinTheta,
            cosTheta = cosTheta,
            metersPerLngDeg = metersPerLngDeg
        )

        // 3. Determine top-banner turn arrow (or offline off-route recovery arrow).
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
            bannerLabelOverride = bannerOverride
        )

        return packet to routeMatch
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
        metersPerLngDeg: Double
    ): List<MapLine> {
        if (routePolyline.size < 2) return emptyList()

        var startIdx = anchorSegmentIndex
        var trailMeters = 0.0
        while (startIdx > 0 && trailMeters < ACTIVE_ROUTE_TRAIL_METERS) {
            trailMeters += OverpassRoadClient.haversineMeters(
                routePolyline[startIdx - 1],
                routePolyline[startIdx]
            )
            startIdx--
        }

        var endIdx = (anchorSegmentIndex + 1).coerceAtMost(routePolyline.size - 1)
        var aheadMeters = 0.0
        while (endIdx < routePolyline.size - 1 && aheadMeters < ACTIVE_ROUTE_LOOKAHEAD_METERS) {
            aheadMeters += OverpassRoadClient.haversineMeters(
                routePolyline[endIdx],
                routePolyline[endIdx + 1]
            )
            endIdx++
        }

        val lines = ArrayList<MapLine>((endIdx - startIdx).coerceAtLeast(1))
        for (i in startIdx until endIdx) {
            val a = routePolyline[i]
            val b = routePolyline[i + 1]
            val ax = (a.lng - riderPosition.lng) * metersPerLngDeg
            val ay = (a.lat - riderPosition.lat) * EARTH_METERS_PER_LAT_DEG
            val bx = (b.lng - riderPosition.lng) * metersPerLngDeg
            val by = (b.lat - riderPosition.lat) * EARTH_METERS_PER_LAT_DEG
            val p1 = metersToScreen(ax, ay, sinTheta, cosTheta)
            val p2 = metersToScreen(bx, by, sinTheta, cosTheta)
            lines += MapLine(p1.first, p1.second, p2.first, p2.second)
        }
        return lines
    }

    private fun metersToScreen(
        eastMeters: Double,
        northMeters: Double,
        sinTheta: Double,
        cosTheta: Double
    ): Pair<Float, Float> {
        val forward = northMeters * cosTheta + eastMeters * sinTheta
        val right = eastMeters * cosTheta - northMeters * sinTheta

        val sx = HardwareDisplayPreviewView.RIDER_ANCHOR_X_PX +
            (right * FakeRouteSimulator.PIXELS_PER_METER).toFloat()
        val sy = HardwareDisplayPreviewView.RIDER_ANCHOR_Y_PX -
            (forward * FakeRouteSimulator.PIXELS_PER_METER).toFloat()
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
