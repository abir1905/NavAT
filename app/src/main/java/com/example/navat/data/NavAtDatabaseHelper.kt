package com.example.navat.data

import android.content.Context
import android.database.sqlite.SQLiteDatabase
import android.database.sqlite.SQLiteOpenHelper

/**
 * Local SQLite database storing offline round trips, cyan route polylines,
 * turn maneuvers, and the 500-meter buffer of OpenStreetMap street/service road segments.
 */
class NavAtDatabaseHelper(context: Context) : SQLiteOpenHelper(
    context.applicationContext,
    DATABASE_NAME,
    null,
    DATABASE_VERSION
) {
    companion object {
        const val DATABASE_NAME = "navat_offline.db"
        const val DATABASE_VERSION = 2

        const val TABLE_TRIPS = "trips"
        const val TABLE_ROUTE_POINTS = "route_points"
        const val TABLE_ROUTE_MANEUVERS = "route_maneuvers"
        const val TABLE_ROAD_SEGMENTS = "road_segments"
    }

    override fun onConfigure(db: SQLiteDatabase) {
        super.onConfigure(db)
        db.setForeignKeyConstraintsEnabled(true)
    }

    override fun onCreate(db: SQLiteDatabase) {
        db.execSQL(
            """
            CREATE TABLE $TABLE_TRIPS (
                id INTEGER PRIMARY KEY AUTOINCREMENT,
                destination_name TEXT NOT NULL,
                shared_url TEXT NOT NULL,
                home_lat REAL NOT NULL,
                home_lng REAL NOT NULL,
                dest_lat REAL NOT NULL,
                dest_lng REAL NOT NULL,
                outbound_distance_m REAL NOT NULL,
                return_distance_m REAL NOT NULL,
                duration_seconds REAL NOT NULL DEFAULT 0,
                buffer_meters INTEGER NOT NULL,
                created_at_ms INTEGER NOT NULL
            )
            """.trimIndent()
        )

        db.execSQL(
            """
            CREATE TABLE $TABLE_ROUTE_POINTS (
                id INTEGER PRIMARY KEY AUTOINCREMENT,
                trip_id INTEGER NOT NULL REFERENCES $TABLE_TRIPS(id) ON DELETE CASCADE,
                leg TEXT NOT NULL,
                seq_index INTEGER NOT NULL,
                lat REAL NOT NULL,
                lng REAL NOT NULL
            )
            """.trimIndent()
        )
        db.execSQL(
            "CREATE INDEX idx_route_points_trip_leg ON $TABLE_ROUTE_POINTS(trip_id, leg, seq_index)"
        )

        db.execSQL(
            """
            CREATE TABLE $TABLE_ROUTE_MANEUVERS (
                id INTEGER PRIMARY KEY AUTOINCREMENT,
                trip_id INTEGER NOT NULL REFERENCES $TABLE_TRIPS(id) ON DELETE CASCADE,
                leg TEXT NOT NULL,
                seq_index INTEGER NOT NULL,
                lat REAL NOT NULL,
                lng REAL NOT NULL,
                turn_type TEXT NOT NULL,
                distance_meters REAL NOT NULL,
                street_name TEXT NOT NULL
            )
            """.trimIndent()
        )
        db.execSQL(
            "CREATE INDEX idx_route_maneuvers_trip_leg ON $TABLE_ROUTE_MANEUVERS(trip_id, leg, seq_index)"
        )

        db.execSQL(
            """
            CREATE TABLE $TABLE_ROAD_SEGMENTS (
                id INTEGER PRIMARY KEY AUTOINCREMENT,
                trip_id INTEGER NOT NULL REFERENCES $TABLE_TRIPS(id) ON DELETE CASCADE,
                osm_way_id INTEGER NOT NULL,
                highway_type TEXT NOT NULL,
                start_lat REAL NOT NULL,
                start_lng REAL NOT NULL,
                end_lat REAL NOT NULL,
                end_lng REAL NOT NULL,
                min_lat REAL NOT NULL,
                max_lat REAL NOT NULL,
                min_lng REAL NOT NULL,
                max_lng REAL NOT NULL
            )
            """.trimIndent()
        )
        db.execSQL(
            "CREATE INDEX idx_road_segments_bbox ON $TABLE_ROAD_SEGMENTS(trip_id, min_lat, max_lat, min_lng, max_lng)"
        )
    }

    override fun onUpgrade(db: SQLiteDatabase, oldVersion: Int, newVersion: Int) {
        if (oldVersion < 2) {
            db.execSQL("ALTER TABLE $TABLE_TRIPS ADD COLUMN duration_seconds REAL NOT NULL DEFAULT 0")
            return
        }
        db.execSQL("DROP TABLE IF EXISTS $TABLE_ROAD_SEGMENTS")
        db.execSQL("DROP TABLE IF EXISTS $TABLE_ROUTE_MANEUVERS")
        db.execSQL("DROP TABLE IF EXISTS $TABLE_ROUTE_POINTS")
        db.execSQL("DROP TABLE IF EXISTS $TABLE_TRIPS")
        onCreate(db)
    }
}
