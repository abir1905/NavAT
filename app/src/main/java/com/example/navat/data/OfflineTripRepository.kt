package com.example.navat.data

import android.content.ContentValues
import android.content.Context
import android.database.sqlite.SQLiteDatabase
import com.example.navat.MapPacket
import com.example.navat.maps.GeoPoint
import com.example.navat.maps.OsmRoadSegment
import com.example.navat.maps.OsrmManeuver
import com.example.navat.maps.OsrmRouteResult
import com.example.navat.maps.OsrmRoutingClient
import com.example.navat.maps.ResolvedDestination
import com.example.navat.navigation.HeadingFusionEngine
import com.example.navat.navigation.HudRepository
import com.example.navat.navigation.LocalRoadTileCache
import com.example.navat.navigation.RoadPolyline
import com.example.navat.navigation.RoadProjector
import com.example.navat.navigation.RouteBoundingBox
import com.example.navat.navigation.StoredManeuver
import com.example.navat.navigation.toOsmSegments
import com.example.navat.navigation.toRoadPolylines
import java.io.File
import java.util.Locale
import java.util.concurrent.ConcurrentHashMap
import kotlin.math.max
import kotlin.math.min
import kotlin.math.roundToInt

enum class TripLeg(val dbValue: String) {
    OUTBOUND("OUTBOUND")
}

data class SavedTripSummary(
    val tripId: Long,
    val destinationName: String,
    val sharedUrl: String,
    val home: GeoPoint,
    val destination: GeoPoint,
    val distanceMeters: Double,
    val durationSeconds: Double,
    val routePointCount: Int,
    val createdAtMs: Long
)

data class LoadedTripLegData(
    val tripId: Long,
    val leg: TripLeg,
    val destinationName: String,
    val legTarget: GeoPoint,
    val polyline: List<GeoPoint>,
    val maneuvers: List<StoredManeuver>,
    val alternativePolylines: List<List<GeoPoint>> = emptyList(),
    val distanceMeters: Double = 0.0,
    val durationSeconds: Double = 0.0
)

/**
 * Coordinates fast single one-way route downloads (OSRM), local SQLite persistence,
 * journey preview data loading, and route-only fallback preview projection.
 */
class OfflineTripRepository(context: Context) {

    companion object {
        private const val BBOX_CACHE_DIR = "overpass_bbox_cache"
        private const val LOCAL_TILE_CACHE_DIR = "overpass_tile_cache"
        private const val MAX_BBOX_CACHE_FILES = 30
        private val inMemoryRoadCache = ConcurrentHashMap<Long, List<OsmRoadSegment>>()
        private val inMemoryBboxRoadCache = ConcurrentHashMap<String, List<OsmRoadSegment>>()
        private val inMemoryBboxPolylineCache = ConcurrentHashMap<String, List<RoadPolyline>>()
        private val bboxDiskLock = Any()

        @Volatile
        private var sharedLocalTileCache: LocalRoadTileCache? = null

        fun getSharedLocalTileCache(context: Context): LocalRoadTileCache {
            sharedLocalTileCache?.let { return it }
            val appCtx = context.applicationContext ?: context
            val created = LocalRoadTileCache(
                cacheDir = File(appCtx.filesDir, LOCAL_TILE_CACHE_DIR),
                maxTiles = LocalRoadTileCache.DEFAULT_MAX_TILES
            )
            synchronized(this) {
                return sharedLocalTileCache ?: created.also { sharedLocalTileCache = it }
            }
        }

        fun buildRoundedBboxCacheKey(bbox: RouteBoundingBox): String {
            return String.format(
                Locale.US,
                "%.3f_%.3f_%.3f_%.3f",
                bbox.minLat,
                bbox.minLng,
                bbox.maxLat,
                bbox.maxLng
            )
        }

        /**
         * Persists FULL parsed OSM [RoadPolyline]s (never truncated to 40 segments) into
         * `bbox_$key.tsv` and enforces the [MAX_BBOX_CACHE_FILES] LRU eviction limit.
         */
        internal fun writeBboxPolylineCacheToDir(
            cacheDir: File,
            key: String,
            polylines: List<RoadPolyline>
        ) {
            synchronized(bboxDiskLock) {
                val target = File(cacheDir, "bbox_$key.tsv")
                val valid = polylines.filter { it.points.size >= 2 }
                if (valid.isEmpty()) {
                    if (target.exists()) runCatching { target.delete() }
                    return
                }
                if (!cacheDir.exists()) {
                    cacheDir.mkdirs()
                }
                LocalRoadTileCache.writePolylinesToFile(target, valid)
                val files = cacheDir.listFiles { file ->
                    file.isFile && file.name.startsWith("bbox_") && file.name.endsWith(".tsv")
                }
                if (files != null && files.size > MAX_BBOX_CACHE_FILES) {
                    files.sortedBy { it.lastModified() }
                        .take(files.size - MAX_BBOX_CACHE_FILES)
                        .forEach { it.delete() }
                }
            }
        }

        /** Reads full [RoadPolyline]s from `bbox_$key.tsv`; deletes empty/corrupt entries. */
        internal fun readBboxPolylineCacheFromDir(
            cacheDir: File,
            key: String
        ): List<RoadPolyline> {
            synchronized(bboxDiskLock) {
                return LocalRoadTileCache.readPolylinesFromFile(File(cacheDir, "bbox_$key.tsv"))
            }
        }

        internal fun writeBboxCacheToDir(
            cacheDir: File,
            key: String,
            segments: List<OsmRoadSegment>
        ) {
            synchronized(bboxDiskLock) {
                val target = File(cacheDir, "bbox_$key.tsv")
                if (segments.isEmpty()) {
                    if (target.exists()) runCatching { target.delete() }
                    return
                }
                if (!cacheDir.exists()) {
                    cacheDir.mkdirs()
                }
                val tmp = File(cacheDir, "bbox_$key.tmp")
                tmp.bufferedWriter(Charsets.UTF_8).use { writer ->
                    for (seg in segments) {
                        val cleanType = seg.highwayType
                            .replace('\t', ' ')
                            .replace('\n', ' ')
                            .replace('\r', ' ')
                            .ifBlank { "road" }
                        writer.append(seg.osmWayId.toString()).append('\t')
                            .append(cleanType).append('\t')
                            .append(seg.startLat.toString()).append('\t')
                            .append(seg.startLng.toString()).append('\t')
                            .append(seg.endLat.toString()).append('\t')
                            .append(seg.endLng.toString()).append('\n')
                    }
                }
                if (target.exists()) target.delete()
                if (!tmp.renameTo(target)) {
                    tmp.copyTo(target, overwrite = true)
                    tmp.delete()
                }
                val files = cacheDir.listFiles { file ->
                    file.isFile && file.name.startsWith("bbox_") && file.name.endsWith(".tsv")
                }
                if (files != null && files.size > MAX_BBOX_CACHE_FILES) {
                    files.sortedBy { it.lastModified() }
                        .take(files.size - MAX_BBOX_CACHE_FILES)
                        .forEach { it.delete() }
                }
            }
        }

        internal fun readBboxCacheFromDir(
            cacheDir: File,
            key: String
        ): List<OsmRoadSegment> {
            synchronized(bboxDiskLock) {
                return LocalRoadTileCache
                    .readPolylinesFromFile(File(cacheDir, "bbox_$key.tsv"))
                    .toOsmSegments()
            }
        }

        fun formatDistanceLabel(distanceMeters: Double): String {
            return if (distanceMeters < 1_000.0) {
                String.format(Locale.US, "%d m", distanceMeters.roundToInt().coerceAtLeast(0))
            } else {
                String.format(Locale.US, "%.1f km", distanceMeters / 1_000.0)
            }
        }

        fun formatDurationLabel(durationSeconds: Double, distanceMeters: Double = 0.0): String {
            val effectiveSec = if (durationSeconds > 0.0) {
                durationSeconds
            } else {
                // Fallback 32 km/h scooter estimate when ETA is omitted
                distanceMeters / (32_000.0 / 3_600.0)
            }
            val totalMinutes = (effectiveSec / 60.0).roundToInt().coerceAtLeast(1)
            val hours = totalMinutes / 60
            val mins = totalMinutes % 60
            return when {
                hours > 0 && mins > 0 -> String.format(Locale.US, "%d hr %d min", hours, mins)
                hours > 0 -> String.format(Locale.US, "%d hr", hours)
                else -> String.format(Locale.US, "%d min", totalMinutes)
            }
        }
    }

    private val appContext = context.applicationContext ?: context
    private val bboxCacheDir: File by lazy { File(appContext.filesDir, BBOX_CACHE_DIR) }
    private val dbHelper = NavAtDatabaseHelper(appContext)

    fun downloadAndSaveOneWayRoute(
        home: GeoPoint,
        destination: ResolvedDestination,
        onProgress: (String) -> Unit
    ): SavedTripSummary {
        home.requireValid("Home")
        destination.coordinate.requireValid("Destination")

        onProgress("Downloading route to ${destination.name} (OSRM)...")
        val route = OsrmRoutingClient.fetchRoute(home, destination.coordinate)

        onProgress("Saving one-way route to offline storage...")
        return saveOneWayRoute(
            destinationName = destination.name,
            sharedUrl = destination.sharedUrl,
            home = home,
            destination = destination.coordinate,
            route = route
        )
    }

    fun saveOneWayRoute(
        destinationName: String,
        sharedUrl: String,
        home: GeoPoint,
        destination: GeoPoint,
        route: OsrmRouteResult
    ): SavedTripSummary {
        val db = dbHelper.writableDatabase
        val nowMs = System.currentTimeMillis()
        var tripId = -1L

        db.beginTransaction()
        try {
            val tripValues = ContentValues().apply {
                put("destination_name", destinationName)
                put("shared_url", sharedUrl)
                put("home_lat", home.lat)
                put("home_lng", home.lng)
                put("dest_lat", destination.lat)
                put("dest_lng", destination.lng)
                put("outbound_distance_m", route.distanceMeters)
                put("return_distance_m", 0.0)
                put("duration_seconds", route.durationSeconds)
                put("buffer_meters", 0)
                put("created_at_ms", nowMs)
            }
            tripId = db.insertOrThrow(NavAtDatabaseHelper.TABLE_TRIPS, null, tripValues)

            insertRoutePoints(db, tripId, TripLeg.OUTBOUND.dbValue, route.polyline)
            insertManeuvers(db, tripId, TripLeg.OUTBOUND, route.maneuvers)
            route.alternativePolylines.take(2).forEachIndexed { idx, altPoly ->
                if (altPoly.size >= 2) {
                    insertRoutePoints(db, tripId, altLegKey(idx + 1), altPoly)
                }
            }

            db.setTransactionSuccessful()
        } finally {
            db.endTransaction()
        }

        return SavedTripSummary(
            tripId = tripId,
            destinationName = destinationName,
            sharedUrl = sharedUrl,
            home = home,
            destination = destination,
            distanceMeters = route.distanceMeters,
            durationSeconds = route.durationSeconds,
            routePointCount = route.polyline.size,
            createdAtMs = nowMs
        )
    }

    private fun altLegKey(index: Int): String = "ALT_$index"

    private fun insertRoutePoints(
        db: SQLiteDatabase,
        tripId: Long,
        legKey: String,
        points: List<GeoPoint>
    ) {
        val stmt = db.compileStatement(
            "INSERT INTO ${NavAtDatabaseHelper.TABLE_ROUTE_POINTS} " +
                "(trip_id, leg, seq_index, lat, lng) VALUES (?, ?, ?, ?, ?)"
        )
        try {
            points.forEachIndexed { idx, pt ->
                stmt.clearBindings()
                stmt.bindLong(1, tripId)
                stmt.bindString(2, legKey)
                stmt.bindLong(3, idx.toLong())
                stmt.bindDouble(4, pt.lat)
                stmt.bindDouble(5, pt.lng)
                stmt.executeInsert()
            }
        } finally {
            stmt.close()
        }
    }

    private fun insertManeuvers(
        db: SQLiteDatabase,
        tripId: Long,
        leg: TripLeg,
        maneuvers: List<OsrmManeuver>
    ) {
        val stmt = db.compileStatement(
            "INSERT INTO ${NavAtDatabaseHelper.TABLE_ROUTE_MANEUVERS} " +
                "(trip_id, leg, seq_index, lat, lng, turn_type, distance_meters, street_name) " +
                "VALUES (?, ?, ?, ?, ?, ?, ?, ?)"
        )
        try {
            maneuvers.forEachIndexed { idx, m ->
                stmt.clearBindings()
                stmt.bindLong(1, tripId)
                stmt.bindString(2, leg.dbValue)
                stmt.bindLong(3, idx.toLong())
                stmt.bindDouble(4, m.location.lat)
                stmt.bindDouble(5, m.location.lng)
                stmt.bindString(6, m.turnType.name)
                stmt.bindDouble(7, m.distanceMeters)
                stmt.bindString(8, m.streetName)
                stmt.executeInsert()
            }
        } finally {
            stmt.close()
        }
    }

    fun getLatestTripSummary(): SavedTripSummary? {
        val db = dbHelper.readableDatabase
        val cursor = db.rawQuery(
            """
            SELECT id, destination_name, shared_url, home_lat, home_lng, dest_lat, dest_lng,
                   outbound_distance_m, duration_seconds, created_at_ms
            FROM ${NavAtDatabaseHelper.TABLE_TRIPS}
            ORDER BY id DESC
            LIMIT 1
            """.trimIndent(),
            null
        )
        cursor.use { c ->
            if (!c.moveToFirst()) return null
            val tripId = c.getLong(0)
            val routeCount = countRows(
                db,
                "SELECT COUNT(*) FROM ${NavAtDatabaseHelper.TABLE_ROUTE_POINTS} WHERE trip_id = ? AND leg = ?",
                arrayOf(tripId.toString(), TripLeg.OUTBOUND.dbValue)
            )
            return SavedTripSummary(
                tripId = tripId,
                destinationName = c.getString(1),
                sharedUrl = c.getString(2),
                home = GeoPoint(c.getDouble(3), c.getDouble(4)),
                destination = GeoPoint(c.getDouble(5), c.getDouble(6)),
                distanceMeters = c.getDouble(7),
                durationSeconds = c.getDouble(8),
                routePointCount = routeCount,
                createdAtMs = c.getLong(9)
            )
        }
    }

    private fun countRows(db: SQLiteDatabase, sql: String, args: Array<String>): Int {
        db.rawQuery(sql, args).use { c ->
            return if (c.moveToFirst()) c.getInt(0) else 0
        }
    }

    fun loadTripPolyline(tripId: Long): List<GeoPoint> {
        return loadRoutePoints(dbHelper.readableDatabase, tripId, TripLeg.OUTBOUND.dbValue)
    }

    /**
     * Projects the saved one-way route polyline and maneuvers into a 240 x 320 [MapPacket]
     * for instant local preview after route preparation.
     */
    fun buildOfflinePreviewPacket(
        tripId: Long,
        leg: TripLeg = TripLeg.OUTBOUND,
        progressFraction: Float = 0.08f,
        mapZoom: Float = HudRepository.displayConfig.value.mapZoom
    ): MapPacket? {
        val db = dbHelper.readableDatabase
        val points = loadRoutePoints(db, tripId, leg.dbValue)
        if (points.size < 2) return null

        val clampedProgress = progressFraction.coerceIn(0f, 0.96f)
        val anchorIdx = (clampedProgress * (points.size - 2)).toInt().coerceIn(0, points.size - 2)
        val rider = points[anchorIdx]
        val ahead = points[(anchorIdx + 1).coerceAtMost(points.size - 1)]
        val headingDeg = HeadingFusionEngine.bearingDegrees(rider, ahead)
        val maneuvers = loadManeuvers(db, tripId, leg)

        val (packet, _) = RoadProjector.projectFrame(
            riderPosition = rider,
            compassHeadingDeg = headingDeg,
            speedKmh = 36,
            routePolyline = points,
            routeManeuvers = maneuvers,
            nearbyRoadSegments = emptyList(),
            mapZoom = mapZoom
        )
        return packet
    }

    private fun loadRoutePoints(db: SQLiteDatabase, tripId: Long, legKey: String): List<GeoPoint> {
        val points = mutableListOf<GeoPoint>()
        db.rawQuery(
            """
            SELECT lat, lng FROM ${NavAtDatabaseHelper.TABLE_ROUTE_POINTS}
            WHERE trip_id = ? AND leg = ?
            ORDER BY seq_index ASC
            """.trimIndent(),
            arrayOf(tripId.toString(), legKey)
        ).use { c ->
            while (c.moveToNext()) {
                points += GeoPoint(c.getDouble(0), c.getDouble(1))
            }
        }
        return points
    }

    fun loadAlternativePolylines(tripId: Long): List<List<GeoPoint>> {
        val db = dbHelper.readableDatabase
        val alt1 = loadRoutePoints(db, tripId, altLegKey(1))
        val alt2 = loadRoutePoints(db, tripId, altLegKey(2))
        return buildList {
            if (alt1.size >= 2) add(alt1)
            if (alt2.size >= 2) add(alt2)
        }
    }

    /**
     * Loads the saved route polyline, alternatives, and maneuvers for [tripId] from local SQLite.
     */
    fun loadTripLegForNavigation(tripId: Long, leg: TripLeg = TripLeg.OUTBOUND): LoadedTripLegData? {
        val db = dbHelper.readableDatabase
        var destName = "Destination"
        var targetPoint: GeoPoint? = null
        var distanceMeters = 0.0
        var durationSeconds = 0.0

        db.rawQuery(
            """
            SELECT destination_name, dest_lat, dest_lng, outbound_distance_m, duration_seconds
            FROM ${NavAtDatabaseHelper.TABLE_TRIPS}
            WHERE id = ?
            LIMIT 1
            """.trimIndent(),
            arrayOf(tripId.toString())
        ).use { c ->
            if (!c.moveToFirst()) return null
            destName = c.getString(0)
            targetPoint = GeoPoint(c.getDouble(1), c.getDouble(2))
            distanceMeters = c.getDouble(3)
            durationSeconds = c.getDouble(4)
        }

        val target = targetPoint ?: return null
        val polyline = loadRoutePoints(db, tripId, leg.dbValue)
        if (polyline.size < 2) return null
        val maneuvers = loadManeuvers(db, tripId, leg)
        val alternatives = loadAlternativePolylines(tripId)

        return LoadedTripLegData(
            tripId = tripId,
            leg = leg,
            destinationName = destName,
            legTarget = target,
            polyline = polyline,
            maneuvers = maneuvers,
            alternativePolylines = alternatives,
            distanceMeters = distanceMeters,
            durationSeconds = durationSeconds
        )
    }

    /**
     * Replaces the route's polyline and maneuvers in SQLite after a silent online reroute.
     */
    fun replaceRouteLeg(tripId: Long, leg: TripLeg = TripLeg.OUTBOUND, newRoute: OsrmRouteResult) {
        val db = dbHelper.writableDatabase
        db.beginTransaction()
        try {
            db.delete(
                NavAtDatabaseHelper.TABLE_ROUTE_POINTS,
                "trip_id = ? AND leg = ?",
                arrayOf(tripId.toString(), leg.dbValue)
            )
            db.delete(
                NavAtDatabaseHelper.TABLE_ROUTE_MANEUVERS,
                "trip_id = ? AND leg = ?",
                arrayOf(tripId.toString(), leg.dbValue)
            )
            insertRoutePoints(db, tripId, leg.dbValue, newRoute.polyline)
            insertManeuvers(db, tripId, leg, newRoute.maneuvers)
            db.setTransactionSuccessful()
        } finally {
            db.endTransaction()
        }
    }

    fun saveTripRoadSegments(tripId: Long, segments: List<OsmRoadSegment>) {
        if (tripId <= 0L) return
        val snapshot = segments.toList()
        if (snapshot.isEmpty()) {
            inMemoryRoadCache.remove(tripId)
        } else {
            inMemoryRoadCache[tripId] = snapshot
        }

        val db = dbHelper.writableDatabase
        db.beginTransaction()
        try {
            db.delete(
                NavAtDatabaseHelper.TABLE_ROAD_SEGMENTS,
                "trip_id = ?",
                arrayOf(tripId.toString())
            )
            if (snapshot.isNotEmpty()) {
                val stmt = db.compileStatement(
                    "INSERT INTO ${NavAtDatabaseHelper.TABLE_ROAD_SEGMENTS} " +
                        "(trip_id, osm_way_id, highway_type, start_lat, start_lng, end_lat, end_lng, " +
                        "min_lat, max_lat, min_lng, max_lng) VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?)"
                )
                try {
                    for (seg in snapshot) {
                        stmt.clearBindings()
                        stmt.bindLong(1, tripId)
                        stmt.bindLong(2, seg.osmWayId)
                        stmt.bindString(3, seg.highwayType)
                        stmt.bindDouble(4, seg.startLat)
                        stmt.bindDouble(5, seg.startLng)
                        stmt.bindDouble(6, seg.endLat)
                        stmt.bindDouble(7, seg.endLng)
                        stmt.bindDouble(8, min(seg.startLat, seg.endLat))
                        stmt.bindDouble(9, max(seg.startLat, seg.endLat))
                        stmt.bindDouble(10, min(seg.startLng, seg.endLng))
                        stmt.bindDouble(11, max(seg.startLng, seg.endLng))
                        stmt.executeInsert()
                    }
                } finally {
                    stmt.close()
                }
            }
            db.setTransactionSuccessful()
        } finally {
            db.endTransaction()
        }
    }

    fun loadTripRoadSegments(tripId: Long): List<OsmRoadSegment> {
        if (tripId <= 0L) return emptyList()
        inMemoryRoadCache[tripId]?.let { cached ->
            if (cached.isNotEmpty()) return cached
            inMemoryRoadCache.remove(tripId)
        }

        val db = dbHelper.readableDatabase
        val loaded = mutableListOf<OsmRoadSegment>()
        db.rawQuery(
            """
            SELECT osm_way_id, highway_type, start_lat, start_lng, end_lat, end_lng
            FROM ${NavAtDatabaseHelper.TABLE_ROAD_SEGMENTS}
            WHERE trip_id = ?
            """.trimIndent(),
            arrayOf(tripId.toString())
        ).use { c ->
            while (c.moveToNext()) {
                loaded += OsmRoadSegment(
                    osmWayId = c.getLong(0),
                    highwayType = c.getString(1),
                    startLat = c.getDouble(2),
                    startLng = c.getDouble(3),
                    endLat = c.getDouble(4),
                    endLng = c.getDouble(5)
                )
            }
        }
        if (loaded.isNotEmpty()) {
            inMemoryRoadCache[tripId] = loaded
        }
        return loaded
    }

    /**
     * Zero-disk-I/O in-memory lookup used on Start Navigation frame 0 to immediately populate
     * the navigation [RoadPolyline] snapshot without stalling on storage or network.
     */
    fun loadInMemorySurroundingPolylines(
        tripId: Long,
        bbox: RouteBoundingBox?
    ): List<RoadPolyline> {
        if (bbox != null) {
            val key = buildRoundedBboxCacheKey(bbox)
            inMemoryBboxPolylineCache[key]?.takeIf { it.isNotEmpty() }?.let { return it }
            inMemoryBboxRoadCache[key]?.takeIf { it.isNotEmpty() }?.let { segs ->
                val polys = segs.toRoadPolylines()
                if (polys.isNotEmpty()) {
                    inMemoryBboxPolylineCache[key] = polys
                    return polys
                }
            }
        }
        if (tripId > 0L) {
            inMemoryRoadCache[tripId]?.takeIf { it.isNotEmpty() }?.let { segs ->
                return segs.toRoadPolylines()
            }
        }
        return emptyList()
    }

    /** Loads full Preview Journey [RoadPolyline]s from memory, disk LRU, or SQLite. */
    fun loadCachedSurroundingPolylines(
        tripId: Long,
        bbox: RouteBoundingBox?
    ): List<RoadPolyline> {
        if (bbox != null) {
            val key = buildRoundedBboxCacheKey(bbox)
            inMemoryBboxPolylineCache[key]?.let { cached ->
                if (cached.isNotEmpty()) {
                    if (tripId > 0L && inMemoryRoadCache[tripId].isNullOrEmpty()) {
                        saveTripRoadSegments(tripId, cached.toOsmSegments())
                    }
                    return cached
                }
                inMemoryBboxPolylineCache.remove(key)
            }
            val diskLoaded = readBboxPolylineCacheFromDir(bboxCacheDir, key)
            if (diskLoaded.isNotEmpty()) {
                inMemoryBboxPolylineCache[key] = diskLoaded
                val segs = diskLoaded.toOsmSegments()
                inMemoryBboxRoadCache[key] = segs
                if (tripId > 0L) {
                    saveTripRoadSegments(tripId, segs)
                }
                return diskLoaded
            }
        }
        val tripLoadedSegs = if (tripId > 0L) loadTripRoadSegments(tripId) else emptyList()
        if (tripLoadedSegs.isNotEmpty()) {
            val tripPolylines = tripLoadedSegs.toRoadPolylines()
            if (bbox != null && tripPolylines.isNotEmpty()) {
                val key = buildRoundedBboxCacheKey(bbox)
                inMemoryBboxPolylineCache[key] = tripPolylines
                inMemoryBboxRoadCache[key] = tripLoadedSegs
                writeBboxPolylineCacheToDir(bboxCacheDir, key, tripPolylines)
            }
            return tripPolylines
        }
        return emptyList()
    }

    /** Persists FULL untruncated [RoadPolyline]s for Preview Journey and live startup cache. */
    fun saveCachedSurroundingPolylines(
        tripId: Long,
        bbox: RouteBoundingBox?,
        polylines: List<RoadPolyline>
    ) {
        val valid = polylines.filter { it.points.size >= 2 }
        if (valid.isEmpty()) {
            if (bbox != null) {
                val key = buildRoundedBboxCacheKey(bbox)
                inMemoryBboxPolylineCache.remove(key)
                inMemoryBboxRoadCache.remove(key)
                writeBboxPolylineCacheToDir(bboxCacheDir, key, emptyList())
            }
            return
        }
        val snapshotPolys = valid.toList()
        val snapshotSegs = snapshotPolys.toOsmSegments()
        if (bbox != null) {
            val key = buildRoundedBboxCacheKey(bbox)
            inMemoryBboxPolylineCache[key] = snapshotPolys
            inMemoryBboxRoadCache[key] = snapshotSegs
            writeBboxPolylineCacheToDir(bboxCacheDir, key, snapshotPolys)
        }
        if (tripId > 0L) {
            saveTripRoadSegments(tripId, snapshotSegs)
        }
    }

    fun loadCachedSurroundingRoads(
        tripId: Long,
        bbox: RouteBoundingBox?
    ): List<OsmRoadSegment> {
        if (bbox != null) {
            val key = buildRoundedBboxCacheKey(bbox)
            inMemoryBboxRoadCache[key]?.let { cached ->
                if (cached.isNotEmpty()) {
                    if (tripId > 0L && inMemoryRoadCache[tripId].isNullOrEmpty()) {
                        saveTripRoadSegments(tripId, cached)
                    }
                    return cached
                }
                inMemoryBboxRoadCache.remove(key)
            }
            val diskLoaded = readBboxCacheFromDir(bboxCacheDir, key)
            if (diskLoaded.isNotEmpty()) {
                inMemoryBboxRoadCache[key] = diskLoaded
                if (inMemoryBboxPolylineCache[key].isNullOrEmpty()) {
                    inMemoryBboxPolylineCache[key] = diskLoaded.toRoadPolylines()
                }
                if (tripId > 0L) {
                    saveTripRoadSegments(tripId, diskLoaded)
                }
                return diskLoaded
            }
        }
        val tripLoaded = if (tripId > 0L) loadTripRoadSegments(tripId) else emptyList()
        if (tripLoaded.isNotEmpty() && bbox != null) {
            val key = buildRoundedBboxCacheKey(bbox)
            inMemoryBboxRoadCache[key] = tripLoaded
            val polys = tripLoaded.toRoadPolylines()
            inMemoryBboxPolylineCache[key] = polys
            writeBboxPolylineCacheToDir(bboxCacheDir, key, polys)
        }
        return tripLoaded
    }

    fun saveCachedSurroundingRoads(
        tripId: Long,
        bbox: RouteBoundingBox?,
        segments: List<OsmRoadSegment>
    ) {
        if (segments.isEmpty()) {
            if (bbox != null) {
                val key = buildRoundedBboxCacheKey(bbox)
                inMemoryBboxRoadCache.remove(key)
                inMemoryBboxPolylineCache.remove(key)
                writeBboxCacheToDir(bboxCacheDir, key, emptyList())
            }
            return
        }
        val snapshot = segments.toList()
        val snapshotPolys = snapshot.toRoadPolylines()
        if (bbox != null) {
            val key = buildRoundedBboxCacheKey(bbox)
            inMemoryBboxRoadCache[key] = snapshot
            if (snapshotPolys.isNotEmpty()) {
                inMemoryBboxPolylineCache[key] = snapshotPolys
                writeBboxPolylineCacheToDir(bboxCacheDir, key, snapshotPolys)
            } else {
                writeBboxCacheToDir(bboxCacheDir, key, snapshot)
            }
        }
        if (tripId > 0L) {
            saveTripRoadSegments(tripId, snapshot)
        }
    }

    private fun loadManeuvers(db: SQLiteDatabase, tripId: Long, leg: TripLeg): List<StoredManeuver> {
        val list = mutableListOf<StoredManeuver>()
        db.rawQuery(
            """
            SELECT lat, lng, turn_type, distance_meters, street_name
            FROM ${NavAtDatabaseHelper.TABLE_ROUTE_MANEUVERS}
            WHERE trip_id = ? AND leg = ?
            ORDER BY seq_index ASC
            """.trimIndent(),
            arrayOf(tripId.toString(), leg.dbValue)
        ).use { c ->
            while (c.moveToNext()) {
                val turnType = runCatching {
                    com.example.navat.TurnArrowType.valueOf(c.getString(2))
                }.getOrDefault(com.example.navat.TurnArrowType.STRAIGHT)
                list += StoredManeuver(
                    location = GeoPoint(c.getDouble(0), c.getDouble(1)),
                    turnType = turnType,
                    distanceMeters = c.getDouble(3),
                    streetName = c.getString(4)
                )
            }
        }
        return list
    }
}
