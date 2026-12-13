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
    val remainingDistanceMeters: Double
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
        isOfflineRecoveryActive: Boolean = false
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
        val routeMatch = computeRouteProgress(riderPosition, routePolyline, metersPerLngDeg)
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
                val nextManeuver = findNextManeuver(
                    riderPosition = riderPosition,
                    routePolyline = routePolyline,
                    routeMatch = routeMatch,
                    maneuvers = routeManeuvers
                )
                Quad(
                    nextManeuver.first.coerceAtLeast(5),
                    nextManeuver.second,
                    null,
                    null
                )
            }

        val packet = MapPacket(
            currentSpeedKmh = speedKmh.coerceAtLeast(0),
            distanceToNextTurnMeters = turnDistanceMeters,
            totalRemainingDistanceKm = (routeMatch.remainingDistanceMeters / 1000.0)
                .toFloat()
                .coerceAtLeast(0.0f),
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
        metersPerLngDeg: Double = EARTH_METERS_PER_LAT_DEG * cos(Math.toRadians(riderPosition.lat)).coerceAtLeast(0.1)
    ): RouteProgressMatch {
        if (routePolyline.isEmpty()) {
            return RouteProgressMatch(0, riderPosition, 0.0, 0.0)
        }
        if (routePolyline.size == 1) {
            val dist = OverpassRoadClient.haversineMeters(riderPosition, routePolyline[0])
            return RouteProgressMatch(0, routePolyline[0], dist, dist)
        }

        var bestIdx = 0
        var bestT = 0.0
        var bestDistSq = Double.MAX_VALUE
        var bestLat = routePolyline[0].lat
        var bestLng = routePolyline[0].lng

        for (i in 0 until routePolyline.size - 1) {
            val a = routePolyline[i]
            val b = routePolyline[i + 1]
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
                bestIdx = i
                bestT = t
                bestLat = a.lat + (b.lat - a.lat) * t
                bestLng = a.lng + (b.lng - a.lng) * t
            }
        }

        val nearestPoint = GeoPoint(bestLat, bestLng)
        var remaining = OverpassRoadClient.haversineMeters(nearestPoint, routePolyline[bestIdx + 1])
        for (i in (bestIdx + 1) until routePolyline.size - 1) {
            remaining += OverpassRoadClient.haversineMeters(routePolyline[i], routePolyline[i + 1])
        }

        // Ignore unused bestT lint by asserting it's bounded
        if (bestT < 0.0) remaining += 0.0

        return RouteProgressMatch(
            nearestSegmentIndex = bestIdx,
            nearestPointOnRoute = nearestPoint,
            distanceToRouteMeters = sqrt(bestDistSq),
            remainingDistanceMeters = remaining
        )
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

    private fun findNextManeuver(
        riderPosition: GeoPoint,
        routePolyline: List<GeoPoint>,
        routeMatch: RouteProgressMatch,
        maneuvers: List<StoredManeuver>
    ): Pair<Int, TurnArrowType> {
        if (maneuvers.size <= 1) {
            return routeMatch.remainingDistanceMeters.toInt() to TurnArrowType.STRAIGHT
        }

        // Pick the closest upcoming maneuver ahead of or near the rider's segment.
        val riderWindowStart = routePolyline[routeMatch.nearestSegmentIndex]
        for (m in maneuvers) {
            val dist = OverpassRoadClient.haversineMeters(riderPosition, m.location)
            if (dist >= 12.0 && dist <= 2500.0 && m.turnType != TurnArrowType.STRAIGHT) {
                return dist.toInt() to m.turnType
            }
        }
        val fallbackDist = OverpassRoadClient.haversineMeters(riderPosition, riderWindowStart)
            .coerceAtLeast(routeMatch.remainingDistanceMeters)
        return fallbackDist.toInt() to TurnArrowType.STRAIGHT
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
