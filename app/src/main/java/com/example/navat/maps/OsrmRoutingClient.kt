package com.example.navat.maps

import com.example.navat.TurnArrowType
import org.json.JSONObject
import java.io.IOException
import java.net.HttpURLConnection
import java.net.URL
import java.util.Locale

data class OsrmManeuver(
    val location: GeoPoint,
    val turnType: TurnArrowType,
    val distanceMeters: Double,
    val streetName: String
)

data class OsrmRouteResult(
    val distanceMeters: Double,
    val durationSeconds: Double,
    val polyline: List<GeoPoint>,
    val maneuvers: List<OsrmManeuver>,
    val alternativePolylines: List<List<GeoPoint>> = emptyList()
)

/**
 * Queries the public OSRM routing API for turn-by-turn road geometry.
 */
object OsrmRoutingClient {

    private const val BASE_URL = "https://router.project-osrm.org/route/v1/driving"
    private const val USER_AGENT = "NavAT/1.0 (Android)"
    private const val CONNECT_TIMEOUT_MS = 12_000
    private const val READ_TIMEOUT_MS = 20_000

    fun buildRouteUrl(origin: GeoPoint, destination: GeoPoint): String {
        origin.requireValid("origin")
        destination.requireValid("destination")
        return String.format(
            Locale.US,
            "%s/%.6f,%.6f;%.6f,%.6f?overview=full&geometries=geojson&steps=true&alternatives=true",
            BASE_URL,
            origin.lng,
            origin.lat,
            destination.lng,
            destination.lat
        )
    }

    @Throws(IOException::class)
    fun fetchRoute(origin: GeoPoint, destination: GeoPoint): OsrmRouteResult {
        val url = buildRouteUrl(origin, destination)
        val connection = (URL(url).openConnection() as HttpURLConnection).apply {
            connectTimeout = CONNECT_TIMEOUT_MS
            readTimeout = READ_TIMEOUT_MS
            requestMethod = "GET"
            setRequestProperty("User-Agent", USER_AGENT)
            setRequestProperty("Accept", "application/json")
        }

        try {
            val code = connection.responseCode
            val stream = if (code in 200..299) connection.inputStream else connection.errorStream
            val body = stream?.bufferedReader()?.use { it.readText() }.orEmpty()
            val trimmed = body.trimStart()
            if (code !in 200..299 || !trimmed.startsWith("{")) {
                throw IOException("OSRM HTTP $code: ${trimmed.take(120)}")
            }
            return parseOsrmJson(trimmed)
        } finally {
            connection.disconnect()
        }
    }

    @Throws(IOException::class)
    fun parseOsrmJson(jsonText: String): OsrmRouteResult {
        val trimmed = jsonText.trimStart()
        if (!trimmed.startsWith("{")) {
            throw IOException("OSRM returned non-JSON response: ${trimmed.take(120)}")
        }
        val root = JSONObject(trimmed)
        val status = root.optString("code")
        if (status != "Ok") {
            val msg = root.optString("message", status)
            throw IOException("OSRM routing failed: $msg")
        }

        val routes = root.optJSONArray("routes")
        if (routes == null || routes.length() == 0) {
            throw IOException("OSRM returned no routes.")
        }

        val route = routes.getJSONObject(0)
        val totalDistance = route.optDouble("distance", 0.0)
        val totalDuration = route.optDouble("duration", 0.0)
        val polyline = parseRouteGeometry(route)

        val alternativePolylines = mutableListOf<List<GeoPoint>>()
        val maxAltRoutes = minOf(routes.length(), 3)
        for (idx in 1 until maxAltRoutes) {
            val altRoute = routes.optJSONObject(idx) ?: continue
            val altPoly = parseRouteGeometry(altRoute)
            if (altPoly.size >= 2) {
                alternativePolylines += altPoly
            }
        }

        val maneuvers = mutableListOf<OsrmManeuver>()
        val legs = route.optJSONArray("legs")
        if (legs != null) {
            for (l in 0 until legs.length()) {
                val steps = legs.getJSONObject(l).optJSONArray("steps") ?: continue
                for (s in 0 until steps.length()) {
                    val step = steps.getJSONObject(s)
                    val maneuver = step.optJSONObject("maneuver") ?: continue
                    val loc = maneuver.optJSONArray("location") ?: continue
                    val locPoint = GeoPoint(lat = loc.getDouble(1), lng = loc.getDouble(0))
                    val type = maneuver.optString("type")
                    val modifier = maneuver.optString("modifier")
                    maneuvers += OsrmManeuver(
                        location = locPoint,
                        turnType = mapOsrmManeuver(type, modifier),
                        distanceMeters = step.optDouble("distance", 0.0),
                        streetName = step.optString("name", "")
                    )
                }
            }
        }

        return OsrmRouteResult(
            distanceMeters = totalDistance,
            durationSeconds = totalDuration,
            polyline = polyline,
            maneuvers = maneuvers,
            alternativePolylines = alternativePolylines
        )
    }

    private fun parseRouteGeometry(route: JSONObject): List<GeoPoint> {
        val geometry = route.optJSONObject("geometry") ?: return emptyList()
        val coordinates = geometry.optJSONArray("coordinates") ?: return emptyList()
        val polyline = ArrayList<GeoPoint>(coordinates.length())
        for (i in 0 until coordinates.length()) {
            val coord = coordinates.getJSONArray(i)
            val lng = coord.getDouble(0)
            val lat = coord.getDouble(1)
            polyline += GeoPoint(lat = lat, lng = lng)
        }
        return polyline
    }

    fun mapOsrmManeuver(type: String, modifier: String): TurnArrowType {
        val normalizedType = type.lowercase(Locale.US)
        val normalizedModifier = modifier.lowercase(Locale.US)
        return when {
            normalizedType.contains("roundabout") || normalizedType.contains("rotary") ->
                TurnArrowType.ROUNDABOUT
            normalizedModifier == "uturn" ->
                TurnArrowType.U_TURN
            normalizedModifier.contains("left") ->
                TurnArrowType.LEFT
            normalizedModifier.contains("right") ->
                TurnArrowType.RIGHT
            else ->
                TurnArrowType.STRAIGHT
        }
    }
}
