package com.example.navat.maps

import okhttp3.OkHttpClient
import okhttp3.Request
import org.json.JSONObject
import java.io.IOException
import java.net.URLEncoder
import java.nio.charset.StandardCharsets
import java.util.concurrent.TimeUnit

/**
 * Searches OpenStreetMap places via Komoot Photon (`photon.komoot.io`) and falls back
 * to Nominatim if Photon returns no results or fails.
 */
object OsmPlaceSearchClient {

    private const val PHOTON_BASE_URL = "https://photon.komoot.io/api/"
    private const val USER_AGENT = "NavAT-AvenisHUD/1.0"
    private const val DEFAULT_LIMIT = 6

    private val httpClient: OkHttpClient by lazy {
        OkHttpClient.Builder()
            .connectTimeout(10, TimeUnit.SECONDS)
            .readTimeout(12, TimeUnit.SECONDS)
            .build()
    }

    fun buildPhotonUrl(query: String, limit: Int = DEFAULT_LIMIT): String {
        val encoded = URLEncoder.encode(query.trim(), StandardCharsets.UTF_8.name())
        return "$PHOTON_BASE_URL?q=$encoded&limit=$limit"
    }

    /**
     * Queries Photon first, falling back to Nominatim if Photon fails or returns zero results.
     */
    @Throws(IOException::class)
    fun search(query: String, limit: Int = DEFAULT_LIMIT): List<PlaceSearchResult> {
        val cleanQuery = query.trim()
        if (cleanQuery.length < 2) return emptyList()

        val photonResults = try {
            queryPhoton(cleanQuery, limit)
        } catch (_: IOException) {
            emptyList()
        }

        if (photonResults.isNotEmpty()) {
            return photonResults
        }

        return NominatimClient.searchPlaces(cleanQuery, limit)
    }

    @Throws(IOException::class)
    private fun queryPhoton(query: String, limit: Int): List<PlaceSearchResult> {
        val url = buildPhotonUrl(query, limit)
        val request = Request.Builder()
            .url(url)
            .header("User-Agent", USER_AGENT)
            .header("Accept", "application/json")
            .get()
            .build()

        httpClient.newCall(request).execute().use { response ->
            val body = response.body.string()
            return parsePhotonGeoJson(response.code, body)
        }
    }

    @Throws(IOException::class)
    fun parsePhotonGeoJson(statusCode: Int, body: String): List<PlaceSearchResult> {
        val trimmed = body.trimStart()
        if (statusCode !in 200..299 || !trimmed.startsWith("{")) {
            throw IOException("Photon HTTP $statusCode: ${trimmed.take(120)}")
        }

        val root = JSONObject(trimmed)
        val features = root.optJSONArray("features") ?: return emptyList()
        val results = ArrayList<PlaceSearchResult>(features.length())

        for (i in 0 until features.length()) {
            val feature = features.getJSONObject(i)
            val geometry = feature.optJSONObject("geometry") ?: continue
            val coords = geometry.optJSONArray("coordinates") ?: continue
            if (coords.length() < 2) continue

            // GeoJSON coordinates are [lon, lat]
            val lng = coords.optDouble(0, Double.NaN)
            val lat = coords.optDouble(1, Double.NaN)
            val point = GeoPoint(lat, lng)
            if (!point.isValid()) continue

            val props = feature.optJSONObject("properties")
            val name = props?.optString("name", "")?.trim().orEmpty()
            val street = props?.optString("street", "")?.trim().orEmpty()
            val city = props?.optString("city", "")?.trim().orEmpty()
                .ifEmpty { props?.optString("town", "")?.trim().orEmpty() }
                .ifEmpty { props?.optString("village", "")?.trim().orEmpty() }
                .ifEmpty { props?.optString("county", "")?.trim().orEmpty() }
            val state = props?.optString("state", "")?.trim().orEmpty()
            val country = props?.optString("country", "")?.trim().orEmpty()

            val title = name.ifEmpty { street }.ifEmpty { city }.ifEmpty { "Selected Place" }
            val subtitleParts = listOf(street, city, state, country)
                .filter { it.isNotEmpty() && it != title }
                .distinct()
            val subtitle = subtitleParts.joinToString(", ")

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
