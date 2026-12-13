package com.example.navat.maps

import java.io.IOException
import java.net.HttpURLConnection
import java.net.URL
import java.net.URLDecoder
import java.nio.charset.StandardCharsets

/**
 * Geographic coordinate pair in decimal degrees (WGS84).
 */
data class GeoPoint(
    val lat: Double,
    val lng: Double
) {
    fun isValid(): Boolean =
        lat.isFinite() && lng.isFinite() && lat in -90.0..90.0 && lng in -180.0..180.0

    fun requireValid(label: String): GeoPoint {
        if (!isValid()) {
            throw IllegalArgumentException("Invalid $label coordinates ($lat, $lng).")
        }
        return this
    }
}

/**
 * Result of resolving a shared Google Maps link into destination coordinates.
 */
data class ResolvedDestination(
    val name: String,
    val sharedUrl: String,
    val resolvedUrl: String,
    val coordinate: GeoPoint
)

/**
 * Follows shortened Google Maps links (such as `maps.app.goo.gl` and `goo.gl/maps`)
 * and extracts exact destination latitude and longitude coordinates.
 */
object GoogleMapsLinkExtractor {

    private const val MAX_REDIRECT_HOPS = 12
    private const val CONNECT_TIMEOUT_MS = 10_000
    private const val READ_TIMEOUT_MS = 12_000
    private const val MAX_HTML_BYTES = 256 * 1024
    private const val USER_AGENT =
        "Mozilla/5.0 (Linux; Android 14) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/124.0.0.0 Mobile Safari/537.36"

    private val urlRegex = Regex("""https?://[^\s<>"']+""")

    // Exact pin marker in Google Maps URLs (prioritized over viewport @lat,lng)
    private val exactPinRegex = Regex("""!3d(-?\d{1,3}(?:\.\d+)?)!4d(-?\d{1,3}(?:\.\d+)?)""")

    // @lat,lng viewport or place coordinate
    private val atCoordRegex = Regex("""@(-?\d{1,3}(?:\.\d+)?),(-?\d{1,3}(?:\.\d+)?)""")

    // Query parameter or path coordinate like ?q=28.6139,77.2090 or /search/28.6139,+77.2090
    private val queryOrPathCoordRegex = Regex(
        """(?:[?&](?:q|ll|sll|daddr|destination|center|query)=|/(?:search|place|dir)/)(-?\d{1,3}\.\d+)[,\s+]+(-?\d{1,3}\.\d+)"""
    )

    // Nested redirect parameter like ?continue=https%3A%2F%2Fwww.google.com%2Fmaps...
    private val nestedContinueRegex = Regex("""[?&](?:continue|q|url)=(https?[^&\s]+)""")

    // Meta / HTML fallback patterns (handles escaped & encoded variants)
    private val htmlMetaCoordRegex = Regex(
        """(?:center=|!3d|@)(-?\d{1,3}\.\d{3,})(?:,|%2C|!4d)(-?\d{1,3}\.\d{3,})"""
    )

    /**
     * Extracts the first HTTP/HTTPS URL from shared text (e.g. Google Maps share text).
     */
    fun extractFirstUrl(sharedText: String?): String? {
        if (sharedText.isNullOrBlank()) return null
        val match = urlRegex.find(sharedText) ?: return null
        return match.value.trimEnd('.', ',', ')', ']', ';')
    }

    /**
     * Derives a clean place label from shared Google Maps text or subject.
     */
    fun extractSharedLabel(sharedText: String?, subject: String?): String {
        val url = extractFirstUrl(sharedText)
        val cleanedText = sharedText
            ?.let { if (url != null) it.replace(url, "") else it }
            ?.lines()
            ?.map { it.trim() }
            ?.firstOrNull { it.isNotEmpty() }

        return cleanedText
            ?: subject?.trim()?.takeIf { it.isNotEmpty() }
            ?: "Shared Destination"
    }

    /**
     * Follows redirects on a shortened Google Maps link and extracts destination coordinates.
     * Must be called off the main thread.
     */
    @Throws(IOException::class, IllegalArgumentException::class)
    fun resolveAndExtract(sharedText: String, subject: String? = null): ResolvedDestination {
        val initialUrl = extractFirstUrl(sharedText)
            ?: throw IllegalArgumentException("No Google Maps URL found in shared content.")
        val label = extractSharedLabel(sharedText, subject)

        // Fast path: coordinates already embedded in the initial URL
        extractCoordinatesFromUrl(initialUrl)?.let { directCoord ->
            return ResolvedDestination(
                name = label,
                sharedUrl = initialUrl,
                resolvedUrl = initialUrl,
                coordinate = directCoord
            )
        }

        var currentUrl = initialUrl
        var lastBody = ""

        for (hop in 0 until MAX_REDIRECT_HOPS) {
            val connection = (URL(currentUrl).openConnection() as HttpURLConnection).apply {
                instanceFollowRedirects = false
                connectTimeout = CONNECT_TIMEOUT_MS
                readTimeout = READ_TIMEOUT_MS
                requestMethod = "GET"
                setRequestProperty("User-Agent", USER_AGENT)
                setRequestProperty("Accept", "text/html,application/xhtml+xml,application/xml;q=0.9,*/*;q=0.8")
            }

            try {
                val status = connection.responseCode
                if (status in 300..399) {
                    val location = connection.getHeaderField("Location")
                        ?: throw IOException("Redirect ($status) missing Location header at $currentUrl")
                    val nextUrl = URL(URL(currentUrl), location).toString()

                    // Unwrap Google consent / url wrapper if it carries the target maps URL
                    val unwrapped = unwrapNestedUrl(nextUrl)
                    currentUrl = unwrapped ?: nextUrl

                    extractCoordinatesFromUrl(currentUrl)?.let { coord ->
                        return ResolvedDestination(
                            name = label,
                            sharedUrl = initialUrl,
                            resolvedUrl = currentUrl,
                            coordinate = coord
                        )
                    }
                    continue
                }

                // Final non-redirect response: check URL and HTML body
                extractCoordinatesFromUrl(currentUrl)?.let { coord ->
                    return ResolvedDestination(
                        name = label,
                        sharedUrl = initialUrl,
                        resolvedUrl = currentUrl,
                        coordinate = coord
                    )
                }

                lastBody = readBoundedBody(connection)
                extractCoordinatesFromHtml(lastBody)?.let { coord ->
                    return ResolvedDestination(
                        name = label,
                        sharedUrl = initialUrl,
                        resolvedUrl = currentUrl,
                        coordinate = coord
                    )
                }
                break
            } finally {
                connection.disconnect()
            }
        }

        // Final check on URL, HTML body, or fallback Nominatim geocoding for place-name links
        val fallbackCoord = extractCoordinatesFromUrl(currentUrl)
            ?: extractCoordinatesFromHtml(lastBody)
            ?: extractPlaceQueryFromUrl(currentUrl)?.let { NominatimClient.geocode(it) }
            ?: label.takeIf { it != "Shared Destination" }?.let { NominatimClient.geocode(it) }
            ?: throw IOException("Could not extract coordinates from resolved URL: $currentUrl")

        return ResolvedDestination(
            name = label,
            sharedUrl = initialUrl,
            resolvedUrl = currentUrl,
            coordinate = fallbackCoord
        )
    }

    /**
     * Parses latitude and longitude from a full or partially resolved Google Maps URL.
     */
    fun extractCoordinatesFromUrl(rawUrl: String): GeoPoint? {
        if (rawUrl.isBlank()) return null

        val decoded = try {
            URLDecoder.decode(rawUrl, StandardCharsets.UTF_8.name())
        } catch (_: IllegalArgumentException) {
            rawUrl
        }

        // 1. Prioritize exact pin marker (!3d<lat>!4d<lng>)
        exactPinRegex.findAll(decoded).lastOrNull()?.let { match ->
            toValidGeoPoint(match.groupValues[1], match.groupValues[2])?.let { return it }
        }

        // 2. Check explicit coordinate query parameters or /search/lat,lng path
        queryOrPathCoordRegex.find(decoded)?.let { match ->
            toValidGeoPoint(match.groupValues[1], match.groupValues[2])?.let { return it }
        }

        // 3. Fallback to @lat,lng map center in URL
        atCoordRegex.find(decoded)?.let { match ->
            toValidGeoPoint(match.groupValues[1], match.groupValues[2])?.let { return it }
        }

        // 4. Recursively inspect unwrapped continue=/q= URL if present
        unwrapNestedUrl(rawUrl)?.let { nested ->
            if (nested != rawUrl) {
                extractCoordinatesFromUrl(nested)?.let { return it }
            }
        }

        return null
    }

    /**
     * Fallback parser scanning HTML response metadata/scripts for Google Maps coordinates.
     */
    fun extractCoordinatesFromHtml(html: String): GeoPoint? {
        if (html.isBlank()) return null

        exactPinRegex.find(html)?.let { match ->
            toValidGeoPoint(match.groupValues[1], match.groupValues[2])?.let { return it }
        }

        htmlMetaCoordRegex.find(html)?.let { match ->
            toValidGeoPoint(match.groupValues[1], match.groupValues[2])?.let { return it }
        }

        return null
    }

    /**
     * Parses a manual "lat, lng" input string into a validated [GeoPoint].
     */
    fun parseLatLngInput(input: String): GeoPoint? {
        if (input.isBlank()) return null
        val parts = input.split(",", " ").map { it.trim() }.filter { it.isNotEmpty() }
        if (parts.size != 2) return null
        return toValidGeoPoint(parts[0], parts[1])
    }

    private fun extractPlaceQueryFromUrl(rawUrl: String): String? {
        val decoded = try {
            URLDecoder.decode(rawUrl, StandardCharsets.UTF_8.name())
        } catch (_: IllegalArgumentException) {
            rawUrl
        }
        val qMatch = Regex("""[?&](?:q|query)=([^&]+)""").find(decoded)
        if (qMatch != null) {
            val candidate = qMatch.groupValues[1].replace('+', ' ').trim()
            if (candidate.isNotBlank() && !candidate.startsWith("http")) return candidate
        }
        val placeMatch = Regex("""/maps/place/([^/@?]+)""").find(decoded)
        if (placeMatch != null) {
            val candidate = placeMatch.groupValues[1].replace('+', ' ').trim()
            if (candidate.isNotBlank()) return candidate
        }
        return null
    }

    private fun unwrapNestedUrl(url: String): String? {
        val match = nestedContinueRegex.find(url) ?: return null
        val encoded = match.groupValues[1]
        return try {
            val decoded = URLDecoder.decode(encoded, StandardCharsets.UTF_8.name())
            if (decoded.startsWith("http")) decoded else null
        } catch (_: IllegalArgumentException) {
            null
        }
    }

    private fun toValidGeoPoint(latStr: String, lngStr: String): GeoPoint? {
        val lat = latStr.toDoubleOrNull() ?: return null
        val lng = lngStr.toDoubleOrNull() ?: return null
        val point = GeoPoint(lat, lng)
        return if (point.isValid()) point else null
    }

    private fun readBoundedBody(connection: HttpURLConnection): String {
        val stream = try {
            connection.inputStream
        } catch (_: IOException) {
            connection.errorStream
        } ?: return ""

        return stream.use { input ->
            val buffer = ByteArray(8192)
            val out = StringBuilder()
            var total = 0
            while (total < MAX_HTML_BYTES) {
                val read = input.read(buffer)
                if (read <= 0) break
                out.append(String(buffer, 0, read, StandardCharsets.UTF_8))
                total += read
            }
            out.toString()
        }
    }
}
