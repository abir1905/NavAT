package com.example.navat.navigation

import com.example.navat.FakeRouteSimulator
import com.example.navat.HardwareDisplayPreviewView
import com.example.navat.MapLine
import com.example.navat.MapPacket
import com.example.navat.MapPoint
import com.example.navat.TurnArrowType
import com.example.navat.maps.GeoPoint
import com.example.navat.maps.OsmRoadSegment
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
 * Reusable pre-allocated scratch buffers and final packed coordinates for [RoadProjector] so
 * the 30 Hz live navigation loop performs zero per-frame list, map, Pair, or MapLine allocations.
 */
class LiveProjectionScratch {
    companion object {
        private const val INITIAL_BG_CAP = 512
        private const val INITIAL_ROUTE_CAP = 256
        private const val HASH_CAP = 2048 // power of two
        private const val HASH_MASK = HASH_CAP - 1
        private const val INTERSECTION_SENTINEL = Long.MIN_VALUE
    }

    // Background candidate primitive scratch buffers
    var candCap: Int = INITIAL_BG_CAP
        private set
    var candStartX = FloatArray(INITIAL_BG_CAP)
    var candStartY = FloatArray(INITIAL_BG_CAP)
    var candEndX = FloatArray(INITIAL_BG_CAP)
    var candEndY = FloatArray(INITIAL_BG_CAP)
    var candDistSq = DoubleArray(INITIAL_BG_CAP)
    var candScore = DoubleArray(INITIAL_BG_CAP)
    var candStartKey = LongArray(INITIAL_BG_CAP)
    var candEndKey = LongArray(INITIAL_BG_CAP)
    var candWayId = LongArray(INITIAL_BG_CAP)
    var candOrder = IntArray(INITIAL_BG_CAP)

    // O(1)-cleared open-addressed hash table for intersection vertex detection
    private val vertexKeys = LongArray(HASH_CAP)
    private val vertexWayIds = LongArray(HASH_CAP)
    private val vertexEpoch = IntArray(HASH_CAP)
    private var hashEpoch: Int = 1

    // Route projection primitive scratch buffers
    var routeCap: Int = INITIAL_ROUTE_CAP
        private set
    var routeScreenX = FloatArray(INITIAL_ROUTE_CAP)
    var routeScreenY = FloatArray(INITIAL_ROUTE_CAP)
    val rawRtStartX = FloatArray(LIVE_MAX_RT_SEGS)
    val rawRtStartY = FloatArray(LIVE_MAX_RT_SEGS)
    val rawRtEndX = FloatArray(LIVE_MAX_RT_SEGS)
    val rawRtEndY = FloatArray(LIVE_MAX_RT_SEGS)

    // Reusable 4-float Cohen-Sutherland clip output [startX, startY, endX, endY]
    val clipBuf = FloatArray(4)

    // Final UDP-ready packed background segments (<= LIVE_MAX_BG_SEGS)
    val outBgStartX = FloatArray(LIVE_MAX_BG_SEGS)
    val outBgStartY = FloatArray(LIVE_MAX_BG_SEGS)
    val outBgEndX = FloatArray(LIVE_MAX_BG_SEGS)
    val outBgEndY = FloatArray(LIVE_MAX_BG_SEGS)
    var outBgCount: Int = 0

    // Final UDP-ready packed active route segments (<= LIVE_MAX_RT_SEGS)
    val outRtStartX = FloatArray(LIVE_MAX_RT_SEGS)
    val outRtStartY = FloatArray(LIVE_MAX_RT_SEGS)
    val outRtEndX = FloatArray(LIVE_MAX_RT_SEGS)
    val outRtEndY = FloatArray(LIVE_MAX_RT_SEGS)
    var outRtCount: Int = 0

    // Scalar telemetry & marker outputs
    var outSpeedKmh: Int = 0
    var outTurnDistanceMeters: Int = 0
    var outTotalRemainingDistanceKm: Float = 0f
    var outTurnArrowType: TurnArrowType = TurnArrowType.STRAIGHT
    var outRecoveryBearingDeg: Float? = null
    var outBannerLabelOverride: String? = null
    var outBakedZoom: Float = 1.0f
    var outHasStartMarker: Boolean = false
    var outStartX: Float = 0f
    var outStartY: Float = 0f
    var outHasDestMarker: Boolean = false
    var outDestX: Float = 0f
    var outDestY: Float = 0f
    var outWaysTotal: Int = 0
    var outWaysCulled: Int = 0

    fun ensureCandidateCapacity(needed: Int) {
        if (needed <= candCap) return
        val newCap = maxOf(needed, candCap * 2)
        candStartX = candStartX.copyOf(newCap)
        candStartY = candStartY.copyOf(newCap)
        candEndX = candEndX.copyOf(newCap)
        candEndY = candEndY.copyOf(newCap)
        candDistSq = candDistSq.copyOf(newCap)
        candScore = candScore.copyOf(newCap)
        candStartKey = candStartKey.copyOf(newCap)
        candEndKey = candEndKey.copyOf(newCap)
        candWayId = candWayId.copyOf(newCap)
        candOrder = candOrder.copyOf(newCap)
        candCap = newCap
    }

    fun ensureRouteCapacity(needed: Int) {
        if (needed <= routeCap) return
        val newCap = maxOf(needed, routeCap * 2)
        routeScreenX = routeScreenX.copyOf(newCap)
        routeScreenY = routeScreenY.copyOf(newCap)
        routeCap = newCap
    }

    fun resetIntersectionTable() {
        val next = hashEpoch + 1
        if (next == Int.MAX_VALUE) {
            vertexEpoch.fill(0)
            hashEpoch = 1
        } else {
            hashEpoch = next
        }
    }

    fun markVertexWay(vKey: Long, wayId: Long) {
        val epoch = hashEpoch
        var slot = mixKey(vKey) and HASH_MASK
        var probes = 0
        while (probes < HASH_CAP) {
            if (vertexEpoch[slot] != epoch) {
                vertexEpoch[slot] = epoch
                vertexKeys[slot] = vKey
                vertexWayIds[slot] = if (wayId <= 0L) INTERSECTION_SENTINEL else wayId
                return
            }
            if (vertexKeys[slot] == vKey) {
                val prev = vertexWayIds[slot]
                if (prev != INTERSECTION_SENTINEL) {
                    if (wayId <= 0L || prev != wayId) {
                        vertexWayIds[slot] = INTERSECTION_SENTINEL
                    }
                }
                return
            }
            slot = (slot + 1) and HASH_MASK
            probes++
        }
    }

    fun isVertexIntersection(vKey: Long): Boolean {
        val epoch = hashEpoch
        var slot = mixKey(vKey) and HASH_MASK
        var probes = 0
        while (probes < HASH_CAP) {
            if (vertexEpoch[slot] != epoch) return false
            if (vertexKeys[slot] == vKey) {
                return vertexWayIds[slot] == INTERSECTION_SENTINEL
            }
            slot = (slot + 1) and HASH_MASK
            probes++
        }
        return false
    }

    private fun mixKey(key: Long): Int {
        val h = (key xor (key ushr 32)).toInt()
        return h * -0x61c88647 // 0x9E3779B9 golden ratio mix
    }

    /** Materializes an immutable [MapPacket] snapshot when UI / simulator / tests need one. */
    fun toMapPacket(): MapPacket {
        val bgLines = if (outBgCount == 0) {
            emptyList()
        } else {
            ArrayList<MapLine>(outBgCount).apply {
                for (i in 0 until outBgCount) {
                    add(MapLine(outBgStartX[i], outBgStartY[i], outBgEndX[i], outBgEndY[i]))
                }
            }
        }
        val rtLines = if (outRtCount == 0) {
            emptyList()
        } else {
            ArrayList<MapLine>(outRtCount).apply {
                for (i in 0 until outRtCount) {
                    add(MapLine(outRtStartX[i], outRtStartY[i], outRtEndX[i], outRtEndY[i]))
                }
            }
        }
        return MapPacket(
            currentSpeedKmh = outSpeedKmh,
            distanceToNextTurnMeters = outTurnDistanceMeters,
            totalRemainingDistanceKm = outTotalRemainingDistanceKm,
            turnArrowType = outTurnArrowType,
            backgroundStreetLines = bgLines,
            activeRouteLines = rtLines,
            recoveryBearingDeg = outRecoveryBearingDeg,
            bannerLabelOverride = outBannerLabelOverride,
            bakedZoom = outBakedZoom,
            isStaticOverview = false,
            overviewStartPoint = if (outHasStartMarker) MapPoint(outStartX, outStartY) else null,
            overviewEndPoint = if (outHasDestMarker) MapPoint(outDestX, outDestY) else null
        )
    }
}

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
    private const val COHEN_INSIDE = 0
    private const val COHEN_LEFT = 1
    private const val COHEN_RIGHT = 2
    private const val COHEN_BOTTOM = 4
    private const val COHEN_TOP = 8

    /**
     * Zero-allocation live 30 Hz projection directly into reusable [scratch] primitive buffers.
     * Pre-culls `RoadPolyline`s against precomputed WGS84 bounds before running trig/clipping,
     * and avoids all list/map/Pair allocations on the hot loop.
     */
    fun projectLiveIntoScratch(
        riderPosition: GeoPoint,
        compassHeadingDeg: Float,
        speedKmh: Int,
        routePolyline: List<GeoPoint>,
        roadPolylines: List<RoadPolyline>,
        precomputedProgress: RouteProgressMatch,
        recoveryMatch: NearestRoadMatch? = null,
        isOfflineRecoveryActive: Boolean = false,
        mapZoom: Float = 1.0f,
        scratch: LiveProjectionScratch
    ) {
        projectCoreIntoScratch(
            riderPosition = riderPosition,
            compassHeadingDeg = compassHeadingDeg,
            speedKmh = speedKmh,
            routePolyline = routePolyline,
            routeMatch = precomputedProgress,
            roadPolylines = roadPolylines,
            legacySegments = emptyList(),
            clipRouteToViewport = true,
            recoveryMatch = recoveryMatch,
            isOfflineRecoveryActive = isOfflineRecoveryActive,
            mapZoom = mapZoom,
            scratch = scratch
        )
    }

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
        val routeMatch = precomputedProgress
            ?: RouteProgressTracker(PrecomputedRoute.from(routePolyline, routeManeuvers))
                .updateProgress(riderPosition)
        val scratch = LiveProjectionScratch()
        projectCoreIntoScratch(
            riderPosition = riderPosition,
            compassHeadingDeg = compassHeadingDeg,
            speedKmh = speedKmh,
            routePolyline = routePolyline,
            routeMatch = routeMatch,
            roadPolylines = roadPolylines,
            legacySegments = emptyList(),
            clipRouteToViewport = true,
            recoveryMatch = recoveryMatch,
            isOfflineRecoveryActive = isOfflineRecoveryActive,
            mapZoom = mapZoom,
            scratch = scratch
        )
        return scratch.toMapPacket() to routeMatch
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
        val routeMatch = precomputedProgress
            ?: RouteProgressTracker(PrecomputedRoute.from(routePolyline, routeManeuvers))
                .updateProgress(riderPosition)
        val scratch = LiveProjectionScratch()
        projectCoreIntoScratch(
            riderPosition = riderPosition,
            compassHeadingDeg = compassHeadingDeg,
            speedKmh = speedKmh,
            routePolyline = routePolyline,
            routeMatch = routeMatch,
            roadPolylines = emptyList(),
            legacySegments = nearbyRoadSegments,
            clipRouteToViewport = false,
            recoveryMatch = recoveryMatch,
            isOfflineRecoveryActive = isOfflineRecoveryActive,
            mapZoom = mapZoom,
            scratch = scratch
        )
        return scratch.toMapPacket() to routeMatch
    }

    private fun projectCoreIntoScratch(
        riderPosition: GeoPoint,
        compassHeadingDeg: Float,
        speedKmh: Int,
        routePolyline: List<GeoPoint>,
        routeMatch: RouteProgressMatch,
        roadPolylines: List<RoadPolyline>,
        legacySegments: List<OsmRoadSegment>,
        clipRouteToViewport: Boolean,
        recoveryMatch: NearestRoadMatch?,
        isOfflineRecoveryActive: Boolean,
        mapZoom: Float,
        scratch: LiveProjectionScratch
    ) {
        val safeZoom = mapZoom.coerceIn(0.4f, 3.0f)
        val zoomOutCompensation = (1.0f / safeZoom).coerceAtLeast(1.0f)
        val metersPerLngDeg =
            EARTH_METERS_PER_LAT_DEG * cos(Math.toRadians(riderPosition.lat)).coerceAtLeast(0.1)

        val thetaRad = Math.toRadians(compassHeadingDeg.toDouble())
        val sinTheta = sin(thetaRad)
        val cosTheta = cos(thetaRad)
        val pxScale = FakeRouteSimulator.PIXELS_PER_METER * safeZoom

        projectAndSelectBackgroundStreetsIntoScratch(
            riderPosition = riderPosition,
            roadPolylines = roadPolylines,
            legacySegments = legacySegments,
            sinTheta = sinTheta,
            cosTheta = cosTheta,
            metersPerLngDeg = metersPerLngDeg,
            pxScale = pxScale,
            mapZoom = safeZoom,
            zoomOutCompensation = zoomOutCompensation,
            scratch = scratch
        )

        projectRouteWindowIntoScratch(
            riderPosition = riderPosition,
            routePolyline = routePolyline,
            anchorSegmentIndex = routeMatch.nearestSegmentIndex,
            sinTheta = sinTheta,
            cosTheta = cosTheta,
            metersPerLngDeg = metersPerLngDeg,
            pxScale = pxScale,
            mapZoom = safeZoom,
            clipToViewport = clipRouteToViewport,
            scratch = scratch
        )

        if (isOfflineRecoveryActive && recoveryMatch != null) {
            scratch.outTurnDistanceMeters = recoveryMatch.distanceMeters.toInt().coerceAtLeast(1)
            scratch.outTurnArrowType = TurnArrowType.STRAIGHT
            scratch.outRecoveryBearingDeg = computeRelativeBearingDeg(
                from = riderPosition,
                to = recoveryMatch.nearestPoint,
                compassHeadingDeg = compassHeadingDeg,
                metersPerLngDeg = metersPerLngDeg
            )
            scratch.outBannerLabelOverride = "REJOIN ROAD"
        } else {
            scratch.outTurnDistanceMeters = routeMatch.distToNextTurnMeters.coerceAtLeast(0)
            scratch.outTurnArrowType = routeMatch.nextTurnType
            scratch.outRecoveryBearingDeg = null
            scratch.outBannerLabelOverride = null
        }

        scratch.outSpeedKmh = speedKmh.coerceAtLeast(0)
        scratch.outTotalRemainingDistanceKm = (routeMatch.distRemainingKm10 / 10.0f).coerceAtLeast(0.0f)
        scratch.outBakedZoom = safeZoom

        if (routePolyline.size >= 2) {
            val startGeo = routePolyline.first()
            if (startGeo.isValid()) {
                val ax = (startGeo.lng - riderPosition.lng) * metersPerLngDeg
                val ay = (startGeo.lat - riderPosition.lat) * EARTH_METERS_PER_LAT_DEG
                val forward = ay * cosTheta + ax * sinTheta
                val right = ax * cosTheta - ay * sinTheta
                scratch.outHasStartMarker = true
                scratch.outStartX = HardwareDisplayPreviewView.RIDER_ANCHOR_X_PX + (right * pxScale).toFloat()
                scratch.outStartY = HardwareDisplayPreviewView.RIDER_ANCHOR_Y_PX - (forward * pxScale).toFloat()
            } else {
                scratch.outHasStartMarker = false
            }

            val destGeo = routePolyline.last()
            if (destGeo.isValid()) {
                val ax = (destGeo.lng - riderPosition.lng) * metersPerLngDeg
                val ay = (destGeo.lat - riderPosition.lat) * EARTH_METERS_PER_LAT_DEG
                val forward = ay * cosTheta + ax * sinTheta
                val right = ax * cosTheta - ay * sinTheta
                scratch.outHasDestMarker = true
                scratch.outDestX = HardwareDisplayPreviewView.RIDER_ANCHOR_X_PX + (right * pxScale).toFloat()
                scratch.outDestY = HardwareDisplayPreviewView.RIDER_ANCHOR_Y_PX - (forward * pxScale).toFloat()
            } else {
                scratch.outHasDestMarker = false
            }
        } else {
            scratch.outHasStartMarker = false
            scratch.outHasDestMarker = false
        }
    }

    private fun projectAndSelectBackgroundStreetsIntoScratch(
        riderPosition: GeoPoint,
        roadPolylines: List<RoadPolyline>,
        legacySegments: List<OsmRoadSegment>,
        sinTheta: Double,
        cosTheta: Double,
        metersPerLngDeg: Double,
        pxScale: Float,
        mapZoom: Float,
        zoomOutCompensation: Float,
        scratch: LiveProjectionScratch
    ) {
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

        val riderLat = riderPosition.lat
        val riderLng = riderPosition.lng
        val anchorX = HardwareDisplayPreviewView.RIDER_ANCHOR_X_PX
        val anchorY = HardwareDisplayPreviewView.RIDER_ANCHOR_Y_PX
        val clipBuf = scratch.clipBuf

        var candCount = 0
        var waysCulled = 0
        val polySize = roadPolylines.size
        scratch.outWaysTotal = polySize

        for (pIdx in 0 until polySize) {
            val poly = roadPolylines[pIdx]
            val pts = poly.points
            if (pts.size < 2) {
                waysCulled++
                continue
            }
            if (poly.maxLat < viewMinLat || poly.minLat > viewMaxLat ||
                poly.maxLng < viewMinLng || poly.minLng > viewMaxLng
            ) {
                waysCulled++
                continue
            }

            val wayId = poly.osmWayId
            for (i in 1 until pts.size) {
                val a = pts[i - 1]
                val b = pts[i]
                val aLat = a.lat
                val aLng = a.lng
                val bLat = b.lat
                val bLng = b.lng
                if (max(aLat, bLat) < viewMinLat || min(aLat, bLat) > viewMaxLat ||
                    max(aLng, bLng) < viewMinLng || min(aLng, bLng) > viewMaxLng
                ) {
                    continue
                }

                val ax = (aLng - riderLng) * metersPerLngDeg
                val ay = (aLat - riderLat) * EARTH_METERS_PER_LAT_DEG
                val bx = (bLng - riderLng) * metersPerLngDeg
                val by = (bLat - riderLat) * EARTH_METERS_PER_LAT_DEG

                val sx1 = anchorX + ((ax * cosTheta - ay * sinTheta) * pxScale).toFloat()
                val sy1 = anchorY - ((ay * cosTheta + ax * sinTheta) * pxScale).toFloat()
                val sx2 = anchorX + ((bx * cosTheta - by * sinTheta) * pxScale).toFloat()
                val sy2 = anchorY - ((by * cosTheta + bx * sinTheta) * pxScale).toFloat()

                if (!clipCohenToArray(
                        sx1, sy1, sx2, sy2,
                        LIVE_VIEWPORT_MIN_X, LIVE_VIEWPORT_MIN_Y, LIVE_VIEWPORT_MAX_X, LIVE_VIEWPORT_MAX_Y,
                        clipBuf
                    )
                ) {
                    continue
                }
                val csx = clipBuf[0]
                val csy = clipBuf[1]
                val cex = clipBuf[2]
                val cey = clipBuf[3]
                val cdx = cex - csx
                val cdy = cey - csy
                if ((cdx * cdx + cdy * cdy) < MIN_CLIPPED_SEGMENT_SQ) continue

                scratch.ensureCandidateCapacity(candCount + 1)
                scratch.candStartX[candCount] = csx
                scratch.candStartY[candCount] = csy
                scratch.candEndX[candCount] = cex
                scratch.candEndY[candCount] = cey
                scratch.candDistSq[candCount] = pointToSegmentDistanceSq(
                    (csx - anchorX).toDouble(),
                    (csy - anchorY).toDouble(),
                    (cex - anchorX).toDouble(),
                    (cey - anchorY).toDouble()
                )
                scratch.candWayId[candCount] = wayId
                scratch.candStartKey[candCount] = quantizeGeoVertex(aLat, aLng)
                scratch.candEndKey[candCount] = quantizeGeoVertex(bLat, bLng)
                scratch.candOrder[candCount] = candCount
                candCount++
            }
        }

        for (sIdx in 0 until legacySegments.size) {
            val seg = legacySegments[sIdx]
            val aLat = seg.startLat
            val aLng = seg.startLng
            val bLat = seg.endLat
            val bLng = seg.endLng
            if (max(aLat, bLat) < viewMinLat || min(aLat, bLat) > viewMaxLat ||
                max(aLng, bLng) < viewMinLng || min(aLng, bLng) > viewMaxLng
            ) {
                continue
            }

            val ax = (aLng - riderLng) * metersPerLngDeg
            val ay = (aLat - riderLat) * EARTH_METERS_PER_LAT_DEG
            val bx = (bLng - riderLng) * metersPerLngDeg
            val by = (bLat - riderLat) * EARTH_METERS_PER_LAT_DEG

            val sx1 = anchorX + ((ax * cosTheta - ay * sinTheta) * pxScale).toFloat()
            val sy1 = anchorY - ((ay * cosTheta + ax * sinTheta) * pxScale).toFloat()
            val sx2 = anchorX + ((bx * cosTheta - by * sinTheta) * pxScale).toFloat()
            val sy2 = anchorY - ((by * cosTheta + bx * sinTheta) * pxScale).toFloat()

            if (!clipCohenToArray(
                    sx1, sy1, sx2, sy2,
                    LIVE_VIEWPORT_MIN_X, LIVE_VIEWPORT_MIN_Y, LIVE_VIEWPORT_MAX_X, LIVE_VIEWPORT_MAX_Y,
                    clipBuf
                )
            ) {
                continue
            }
            val csx = clipBuf[0]
            val csy = clipBuf[1]
            val cex = clipBuf[2]
            val cey = clipBuf[3]
            val cdx = cex - csx
            val cdy = cey - csy
            if ((cdx * cdx + cdy * cdy) < MIN_CLIPPED_SEGMENT_SQ) continue

            scratch.ensureCandidateCapacity(candCount + 1)
            scratch.candStartX[candCount] = csx
            scratch.candStartY[candCount] = csy
            scratch.candEndX[candCount] = cex
            scratch.candEndY[candCount] = cey
            scratch.candDistSq[candCount] = pointToSegmentDistanceSq(
                (csx - anchorX).toDouble(),
                (csy - anchorY).toDouble(),
                (cex - anchorX).toDouble(),
                (cey - anchorY).toDouble()
            )
            scratch.candWayId[candCount] = seg.osmWayId
            scratch.candStartKey[candCount] = quantizeGeoVertex(aLat, aLng)
            scratch.candEndKey[candCount] = quantizeGeoVertex(bLat, bLng)
            scratch.candOrder[candCount] = candCount
            candCount++
        }

        scratch.outWaysCulled = waysCulled

        if (candCount <= LIVE_MAX_BG_SEGS) {
            for (i in 0 until candCount) {
                scratch.outBgStartX[i] = scratch.candStartX[i]
                scratch.outBgStartY[i] = scratch.candStartY[i]
                scratch.outBgEndX[i] = scratch.candEndX[i]
                scratch.outBgEndY[i] = scratch.candEndY[i]
            }
            scratch.outBgCount = candCount
            return
        }

        // Mark geo vertices shared across distinct ways as connected intersections using O(1)-cleared table.
        scratch.resetIntersectionTable()
        for (i in 0 until candCount) {
            val wId = scratch.candWayId[i]
            scratch.markVertexWay(scratch.candStartKey[i], wId)
            scratch.markVertexWay(scratch.candEndKey[i], wId)
        }
        for (i in 0 until candCount) {
            val isIntersection =
                scratch.isVertexIntersection(scratch.candStartKey[i]) ||
                    scratch.isVertexIntersection(scratch.candEndKey[i])
            scratch.candScore[i] = if (isIntersection) scratch.candDistSq[i] * 0.55 else scratch.candDistSq[i]
        }

        // In-place top-LIVE_MAX_BG_SEGS partial selection (zero sorting/List allocations).
        val order = scratch.candOrder
        val scores = scratch.candScore
        for (slot in 0 until LIVE_MAX_BG_SEGS) {
            var bestIdx = slot
            var bestScore = scores[order[slot]]
            for (j in (slot + 1) until candCount) {
                val candIdx = order[j]
                val s = scores[candIdx]
                if (s < bestScore) {
                    bestScore = s
                    bestIdx = j
                }
            }
            if (bestIdx != slot) {
                val tmp = order[slot]
                order[slot] = order[bestIdx]
                order[bestIdx] = tmp
            }
            val src = order[slot]
            scratch.outBgStartX[slot] = scratch.candStartX[src]
            scratch.outBgStartY[slot] = scratch.candStartY[src]
            scratch.outBgEndX[slot] = scratch.candEndX[src]
            scratch.outBgEndY[slot] = scratch.candEndY[src]
        }
        scratch.outBgCount = LIVE_MAX_BG_SEGS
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
        val out4 = FloatArray(4)
        return if (clipCohenToArray(x0, y0, x1, y1, minX, minY, maxX, maxY, out4)) {
            MapLine(out4[0], out4[1], out4[2], out4[3])
        } else {
            null
        }
    }

    private fun clipCohenToArray(
        x0: Float,
        y0: Float,
        x1: Float,
        y1: Float,
        minX: Float,
        minY: Float,
        maxX: Float,
        maxY: Float,
        out4: FloatArray
    ): Boolean {
        if (!x0.isFinite() || !y0.isFinite() || !x1.isFinite() || !y1.isFinite()) return false

        var cx0 = x0
        var cy0 = y0
        var cx1 = x1
        var cy1 = y1
        var out0 = cohenOutcode(cx0, cy0, minX, minY, maxX, maxY)
        var out1 = cohenOutcode(cx1, cy1, minX, minY, maxX, maxY)

        repeat(8) {
            if ((out0 or out1) == 0) {
                out4[0] = cx0
                out4[1] = cy0
                out4[2] = cx1
                out4[3] = cy1
                return true
            }
            if ((out0 and out1) != 0) {
                return false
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
        return if ((out0 or out1) == 0) {
            out4[0] = cx0
            out4[1] = cy0
            out4[2] = cx1
            out4[3] = cy1
            true
        } else {
            false
        }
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

    private fun projectRouteWindowIntoScratch(
        riderPosition: GeoPoint,
        routePolyline: List<GeoPoint>,
        anchorSegmentIndex: Int,
        sinTheta: Double,
        cosTheta: Double,
        metersPerLngDeg: Double,
        pxScale: Float,
        mapZoom: Float,
        clipToViewport: Boolean,
        scratch: LiveProjectionScratch
    ) {
        val size = routePolyline.size
        if (size < 2) {
            scratch.outRtCount = 0
            return
        }

        val zoomOutComp = (1.0f / mapZoom).coerceAtLeast(1.0f)
        val trailLimit = ACTIVE_ROUTE_TRAIL_METERS * zoomOutComp
        val lookaheadLimit = ACTIVE_ROUTE_LOOKAHEAD_METERS * zoomOutComp

        var startIdx = anchorSegmentIndex.coerceIn(0, size - 2)
        var trailMeters = 0.0
        while (startIdx > 0 && trailMeters < trailLimit) {
            val a = routePolyline[startIdx - 1]
            val b = routePolyline[startIdx]
            val dx = (b.lng - a.lng) * metersPerLngDeg
            val dy = (b.lat - a.lat) * EARTH_METERS_PER_LAT_DEG
            trailMeters += sqrt(dx * dx + dy * dy)
            startIdx--
        }

        var endIdx = (anchorSegmentIndex + 1).coerceIn(1, size - 1)
        var aheadMeters = 0.0
        while (endIdx < size - 1 && aheadMeters < lookaheadLimit) {
            val a = routePolyline[endIdx]
            val b = routePolyline[endIdx + 1]
            val dx = (b.lng - a.lng) * metersPerLngDeg
            val dy = (b.lat - a.lat) * EARTH_METERS_PER_LAT_DEG
            aheadMeters += sqrt(dx * dx + dy * dy)
            endIdx++
        }

        val riderLat = riderPosition.lat
        val riderLng = riderPosition.lng
        val anchorX = HardwareDisplayPreviewView.RIDER_ANCHOR_X_PX
        val anchorY = HardwareDisplayPreviewView.RIDER_ANCHOR_Y_PX

        if (!clipToViewport) {
            var count = 0
            for (i in startIdx until endIdx) {
                if (count >= LIVE_MAX_RT_SEGS) break
                val a = routePolyline[i]
                val b = routePolyline[i + 1]
                val ax = (a.lng - riderLng) * metersPerLngDeg
                val ay = (a.lat - riderLat) * EARTH_METERS_PER_LAT_DEG
                val bx = (b.lng - riderLng) * metersPerLngDeg
                val by = (b.lat - riderLat) * EARTH_METERS_PER_LAT_DEG
                scratch.outRtStartX[count] = anchorX + ((ax * cosTheta - ay * sinTheta) * pxScale).toFloat()
                scratch.outRtStartY[count] = anchorY - ((ay * cosTheta + ax * sinTheta) * pxScale).toFloat()
                scratch.outRtEndX[count] = anchorX + ((bx * cosTheta - by * sinTheta) * pxScale).toFloat()
                scratch.outRtEndY[count] = anchorY - ((by * cosTheta + bx * sinTheta) * pxScale).toFloat()
                count++
            }
            scratch.outRtCount = count
            return
        }

        val ptCount = endIdx - startIdx + 1
        scratch.ensureRouteCapacity(ptCount)
        val rx = scratch.routeScreenX
        val ry = scratch.routeScreenY
        for (k in 0 until ptCount) {
            val pt = routePolyline[startIdx + k]
            val ax = (pt.lng - riderLng) * metersPerLngDeg
            val ay = (pt.lat - riderLat) * EARTH_METERS_PER_LAT_DEG
            rx[k] = anchorX + ((ax * cosTheta - ay * sinTheta) * pxScale).toFloat()
            ry[k] = anchorY - ((ay * cosTheta + ax * sinTheta) * pxScale).toFloat()
        }

        val clipBuf = scratch.clipBuf
        var filteredCount = 0
        var rawCount = 0
        var overflow = false

        for (k in 1 until ptCount) {
            if (!clipCohenToArray(
                    rx[k - 1], ry[k - 1], rx[k], ry[k],
                    LIVE_VIEWPORT_MIN_X, LIVE_VIEWPORT_MIN_Y, LIVE_VIEWPORT_MAX_X, LIVE_VIEWPORT_MAX_Y,
                    clipBuf
                )
            ) {
                continue
            }
            val csx = clipBuf[0]
            val csy = clipBuf[1]
            val cex = clipBuf[2]
            val cey = clipBuf[3]

            if (rawCount < LIVE_MAX_RT_SEGS) {
                scratch.rawRtStartX[rawCount] = csx
                scratch.rawRtStartY[rawCount] = csy
                scratch.rawRtEndX[rawCount] = cex
                scratch.rawRtEndY[rawCount] = cey
                rawCount++
            }
            val dx = cex - csx
            val dy = cey - csy
            if ((dx * dx + dy * dy) >= MIN_CLIPPED_SEGMENT_SQ) {
                if (filteredCount < LIVE_MAX_RT_SEGS) {
                    scratch.outRtStartX[filteredCount] = csx
                    scratch.outRtStartY[filteredCount] = csy
                    scratch.outRtEndX[filteredCount] = cex
                    scratch.outRtEndY[filteredCount] = cey
                    filteredCount++
                } else {
                    overflow = true
                    break
                }
            }
        }

        if (!overflow) {
            if (filteredCount > 0) {
                scratch.outRtCount = filteredCount
            } else {
                for (i in 0 until rawCount) {
                    scratch.outRtStartX[i] = scratch.rawRtStartX[i]
                    scratch.outRtStartY[i] = scratch.rawRtStartY[i]
                    scratch.outRtEndX[i] = scratch.rawRtEndX[i]
                    scratch.outRtEndY[i] = scratch.rawRtEndY[i]
                }
                scratch.outRtCount = rawCount
            }
            return
        }

        // Only allocate MapPoint list & simplify in the rare case > 25 route segments lie inside viewport.
        val ptsList = ArrayList<MapPoint>(ptCount).apply {
            for (k in 0 until ptCount) add(MapPoint(rx[k], ry[k]))
        }
        val simplified = StaticRouteOverviewProjector.simplifyPolylineToMaxSegments(
            points = ptsList,
            maxSegments = LIVE_MAX_RT_SEGS
        )
        var sCount = 0
        for (i in 1 until simplified.size) {
            if (sCount >= LIVE_MAX_RT_SEGS) break
            val a = simplified[i - 1]
            val b = simplified[i]
            if (!clipCohenToArray(
                    a.x, a.y, b.x, b.y,
                    LIVE_VIEWPORT_MIN_X, LIVE_VIEWPORT_MIN_Y, LIVE_VIEWPORT_MAX_X, LIVE_VIEWPORT_MAX_Y,
                    clipBuf
                )
            ) {
                continue
            }
            scratch.outRtStartX[sCount] = clipBuf[0]
            scratch.outRtStartY[sCount] = clipBuf[1]
            scratch.outRtEndX[sCount] = clipBuf[2]
            scratch.outRtEndY[sCount] = clipBuf[3]
            sCount++
        }
        scratch.outRtCount = sCount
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
}
