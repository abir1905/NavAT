package com.example.navat.navigation

import com.example.navat.MapLine
import com.example.navat.MapPacket
import com.example.navat.MapPoint
import com.example.navat.TurnArrowType
import com.example.navat.data.OfflineTripRepository
import com.example.navat.maps.GeoPoint
import com.example.navat.maps.OsmRoadSegment
import com.example.navat.streaming.UdpMapSerializer
import kotlin.math.cos
import kotlin.math.hypot
import kotlin.math.max
import kotlin.math.min
import kotlin.math.roundToInt

data class RouteBoundingBox(
    val minLat: Double,
    val minLng: Double,
    val maxLat: Double,
    val maxLng: Double
)

/**
 * Projects an entire route (plus up to 2 OSRM alternative routes and optional Overpass
 * major surrounding roads) into a north-up, aspect-ratio-preserving static overview
 * inside the 240 x 320 HUD map viewport (`x: 14..226`, `y: 66..272`).
 */
object StaticRouteOverviewProjector {

    const val VIEWPORT_MIN_X = 14f
    const val VIEWPORT_MAX_X = 226f
    const val VIEWPORT_MIN_Y = 66f
    const val VIEWPORT_MAX_Y = 272f

    const val MAX_RT_SEGS = UdpMapSerializer.MAX_RT_SEGMENTS // 25
    const val MAX_BG_SEGS = UdpMapSerializer.MAX_BG_SEGMENTS // 40

    private const val MIN_SPAN_DEG = 1e-5
    private const val BBOX_PADDING_DEG = 0.003

    fun computePaddedBoundingBox(
        primaryPolyline: List<GeoPoint>,
        alternativePolylines: List<List<GeoPoint>> = emptyList()
    ): RouteBoundingBox? {
        val raw = computeRawBoundingBox(primaryPolyline, alternativePolylines) ?: return null
        val isNullIsland =
            kotlin.math.abs(raw.minLat) < 1e-6 &&
                kotlin.math.abs(raw.maxLat) < 1e-6 &&
                kotlin.math.abs(raw.minLng) < 1e-6 &&
                kotlin.math.abs(raw.maxLng) < 1e-6
        if (isNullIsland) return null

        val south = (raw.minLat - BBOX_PADDING_DEG).coerceIn(-89.9, 89.9)
        val west = (raw.minLng - BBOX_PADDING_DEG).coerceIn(-179.9, 179.9)
        val north = (raw.maxLat + BBOX_PADDING_DEG).coerceIn(-89.9, 89.9)
        val east = (raw.maxLng + BBOX_PADDING_DEG).coerceIn(-179.9, 179.9)
        if (!south.isFinite() || !west.isFinite() || !north.isFinite() || !east.isFinite()) return null
        if (south >= north || west >= east) return null

        return RouteBoundingBox(
            minLat = south,
            minLng = west,
            maxLat = north,
            maxLng = east
        )
    }

    fun project(
        primaryPolyline: List<GeoPoint>,
        alternativePolylines: List<List<GeoPoint>> = emptyList(),
        surroundingRoads: List<OsmRoadSegment> = emptyList(),
        destinationName: String = "Route",
        totalDistanceMeters: Double = 0.0,
        totalDurationSeconds: Double = 0.0
    ): MapPacket? {
        val validPrimary = primaryPolyline.filter { it.isValid() }
        if (validPrimary.size < 2) return null

        val validAlts = alternativePolylines
            .take(2)
            .map { poly -> poly.filter { it.isValid() } }
            .filter { it.size >= 2 }

        val bbox = computeRawBoundingBox(validPrimary, validAlts) ?: return null
        val midLat = (bbox.minLat + bbox.maxLat) * 0.5
        val midLng = (bbox.minLng + bbox.maxLng) * 0.5
        val cosLat = cos(Math.toRadians(midLat)).coerceAtLeast(0.1)

        val spanX = max((bbox.maxLng - bbox.minLng) * cosLat, MIN_SPAN_DEG)
        val spanY = max(bbox.maxLat - bbox.minLat, MIN_SPAN_DEG)

        val vpWidth = (VIEWPORT_MAX_X - VIEWPORT_MIN_X).toDouble()
        val vpHeight = (VIEWPORT_MAX_Y - VIEWPORT_MIN_Y).toDouble()
        val scale = min(vpWidth / spanX, vpHeight / spanY)

        val vpCenterX = (VIEWPORT_MIN_X + VIEWPORT_MAX_X) * 0.5f
        val vpCenterY = (VIEWPORT_MIN_Y + VIEWPORT_MAX_Y) * 0.5f

        val toScreen: (GeoPoint) -> MapPoint = { pt ->
            val dx = (pt.lng - midLng) * cosLat
            val dy = pt.lat - midLat
            MapPoint(
                x = vpCenterX + (dx * scale).toFloat(),
                y = vpCenterY - (dy * scale).toFloat()
            )
        }

        val projectedPrimary = validPrimary.map(toScreen)
        val simplifiedPrimary = simplifyPolylineToMaxSegments(projectedPrimary, MAX_RT_SEGS)
        val primaryLines = toMapLines(simplifiedPrimary).take(MAX_RT_SEGS)

        val maxAltSegmentsEach = if (validAlts.size <= 1) 14 else 10
        val alternateLines = ArrayList<MapLine>(MAX_BG_SEGS)
        for (altPoly in validAlts) {
            val remaining = (MAX_BG_SEGS - alternateLines.size).coerceAtLeast(0)
            if (remaining <= 0) break
            val budget = min(maxAltSegmentsEach, remaining)
            val projectedAlt = altPoly.map(toScreen)
            val simplifiedAlt = simplifyPolylineToMaxSegments(projectedAlt, budget)
            alternateLines += toMapLines(simplifiedAlt).take(budget)
        }

        val remainingBgSlots = (MAX_BG_SEGS - alternateLines.size).coerceAtLeast(0)
        val surroundingLines = projectAndSelectMajorRoads(
            roads = surroundingRoads,
            toScreen = toScreen,
            maxSegments = remainingBgSlots
        )

        val effectiveDistanceM = if (totalDistanceMeters > 0.0) {
            totalDistanceMeters
        } else {
            computePolylineLengthMeters(validPrimary)
        }

        val startPoint = projectedPrimary.first()
        val endPoint = projectedPrimary.last()

        return MapPacket(
            currentSpeedKmh = 0,
            distanceToNextTurnMeters = effectiveDistanceM.roundToInt().coerceIn(0, 65_535),
            totalRemainingDistanceKm = (effectiveDistanceM / 1_000.0).toFloat().coerceAtLeast(0f),
            turnArrowType = TurnArrowType.STRAIGHT,
            backgroundStreetLines = surroundingLines,
            activeRouteLines = primaryLines,
            bannerLabelOverride = "ROUTE PREVIEW",
            bakedZoom = 1.0f,
            isStaticOverview = true,
            alternateRouteLines = alternateLines,
            overviewStartPoint = startPoint,
            overviewEndPoint = endPoint,
            overviewSubtitle = destinationName.ifBlank { "Route Preview" },
            overviewDistanceText = OfflineTripRepository.formatDistanceLabel(effectiveDistanceM),
            overviewDurationText = OfflineTripRepository.formatDurationLabel(
                durationSeconds = totalDurationSeconds,
                distanceMeters = effectiveDistanceM
            )
        )
    }

    /**
     * Simplifies [points] using Ramer-Douglas-Peucker so the resulting polyline has
     * at most [maxSegments] segments (`maxSegments + 1` vertices), always preserving
     * start and end points.
     */
    fun simplifyPolylineToMaxSegments(
        points: List<MapPoint>,
        maxSegments: Int
    ): List<MapPoint> {
        if (points.size <= 2 || maxSegments < 1) {
            return if (points.size >= 2) listOf(points.first(), points.last()) else points
        }
        val maxVertices = maxSegments + 1
        if (points.size <= maxVertices) {
            return points
        }

        var lo = 0.0f
        var hi = 320.0f
        var best = douglasPeucker(points, hi)

        repeat(24) {
            val mid = (lo + hi) * 0.5f
            val candidate = douglasPeucker(points, mid)
            if (candidate.size <= maxVertices) {
                best = candidate
                hi = mid
            } else {
                lo = mid
            }
        }

        if (best.size <= maxVertices) {
            return best
        }

        // Uniform stride fallback if an extreme geometry still exceeds maxVertices
        val sampled = ArrayList<MapPoint>(maxVertices)
        val lastIdx = best.lastIndex
        for (i in 0 until maxVertices - 1) {
            val idx = ((i.toDouble() / (maxVertices - 1)) * lastIdx).toInt().coerceIn(0, lastIdx)
            sampled += best[idx]
        }
        sampled += best.last()
        return sampled
    }

    private fun douglasPeucker(points: List<MapPoint>, epsilon: Float): List<MapPoint> {
        if (points.size <= 2) return points
        val keep = BooleanArray(points.size)
        keep[0] = true
        keep[points.lastIndex] = true

        val stack = ArrayDeque<IntRange>()
        stack.addLast(0..points.lastIndex)

        while (stack.isNotEmpty()) {
            val range = stack.removeLast()
            val startIdx = range.first
            val endIdx = range.last
            if (endIdx - startIdx <= 1) continue

            val a = points[startIdx]
            val b = points[endIdx]
            var maxDist = -1f
            var splitIdx = -1

            for (i in (startIdx + 1) until endIdx) {
                val d = perpendicularDistance(points[i], a, b)
                if (d > maxDist) {
                    maxDist = d
                    splitIdx = i
                }
            }

            if (maxDist > epsilon && splitIdx > startIdx) {
                keep[splitIdx] = true
                stack.addLast(startIdx..splitIdx)
                stack.addLast(splitIdx..endIdx)
            }
        }

        val out = ArrayList<MapPoint>(points.size)
        for (i in points.indices) {
            if (keep[i]) out += points[i]
        }
        return out
    }

    private fun perpendicularDistance(p: MapPoint, a: MapPoint, b: MapPoint): Float {
        val dx = b.x - a.x
        val dy = b.y - a.y
        val lenSq = dx * dx + dy * dy
        if (lenSq <= 1e-6f) {
            return hypot((p.x - a.x).toDouble(), (p.y - a.y).toDouble()).toFloat()
        }
        val t = (((p.x - a.x) * dx + (p.y - a.y) * dy) / lenSq).coerceIn(0f, 1f)
        val projX = a.x + dx * t
        val projY = a.y + dy * t
        return hypot((p.x - projX).toDouble(), (p.y - projY).toDouble()).toFloat()
    }

    private fun projectAndSelectMajorRoads(
        roads: List<OsmRoadSegment>,
        toScreen: (GeoPoint) -> MapPoint,
        maxSegments: Int
    ): List<MapLine> {
        if (roads.isEmpty() || maxSegments <= 0) return emptyList()

        data class RankedRoadLine(
            val line: MapLine,
            val highwayRank: Int,
            val screenLength: Float
        )

        // Chain consecutive segments of the same osmWayId and simplify gently so long highways
        // use fewer of the 40 bgSeg slots.
        val chainedWays = mutableListOf<Pair<String, List<MapPoint>>>()
        var currentWayId = Long.MIN_VALUE
        var currentHighway = "road"
        var currentPts = mutableListOf<MapPoint>()

        fun flushWay() {
            if (currentPts.size >= 2) {
                val simplified = if (currentPts.size > 2) {
                    douglasPeucker(currentPts, epsilon = 1.5f)
                } else {
                    currentPts
                }
                chainedWays += currentHighway to simplified
            }
            currentPts = mutableListOf()
        }

        for (seg in roads) {
            val p1 = toScreen(GeoPoint(seg.startLat, seg.startLng))
            val p2 = toScreen(GeoPoint(seg.endLat, seg.endLng))
            val canChain = seg.osmWayId > 0L &&
                seg.osmWayId == currentWayId &&
                currentPts.isNotEmpty() &&
                hypot((currentPts.last().x - p1.x).toDouble(), (currentPts.last().y - p1.y).toDouble()) < 0.5

            if (canChain) {
                currentPts += p2
            } else {
                flushWay()
                currentWayId = seg.osmWayId
                currentHighway = seg.highwayType
                currentPts += p1
                currentPts += p2
            }
        }
        flushWay()

        val candidates = mutableListOf<RankedRoadLine>()
        for ((highway, pts) in chainedWays) {
            val rank = highwayPriorityRank(highway)
            for (i in 1 until pts.size) {
                val a = pts[i - 1]
                val b = pts[i]
                if (!intersectsViewport(a, b)) continue
                val len = hypot((b.x - a.x).toDouble(), (b.y - a.y).toDouble()).toFloat()
                if (len < 0.5f) continue
                candidates += RankedRoadLine(
                    line = MapLine(a.x, a.y, b.x, b.y),
                    highwayRank = rank,
                    screenLength = len
                )
            }
        }

        if (candidates.size <= maxSegments) {
            return candidates.map { it.line }
        }

        return candidates
            .sortedWith(
                compareBy<RankedRoadLine> { it.highwayRank }
                    .thenByDescending { it.screenLength }
            )
            .take(maxSegments)
            .map { it.line }
    }

    private fun highwayPriorityRank(highwayType: String): Int {
        return when (highwayType.lowercase()) {
            "motorway", "motorway_link" -> 0
            "trunk", "trunk_link" -> 1
            "primary", "primary_link" -> 2
            "secondary", "secondary_link" -> 3
            "tertiary", "tertiary_link" -> 4
            "unclassified" -> 5
            else -> 6
        }
    }

    private fun intersectsViewport(a: MapPoint, b: MapPoint): Boolean {
        val minX = min(a.x, b.x)
        val maxX = max(a.x, b.x)
        val minY = min(a.y, b.y)
        val maxY = max(a.y, b.y)
        return maxX >= 0f && minX <= 240f && maxY >= 56f && minY <= 276f
    }

    private fun toMapLines(points: List<MapPoint>): List<MapLine> {
        if (points.size < 2) return emptyList()
        val lines = ArrayList<MapLine>(points.size - 1)
        for (i in 1 until points.size) {
            val a = points[i - 1]
            val b = points[i]
            lines += MapLine(a.x, a.y, b.x, b.y)
        }
        return lines
    }

    private fun computeRawBoundingBox(
        primaryPolyline: List<GeoPoint>,
        alternativePolylines: List<List<GeoPoint>>
    ): RouteBoundingBox? {
        var minLat = Double.POSITIVE_INFINITY
        var maxLat = Double.NEGATIVE_INFINITY
        var minLng = Double.POSITIVE_INFINITY
        var maxLng = Double.NEGATIVE_INFINITY
        var hasPoints = false

        fun expand(points: List<GeoPoint>) {
            for (pt in points) {
                if (!pt.isValid()) continue
                hasPoints = true
                if (pt.lat < minLat) minLat = pt.lat
                if (pt.lat > maxLat) maxLat = pt.lat
                if (pt.lng < minLng) minLng = pt.lng
                if (pt.lng > maxLng) maxLng = pt.lng
            }
        }

        expand(primaryPolyline)
        for (alt in alternativePolylines) {
            expand(alt)
        }
        if (!hasPoints) return null
        return RouteBoundingBox(minLat, minLng, maxLat, maxLng)
    }

    private fun computePolylineLengthMeters(points: List<GeoPoint>): Double {
        if (points.size < 2) return 0.0
        var total = 0.0
        for (i in 1 until points.size) {
            total += com.example.navat.maps.OverpassRoadClient.haversineMeters(
                points[i - 1],
                points[i]
            )
        }
        return total
    }
}
