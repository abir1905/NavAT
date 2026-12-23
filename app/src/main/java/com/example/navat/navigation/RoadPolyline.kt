package com.example.navat.navigation

import com.example.navat.maps.GeoPoint
import com.example.navat.maps.OsmRoadSegment
import java.util.Locale
import kotlin.math.max
import kotlin.math.min

/**
 * Immutable OSM road polyline with precomputed WGS84 bounding box for zero-allocation
 * culling inside the 30 Hz live projection loop.
 */
data class RoadPolyline(
    val osmWayId: Long,
    val highwayType: String,
    val points: List<GeoPoint>
) {
    val minLat: Double
    val maxLat: Double
    val minLng: Double
    val maxLng: Double

    init {
        var sLat = Double.POSITIVE_INFINITY
        var nLat = Double.NEGATIVE_INFINITY
        var wLng = Double.POSITIVE_INFINITY
        var eLng = Double.NEGATIVE_INFINITY
        for (pt in points) {
            if (!pt.isValid()) continue
            if (pt.lat < sLat) sLat = pt.lat
            if (pt.lat > nLat) nLat = pt.lat
            if (pt.lng < wLng) wLng = pt.lng
            if (pt.lng > eLng) eLng = pt.lng
        }
        if (sLat.isFinite() && nLat.isFinite() && wLng.isFinite() && eLng.isFinite()) {
            minLat = sLat
            maxLat = nLat
            minLng = wLng
            maxLng = eLng
        } else {
            minLat = 0.0
            maxLat = 0.0
            minLng = 0.0
            maxLng = 0.0
        }
    }

    /** Expands consecutive vertex pairs into [OsmRoadSegment]s for legacy callers/tests. */
    fun toOsmSegments(): List<OsmRoadSegment> {
        if (points.size < 2) return emptyList()
        val out = ArrayList<OsmRoadSegment>(points.size - 1)
        for (i in 1 until points.size) {
            val prev = points[i - 1]
            val curr = points[i]
            out += OsmRoadSegment(
                osmWayId = osmWayId,
                highwayType = highwayType,
                startLat = prev.lat,
                startLng = prev.lng,
                endLat = curr.lat,
                endLng = curr.lng
            )
        }
        return out
    }
}

/** Converts a list of [RoadPolyline]s into flat [OsmRoadSegment]s without truncation. */
fun List<RoadPolyline>.toOsmSegments(): List<OsmRoadSegment> {
    if (isEmpty()) return emptyList()
    val out = ArrayList<OsmRoadSegment>(size * 2)
    for (poly in this) {
        out += poly.toOsmSegments()
    }
    return out
}

/**
 * Reconstructs ordered [RoadPolyline]s from consecutive [OsmRoadSegment]s grouped by way ID.
 */
fun List<OsmRoadSegment>.toRoadPolylines(): List<RoadPolyline> {
    if (isEmpty()) return emptyList()
    val out = ArrayList<RoadPolyline>()
    var curWayId = Long.MIN_VALUE
    var curType = "road"
    var curPoints = ArrayList<GeoPoint>()

    fun flushCurrent() {
        if (curPoints.size >= 2) {
            out += RoadPolyline(
                osmWayId = if (curWayId > 0L) curWayId else 0L,
                highwayType = curType,
                points = curPoints
            )
        }
        curPoints = ArrayList()
    }

    for (seg in this) {
        val a = GeoPoint(seg.startLat, seg.startLng)
        val b = GeoPoint(seg.endLat, seg.endLng)
        if (!a.isValid() || !b.isValid()) continue

        val sameWay = seg.osmWayId > 0L && seg.osmWayId == curWayId
        val contiguous = curPoints.isNotEmpty() &&
            kotlin.math.abs(curPoints.last().lat - a.lat) < 1e-7 &&
            kotlin.math.abs(curPoints.last().lng - a.lng) < 1e-7

        if (sameWay && contiguous) {
            curPoints.add(b)
        } else {
            flushCurrent()
            curWayId = seg.osmWayId
            curType = seg.highwayType.ifBlank { "road" }
            curPoints.add(a)
            curPoints.add(b)
        }
    }
    flushCurrent()
    return out
}

/**
 * Deduplicates and merges [base] (Preview Journey full polylines) and [overlay] (fetched/cached
 * local high-detail tile polylines) into a fresh immutable [List] without ever discarding [base].
 * Ways with positive [RoadPolyline.osmWayId] dedupe by way ID (retaining the richer vertex chain);
 * anonymous polylines dedupe by coarse endpoint + point-count coordinate hash.
 */
fun mergeRoadPolylines(
    base: List<RoadPolyline>,
    overlay: List<RoadPolyline>
): List<RoadPolyline> {
    if (base.isEmpty() && overlay.isEmpty()) return emptyList()
    val byWayId = LinkedHashMap<Long, RoadPolyline>(base.size + overlay.size)
    val byCoordHash = LinkedHashMap<String, RoadPolyline>()

    fun insert(poly: RoadPolyline) {
        if (poly.points.size < 2) return
        if (poly.osmWayId > 0L) {
            val existing = byWayId[poly.osmWayId]
            if (existing == null || poly.points.size > existing.points.size) {
                byWayId[poly.osmWayId] = poly
            }
        } else {
            val key = coarsePolylineHash(poly)
            val existing = byCoordHash[key]
            if (existing == null || poly.points.size > existing.points.size) {
                byCoordHash[key] = poly
            }
        }
    }

    for (poly in base) insert(poly)
    for (poly in overlay) insert(poly)

    val merged = ArrayList<RoadPolyline>(byWayId.size + byCoordHash.size)
    merged.addAll(byWayId.values)
    merged.addAll(byCoordHash.values)
    return merged
}

private fun coarsePolylineHash(poly: RoadPolyline): String {
    val first = poly.points.first()
    val last = poly.points.last()
    val minLat = min(first.lat, last.lat)
    val maxLat = max(first.lat, last.lat)
    val minLng = min(first.lng, last.lng)
    val maxLng = max(first.lng, last.lng)
    return String.format(
        Locale.US,
        "%.5f,%.5f_%.5f,%.5f_%d_%s",
        minLat,
        minLng,
        maxLat,
        maxLng,
        poly.points.size,
        poly.highwayType
    )
}
