package com.example.navat.navigation

import com.example.navat.maps.GeoPoint
import com.example.navat.maps.OsmRoadSegment
import com.example.navat.maps.OverpassRoadClient

data class TileCacheEvaluation(
    val segments: List<OsmRoadSegment>,
    val shouldFetchCenter: GeoPoint?
)

/**
 * Thread-safe in-memory LRU cache and refresh scheduler for ~500 m rolling Overpass tiles
 * during active navigation:
 * - When online: triggers a background Overpass fetch only when the rider moves > 200 m
 *   from the last fetched tile center and no nearby cached tile covers the position.
 * - When offline or if Overpass times out/fails: immediately returns an empty segment list so
 *   navigation seamlessly falls back to route-only rendering (`bgCount = 0`) without stalling.
 */
class RollingRoadTileCache(
    private val refreshDistanceMeters: Double = DEFAULT_REFRESH_DISTANCE_METERS,
    private val tileReuseRadiusMeters: Double = DEFAULT_TILE_REUSE_RADIUS_METERS,
    private val tileRadiusMeters: Double = DEFAULT_TILE_RADIUS_METERS,
    private val maxCachedTiles: Int = DEFAULT_MAX_CACHED_TILES,
    private val retryCooldownMs: Long = DEFAULT_RETRY_COOLDOWN_MS
) {
    companion object {
        const val DEFAULT_REFRESH_DISTANCE_METERS = 200.0
        const val DEFAULT_TILE_REUSE_RADIUS_METERS = 160.0
        const val DEFAULT_TILE_RADIUS_METERS = 400.0
        const val DEFAULT_MAX_CACHED_TILES = 24
        const val DEFAULT_RETRY_COOLDOWN_MS = 10_000L
    }

    private data class CachedTile(
        val key: String,
        val center: GeoPoint,
        val segments: List<OsmRoadSegment>
    )

    private val lock = Any()
    private val lruTiles = object : LinkedHashMap<String, CachedTile>(maxCachedTiles, 0.75f, true) {
        override fun removeEldestEntry(eldest: MutableMap.MutableEntry<String, CachedTile>?): Boolean {
            return size > maxCachedTiles
        }
    }

    private var activeTile: CachedTile? = null
    private var lastFetchedCenter: GeoPoint? = null
    private var fetchInFlight: Boolean = false
    private var lastFailureElapsedMs: Long = 0L
    private var seededTripRoads: List<OsmRoadSegment> = emptyList()
    private var coveredRouteBounds: RouteBoundingBox? = null

    fun reset() {
        synchronized(lock) {
            lruTiles.clear()
            activeTile = null
            lastFetchedCenter = null
            fetchInFlight = false
            lastFailureElapsedMs = 0L
            seededTripRoads = emptyList()
            coveredRouteBounds = null
        }
    }

    /**
     * Pre-loads cached surrounding roads (e.g. fetched during Preview Journey) so that
     * Start Navigation immediately projects nearby streets on frame 0 without waiting for
     * the first local 400 m Overpass tile fetch.
     */
    fun seedTripRoads(segments: List<OsmRoadSegment>) {
        synchronized(lock) {
            seededTripRoads = segments.toList()
        }
    }

    /**
     * Seeds cached surrounding roads together with the rounded route bounding box they cover,
     * allowing navigation startup to serve them instantaneously without hitting Overpass again
     * while the rider remains inside [bounds].
     */
    fun seedCoveredRouteBounds(bounds: RouteBoundingBox, segments: List<OsmRoadSegment>) {
        synchronized(lock) {
            seededTripRoads = segments.toList()
            coveredRouteBounds = if (segments.isNotEmpty()) bounds else null
        }
    }

    fun evaluate(
        position: GeoPoint,
        isOnline: Boolean,
        nowElapsedMs: Long
    ): TileCacheEvaluation {
        synchronized(lock) {
            if (!isOnline) {
                return TileCacheEvaluation(
                    segments = emptyList(),
                    shouldFetchCenter = null
                )
            }

            // 0. If cached route-bounds data covers the current position, serve directly from cache.
            val coveredBounds = coveredRouteBounds
            if (coveredBounds != null &&
                position.lat in coveredBounds.minLat..coveredBounds.maxLat &&
                position.lng in coveredBounds.minLng..coveredBounds.maxLng
            ) {
                return TileCacheEvaluation(
                    segments = mergeWithSeededRoadsLocked(emptyList(), position),
                    shouldFetchCenter = null
                )
            }

            // 1. Reuse an already-cached tile in memory if it covers within 160 m of position.
            val nearbyCached = findNearestCachedTileLocked(position, tileReuseRadiusMeters)
            if (nearbyCached != null) {
                activeTile = nearbyCached
                lastFetchedCenter = nearbyCached.center
                lastFailureElapsedMs = 0L
                return TileCacheEvaluation(
                    segments = mergeWithSeededRoadsLocked(nearbyCached.segments, position),
                    shouldFetchCenter = null
                )
            }

            // 2. Check whether we moved > 200 m from the last fetched center (or haven't fetched yet).
            val lastCenter = lastFetchedCenter
            val movedPastThreshold = lastCenter == null ||
                OverpassRoadClient.haversineMeters(lastCenter, position) > refreshDistanceMeters

            val canRetryAfterFailure = lastFailureElapsedMs == 0L ||
                (nowElapsedMs - lastFailureElapsedMs) >= retryCooldownMs

            val fetchCenter = if (movedPastThreshold && !fetchInFlight && canRetryAfterFailure) {
                fetchInFlight = true
                position
            } else {
                null
            }

            // Keep overlapping segments only while still within the 500 m tile footprint
            // and not in an active Overpass failure fallback state.
            val currentActive = activeTile
            val currentFineSegments = if (currentActive != null &&
                OverpassRoadClient.haversineMeters(currentActive.center, position) <= tileRadiusMeters &&
                lastFailureElapsedMs == 0L
            ) {
                currentActive.segments
            } else {
                emptyList()
            }

            return TileCacheEvaluation(
                segments = mergeWithSeededRoadsLocked(currentFineSegments, position),
                shouldFetchCenter = fetchCenter
            )
        }
    }

    fun onFetchSuccess(
        center: GeoPoint,
        segments: List<OsmRoadSegment>
    ) {
        synchronized(lock) {
            val key = tileKey(center)
            val tile = CachedTile(key = key, center = center, segments = segments)
            lruTiles[key] = tile
            activeTile = tile
            lastFetchedCenter = center
            lastFailureElapsedMs = 0L
            fetchInFlight = false
        }
    }

    fun onFetchFailure(nowElapsedMs: Long) {
        synchronized(lock) {
            activeTile = null
            lastFailureElapsedMs = nowElapsedMs
            fetchInFlight = false
        }
    }

    fun cachedTileCount(): Int = synchronized(lock) { lruTiles.size }

    private fun mergeWithSeededRoadsLocked(
        fineSegments: List<OsmRoadSegment>,
        position: GeoPoint
    ): List<OsmRoadSegment> {
        if (seededTripRoads.isEmpty()) return fineSegments
        val slicedSeeded = sliceRoadsAroundLocked(position, tileRadiusMeters + 100.0)
        if (slicedSeeded.isEmpty()) return fineSegments
        if (fineSegments.isEmpty()) return slicedSeeded

        val merged = ArrayList<OsmRoadSegment>(fineSegments.size + slicedSeeded.size)
        val seenWays = HashSet<Long>(fineSegments.size)
        for (seg in fineSegments) {
            merged += seg
            if (seg.osmWayId > 0L) seenWays.add(seg.osmWayId)
        }
        for (seg in slicedSeeded) {
            if (seg.osmWayId <= 0L || !seenWays.contains(seg.osmWayId)) {
                merged += seg
            }
        }
        return merged
    }

    private fun sliceRoadsAroundLocked(
        position: GeoPoint,
        radiusMeters: Double
    ): List<OsmRoadSegment> {
        val cosLat = kotlin.math.cos(Math.toRadians(position.lat)).coerceAtLeast(0.1)
        val dLat = radiusMeters / 111_320.0
        val dLng = radiusMeters / (111_320.0 * cosLat)
        val minLat = position.lat - dLat
        val maxLat = position.lat + dLat
        val minLng = position.lng - dLng
        val maxLng = position.lng + dLng

        val out = ArrayList<OsmRoadSegment>()
        for (seg in seededTripRoads) {
            val segMinLat = kotlin.math.min(seg.startLat, seg.endLat)
            val segMaxLat = kotlin.math.max(seg.startLat, seg.endLat)
            val segMinLng = kotlin.math.min(seg.startLng, seg.endLng)
            val segMaxLng = kotlin.math.max(seg.startLng, seg.endLng)
            if (segMaxLat >= minLat && segMinLat <= maxLat &&
                segMaxLng >= minLng && segMinLng <= maxLng
            ) {
                out += seg
            }
        }
        return out
    }

    private fun findNearestCachedTileLocked(
        position: GeoPoint,
        maxCenterDistanceMeters: Double
    ): CachedTile? {
        var bestTile: CachedTile? = null
        var bestDist = maxCenterDistanceMeters
        for (tile in lruTiles.values) {
            val d = OverpassRoadClient.haversineMeters(tile.center, position)
            if (d <= bestDist) {
                bestDist = d
                bestTile = tile
            }
        }
        if (bestTile != null) {
            // Touch entry in access-ordered LinkedHashMap to keep LRU order fresh
            lruTiles[bestTile.key]
        }
        return bestTile
    }

    private fun tileKey(center: GeoPoint): String {
        val latCell = kotlin.math.floor(center.lat / 0.0018).toLong()
        val lngCell = kotlin.math.floor(center.lng / 0.0018).toLong()
        return "$latCell:$lngCell"
    }
}
