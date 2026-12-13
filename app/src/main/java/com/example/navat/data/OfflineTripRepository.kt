package com.example.navat.data

import android.content.ContentValues
import android.content.Context
import android.database.sqlite.SQLiteDatabase
import com.example.navat.FakeRouteSimulator
import com.example.navat.HardwareDisplayPreviewView
import com.example.navat.MapLine
import com.example.navat.MapPacket
import com.example.navat.TurnArrowType
import com.example.navat.maps.GeoPoint
import com.example.navat.maps.OsmRoadSegment
import com.example.navat.maps.OsrmManeuver
import com.example.navat.maps.OsrmRouteResult
import com.example.navat.maps.OsrmRoutingClient
import com.example.navat.maps.OverpassRoadClient
import com.example.navat.maps.ResolvedDestination
import com.example.navat.navigation.StoredManeuver
import kotlin.math.atan2
import kotlin.math.cos
import kotlin.math.max
import kotlin.math.min
import kotlin.math.sin

enum class TripLeg(val dbValue: String) {
    OUTBOUND("OUTBOUND"),
    RETURN("RETURN")
}

data class SavedTripSummary(
    val tripId: Long,
    val destinationName: String,
    val sharedUrl: String,
    val home: GeoPoint,
    val destination: GeoPoint,
    val outboundDistanceMeters: Double,
    val returnDistanceMeters: Double,
    val bufferMeters: Int,
    val routePointCount: Int,
    val roadSegmentCount: Int,
    val createdAtMs: Long,
    val backgroundStreetsError: String? = null
)

data class LoadedTripLegData(
    val tripId: Long,
    val leg: TripLeg,
    val destinationName: String,
    val legTarget: GeoPoint,
    val polyline: List<GeoPoint>,
    val maneuvers: List<StoredManeuver>
)

/**
 * Coordinates downloading round-trip routes (OSRM) and 500m street/service-road corridors
 * (Overpass API), persisting everything into SQLite, and querying offline map frames.
 */
class OfflineTripRepository(context: Context) {

    companion object {
        const val BUFFER_METERS = 400
        private const val EARTH_METERS_PER_LAT_DEG = 111_320.0
    }

    private val dbHelper = NavAtDatabaseHelper(context)

    fun downloadAndSaveRoundTrip(
        home: GeoPoint,
        destination: ResolvedDestination,
        onProgress: (String) -> Unit
    ): SavedTripSummary {
        home.requireValid("Home")
        destination.coordinate.requireValid("Destination")

        onProgress("Routing Home → Destination (OSRM)...")
        val outbound = OsrmRoutingClient.fetchRoute(home, destination.coordinate)

        onProgress("Routing Destination → Home (OSRM)...")
        val returnLeg = OsrmRoutingClient.fetchRoute(destination.coordinate, home)

        onProgress("Downloading 400m street & service road buffer (Overpass)...")
        var streetsError: String? = null
        val roadSegments = try {
            OverpassRoadClient.fetchCorridorStreets(
                polylines = listOf(outbound.polyline, returnLeg.polyline),
                bufferMeters = BUFFER_METERS
            )
        } catch (e: Exception) {
            streetsError = e.message ?: "Background streets unavailable"
            emptyList()
        }

        val saveMsg = if (streetsError == null) {
            "Saving ${roadSegments.size} road lines to offline SQLite database..."
        } else {
            "Route saved (background streets unavailable)..."
        }
        onProgress(saveMsg)

        return saveRoundTrip(
            destinationName = destination.name,
            sharedUrl = destination.sharedUrl,
            home = home,
            destination = destination.coordinate,
            outbound = outbound,
            returnLeg = returnLeg,
            roadSegments = roadSegments,
            backgroundStreetsError = streetsError
        )
    }

    fun saveRoundTrip(
        destinationName: String,
        sharedUrl: String,
        home: GeoPoint,
        destination: GeoPoint,
        outbound: OsrmRouteResult,
        returnLeg: OsrmRouteResult,
        roadSegments: List<OsmRoadSegment>,
        backgroundStreetsError: String? = null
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
                put("outbound_distance_m", outbound.distanceMeters)
                put("return_distance_m", returnLeg.distanceMeters)
                put("buffer_meters", BUFFER_METERS)
                put("created_at_ms", nowMs)
            }
            tripId = db.insertOrThrow(NavAtDatabaseHelper.TABLE_TRIPS, null, tripValues)

            insertRoutePoints(db, tripId, TripLeg.OUTBOUND, outbound.polyline)
            insertRoutePoints(db, tripId, TripLeg.RETURN, returnLeg.polyline)

            insertManeuvers(db, tripId, TripLeg.OUTBOUND, outbound.maneuvers)
            insertManeuvers(db, tripId, TripLeg.RETURN, returnLeg.maneuvers)

            insertRoadSegments(db, tripId, roadSegments)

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
            outboundDistanceMeters = outbound.distanceMeters,
            returnDistanceMeters = returnLeg.distanceMeters,
            bufferMeters = BUFFER_METERS,
            routePointCount = outbound.polyline.size + returnLeg.polyline.size,
            roadSegmentCount = roadSegments.size,
            createdAtMs = nowMs,
            backgroundStreetsError = backgroundStreetsError
        )
    }

    private fun insertRoutePoints(
        db: SQLiteDatabase,
        tripId: Long,
        leg: TripLeg,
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
                stmt.bindString(2, leg.dbValue)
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

    private fun insertRoadSegments(
        db: SQLiteDatabase,
        tripId: Long,
        segments: List<OsmRoadSegment>
    ) {
        val stmt = db.compileStatement(
            "INSERT INTO ${NavAtDatabaseHelper.TABLE_ROAD_SEGMENTS} " +
                "(trip_id, osm_way_id, highway_type, start_lat, start_lng, end_lat, end_lng, " +
                "min_lat, max_lat, min_lng, max_lng) VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?)"
        )
        try {
            for (seg in segments) {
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

    fun getLatestTripSummary(): SavedTripSummary? {
        val db = dbHelper.readableDatabase
        val cursor = db.rawQuery(
            """
            SELECT id, destination_name, shared_url, home_lat, home_lng, dest_lat, dest_lng,
                   outbound_distance_m, return_distance_m, buffer_meters, created_at_ms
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
                "SELECT COUNT(*) FROM ${NavAtDatabaseHelper.TABLE_ROUTE_POINTS} WHERE trip_id = ?",
                arrayOf(tripId.toString())
            )
            val roadCount = countRows(
                db,
                "SELECT COUNT(*) FROM ${NavAtDatabaseHelper.TABLE_ROAD_SEGMENTS} WHERE trip_id = ?",
                arrayOf(tripId.toString())
            )
            return SavedTripSummary(
                tripId = tripId,
                destinationName = c.getString(1),
                sharedUrl = c.getString(2),
                home = GeoPoint(c.getDouble(3), c.getDouble(4)),
                destination = GeoPoint(c.getDouble(5), c.getDouble(6)),
                outboundDistanceMeters = c.getDouble(7),
                returnDistanceMeters = c.getDouble(8),
                bufferMeters = c.getInt(9),
                routePointCount = routeCount,
                roadSegmentCount = roadCount,
                createdAtMs = c.getLong(10)
            )
        }
    }

    private fun countRows(db: SQLiteDatabase, sql: String, args: Array<String>): Int {
        db.rawQuery(sql, args).use { c ->
            return if (c.moveToFirst()) c.getInt(0) else 0
        }
    }

    /**
     * Reads the saved route leg and surrounding 500m SQLite road segments completely offline
     * and projects them into a 240 x 320 [MapPacket] centered on the rider's progress along the leg.
     */
    fun buildOfflinePreviewPacket(
        tripId: Long,
        leg: TripLeg,
        progressFraction: Float = 0.08f
    ): MapPacket? {
        val db = dbHelper.readableDatabase
        val points = loadRoutePoints(db, tripId, leg)
        if (points.size < 2) return null

        val clampedProgress = progressFraction.coerceIn(0f, 0.96f)
        val anchorIdx = (clampedProgress * (points.size - 2)).toInt().coerceIn(0, points.size - 2)
        val rider = points[anchorIdx]
        val ahead = points[(anchorIdx + 1).coerceAtMost(points.size - 1)]

        val metersPerLngDeg = EARTH_METERS_PER_LAT_DEG * cos(Math.toRadians(rider.lat)).coerceAtLeast(0.1)
        val dx = (ahead.lng - rider.lng) * metersPerLngDeg
        val dy = (ahead.lat - rider.lat) * EARTH_METERS_PER_LAT_DEG
        val headingRad = atan2(dy, dx)

        val latPad = 550.0 / EARTH_METERS_PER_LAT_DEG
        val lngPad = 550.0 / metersPerLngDeg
        val nearbyStreets = loadRoadSegmentsInBounds(
            db = db,
            tripId = tripId,
            minLat = rider.lat - latPad,
            maxLat = rider.lat + latPad,
            minLng = rider.lng - lngPad,
            maxLng = rider.lng + lngPad
        )

        val greyLines = nearbyStreets.map { seg ->
            val p1 = projectToScreen(seg.startLat, seg.startLng, rider, headingRad, metersPerLngDeg)
            val p2 = projectToScreen(seg.endLat, seg.endLng, rider, headingRad, metersPerLngDeg)
            MapLine(p1.first, p1.second, p2.first, p2.second)
        }

        val windowStart = (anchorIdx - 6).coerceAtLeast(0)
        val windowEnd = (anchorIdx + 60).coerceAtMost(points.size - 1)
        val cyanLines = mutableListOf<MapLine>()
        for (i in windowStart until windowEnd) {
            val a = points[i]
            val b = points[i + 1]
            val p1 = projectToScreen(a.lat, a.lng, rider, headingRad, metersPerLngDeg)
            val p2 = projectToScreen(b.lat, b.lng, rider, headingRad, metersPerLngDeg)
            cyanLines += MapLine(p1.first, p1.second, p2.first, p2.second)
        }

        var remainingMeters = 0.0
        for (i in anchorIdx until points.size - 1) {
            remainingMeters += OverpassRoadClient.haversineMeters(points[i], points[i + 1])
        }

        val nextManeuver = findNextManeuver(db, tripId, leg, rider)
        return MapPacket(
            currentSpeedKmh = 36,
            distanceToNextTurnMeters = nextManeuver.first.coerceAtLeast(10),
            totalRemainingDistanceKm = (remainingMeters / 1000.0).toFloat().coerceAtLeast(0.1f),
            turnArrowType = nextManeuver.second,
            backgroundStreetLines = greyLines,
            activeRouteLines = cyanLines
        )
    }

    private fun loadRoutePoints(db: SQLiteDatabase, tripId: Long, leg: TripLeg): List<GeoPoint> {
        val points = mutableListOf<GeoPoint>()
        db.rawQuery(
            """
            SELECT lat, lng FROM ${NavAtDatabaseHelper.TABLE_ROUTE_POINTS}
            WHERE trip_id = ? AND leg = ?
            ORDER BY seq_index ASC
            """.trimIndent(),
            arrayOf(tripId.toString(), leg.dbValue)
        ).use { c ->
            while (c.moveToNext()) {
                points += GeoPoint(c.getDouble(0), c.getDouble(1))
            }
        }
        return points
    }

    private fun loadRoadSegmentsInBounds(
        db: SQLiteDatabase,
        tripId: Long,
        minLat: Double,
        maxLat: Double,
        minLng: Double,
        maxLng: Double
    ): List<OsmRoadSegment> {
        val result = mutableListOf<OsmRoadSegment>()
        db.rawQuery(
            """
            SELECT osm_way_id, highway_type, start_lat, start_lng, end_lat, end_lng
            FROM ${NavAtDatabaseHelper.TABLE_ROAD_SEGMENTS}
            WHERE trip_id = ?
              AND max_lat >= ? AND min_lat <= ?
              AND max_lng >= ? AND min_lng <= ?
            """.trimIndent(),
            arrayOf(
                tripId.toString(),
                minLat.toString(),
                maxLat.toString(),
                minLng.toString(),
                maxLng.toString()
            )
        ).use { c ->
            while (c.moveToNext()) {
                result += OsmRoadSegment(
                    osmWayId = c.getLong(0),
                    highwayType = c.getString(1),
                    startLat = c.getDouble(2),
                    startLng = c.getDouble(3),
                    endLat = c.getDouble(4),
                    endLng = c.getDouble(5)
                )
            }
        }
        return result
    }

    private fun findNextManeuver(
        db: SQLiteDatabase,
        tripId: Long,
        leg: TripLeg,
        rider: GeoPoint
    ): Pair<Int, TurnArrowType> {
        db.rawQuery(
            """
            SELECT lat, lng, turn_type FROM ${NavAtDatabaseHelper.TABLE_ROUTE_MANEUVERS}
            WHERE trip_id = ? AND leg = ? AND seq_index > 0
            ORDER BY seq_index ASC
            """.trimIndent(),
            arrayOf(tripId.toString(), leg.dbValue)
        ).use { c ->
            var bestDist = Double.MAX_VALUE
            var bestType = TurnArrowType.STRAIGHT
            while (c.moveToNext()) {
                val pt = GeoPoint(c.getDouble(0), c.getDouble(1))
                val dist = OverpassRoadClient.haversineMeters(rider, pt)
                if (dist in 15.0..bestDist) {
                    bestDist = dist
                    bestType = runCatching { TurnArrowType.valueOf(c.getString(2)) }
                        .getOrDefault(TurnArrowType.STRAIGHT)
                }
            }
            return (if (bestDist == Double.MAX_VALUE) 250 else bestDist.toInt()) to bestType
        }
    }

    private fun projectToScreen(
        lat: Double,
        lng: Double,
        rider: GeoPoint,
        headingRad: Double,
        metersPerLngDeg: Double
    ): Pair<Float, Float> {
        val dx = (lng - rider.lng) * metersPerLngDeg
        val dy = (lat - rider.lat) * EARTH_METERS_PER_LAT_DEG

        val sinH = sin(headingRad)
        val cosH = cos(headingRad)
        val forward = dx * cosH + dy * sinH
        val right = dx * sinH - dy * cosH

        val sx = HardwareDisplayPreviewView.RIDER_ANCHOR_X_PX + (right * FakeRouteSimulator.PIXELS_PER_METER).toFloat()
        val sy = HardwareDisplayPreviewView.RIDER_ANCHOR_Y_PX - (forward * FakeRouteSimulator.PIXELS_PER_METER).toFloat()
        return sx to sy
    }

    /**
     * Loads the saved route polyline and maneuvers for [tripId] + [leg] from local SQLite.
     */
    fun loadTripLegForNavigation(tripId: Long, leg: TripLeg): LoadedTripLegData? {
        val db = dbHelper.readableDatabase
        var destName = "Destination"
        var targetPoint: GeoPoint? = null

        db.rawQuery(
            """
            SELECT destination_name, home_lat, home_lng, dest_lat, dest_lng
            FROM ${NavAtDatabaseHelper.TABLE_TRIPS}
            WHERE id = ?
            LIMIT 1
            """.trimIndent(),
            arrayOf(tripId.toString())
        ).use { c ->
            if (!c.moveToFirst()) return null
            destName = c.getString(0)
            targetPoint = if (leg == TripLeg.OUTBOUND) {
                GeoPoint(c.getDouble(3), c.getDouble(4))
            } else {
                GeoPoint(c.getDouble(1), c.getDouble(2))
            }
        }

        val target = targetPoint ?: return null
        val polyline = loadRoutePoints(db, tripId, leg)
        if (polyline.size < 2) return null
        val maneuvers = loadManeuvers(db, tripId, leg)

        return LoadedTripLegData(
            tripId = tripId,
            leg = leg,
            destinationName = destName,
            legTarget = target,
            polyline = polyline,
            maneuvers = maneuvers
        )
    }

    /**
     * Queries local SQLite for all saved street & service-road segments intersecting a square
     * window of [radiusMeters] around [center].
     */
    fun queryNearbyRoadSegments(
        tripId: Long,
        center: GeoPoint,
        radiusMeters: Double = 300.0
    ): List<OsmRoadSegment> {
        val db = dbHelper.readableDatabase
        val metersPerLngDeg = EARTH_METERS_PER_LAT_DEG * cos(Math.toRadians(center.lat)).coerceAtLeast(0.1)
        val latPad = radiusMeters / EARTH_METERS_PER_LAT_DEG
        val lngPad = radiusMeters / metersPerLngDeg
        return loadRoadSegmentsInBounds(
            db = db,
            tripId = tripId,
            minLat = center.lat - latPad,
            maxLat = center.lat + latPad,
            minLng = center.lng - lngPad,
            maxLng = center.lng + lngPad
        )
    }

    /**
     * Replaces the active leg's route polyline and maneuvers in SQLite after a silent online reroute.
     */
    fun replaceRouteLeg(tripId: Long, leg: TripLeg, newRoute: OsrmRouteResult) {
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
            insertRoutePoints(db, tripId, leg, newRoute.polyline)
            insertManeuvers(db, tripId, leg, newRoute.maneuvers)
            db.setTransactionSuccessful()
        } finally {
            db.endTransaction()
        }
    }

    private fun loadManeuvers(db: SQLiteDatabase, tripId: Long, leg: TripLeg): List<StoredManeuver> {
        val maneuvers = mutableListOf<StoredManeuver>()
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
                val turn = runCatching { TurnArrowType.valueOf(c.getString(2)) }
                    .getOrDefault(TurnArrowType.STRAIGHT)
                maneuvers += StoredManeuver(
                    location = GeoPoint(c.getDouble(0), c.getDouble(1)),
                    turnType = turn,
                    distanceMeters = c.getDouble(3),
                    streetName = c.getString(4)
                )
            }
        }
        return maneuvers
    }
}
