package com.example.navat.maps

import okhttp3.OkHttpClient
import okhttp3.Request
import org.json.JSONArray
import org.json.JSONObject
import java.io.IOException
import java.net.URLEncoder
import java.nio.charset.StandardCharsets
import java.util.concurrent.TimeUnit

data class PlaceSearchResult(
    val title: String,
    val subtitle: String,
    val lat: Double,
    val lng: Double
) {
    fun toGeoPoint(): GeoPoint = GeoPoint(lat, lng)
}

/**
 * Geocoding helper backed by OpenStreetMap Nominatim with forced JSON output
 * and a custom User-Agent header.
 */
object NominatimClient {

    private const val BASE_URL = "https://nominatim.openstreetmap.org/search"
    private const val USER_AGENT = "NavAT-AvenisHUD/1.0"

    private val httpClient: OkHttpClient by lazy {
        OkHttpClient.Builder()
            .connectTimeout(10, TimeUnit.SECONDS)
            .readTimeout(12, TimeUnit.SECONDS)
            .build()
    }

    fun buildSearchUrl(query: String, limit: Int = 1): String {
        val encoded = URLEncoder.encode(query.trim(), StandardCharsets.UTF_8.name())
        return "$BASE_URL?q=$encoded&format=json&limit=$limit"
    }

    @Throws(IOException::class)
    fun geocode(query: String): GeoPoint? {
        return searchPlaces(query, limit = 1).firstOrNull()?.toGeoPoint()
    }

    @Throws(IOException::class)
    fun searchPlaces(query: String, limit: Int = 6): List<PlaceSearchResult> {
        if (query.isBlank()) return emptyList()
        val url = buildSearchUrl(query, limit)
        val request = Request.Builder()
            .url(url)
            .header("User-Agent", USER_AGENT)
            .header("Accept", "application/json")
            .get()
            .build()

        httpClient.newCall(request).execute().use { response ->
            val body = response.body.string()
            return parseNominatimResults(response.code, body)
        }
    }

    @Throws(IOException::class)
    fun parseNominatimJson(statusCode: Int, body: String): GeoPoint? {
        return parseNominatimResults(statusCode, body).firstOrNull()?.toGeoPoint()
    }

    @Throws(IOException::class)
    fun parseNominatimResults(statusCode: Int, body: String): List<PlaceSearchResult> {
        val trimmed = body.trimStart()
        val isSuccessful = statusCode in 200..299
        if (!isSuccessful || (!trimmed.startsWith("[") && !trimmed.startsWith("{"))) {
            throw IOException("Nominatim HTTP $statusCode: ${trimmed.take(120)}")
        }

        if (trimmed.startsWith("{")) {
            val obj = JSONObject(trimmed)
            val err = obj.optString("error", "Unexpected response")
            throw IOException("Nominatim HTTP $statusCode: ${err.take(120)}")
        }

        val array = JSONArray(trimmed)
        val results = ArrayList<PlaceSearchResult>(array.length())
        for (i in 0 until array.length()) {
            val item = array.getJSONObject(i)
            val lat = item.optString("lat").toDoubleOrNull() ?: continue
            val lng = item.optString("lon").toDoubleOrNull() ?: continue
            val point = GeoPoint(lat, lng)
            if (!point.isValid()) continue

            val displayName = item.optString("display_name", "").trim()
            val explicitName = item.optString("name", "").trim()
            val parts = displayName.split(",").map { it.trim() }.filter { it.isNotEmpty() }
            val title = explicitName.ifEmpty { parts.firstOrNull() ?: "Pinned Location" }
            val subtitle = parts.drop(1).take(3).joinToString(", ")

            results += PlaceSearchResult(
                title = title,
                subtitle = subtitle,
                lat = lat,
                lng = lng
            )
        }
        return results
    }
}
