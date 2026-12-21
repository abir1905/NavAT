package com.example.navat.maps

import okhttp3.FormBody
import okhttp3.OkHttpClient
import okhttp3.Request
import org.json.JSONObject
import java.io.IOException
import java.util.Locale
import java.util.concurrent.TimeUnit
import kotlin.math.asin
import kotlin.math.cos
import kotlin.math.pow
import kotlin.math.sin
import kotlin.math.sqrt

/**
 * A single OSM road segment stored for offline map rendering.
 */
data class OsmRoadSegment(
    val osmWayId: Long,
    val highwayType: String,
    val startLat: Double,
    val startLng: Double,
    val endLat: Double,
    val endLng: Double
)

/**
 * Fetches OpenStreetMap road geometries (including service roads) within a corridor buffer
 * along the outbound and return route polylines using the Overpass API.
 */
object OverpassRoadClient {

    private val OVERPASS_ENDPOINTS = listOf(
        "https://overpass-api.de/api/interpreter",
        "https://overpass.kumi.systems/api/interpreter"
    )

    private const val USER_AGENT = "NavAT-AvenisHUD/1.0"
    private const val DEFAULT_BUFFER_METERS = 400
    private const val MIN_DOWNSAMPLE_SPACING_METERS = 250.0
    private const val MAX_QUERY_COORDINATES = 119 // Strictly under 120 points
    private const val EARTH_RADIUS_METERS = 6_371_000.0

    private const val HIGHWAY_FILTER =
        "motorway|trunk|primary|secondary|tertiary|unclassified|residential|service"

    private val paragraphRegex = Regex("""<p[^>]*>(.*?)</p>""", setOf(RegexOption.DOT_MATCHES_ALL, RegexOption.IGNORE_CASE))
    private val htmlTagRegex = Regex("""<[^>]+>""")
    private val multiSpaceRegex = Regex("""\s+""")

    private val httpClient: OkHttpClient by lazy {
        OkHttpClient.Builder()
            .connectTimeout(15, TimeUnit.SECONDS)
            .readTimeout(35, TimeUnit.SECONDS)
            .writeTimeout(15, TimeUnit.SECONDS)
            .build()
    }

    /**
     * Downsamples the combined outbound + return polylines so consecutive points are at least
     * [minSpacingMeters] (default 250 m) apart while keeping total points strictly under 120.
     */
    fun sampleCorridorPoints(
        polylines: List<List<GeoPoint>>,
        minSpacingMeters: Double = MIN_DOWNSAMPLE_SPACING_METERS,
        maxPoints: Int = MAX_QUERY_COORDINATES
    ): List<GeoPoint> {
        val rawCombined = polylines.flatten().filter { it.isValid() }
        if (rawCombined.isEmpty()) return emptyList()

        val spaced = mutableListOf<GeoPoint>()
        var lastKept = rawCombined.first()
        spaced += lastKept

        for (i in 1 until rawCombined.size) {
            val candidate = rawCombined[i]
            if (haversineMeters(lastKept, candidate) >= minSpacingMeters) {
                // Skip near-duplicates when the return leg retraces the outbound leg
                val nearExisting = spaced.any { haversineMeters(it, candidate) < minSpacingMeters * 0.6 }
                if (!nearExisting) {
                    spaced += candidate
                    lastKept = candidate
                }
            }
        }

        val lastPoint = rawCombined.last()
        if (haversineMeters(lastKept, lastPoint) >= minSpacingMeters) {
            spaced += lastPoint
        }

        if (spaced.size <= maxPoints) {
            return spaced
        }

        // Thin uniformly when a very long trip produces >= 120 points at 250 m spacing,
        // preserving >= 250 m spacing and capping strictly under 120 points.
        val thinned = ArrayList<GeoPoint>(maxPoints)
        val stride = (spaced.size.toDouble() / (maxPoints - 1)).coerceAtLeast(1.0)
        var cursor = 0.0
        while (cursor < spaced.size && thinned.size < maxPoints - 1) {
            val candidate = spaced[cursor.toInt()]
            if (thinned.isEmpty() || haversineMeters(thinned.last(), candidate) >= minSpacingMeters) {
                thinned += candidate
            }
            cursor += stride
        }
        val tail = spaced.last()
        if (thinned.size < maxPoints && (thinned.isEmpty() || haversineMeters(thinned.last(), tail) >= minSpacingMeters)) {
            thinned += tail
        }
        return thinned
    }

    /**
     * Builds the strict Overpass QL `around` query with coordinates rounded to 5 decimal places.
     */
    fun buildOverpassAroundQuery(
        points: List<GeoPoint>,
        bufferMeters: Int = DEFAULT_BUFFER_METERS
    ): String {
        val validPoints = points.filter { it.isValid() }.take(MAX_QUERY_COORDINATES)
        if (validPoints.isEmpty()) {
            throw IllegalArgumentException("Cannot build Overpass query without valid coordinates.")
        }
        val coordList = validPoints.joinToString(",") { point ->
            String.format(Locale.US, "%.5f,%.5f", point.lat, point.lng)
        }
        return "[out:json][timeout:25];way[\"highway\"~\"$HIGHWAY_FILTER\"](around:$bufferMeters,$coordList);out body;>;out skel qt;"
    }

    /**
     * Downloads and deduplicates OSM road segments around [polylines] using proper form-encoded
     * OkHttp POST requests, trying the backup mirror if the primary server returns XHTML/XML or fails.
     *
     * @param onChunkProgress Optional progress callback reporting `(completedChunks, totalChunks)`
     *   where `completedChunks` is the number of endpoint attempts made (`1..OVERPASS_ENDPOINTS.size`)
     *   and `totalChunks` is `OVERPASS_ENDPOINTS.size`.
     */
    @Throws(IOException::class)
    fun fetchCorridorStreets(
        polylines: List<List<GeoPoint>>,
        bufferMeters: Int = DEFAULT_BUFFER_METERS,
        onChunkProgress: ((completedChunks: Int, totalChunks: Int) -> Unit)? = null
    ): List<OsmRoadSegment> {
        val anchors = sampleCorridorPoints(polylines)
        if (anchors.isEmpty()) return emptyList()

        val query = buildOverpassAroundQuery(anchors, bufferMeters)
        val seenWayIds = HashSet<Long>()
        var lastError: IOException? = null

        for ((index, endpoint) in OVERPASS_ENDPOINTS.withIndex()) {
            try {
                val jsonBody = executeOverpassFormPost(endpoint, query)
                val parsed = parseOverpassWays(jsonBody, seenWayIds)
                onChunkProgress?.invoke(index + 1, OVERPASS_ENDPOINTS.size)
                return parsed
            } catch (e: IOException) {
                lastError = e
            }
        }

        throw lastError ?: IOException("Overpass API failed on both primary and backup servers.")
    }

    @Throws(IOException::class)
    private fun executeOverpassFormPost(endpoint: String, query: String): String {
        val formBody = FormBody.Builder()
            .add("data", query)
            .build()

        val request = Request.Builder()
            .url(endpoint)
            .header("User-Agent", USER_AGENT)
            .header("Accept", "application/json")
            .post(formBody)
            .build()

        httpClient.newCall(request).execute().use { response ->
            val body = response.body.string()
            val trimmed = body.trimStart()
            if (!response.isSuccessful || !trimmed.startsWith("{")) {
                val detail = if (trimmed.startsWith("<")) {
                    extractHtmlErrorText(trimmed)
                } else {
                    trimmed.take(120)
                }
                throw IOException("Overpass HTTP ${response.code}: $detail")
            }
            return trimmed
        }
    }

    /**
     * Extracts human-readable error text from `<p>` tags when Overpass returns XHTML/XML.
     */
    fun extractHtmlErrorText(xmlOrHtml: String): String {
        val paragraphs = paragraphRegex.findAll(xmlOrHtml)
            .map { match ->
                match.groupValues[1]
                    .replace(htmlTagRegex, " ")
                    .replace("&amp;", "&")
                    .replace("&lt;", "<")
                    .replace("&gt;", ">")
                    .replace("&quot;", "\"")
                    .replace("&#39;", "'")
                    .replace(multiSpaceRegex, " ")
                    .trim()
            }
            .filter { it.isNotEmpty() }
            .toList()

        if (paragraphs.isNotEmpty()) {
            return paragraphs.joinToString(" | ").take(240)
        }

        return xmlOrHtml
            .replace(htmlTagRegex, " ")
            .replace(multiSpaceRegex, " ")
            .trim()
            .take(120)
    }

    /**
     * Parses Overpass `out body;>;out skel qt;` (nodes + ways) or `out geom;` JSON
     * into [OsmRoadSegment]s, skipping duplicate [seenWayIds].
     */
    @Throws(IOException::class)
    fun parseOverpassWays(
        jsonText: String,
        seenWayIds: MutableSet<Long> = HashSet()
    ): List<OsmRoadSegment> {
        val trimmed = jsonText.trimStart()
        if (!trimmed.startsWith("{")) {
            val detail = if (trimmed.startsWith("<")) {
                extractHtmlErrorText(trimmed)
            } else {
                trimmed.take(120)
            }
            throw IOException("Overpass returned non-JSON response: $detail")
        }

        val root = JSONObject(trimmed)
        val remark = root.optString("remark", "")
        val elements = root.optJSONArray("elements")
        if ((elements == null || elements.length() == 0) && remark.isNotBlank()) {
            throw IOException("Overpass error: ${remark.take(120)}")
        }
        if (elements == null) return emptyList()

        // First pass: index all nodes from `>;out skel qt;`
        val nodeMap = HashMap<Long, GeoPoint>(elements.length())
        for (i in 0 until elements.length()) {
            val el = elements.getJSONObject(i)
            if (el.optString("type") == "node") {
                val nodeId = el.optLong("id", -1L)
                if (nodeId > 0L && el.has("lat") && el.has("lon")) {
                    nodeMap[nodeId] = GeoPoint(el.getDouble("lat"), el.getDouble("lon"))
                }
            }
        }

        // Second pass: convert ways to line segments using nodeMap or inline geometry
        val segments = ArrayList<OsmRoadSegment>(elements.length() * 2)
        for (i in 0 until elements.length()) {
            val el = elements.getJSONObject(i)
            if (el.optString("type") != "way") continue

            val wayId = el.optLong("id", -1L)
            if (wayId <= 0L || !seenWayIds.add(wayId)) continue

            val tags = el.optJSONObject("tags")
            val highwayType = tags?.optString("highway", "road") ?: "road"

            val wayPoints = mutableListOf<GeoPoint>()
            val nodesArray = el.optJSONArray("nodes")
            if (nodesArray != null && nodesArray.length() >= 2) {
                for (n in 0 until nodesArray.length()) {
                    val nodeId = nodesArray.optLong(n, -1L)
                    nodeMap[nodeId]?.let { wayPoints += it }
                }
            } else {
                val geometry = el.optJSONArray("geometry")
                if (geometry != null && geometry.length() >= 2) {
                    for (g in 0 until geometry.length()) {
                        val pt = geometry.getJSONObject(g)
                        wayPoints += GeoPoint(pt.getDouble("lat"), pt.getDouble("lon"))
                    }
                }
            }

            for (w in 1 until wayPoints.size) {
                val prev = wayPoints[w - 1]
                val curr = wayPoints[w]
                segments += OsmRoadSegment(
                    osmWayId = wayId,
                    highwayType = highwayType,
                    startLat = prev.lat,
                    startLng = prev.lng,
                    endLat = curr.lat,
                    endLng = curr.lng
                )
            }
        }

        return segments
    }

    fun haversineMeters(a: GeoPoint, b: GeoPoint): Double {
        val dLat = Math.toRadians(b.lat - a.lat)
        val dLng = Math.toRadians(b.lng - a.lng)
        val lat1 = Math.toRadians(a.lat)
        val lat2 = Math.toRadians(b.lat)
        val h = sin(dLat / 2).pow(2.0) + cos(lat1) * cos(lat2) * sin(dLng / 2).pow(2.0)
        return 2.0 * EARTH_RADIUS_METERS * asin(sqrt(h))
    }
}
