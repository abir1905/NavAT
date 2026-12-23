package com.example.navat.maps

import android.util.Log
import com.example.navat.BuildConfig
import com.example.navat.navigation.HeadingFusionEngine
import com.example.navat.navigation.RoadPolyline
import com.example.navat.navigation.RouteBoundingBox
import com.example.navat.navigation.toOsmSegments
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import org.json.JSONObject
import java.io.IOException
import java.io.InterruptedIOException
import java.net.HttpURLConnection
import java.net.SocketTimeoutException
import java.net.URI
import java.net.URL
import java.net.URLEncoder
import java.net.UnknownHostException
import java.nio.charset.StandardCharsets
import java.util.Locale
import javax.net.ssl.SSLException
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
 * Fetches OpenStreetMap road geometries using `overpass.ch` (authenticated via `X-API-Key` header)
 * with a single conditional fallback to `overpass.private.coffee` on blank key, timeout, or 5xx.
 *
 * Uses the system default network (no transport binding) so Android Private DNS (`dns.google`)
 * works identically to Chrome, and serializes queries behind its own dedicated [overpassMutex]
 * + [overpassScope] so free-plan 1-parallel-query limits are respected without touching the 30 Hz HUD loop.
 */
object OverpassRoadClient {

    const val LOG_TAG = "NavAT_OVERPASS"

    const val OVERPASS_CH_ENDPOINT = "https://api.overpass.ch/v1/interpreter"
    const val OVERPASS_FALLBACK_ENDPOINT = "https://overpass.private.coffee/api/interpreter"
    val OVERPASS_ENDPOINTS = listOf(
        OVERPASS_CH_ENDPOINT,
        OVERPASS_FALLBACK_ENDPOINT
    )

    const val USER_AGENT = "NavAT-HUD/1.0 (Android)"
    const val FORM_CONTENT_TYPE = "application/x-www-form-urlencoded; charset=UTF-8"
    const val HEADER_API_KEY = "X-API-Key"
    const val CONNECT_TIMEOUT_MS = 12_000
    const val READ_TIMEOUT_MS = 30_000

    private const val DEFAULT_BUFFER_METERS = 400
    private const val MIN_DOWNSAMPLE_SPACING_METERS = 250.0
    private const val MAX_QUERY_COORDINATES = 119 // Strictly under 120 points
    private const val EARTH_RADIUS_METERS = 6_371_000.0
    private const val ERROR_SNIPPET_MAX_CHARS = 300

    private const val HIGHWAY_FILTER =
        "motorway|trunk|primary|secondary|tertiary|unclassified|residential|service"
    private const val TIGHT_HIGHWAY_FILTER =
        "^(motorway|trunk|primary|secondary|tertiary|unclassified|residential|service|living_street)$"
    private const val BBOX_EXCLUDED_HIGHWAY_FILTER =
        "^(footway|path|steps|pedestrian|cycleway|bridleway|corridor|proposed|construction|elevator|platform)$"
    const val LOCAL_TILE_HALF_SPAN_DEG = 0.0045
    const val LOCAL_TILE_OFFSET_METERS = 150.0
    private const val LOCAL_TILE_HIGHWAY_FILTER =
        "^(motorway|trunk|primary|secondary|tertiary|unclassified|residential|service|living_street|road|track|motorway_link|trunk_link|primary_link|secondary_link|tertiary_link)$"

    // Dedicated concurrency guard & scope strictly local to Overpass (never shared with HUD UDP).
    private val overpassMutex = Mutex()
    private val overpassScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)

    private val KNOWN_OVERPASS_PHRASES = listOf(
        "concurrency_limit" to "concurrency_limit",
        "quota_exceeded" to "quota_exceeded",
        "rate_limited" to "rate_limited",
        "rate limit" to "rate_limited",
        "encoding error" to "encoding error",
        "parse error" to "parse error",
        "too busy" to "too busy",
        "load too high" to "too busy",
        "runtime error" to "runtime error",
        "out of memory" to "out of memory",
        "timed out" to "timeout",
        "timeout" to "timeout"
    )

    private val ERROR_REMARK_KEYWORDS = listOf(
        "error",
        "timeout",
        "timed out",
        "memory",
        "rate",
        "quota",
        "limit",
        "busy",
        "abort",
        "killed",
        "too many"
    )

    private val paragraphRegex = Regex("""<p[^>]*>(.*?)</p>""", setOf(RegexOption.DOT_MATCHES_ALL, RegexOption.IGNORE_CASE))
    private val titleRegex = Regex("""<title[^>]*>(.*?)</title>""", setOf(RegexOption.DOT_MATCHES_ALL, RegexOption.IGNORE_CASE))
    private val htmlTagRegex = Regex("""<[^>]+>""")
    private val multiSpaceRegex = Regex("""\s+""")

    private class OverpassMirrorException(
        val httpCode: Int,
        val canFallback: Boolean,
        val shortSummary: String,
        val snippet: String,
        message: String,
        val retryAfterSeconds: Long? = null
    ) : IOException(message)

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
     * Downloads and deduplicates OSM road segments around [polylines] using serialized Overpass
     * POST requests (at most 1 concurrent query).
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
        return runBlocking {
            executeSerializedOverpassQuery(
                query = query,
                seenWayIds = seenWayIds,
                onAttemptSuccess = { attemptIndex ->
                    onChunkProgress?.invoke(attemptIndex + 1, OVERPASS_ENDPOINTS.size)
                }
            )
        }
    }

    /**
     * Builds the tight Overpass QL query for rolling live tiles around [center].
     */
    fun buildNearbyRadiusQuery(
        center: GeoPoint,
        radiusMeters: Int = DEFAULT_BUFFER_METERS
    ): String {
        center.requireValid("Live Overpass tile center")
        val coords = String.format(Locale.US, "%.5f,%.5f", center.lat, center.lng)
        return "[out:json][timeout:25];way[\"highway\"~\"$TIGHT_HIGHWAY_FILTER\"](around:$radiusMeters,$coords);out geom qt;"
    }

    /**
     * Fetches a live geographic tile (`around:400`) of surrounding streets around [center].
     */
    @Throws(IOException::class)
    fun fetchNearbyRoadsRadius(
        center: GeoPoint,
        radiusMeters: Int = DEFAULT_BUFFER_METERS
    ): List<OsmRoadSegment> {
        val query = buildNearbyRadiusQuery(center, radiusMeters)
        return runBlocking {
            executeSerializedOverpassQuery(query = query)
        }
    }

    internal data class OverpassParseStats<T>(
        val data: T,
        val rawElements: Int,
        val parsedWays: Int,
        val itemCount: Int,
        val remark: String
    )

    /** Extracts a `Retry-After` seconds hint from an Overpass error chain, if present. */
    fun extractRetryAfterSeconds(error: Throwable): Long? {
        var cur: Throwable? = error
        while (cur != null) {
            if (cur is OverpassMirrorException && cur.retryAfterSeconds != null) {
                return cur.retryAfterSeconds
            }
            cur = cur.cause
        }
        return null
    }

    /**
     * Computes a local tile fetch center anchored at [position], nudged [LOCAL_TILE_OFFSET_METERS]
     * ahead along [headingDeg] when moving above [HeadingFusionEngine.GPS_HEADING_SPEED_THRESHOLD_KMH].
     */
    fun computeLookaheadTileCenter(
        position: GeoPoint,
        speedKmh: Int,
        headingDeg: Float
    ): GeoPoint {
        position.requireValid("Local tile center")
        if (speedKmh < HeadingFusionEngine.GPS_HEADING_SPEED_THRESHOLD_KMH) {
            return position
        }
        val rad = Math.toRadians(headingDeg.toDouble())
        val dNorthMeters = LOCAL_TILE_OFFSET_METERS * cos(rad)
        val dEastMeters = LOCAL_TILE_OFFSET_METERS * sin(rad)
        val dLat = dNorthMeters / 111_320.0
        val metersPerLng = (111_320.0 * cos(Math.toRadians(position.lat))).coerceAtLeast(10_000.0)
        val dLng = dEastMeters / metersPerLng
        return GeoPoint(
            lat = (position.lat + dLat).coerceIn(-89.9, 89.9),
            lng = (position.lng + dLng).coerceIn(-179.9, 179.9)
        )
    }

    /** Builds a `+-halfSpanDeg` (`+-0.0045` deg) local tile bounding box centered on [center]. */
    fun computeLocalTileBounds(
        center: GeoPoint,
        halfSpanDeg: Double = LOCAL_TILE_HALF_SPAN_DEG
    ): RouteBoundingBox {
        center.requireValid("Local tile bbox center")
        return RouteBoundingBox(
            minLat = (center.lat - halfSpanDeg).coerceIn(-89.9, 89.9),
            minLng = (center.lng - halfSpanDeg).coerceIn(-179.9, 179.9),
            maxLat = (center.lat + halfSpanDeg).coerceIn(-89.9, 89.9),
            maxLng = (center.lng + halfSpanDeg).coerceIn(-179.9, 179.9)
        )
    }

    /**
     * Validates and formats `(south,west,north,east)` coordinates strictly in `Locale.US`
     * with 6 decimal places, ensuring `south < north`, `west < east`, and non-Null-Island bounds.
     */
    fun formatBboxCoordinates(
        minLat: Double,
        minLng: Double,
        maxLat: Double,
        maxLng: Double
    ): String {
        val south = minOf(minLat, maxLat)
        val north = maxOf(minLat, maxLat)
        val west = minOf(minLng, maxLng)
        val east = maxOf(minLng, maxLng)
        val isNullIsland =
            kotlin.math.abs(south) < 1e-6 &&
                kotlin.math.abs(north) < 1e-6 &&
                kotlin.math.abs(west) < 1e-6 &&
                kotlin.math.abs(east) < 1e-6
        require(
            south.isFinite() && west.isFinite() && north.isFinite() && east.isFinite() &&
                south < north && west < east && !isNullIsland
        ) {
            "Invalid Overpass bounding box: ($south,$west,$north,$east)"
        }
        return String.format(Locale.US, "%.6f,%.6f,%.6f,%.6f", south, west, north, east)
    }

    fun formatBboxCoordinatesOrEmpty(
        minLat: Double,
        minLng: Double,
        maxLat: Double,
        maxLng: Double
    ): String {
        return runCatching { formatBboxCoordinates(minLat, minLng, maxLat, maxLng) }
            .getOrDefault("")
    }

    /**
     * Builds an Overpass QL bounding-box query for surrounding drivable & neighborhood roads within
     * `[south, west, north, east]` for the Static Route Overview and cached route bounds.
     */
    fun buildMajorRoadsBboxQuery(
        minLat: Double,
        minLng: Double,
        maxLat: Double,
        maxLng: Double
    ): String {
        val bbox = formatBboxCoordinates(minLat, minLng, maxLat, maxLng)
        return "[out:json][timeout:25];way[\"highway\"][\"highway\"!~\"$BBOX_EXCLUDED_HIGHWAY_FILTER\"]($bbox);out geom qt;"
    }

    /**
     * Builds the high-detail local navigation tile query (`timeout:20`) over `(south,west,north,east)`.
     */
    fun buildLocalTileBboxQuery(
        minLat: Double,
        minLng: Double,
        maxLat: Double,
        maxLng: Double
    ): String {
        val bbox = formatBboxCoordinates(minLat, minLng, maxLat, maxLng)
        return "[out:json][timeout:20];way[\"highway\"~\"$LOCAL_TILE_HIGHWAY_FILTER\"]($bbox);out geom qt;"
    }

    /**
     * Suspending serialized fetch returning FULL parsed OSM [RoadPolyline]s within `[minLat, minLng, maxLat, maxLng]`.
     */
    @Throws(IOException::class)
    suspend fun fetchMajorRoadPolylinesInBoundingBoxSuspend(
        minLat: Double,
        minLng: Double,
        maxLat: Double,
        maxLng: Double
    ): List<RoadPolyline> {
        val bboxLabel = formatBboxCoordinates(minLat, minLng, maxLat, maxLng)
        val query = buildMajorRoadsBboxQuery(minLat, minLng, maxLat, maxLng)
        return executeSerializedOverpassTyped(
            query = query,
            bboxLabel = bboxLabel,
            detailedParser = { jsonBody ->
                val res = parseOverpassPolylinesWithStats(jsonBody, HashSet(), redactSecret = BuildConfig.OVERPASS_CH_API_KEY)
                OverpassParseStats(res.data, res.rawElements, res.parsedWays, res.itemCount, res.remark)
            }
        )
    }

    /**
     * Suspending serialized fetch for a ~500 m high-detail local navigation tile centered on [center].
     */
    @Throws(IOException::class)
    suspend fun fetchLocalTilePolylinesSuspend(
        center: GeoPoint,
        halfSpanDeg: Double = LOCAL_TILE_HALF_SPAN_DEG
    ): List<RoadPolyline> {
        val bounds = computeLocalTileBounds(center, halfSpanDeg)
        val bboxLabel = formatBboxCoordinates(bounds.minLat, bounds.minLng, bounds.maxLat, bounds.maxLng)
        val query = buildLocalTileBboxQuery(bounds.minLat, bounds.minLng, bounds.maxLat, bounds.maxLng)
        return executeSerializedOverpassTyped(
            query = query,
            bboxLabel = bboxLabel,
            detailedParser = { jsonBody ->
                parseOverpassPolylinesWithStats(jsonBody, HashSet(), redactSecret = BuildConfig.OVERPASS_CH_API_KEY)
            }
        )
    }

    /**
     * Suspending serialized fetch of surrounding roads within `[minLat, minLng, maxLat, maxLng]`
     * on [overpassScope] guarded by [overpassMutex] so at most one Overpass query runs at a time.
     */
    @Throws(IOException::class)
    suspend fun fetchMajorRoadsInBoundingBoxSuspend(
        minLat: Double,
        minLng: Double,
        maxLat: Double,
        maxLng: Double
    ): List<OsmRoadSegment> {
        val bboxLabel = formatBboxCoordinates(minLat, minLng, maxLat, maxLng)
        val query = buildMajorRoadsBboxQuery(minLat, minLng, maxLat, maxLng)
        return executeSerializedOverpassQuery(query = query, bboxLabel = bboxLabel)
    }

    /**
     * Synchronous wrapper for surrounding-road bounding-box fetch.
     */
    @Throws(IOException::class)
    fun fetchMajorRoadsInBoundingBox(
        minLat: Double,
        minLng: Double,
        maxLat: Double,
        maxLng: Double
    ): List<OsmRoadSegment> {
        val bboxLabel = formatBboxCoordinates(minLat, minLng, maxLat, maxLng)
        val query = buildMajorRoadsBboxQuery(minLat, minLng, maxLat, maxLng)
        return runBlocking {
            executeSerializedOverpassQuery(query = query, bboxLabel = bboxLabel)
        }
    }

    @Throws(IOException::class)
    internal suspend fun executeSerializedOverpassQuery(
        query: String,
        seenWayIds: MutableSet<Long> = HashSet(),
        apiKey: String = BuildConfig.OVERPASS_CH_API_KEY,
        primaryEndpoint: String = OVERPASS_CH_ENDPOINT,
        fallbackEndpoint: String = OVERPASS_FALLBACK_ENDPOINT,
        bboxLabel: String = "",
        onAttemptSuccess: ((Int) -> Unit)? = null,
        parser: ((String) -> List<OsmRoadSegment>)? = null
    ): List<OsmRoadSegment> {
        val detailedParser: (String) -> OverpassParseStats<List<OsmRoadSegment>> = if (parser == null) {
            { jsonBody -> parseOverpassWaysWithStats(jsonBody, seenWayIds, redactSecret = apiKey) }
        } else {
            { jsonBody ->
                val segs = parser(jsonBody)
                OverpassParseStats(
                    data = segs,
                    rawElements = segs.size,
                    parsedWays = segs.asSequence().map { it.osmWayId }.distinct().count(),
                    itemCount = segs.size,
                    remark = ""
                )
            }
        }
        return executeSerializedOverpassTyped(
            query = query,
            apiKey = apiKey,
            primaryEndpoint = primaryEndpoint,
            fallbackEndpoint = fallbackEndpoint,
            bboxLabel = bboxLabel,
            onAttemptSuccess = onAttemptSuccess,
            detailedParser = detailedParser
        )
    }

    @Throws(IOException::class)
    internal suspend fun <T> executeSerializedOverpassTyped(
        query: String,
        apiKey: String = BuildConfig.OVERPASS_CH_API_KEY,
        primaryEndpoint: String = OVERPASS_CH_ENDPOINT,
        fallbackEndpoint: String = OVERPASS_FALLBACK_ENDPOINT,
        bboxLabel: String = "",
        onAttemptSuccess: ((Int) -> Unit)? = null,
        detailedParser: (String) -> OverpassParseStats<T>
    ): T {
        return overpassScope.async {
            overpassMutex.withLock {
                executeWithConditionalFallbackTyped(
                    query = query,
                    apiKey = apiKey,
                    primaryEndpoint = primaryEndpoint,
                    fallbackEndpoint = fallbackEndpoint,
                    bboxLabel = bboxLabel,
                    onAttemptSuccess = onAttemptSuccess,
                    detailedParser = detailedParser
                )
            }
        }.await()
    }

    @Throws(IOException::class)
    internal fun executeWithConditionalFallback(
        query: String,
        apiKey: String = BuildConfig.OVERPASS_CH_API_KEY,
        primaryEndpoint: String = OVERPASS_CH_ENDPOINT,
        fallbackEndpoint: String = OVERPASS_FALLBACK_ENDPOINT,
        bboxLabel: String = "",
        onAttemptSuccess: ((Int) -> Unit)? = null,
        parser: (String) -> List<OsmRoadSegment> = { jsonBody ->
            parseOverpassWays(jsonBody, HashSet(), redactSecret = apiKey)
        }
    ): List<OsmRoadSegment> {
        return executeWithConditionalFallbackTyped(
            query = query,
            apiKey = apiKey,
            primaryEndpoint = primaryEndpoint,
            fallbackEndpoint = fallbackEndpoint,
            bboxLabel = bboxLabel,
            onAttemptSuccess = onAttemptSuccess,
            detailedParser = { jsonBody ->
                val segs = parser(jsonBody)
                OverpassParseStats(
                    data = segs,
                    rawElements = segs.size,
                    parsedWays = segs.asSequence().map { it.osmWayId }.distinct().count(),
                    itemCount = segs.size,
                    remark = ""
                )
            }
        )
    }

    @Throws(IOException::class)
    private fun <T> executeWithConditionalFallbackTyped(
        query: String,
        apiKey: String,
        primaryEndpoint: String,
        fallbackEndpoint: String,
        bboxLabel: String,
        onAttemptSuccess: ((Int) -> Unit)?,
        detailedParser: (String) -> OverpassParseStats<T>
    ): T {
        val trimmedKey = apiKey.trim()
        if (trimmedKey.isEmpty()) {
            logWarn("bbox=${bboxLabel.ifBlank { "around" }} fromCache=false host=${extractHost(primaryEndpoint)} status=-1 reason=missing_api_key_fallback")
            return executeSingleEndpointTyped(
                endpoint = fallbackEndpoint,
                query = query,
                apiKeyHeader = null,
                redactSecret = "",
                bboxLabel = bboxLabel,
                attemptIndex = 1,
                onAttemptSuccess = onAttemptSuccess,
                detailedParser = detailedParser
            )
        }

        val primaryLabel = shortMirrorLabel(primaryEndpoint)
        try {
            return executeSingleEndpointTyped(
                endpoint = primaryEndpoint,
                query = query,
                apiKeyHeader = trimmedKey,
                redactSecret = trimmedKey,
                bboxLabel = bboxLabel,
                attemptIndex = 0,
                onAttemptSuccess = onAttemptSuccess,
                detailedParser = detailedParser
            )
        } catch (primaryErr: OverpassMirrorException) {
            if (!primaryErr.canFallback) {
                throw IOException("$primaryLabel: ${primaryErr.shortSummary}", primaryErr)
            }
            val fallbackLabel = shortMirrorLabel(fallbackEndpoint)
            try {
                return executeSingleEndpointTyped(
                    endpoint = fallbackEndpoint,
                    query = query,
                    apiKeyHeader = null,
                    redactSecret = trimmedKey,
                    bboxLabel = bboxLabel,
                    attemptIndex = 1,
                    onAttemptSuccess = onAttemptSuccess,
                    detailedParser = detailedParser
                )
            } catch (fallbackErr: OverpassMirrorException) {
                throw IOException(
                    "$primaryLabel: ${primaryErr.shortSummary} | $fallbackLabel: ${fallbackErr.shortSummary}",
                    fallbackErr
                )
            } catch (fallbackIo: IOException) {
                val fallbackReason = classifyExceptionSummary(fallbackIo)
                throw IOException(
                    "$primaryLabel: ${primaryErr.shortSummary} | $fallbackLabel: $fallbackReason",
                    fallbackIo
                )
            }
        } catch (primaryIo: IOException) {
            val primaryReason = classifyExceptionSummary(primaryIo)
            val isTimeout = isTimeoutException(primaryIo)
            if (!isTimeout) {
                throw IOException("$primaryLabel: $primaryReason", primaryIo)
            }
            val fallbackLabel = shortMirrorLabel(fallbackEndpoint)
            try {
                return executeSingleEndpointTyped(
                    endpoint = fallbackEndpoint,
                    query = query,
                    apiKeyHeader = null,
                    redactSecret = trimmedKey,
                    bboxLabel = bboxLabel,
                    attemptIndex = 1,
                    onAttemptSuccess = onAttemptSuccess,
                    detailedParser = detailedParser
                )
            } catch (fallbackErr: OverpassMirrorException) {
                throw IOException(
                    "$primaryLabel: $primaryReason | $fallbackLabel: ${fallbackErr.shortSummary}",
                    fallbackErr
                )
            } catch (fallbackIo: IOException) {
                val fallbackReason = classifyExceptionSummary(fallbackIo)
                throw IOException(
                    "$primaryLabel: $primaryReason | $fallbackLabel: $fallbackReason",
                    fallbackIo
                )
            }
        }
    }

    @Throws(IOException::class)
    private fun <T> executeSingleEndpointTyped(
        endpoint: String,
        query: String,
        apiKeyHeader: String?,
        redactSecret: String,
        bboxLabel: String,
        attemptIndex: Int,
        onAttemptSuccess: ((Int) -> Unit)?,
        detailedParser: (String) -> OverpassParseStats<T>
    ): T {
        val host = extractHost(endpoint)
        val effectiveBbox = bboxLabel.ifBlank { "around" }
        val startNs = System.nanoTime()
        try {
            val jsonBody = executeOverpassFormPost(endpoint, query, host, apiKeyHeader, redactSecret, startNs)
            val parsedResult = detailedParser(jsonBody)
            val elapsedMs = (System.nanoTime() - startNs) / 1_000_000L
            val remarkLabel = if (parsedResult.remark.isBlank()) {
                "none"
            } else {
                "\"${sanitizeLogSnippet(parsedResult.remark, redactSecret)}\""
            }
            logInfo(
                "bbox=$effectiveBbox fromCache=false httpCode=200 host=$host elapsedMs=$elapsedMs " +
                    "rawElements=${parsedResult.rawElements} parsedWays=${parsedResult.parsedWays} " +
                    "finalSegments=${parsedResult.itemCount} remark=$remarkLabel"
            )
            onAttemptSuccess?.invoke(attemptIndex)
            return parsedResult.data
        } catch (e: OverpassMirrorException) {
            val elapsedMs = (System.nanoTime() - startNs) / 1_000_000L
            logWarn(
                "bbox=$effectiveBbox fromCache=false httpCode=${e.httpCode} host=$host elapsedMs=$elapsedMs " +
                    "rawElements=0 parsedWays=0 finalSegments=0 " +
                    "remark=\"${sanitizeLogSnippet(e.shortSummary, redactSecret)}\" error=${e.snippet}"
            )
            throw e
        } catch (e: IOException) {
            val elapsedMs = (System.nanoTime() - startNs) / 1_000_000L
            logWarn(
                "bbox=$effectiveBbox fromCache=false httpCode=-1 host=$host elapsedMs=$elapsedMs " +
                    "rawElements=0 parsedWays=0 finalSegments=0 " +
                    "remark=\"${e.javaClass.simpleName}\" error=${sanitizeLogSnippet(e.message.orEmpty(), redactSecret)}"
            )
            throw e
        }
    }

    @Throws(IOException::class)
    private fun executeOverpassFormPost(
        endpoint: String,
        query: String,
        host: String,
        apiKeyHeader: String?,
        redactSecret: String,
        startNs: Long
    ): String {
        val body = "data=" + URLEncoder.encode(query, StandardCharsets.UTF_8.name())
        val bodyBytes = body.toByteArray(StandardCharsets.UTF_8)

        // Uses system default network & DNS (no ConnectivityManager/transport binding) so
        // Android Private DNS (e.g. dns.google) works identically to Chrome.
        val connection = (URL(endpoint).openConnection() as HttpURLConnection).apply {
            connectTimeout = CONNECT_TIMEOUT_MS
            readTimeout = READ_TIMEOUT_MS
            requestMethod = "POST"
            doOutput = true
            useCaches = false
            instanceFollowRedirects = true
            setFixedLengthStreamingMode(bodyBytes.size)
            setRequestProperty("User-Agent", USER_AGENT)
            setRequestProperty("Content-Type", FORM_CONTENT_TYPE)
            setRequestProperty("Accept", "*/*")
            if (!apiKeyHeader.isNullOrBlank()) {
                setRequestProperty(HEADER_API_KEY, apiKeyHeader)
            }
        }

        try {
            connection.outputStream.use { out ->
                out.write(bodyBytes)
            }
            val code = connection.responseCode
            val retryAfter = connection.getHeaderField("Retry-After")?.trim().orEmpty()
            val stream = if (code in 200..299) connection.inputStream else connection.errorStream
            val raw = stream?.bufferedReader(StandardCharsets.UTF_8)?.use { it.readText() }.orEmpty()
            val trimmed = raw.trimStart()
            val elapsedMs = (System.nanoTime() - startNs) / 1_000_000L

            if (code == 429) {
                val reason = classifyRateLimitReason(raw)
                val retryAfterSec = retryAfter.toLongOrNull()?.coerceAtLeast(1L)
                val retrySuffix = formatRetryAfterSuffix(retryAfter)
                val snippet = sanitizeLogSnippet(raw, redactSecret)
                throw OverpassMirrorException(
                    httpCode = 429,
                    canFallback = false,
                    shortSummary = "HTTP 429 ($reason$retrySuffix)",
                    snippet = snippet,
                    message = "Overpass HTTP 429 ($reason$retrySuffix) from $host (${elapsedMs}ms)",
                    retryAfterSeconds = retryAfterSec
                )
            }

            if (code !in 200..299) {
                val snippet = sanitizeLogSnippet(raw, redactSecret)
                val shortPhrase = extractShortOverpassPhrase(trimmed, code)
                val summary = if (shortPhrase != null && !shortPhrase.startsWith("HTTP ")) {
                    "HTTP $code ($shortPhrase)"
                } else {
                    "HTTP $code"
                }
                throw OverpassMirrorException(
                    httpCode = code,
                    canFallback = code in 500..599,
                    shortSummary = summary,
                    snippet = snippet,
                    message = "Overpass HTTP $code from $host (${elapsedMs}ms): $snippet"
                )
            }
            if (!trimmed.startsWith("{")) {
                val snippet = sanitizeLogSnippet(raw, redactSecret)
                val shortPhrase = extractShortOverpassPhrase(trimmed, code)
                    ?: "non-JSON ($code)"
                throw OverpassMirrorException(
                    httpCode = code,
                    canFallback = false,
                    shortSummary = shortPhrase,
                    snippet = snippet,
                    message = "Overpass non-JSON HTTP $code from $host: $shortPhrase"
                )
            }
            return trimmed
        } finally {
            connection.disconnect()
        }
    }

    internal fun classifyRateLimitReason(raw: String): String {
        val lower = raw.lowercase(Locale.US)
        return when {
            lower.contains("concurrency_limit") ||
                lower.contains("concurrency limit") ||
                lower.contains("parallel") ||
                lower.contains("concurrent") -> "concurrency_limit"
            lower.contains("quota_exceeded") ||
                lower.contains("quota exceeded") ||
                lower.contains("quota") -> "quota_exceeded"
            else -> "rate_limited"
        }
    }

    private fun formatRetryAfterSuffix(retryAfter: String): String {
        if (retryAfter.isBlank()) return ""
        val value = if (retryAfter.all { it.isDigit() }) "${retryAfter}s" else retryAfter
        return ", retry $value"
    }

    internal fun extractShortOverpassPhrase(raw: String, httpCode: Int = 200): String? {
        if (raw.isBlank()) return if (httpCode in 200..299) "empty response ($httpCode)" else null
        val readable = if (raw.trimStart().startsWith("<")) {
            extractHtmlErrorText(raw)
        } else {
            raw.replace(multiSpaceRegex, " ").trim()
        }
        val lower = readable.lowercase(Locale.US)
        for ((needle, label) in KNOWN_OVERPASS_PHRASES) {
            if (lower.contains(needle)) {
                return label
            }
        }
        val title = titleRegex.find(raw)?.groupValues?.getOrNull(1)
            ?.replace(htmlTagRegex, " ")
            ?.replace(multiSpaceRegex, " ")
            ?.trim()
            .orEmpty()
        val candidate = readable
            .ifBlank { title }
            .replace("The following error occurred:", "", ignoreCase = true)
            .trim()
        if (candidate.isBlank()) return null
        val clause = candidate.split('.', ';', '\n').firstOrNull { it.isNotBlank() }?.trim() ?: candidate
        return clause.take(48).trim()
    }

    internal fun shortMirrorLabel(hostOrUrl: String): String {
        val host = if (hostOrUrl.contains("://")) extractHost(hostOrUrl) else hostOrUrl
        return when (host.lowercase(Locale.US)) {
            "api.overpass.ch" -> "overpass.ch"
            "overpass.private.coffee" -> "private.coffee"
            else -> host
        }
    }

    private fun extractHost(endpoint: String): String {
        return runCatching { URI(endpoint).host }.getOrNull()?.takeIf { it.isNotBlank() } ?: endpoint
    }

    private fun isTimeoutException(e: IOException): Boolean {
        return e is SocketTimeoutException ||
            (e is InterruptedIOException && e.message?.contains("timeout", ignoreCase = true) == true)
    }

    private fun classifyExceptionSummary(e: IOException): String {
        return when {
            isTimeoutException(e) -> "timeout"
            e is UnknownHostException -> "DNS fail"
            e is SSLException -> "TLS ${e.javaClass.simpleName}"
            else -> e.javaClass.simpleName
        }
    }

    private fun containsErrorRemarkKeyword(remark: String): Boolean {
        val lower = remark.lowercase(Locale.US)
        return ERROR_REMARK_KEYWORDS.any { lower.contains(it) }
    }

    private fun sanitizeLogSnippet(raw: String, redactSecret: String = ""): String {
        val cleaned = raw.replace('\r', ' ').replace('\n', ' ').trim().take(ERROR_SNIPPET_MAX_CHARS)
        return if (redactSecret.isNotBlank()) {
            cleaned.replace(redactSecret, "[REDACTED]")
        } else {
            cleaned
        }
    }

    private fun logInfo(msg: String) {
        runCatching { Log.i(LOG_TAG, msg) }
    }

    private fun logWarn(msg: String) {
        runCatching { Log.w(LOG_TAG, msg) }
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

    internal fun resolveWayPolylinePoints(
        inlineGeometry: List<GeoPoint>,
        nodeIds: List<Long>,
        nodeMap: Map<Long, GeoPoint>
    ): List<GeoPoint> {
        if (inlineGeometry.size >= 2) {
            return inlineGeometry
        }
        if (nodeIds.size < 2 || nodeMap.isEmpty()) {
            return emptyList()
        }
        val resolved = ArrayList<GeoPoint>(nodeIds.size)
        for (nodeId in nodeIds) {
            nodeMap[nodeId]?.let { resolved += it }
        }
        return if (resolved.size >= 2) resolved else emptyList()
    }

    /**
     * Parses Overpass `out geom qt;` or `out body;>;out skel qt;` JSON into full untruncated [RoadPolyline]s.
     */
    @Throws(IOException::class)
    fun parseOverpassPolylines(
        jsonText: String,
        seenWayIds: MutableSet<Long> = HashSet(),
        redactSecret: String = ""
    ): List<RoadPolyline> {
        return parseOverpassPolylinesWithStats(jsonText, seenWayIds, redactSecret).data
    }

    /**
     * Parses Overpass `out geom qt;` (inline geometry) or `out body;>;out skel qt;` (nodes + ways)
     * JSON into [OsmRoadSegment]s, skipping duplicate [seenWayIds].
     */
    @Throws(IOException::class)
    fun parseOverpassWays(
        jsonText: String,
        seenWayIds: MutableSet<Long> = HashSet(),
        redactSecret: String = ""
    ): List<OsmRoadSegment> {
        return parseOverpassWaysWithStats(jsonText, seenWayIds, redactSecret).data
    }

    @Throws(IOException::class)
    internal fun parseOverpassWaysWithStats(
        jsonText: String,
        seenWayIds: MutableSet<Long> = HashSet(),
        redactSecret: String = ""
    ): OverpassParseStats<List<OsmRoadSegment>> {
        val polyRes = parseOverpassPolylinesWithStats(jsonText, seenWayIds, redactSecret)
        val segments = polyRes.data.toOsmSegments()
        return OverpassParseStats(
            data = segments,
            rawElements = polyRes.rawElements,
            parsedWays = polyRes.parsedWays,
            itemCount = segments.size,
            remark = polyRes.remark
        )
    }

    @Throws(IOException::class)
    internal fun parseOverpassPolylinesWithStats(
        jsonText: String,
        seenWayIds: MutableSet<Long> = HashSet(),
        redactSecret: String = ""
    ): OverpassParseStats<List<RoadPolyline>> {
        val trimmed = jsonText.trimStart()
        if (!trimmed.startsWith("{")) {
            val detail = if (trimmed.startsWith("<")) {
                extractHtmlErrorText(trimmed)
            } else {
                sanitizeLogSnippet(trimmed, redactSecret).take(120)
            }
            throw IOException("Overpass returned non-JSON response: $detail")
        }

        val root = JSONObject(trimmed)
        val remark = root.optString("remark", "").trim()
        val elements = root.optJSONArray("elements")
        val rawElements = elements?.length() ?: 0
        if (remark.isNotBlank()) {
            logWarn("remark=\"${sanitizeLogSnippet(remark, redactSecret)}\" rawElements=$rawElements")
            val isErrorRemark = (elements == null || elements.length() == 0) ||
                containsErrorRemarkKeyword(remark)
            if (isErrorRemark) {
                val snippet = sanitizeLogSnippet(trimmed, redactSecret)
                val shortPhrase = extractShortOverpassPhrase(remark, 200) ?: "remark error"
                throw OverpassMirrorException(
                    httpCode = 200,
                    canFallback = false,
                    shortSummary = "remark: $shortPhrase",
                    snippet = snippet,
                    message = "Overpass HTTP 200 remark: ${remark.take(ERROR_SNIPPET_MAX_CHARS)}"
                )
            }
        }
        if (elements == null) {
            return OverpassParseStats(emptyList(), 0, 0, 0, remark)
        }

        // Collect separate node coordinates in case the response uses `out body;>;out skel qt;`
        // without inline `geometry`.
        val nodeMap = HashMap<Long, GeoPoint>(elements.length())
        for (i in 0 until elements.length()) {
            val el = elements.optJSONObject(i) ?: continue
            if (el.optString("type") == "node") {
                val nodeId = el.optLong("id", -1L)
                if (nodeId > 0L && el.has("lat") && el.has("lon")) {
                    val lat = el.optDouble("lat", Double.NaN)
                    val lon = el.optDouble("lon", Double.NaN)
                    if (lat.isFinite() && lon.isFinite()) {
                        nodeMap[nodeId] = GeoPoint(lat, lon)
                    }
                }
            }
        }

        // Convert ways to full untruncated RoadPolylines, reading inline `geometry` first because
        // `out geom qt;` includes BOTH `nodes` IDs and inline `geometry` without `node` elements.
        var parsedWays = 0
        var totalSegments = 0
        val polylines = ArrayList<RoadPolyline>(elements.length())
        for (i in 0 until elements.length()) {
            val el = elements.optJSONObject(i) ?: continue
            if (el.optString("type") != "way") continue

            val wayId = el.optLong("id", -1L)
            if (wayId <= 0L || !seenWayIds.add(wayId)) continue

            val tags = el.optJSONObject("tags")
            val highwayType = tags?.optString("highway", "road")?.takeIf { it.isNotBlank() } ?: "road"

            val inlineGeometry = mutableListOf<GeoPoint>()
            val geometry = el.optJSONArray("geometry")
            if (geometry != null && geometry.length() >= 2) {
                for (g in 0 until geometry.length()) {
                    val pt = geometry.optJSONObject(g) ?: continue
                    if (pt.has("lat") && pt.has("lon")) {
                        val lat = pt.optDouble("lat", Double.NaN)
                        val lon = pt.optDouble("lon", Double.NaN)
                        if (lat.isFinite() && lon.isFinite()) {
                            inlineGeometry += GeoPoint(lat, lon)
                        }
                    }
                }
            }

            val nodeIds = if (inlineGeometry.size < 2) {
                val nodesArray = el.optJSONArray("nodes")
                if (nodesArray != null && nodesArray.length() >= 2) {
                    List(nodesArray.length()) { n -> nodesArray.optLong(n, -1L) }
                } else {
                    emptyList()
                }
            } else {
                emptyList()
            }

            val wayPoints = resolveWayPolylinePoints(inlineGeometry, nodeIds, nodeMap)
            if (wayPoints.size >= 2) {
                parsedWays++
                totalSegments += wayPoints.size - 1
                polylines += RoadPolyline(
                    osmWayId = wayId,
                    highwayType = highwayType,
                    points = wayPoints.toList()
                )
            }
        }

        return OverpassParseStats(
            data = polylines,
            rawElements = rawElements,
            parsedWays = parsedWays,
            itemCount = totalSegments,
            remark = remark
        )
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
