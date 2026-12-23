package com.example.navat.navigation

import com.example.navat.maps.GeoPoint
import com.example.navat.maps.OsmRoadSegment
import java.io.File
import java.util.Locale
import kotlin.math.floor

/**
 * Thread-safe in-memory + optional disk LRU cache (30 tiles by default) keyed by `0.003` deg
 * grid cells (~330 m) for local high-detail navigation road tiles.
 *
 * Never stores empty 0-polyline tiles, and automatically purges empty/corrupt tile files on read.
 */
class LocalRoadTileCache(
    private val cacheDir: File? = null,
    private val maxTiles: Int = DEFAULT_MAX_TILES
) {

    companion object {
        const val CELL_SIZE_DEG = 0.003
        const val DEFAULT_MAX_TILES = 30
        private const val FILE_PREFIX = "tile_"
        private const val FILE_SUFFIX = ".tsv"
        private const val POLYLINE_RECORD_PREFIX = "P"

        /**
         * Snaps [point] onto a deterministic `0.003` deg grid cell key (`"12.900_77.502"`),
         * avoiding IEEE-754 boundary rounding drift at exact multiples of `0.003`.
         */
        fun cellKeyFor(point: GeoPoint): String {
            val latMilli = floor((point.lat * 1000.0 + 1e-6) / 3.0).toLong() * 3L
            val lngMilli = floor((point.lng * 1000.0 + 1e-6) / 3.0).toLong() * 3L
            return String.format(Locale.US, "%.3f_%.3f", latMilli / 1000.0, lngMilli / 1000.0)
        }

        /** Encodes full [RoadPolyline]s losslessly to a UTF-8 TSV file without truncating vertices. */
        fun writePolylinesToFile(target: File, polylines: List<RoadPolyline>) {
            val valid = polylines.filter { it.points.size >= 2 }
            if (valid.isEmpty()) {
                if (target.exists()) runCatching { target.delete() }
                return
            }
            target.parentFile?.let { parent ->
                if (!parent.exists()) parent.mkdirs()
            }
            val tmp = File(target.parentFile, "${target.name}.tmp")
            tmp.bufferedWriter(Charsets.UTF_8).use { writer ->
                for (poly in valid) {
                    val cleanType = poly.highwayType
                        .replace('\t', ' ')
                        .replace('\n', ' ')
                        .replace('\r', ' ')
                        .ifBlank { "road" }
                    writer.append(POLYLINE_RECORD_PREFIX).append('\t')
                        .append(poly.osmWayId.toString()).append('\t')
                        .append(cleanType).append('\t')
                    for (i in poly.points.indices) {
                        if (i > 0) writer.append(';')
                        val pt = poly.points[i]
                        writer.append(pt.lat.toString()).append(',').append(pt.lng.toString())
                    }
                    writer.append('\n')
                }
            }
            if (target.exists()) target.delete()
            if (!tmp.renameTo(target)) {
                tmp.copyTo(target, overwrite = true)
                tmp.delete()
            }
        }

        /**
         * Reads either full `P\t...` polyline records or legacy 6-column [OsmRoadSegment] records
         * from [target]. Deletes and returns empty if zero valid polylines exist.
         */
        fun readPolylinesFromFile(target: File): List<RoadPolyline> {
            if (!target.isFile) return emptyList()
            val directPolylines = ArrayList<RoadPolyline>()
            val legacySegments = ArrayList<OsmRoadSegment>()

            runCatching {
                target.bufferedReader(Charsets.UTF_8).useLines { lines ->
                    for (line in lines) {
                        if (line.isBlank()) continue
                        val parts = line.split('\t')
                        if (parts[0] == POLYLINE_RECORD_PREFIX && parts.size >= 4) {
                            val wayId = parts[1].toLongOrNull() ?: 0L
                            val highway = parts[2].ifBlank { "road" }
                            val rawCoords = parts[3].split(';')
                            val pts = ArrayList<GeoPoint>(rawCoords.size)
                            for (coord in rawCoords) {
                                val commaIdx = coord.indexOf(',')
                                if (commaIdx <= 0) continue
                                val lat = coord.substring(0, commaIdx).toDoubleOrNull() ?: continue
                                val lng = coord.substring(commaIdx + 1).toDoubleOrNull() ?: continue
                                val pt = GeoPoint(lat, lng)
                                if (pt.isValid()) pts += pt
                            }
                            if (pts.size >= 2) {
                                directPolylines += RoadPolyline(wayId, highway, pts)
                            }
                        } else if (parts.size >= 6) {
                            val wayId = parts[0].toLongOrNull() ?: continue
                            val highway = parts[1]
                            val sLat = parts[2].toDoubleOrNull() ?: continue
                            val sLng = parts[3].toDoubleOrNull() ?: continue
                            val eLat = parts[4].toDoubleOrNull() ?: continue
                            val eLng = parts[5].toDoubleOrNull() ?: continue
                            legacySegments += OsmRoadSegment(wayId, highway, sLat, sLng, eLat, eLng)
                        }
                    }
                }
            }

            val combined = when {
                legacySegments.isEmpty() -> directPolylines
                directPolylines.isEmpty() -> legacySegments.toRoadPolylines()
                else -> directPolylines + legacySegments.toRoadPolylines()
            }
            if (combined.isEmpty()) {
                runCatching { target.delete() }
                return emptyList()
            }
            return combined
        }
    }

    private val lock = Any()
    private val memoryLru = object : LinkedHashMap<String, List<RoadPolyline>>(maxTiles, 0.75f, true) {
        override fun removeEldestEntry(eldest: MutableMap.MutableEntry<String, List<RoadPolyline>>?): Boolean {
            return size > maxTiles
        }
    }

    /** Fast snapshot lookup from in-memory LRU only (zero disk I/O). */
    fun getFromMemory(cellKey: String): List<RoadPolyline>? {
        synchronized(lock) {
            val hit = memoryLru[cellKey]
            return hit?.takeIf { it.isNotEmpty() }
        }
    }

    /** Returns all polylines currently warm in the in-memory tile LRU (zero disk I/O). */
    fun snapshotAllMemoryTiles(): List<RoadPolyline> {
        synchronized(lock) {
            if (memoryLru.isEmpty()) return emptyList()
            val out = ArrayList<RoadPolyline>()
            for (tile in memoryLru.values) {
                out.addAll(tile)
            }
            return out
        }
    }

    /** Loads a tile from memory first, then from disk LRU (promoting to memory on disk hit). */
    fun get(cellKey: String): List<RoadPolyline>? {
        getFromMemory(cellKey)?.let { return it }
        val dir = cacheDir ?: return null
        val target = File(dir, "$FILE_PREFIX$cellKey$FILE_SUFFIX")
        val loaded = readPolylinesFromFile(target)
        if (loaded.isEmpty()) return null
        runCatching { target.setLastModified(System.currentTimeMillis()) }
        synchronized(lock) {
            memoryLru[cellKey] = loaded
        }
        return loaded
    }

    /** Stores non-empty tile polylines in memory + disk LRU, evicting oldest beyond [maxTiles]. */
    fun put(cellKey: String, polylines: List<RoadPolyline>) {
        val valid = polylines.filter { it.points.size >= 2 }
        if (valid.isEmpty()) {
            synchronized(lock) {
                memoryLru.remove(cellKey)
            }
            cacheDir?.let { dir ->
                val target = File(dir, "$FILE_PREFIX$cellKey$FILE_SUFFIX")
                if (target.exists()) runCatching { target.delete() }
            }
            return
        }
        synchronized(lock) {
            memoryLru[cellKey] = valid
        }
        val dir = cacheDir ?: return
        synchronized(lock) {
            val target = File(dir, "$FILE_PREFIX$cellKey$FILE_SUFFIX")
            writePolylinesToFile(target, valid)
            val files = dir.listFiles { f ->
                f.isFile && f.name.startsWith(FILE_PREFIX) && f.name.endsWith(FILE_SUFFIX)
            }
            if (files != null && files.size > maxTiles) {
                files.sortedBy { it.lastModified() }
                    .take(files.size - maxTiles)
                    .forEach { it.delete() }
            }
        }
    }

    fun memorySize(): Int = synchronized(lock) { memoryLru.size }
}

sealed class TileFetchAction {
    data class SkipOffline(val cellKey: String) : TileFetchAction()
    data class ReuseCachedTile(val cellKey: String, val polylines: List<RoadPolyline>) : TileFetchAction()
    data class FetchFromOverpass(val cellKey: String, val fetchCenter: GeoPoint) : TileFetchAction()
    data object HoldExisting : TileFetchAction()
}

/**
 * Pure state machine governing when the async background tile fetcher may hit Overpass:
 * - Short-circuits immediately when offline (0 network calls).
 * - Serves cached `0.003` deg memory/disk tiles with 0 Overpass quota.
 * - Requires online validated connectivity, `> 250 m` displacement (or first tile), and
 *   `>= 10 s` elapsed since the last Overpass query (honoring HTTP 429 `Retry-After`).
 */
class LiveTileFetchCoordinator(
    private val refreshDistanceMeters: Double = DEFAULT_REFRESH_DISTANCE_METERS,
    private val minQueryIntervalMs: Long = DEFAULT_MIN_QUERY_INTERVAL_MS
) {
    companion object {
        const val DEFAULT_REFRESH_DISTANCE_METERS = 250.0
        const val DEFAULT_MIN_QUERY_INTERVAL_MS = 10_000L
    }

    private var lastFetchedGpsPos: GeoPoint? = null
    private var lastAppliedCellKey: String? = null
    private var nextAllowedQueryElapsedMs: Long = 0L

    fun evaluate(
        gpsPos: GeoPoint,
        lookaheadCenter: GeoPoint,
        isValidatedOnline: Boolean,
        nowElapsedMs: Long,
        tileCache: LocalRoadTileCache
    ): TileFetchAction {
        val cellKey = LocalRoadTileCache.cellKeyFor(lookaheadCenter)
        val cached = tileCache.get(cellKey)
        if (cached != null) {
            if (cellKey != lastAppliedCellKey) {
                lastAppliedCellKey = cellKey
                lastFetchedGpsPos = gpsPos
                return TileFetchAction.ReuseCachedTile(cellKey, cached)
            }
            return TileFetchAction.HoldExisting
        }

        if (!isValidatedOnline) {
            return TileFetchAction.SkipOffline(cellKey)
        }

        val prevPos = lastFetchedGpsPos
        val movedEnough = prevPos == null ||
            com.example.navat.maps.OverpassRoadClient.haversineMeters(prevPos, gpsPos) > refreshDistanceMeters
        if (!movedEnough) {
            return TileFetchAction.HoldExisting
        }

        if (nowElapsedMs < nextAllowedQueryElapsedMs) {
            return TileFetchAction.HoldExisting
        }

        nextAllowedQueryElapsedMs = nowElapsedMs + minQueryIntervalMs
        return TileFetchAction.FetchFromOverpass(cellKey, lookaheadCenter)
    }

    fun onFetchSucceeded(cellKey: String, gpsPos: GeoPoint, nowElapsedMs: Long) {
        lastAppliedCellKey = cellKey
        lastFetchedGpsPos = gpsPos
        nextAllowedQueryElapsedMs = maxOf(nextAllowedQueryElapsedMs, nowElapsedMs + minQueryIntervalMs)
    }

    fun onFetchFailed(nowElapsedMs: Long, retryAfterSeconds: Long?) {
        val backoffMs = maxOf(minQueryIntervalMs, (retryAfterSeconds ?: 10L) * 1_000L)
        nextAllowedQueryElapsedMs = nowElapsedMs + backoffMs
    }

    fun reset() {
        lastFetchedGpsPos = null
        lastAppliedCellKey = null
        nextAllowedQueryElapsedMs = 0L
    }
}
