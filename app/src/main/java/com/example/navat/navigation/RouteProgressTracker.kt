package com.example.navat.navigation

import com.example.navat.TurnArrowType
import com.example.navat.maps.GeoPoint
import com.example.navat.maps.OverpassRoadClient
import kotlin.math.cos
import kotlin.math.max
import kotlin.math.min
import kotlin.math.roundToInt
import kotlin.math.sqrt

data class IndexedManeuver(
    val maneuver: StoredManeuver,
    val stepCumDistMeters: Double
)

/**
 * Immutable route representation with precomputed cumulative vertex distances (`cumDist`)
 * and maneuver projections (`indexedManeuvers`) so 50 Hz progress lookups require no loops over the full route.
 */
class PrecomputedRoute(
    val polyline: List<GeoPoint>,
    val cumDist: DoubleArray,
    val totalRouteMeters: Double,
    val indexedManeuvers: List<IndexedManeuver>
) {
    companion object {
        private const val EARTH_METERS_PER_LAT_DEG = 111_320.0
        private const val SEQUENTIAL_MATCH_FALLBACK_METERS = 50.0

        fun from(
            polyline: List<GeoPoint>,
            maneuvers: List<StoredManeuver>
        ): PrecomputedRoute {
            if (polyline.isEmpty()) {
                return PrecomputedRoute(emptyList(), DoubleArray(0), 0.0, emptyList())
            }

            val cumDist = DoubleArray(polyline.size)
            cumDist[0] = 0.0
            for (i in 1 until polyline.size) {
                cumDist[i] = cumDist[i - 1] +
                    OverpassRoadClient.haversineMeters(polyline[i - 1], polyline[i])
            }
            val totalMeters = cumDist.last()

            if (polyline.size == 1 || maneuvers.isEmpty()) {
                val mapped = maneuvers.map { IndexedManeuver(it, 0.0) }
                return PrecomputedRoute(polyline, cumDist, totalMeters, mapped)
            }

            val lastSeg = polyline.size - 2
            var cursorSeg = 0
            val mappedManeuvers = ArrayList<IndexedManeuver>(maneuvers.size)

            for (maneuver in maneuvers) {
                val forwardMatch = findClosestSegmentInRange(
                    point = maneuver.location,
                    polyline = polyline,
                    startSeg = cursorSeg,
                    endSeg = lastSeg
                )
                val chosen = if (forwardMatch.distanceMeters > SEQUENTIAL_MATCH_FALLBACK_METERS && cursorSeg > 0) {
                    val fullMatch = findClosestSegmentInRange(
                        point = maneuver.location,
                        polyline = polyline,
                        startSeg = 0,
                        endSeg = lastSeg
                    )
                    if (fullMatch.distanceMeters < forwardMatch.distanceMeters) fullMatch else forwardMatch
                } else {
                    forwardMatch
                }

                cursorSeg = max(cursorSeg, chosen.segIndex)
                val segLen = cumDist[chosen.segIndex + 1] - cumDist[chosen.segIndex]
                val stepCumDist = (cumDist[chosen.segIndex] + chosen.fraction * segLen)
                    .coerceIn(0.0, totalMeters)
                mappedManeuvers += IndexedManeuver(maneuver, stepCumDist)
            }

            val sortedManeuvers = mappedManeuvers.sortedBy { it.stepCumDistMeters }
            return PrecomputedRoute(polyline, cumDist, totalMeters, sortedManeuvers)
        }

        internal data class SegmentProjection(
            val segIndex: Int,
            val fraction: Double,
            val nearestPoint: GeoPoint,
            val distanceMeters: Double
        )

        internal fun findClosestSegmentInRange(
            point: GeoPoint,
            polyline: List<GeoPoint>,
            startSeg: Int,
            endSeg: Int
        ): SegmentProjection {
            val safeStart = startSeg.coerceIn(0, (polyline.size - 2).coerceAtLeast(0))
            val safeEnd = endSeg.coerceIn(safeStart, (polyline.size - 2).coerceAtLeast(0))
            val metersPerLngDeg =
                EARTH_METERS_PER_LAT_DEG * cos(Math.toRadians(point.lat)).coerceAtLeast(0.1)

            var bestIdx = safeStart
            var bestT = 0.0
            var bestDistSq = Double.MAX_VALUE
            var bestLat = polyline[safeStart].lat
            var bestLng = polyline[safeStart].lng

            for (i in safeStart..safeEnd) {
                val a = polyline[i]
                val b = polyline[i + 1]
                val ax = (a.lng - point.lng) * metersPerLngDeg
                val ay = (a.lat - point.lat) * EARTH_METERS_PER_LAT_DEG
                val bx = (b.lng - point.lng) * metersPerLngDeg
                val by = (b.lat - point.lat) * EARTH_METERS_PER_LAT_DEG

                val abx = bx - ax
                val aby = by - ay
                val lenSq = abx * abx + aby * aby
                val t = if (lenSq <= 1e-9) {
                    0.0
                } else {
                    (((-ax) * abx + (-ay) * aby) / lenSq).coerceIn(0.0, 1.0)
                }

                val cx = ax + abx * t
                val cy = ay + aby * t
                val distSq = cx * cx + cy * cy
                if (distSq < bestDistSq) {
                    bestDistSq = distSq
                    bestIdx = i
                    bestT = t
                    bestLat = a.lat + (b.lat - a.lat) * t
                    bestLng = a.lng + (b.lng - a.lng) * t
                }
            }

            return SegmentProjection(
                segIndex = bestIdx,
                fraction = bestT,
                nearestPoint = GeoPoint(bestLat, bestLng),
                distanceMeters = sqrt(bestDistSq)
            )
        }
    }
}

/**
 * Tracks monotonic forward progress along a [PrecomputedRoute] using a forward-looking
 * polyline projection window and computes the strictly progress-based next turn and remaining distance.
 */
class RouteProgressTracker(
    initialRoute: PrecomputedRoute = PrecomputedRoute.from(emptyList(), emptyList())
) {
    companion object {
        const val FORWARD_WINDOW_SEGMENTS = 25
        const val OFF_ROUTE_THRESHOLD_METERS = 40.0
        const val PASS_MANEUVER_LOOKAHEAD_METERS = 10.0
    }

    private val lock = Any()
    private var precomputedRoute: PrecomputedRoute = initialRoute

    var lastMatchedSegIndex: Int = 0
        private set

    var maxProgressMeters: Double = 0.0
        private set

    private var wasOffRoute: Boolean = false

    fun setRoute(route: PrecomputedRoute) {
        synchronized(lock) {
            precomputedRoute = route
            lastMatchedSegIndex = 0
            maxProgressMeters = 0.0
            wasOffRoute = false
        }
    }

    fun getCurrentRoute(): PrecomputedRoute = synchronized(lock) { precomputedRoute }

    fun updateProgress(riderPosition: GeoPoint): RouteProgressMatch {
        synchronized(lock) {
            val route = precomputedRoute
            val polyline = route.polyline
            if (polyline.isEmpty()) {
                return RouteProgressMatch(
                    nearestSegmentIndex = 0,
                    nearestPointOnRoute = riderPosition,
                    distanceToRouteMeters = 0.0,
                    remainingDistanceMeters = 0.0
                )
            }
            if (polyline.size == 1) {
                val dist = OverpassRoadClient.haversineMeters(riderPosition, polyline[0])
                return RouteProgressMatch(
                    nearestSegmentIndex = 0,
                    nearestPointOnRoute = polyline[0],
                    distanceToRouteMeters = dist,
                    remainingDistanceMeters = dist,
                    distToNextTurnMeters = dist.roundToInt(),
                    nextTurnType = TurnArrowType.STRAIGHT,
                    distRemainingKm10 = max(0, (dist / 100.0).roundToInt())
                )
            }

            val lastSeg = polyline.size - 2
            val windowStart = lastMatchedSegIndex.coerceIn(0, lastSeg)
            val windowEnd = min(windowStart + FORWARD_WINDOW_SEGMENTS, lastSeg)

            val windowMatch = PrecomputedRoute.findClosestSegmentInRange(
                point = riderPosition,
                polyline = polyline,
                startSeg = windowStart,
                endSeg = windowEnd
            )

            var usedGlobalFallback = false
            val chosen = if (windowMatch.distanceMeters > OFF_ROUTE_THRESHOLD_METERS) {
                val fullMatch = PrecomputedRoute.findClosestSegmentInRange(
                    point = riderPosition,
                    polyline = polyline,
                    startSeg = 0,
                    endSeg = lastSeg
                )
                if (fullMatch.distanceMeters < windowMatch.distanceMeters) {
                    usedGlobalFallback = true
                    fullMatch
                } else {
                    windowMatch
                }
            } else {
                windowMatch
            }

            val segLen = route.cumDist[chosen.segIndex + 1] - route.cumDist[chosen.segIndex]
            val rawProgress = (route.cumDist[chosen.segIndex] + chosen.fraction * segLen)
                .coerceIn(0.0, route.totalRouteMeters)

            if (chosen.distanceMeters <= OFF_ROUTE_THRESHOLD_METERS) {
                if (usedGlobalFallback || wasOffRoute) {
                    // Rider rejoined or snapped to a valid section after being off-route.
                    maxProgressMeters = rawProgress
                    lastMatchedSegIndex = chosen.segIndex
                    wasOffRoute = false
                } else {
                    // On-route in forward window: clamp monotonic so GPS jitter never pushes backward.
                    maxProgressMeters = max(maxProgressMeters, rawProgress)
                    lastMatchedSegIndex = max(lastMatchedSegIndex, chosen.segIndex)
                }
            } else {
                wasOffRoute = true
            }

            val progressMeters = maxProgressMeters
            val remainingMeters = max(0.0, route.totalRouteMeters - progressMeters)
            val distRemainingKm10 = max(0, ((route.totalRouteMeters - progressMeters) / 100.0).roundToInt())

            val nextStep = route.indexedManeuvers.firstOrNull {
                it.stepCumDistMeters > progressMeters + PASS_MANEUVER_LOOKAHEAD_METERS
            }
            val distToNextTurnMeters = if (nextStep != null) {
                max(0, (nextStep.stepCumDistMeters - progressMeters).roundToInt())
            } else {
                max(0, (route.totalRouteMeters - progressMeters).roundToInt())
            }
            val nextTurnType = nextStep?.maneuver?.turnType ?: TurnArrowType.STRAIGHT

            return RouteProgressMatch(
                nearestSegmentIndex = if (chosen.distanceMeters <= OFF_ROUTE_THRESHOLD_METERS) {
                    lastMatchedSegIndex
                } else {
                    chosen.segIndex
                },
                nearestPointOnRoute = chosen.nearestPoint,
                distanceToRouteMeters = chosen.distanceMeters,
                remainingDistanceMeters = remainingMeters,
                progressMeters = progressMeters,
                distToNextTurnMeters = distToNextTurnMeters,
                nextTurnType = nextTurnType,
                distRemainingKm10 = distRemainingKm10
            )
        }
    }
}
