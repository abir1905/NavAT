package com.example.navat

import com.example.navat.data.OfflineTripRepository
import com.example.navat.maps.GeoPoint
import com.example.navat.maps.NominatimClient
import com.example.navat.maps.OsmPlaceSearchClient
import com.example.navat.maps.OsmRoadSegment
import com.example.navat.maps.OsrmRoutingClient
import com.example.navat.maps.OverpassRoadClient
import com.example.navat.navigation.LiveTileFetchCoordinator
import com.example.navat.navigation.LocalRoadTileCache
import com.example.navat.navigation.RoadPolyline
import com.example.navat.navigation.RollingRoadTileCache
import com.example.navat.navigation.RouteBoundingBox
import com.example.navat.navigation.StaticRouteOverviewProjector
import com.example.navat.navigation.TileFetchAction
import com.example.navat.navigation.mergeRoadPolylines
import com.example.navat.navigation.toOsmSegments
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test
import java.io.IOException
import java.net.InetAddress
import java.net.ServerSocket
import java.net.URLEncoder
import java.nio.charset.StandardCharsets
import java.nio.file.Files
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicReference
import kotlinx.coroutines.async
import kotlinx.coroutines.runBlocking

class OfflineRoutingLogicTest {

    @Test
    fun osrmBuildRouteUrl_usesLngLatOrder() {
        val origin = GeoPoint(12.9716, 77.5946)
        val dest = GeoPoint(13.3702, 77.6835)
        val url = OsrmRoutingClient.buildRouteUrl(origin, dest)

        assertTrue(url.contains("77.594600,12.971600;77.683500,13.370200"))
        assertTrue(url.contains("overview=full"))
        assertTrue(url.contains("geometries=geojson"))
        assertTrue(url.contains("steps=true"))
        assertTrue(url.contains("alternatives=true"))
    }

    @Test
    fun osrmBuildRouteUrl_rejectsNaNOrigin() {
        val badOrigin = GeoPoint(Double.NaN, 77.5946)
        val dest = GeoPoint(13.3702, 77.6835)
        assertFalse(badOrigin.isValid())

        try {
            OsrmRoutingClient.buildRouteUrl(badOrigin, dest)
            fail("Expected IllegalArgumentException for NaN origin")
        } catch (_: IllegalArgumentException) {
            // expected
        }
    }

    @Test
    fun osrmMapManeuver_mapsAllArrowTypes() {
        assertEquals(TurnArrowType.ROUNDABOUT, OsrmRoutingClient.mapOsrmManeuver("roundabout", "right"))
        assertEquals(TurnArrowType.U_TURN, OsrmRoutingClient.mapOsrmManeuver("turn", "uturn"))
        assertEquals(TurnArrowType.LEFT, OsrmRoutingClient.mapOsrmManeuver("turn", "sharp left"))
        assertEquals(TurnArrowType.RIGHT, OsrmRoutingClient.mapOsrmManeuver("turn", "slight right"))
        assertEquals(TurnArrowType.STRAIGHT, OsrmRoutingClient.mapOsrmManeuver("continue", "straight"))
    }

    @Test
    fun overpassCorridorSampling_downsamplesUnder120PointsAt250mAndFormatsStrictQuery() {
        // Dense ~50 km simulated polyline (500 points spaced ~100 m apart)
        val denseRoute = (0..500).map { idx ->
            GeoPoint(12.90000 + idx * 0.0009, 77.50000 + (idx % 5) * 0.0001)
        }

        val anchors = OverpassRoadClient.sampleCorridorPoints(listOf(denseRoute))
        assertTrue("Expected < 120 points, got ${anchors.size}", anchors.size < 120)
        assertTrue("Expected at least 10 points, got ${anchors.size}", anchors.size >= 10)

        for (i in 1 until anchors.size) {
            val spacing = OverpassRoadClient.haversineMeters(anchors[i - 1], anchors[i])
            assertTrue("Expected >= 250 m spacing, got $spacing", spacing >= 249.0)
        }

        val query = OverpassRoadClient.buildOverpassAroundQuery(anchors)
        assertTrue(
            query.startsWith(
                "[out:json][timeout:25];way[\"highway\"~\"motorway|trunk|primary|secondary|tertiary|unclassified|residential|service\"](around:400,"
            )
        )
        assertTrue(query.endsWith(");out body;>;out skel qt;"))
        // Verify 5 decimal places on first coordinate
        assertTrue(query.contains("(around:400,12.90000,77.50000"))
    }

    @Test
    fun xhtmlErrorResponses_extractParagraphTextAndRejectNonJson() {
        val xhtmlError = """
            <?xml version="1.0" encoding="UTF-8"?>
            <!DOCTYPE html PUBLIC "-//W3C//DTD XHTML 1.0 Strict//EN" "http://www.w3.org/TR/xhtml1/DTD/xhtml1-strict.dtd">
            <html><body>
            <p>Error: runtime error: Query timed out in "around" at line 1 after 25 seconds.</p>
            </body></html>
        """.trimIndent()

        val extracted = OverpassRoadClient.extractHtmlErrorText(xhtmlError)
        assertTrue(extracted.contains("Query timed out"))
        assertFalse(extracted.contains("<!DOCTYPE"))

        try {
            OverpassRoadClient.parseOverpassWays(xhtmlError)
            fail("Expected IOException when Overpass returns XHTML")
        } catch (e: IOException) {
            assertTrue(e.message!!.contains("Query timed out"))
        }

        try {
            OsrmRoutingClient.parseOsrmJson(xhtmlError)
            fail("Expected IOException when OSRM returns XML")
        } catch (e: IOException) {
            assertTrue(e.message!!.contains("<?xml"))
        }

        try {
            NominatimClient.parseNominatimJson(403, xhtmlError)
            fail("Expected IOException when Nominatim returns 403 XML")
        } catch (e: IOException) {
            assertTrue(e.message!!.contains("403"))
        }
    }

    @Test
    fun nominatimSearchUrl_includesFormatJson() {
        val url = NominatimClient.buildSearchUrl("Nandi Hills")
        assertTrue(url.contains("format=json"))
        assertTrue(url.contains("q=Nandi+Hills"))
    }

    @Test
    fun photonSearchUrl_usesKomootApiLimit6AndRejectsNonJson() {
        val url = OsmPlaceSearchClient.buildPhotonUrl("Nandi Hills")
        assertEquals("https://photon.komoot.io/api/?q=Nandi+Hills&limit=6", url)

        try {
            OsmPlaceSearchClient.parsePhotonGeoJson(502, "<html>Bad Gateway</html>")
            fail("Expected IOException for non-JSON Photon response")
        } catch (e: IOException) {
            assertTrue(e.message!!.contains("502"))
        }
    }

    @Test
    fun rollingRoadTileCache_refreshesEvery200mUsesMemoryCacheAndFallsBackOffline() {
        val cache = RollingRoadTileCache()
        val p0 = GeoPoint(12.9000, 77.5000)
        val segA = OsmRoadSegment(101L, "residential", 12.9000, 77.5000, 12.9010, 77.5005)
        val segB = OsmRoadSegment(202L, "service", 12.9025, 77.5000, 12.9030, 77.5005)

        // 1. Offline upfront -> returns empty background segments & never requests Overpass
        val offlineStart = cache.evaluate(p0, isOnline = false, nowElapsedMs = 1_000L)
        assertTrue(offlineStart.segments.isEmpty())
        assertNull(offlineStart.shouldFetchCenter)

        // 2. Online initial fix -> triggers fetch at p0
        val initFetch = cache.evaluate(p0, isOnline = true, nowElapsedMs = 2_000L)
        assertNotNull(initFetch.shouldFetchCenter)

        // Second tick while fetch is in flight must not spam a second Overpass call
        val whileInFlight = cache.evaluate(GeoPoint(12.9001, 77.5000), isOnline = true, nowElapsedMs = 2_020L)
        assertNull(whileInFlight.shouldFetchCenter)

        cache.onFetchSuccess(p0, listOf(segA))
        assertEquals(1, cache.cachedTileCount())

        // 3. Move 100 m (< 200 m) -> serves cached segments without refetching
        val moved100m = cache.evaluate(GeoPoint(12.9009, 77.5000), isOnline = true, nowElapsedMs = 3_000L)
        assertEquals(listOf(segA), moved100m.segments)
        assertNull(moved100m.shouldFetchCenter)

        // 4. Move ~278 m (> 200 m) north -> triggers next tile fetch while keeping 500 m overlap seamlessly
        val p1 = GeoPoint(12.9025, 77.5000)
        val moved278m = cache.evaluate(p1, isOnline = true, nowElapsedMs = 4_000L)
        assertNotNull(moved278m.shouldFetchCenter)
        assertEquals(listOf(segA), moved278m.segments)

        cache.onFetchSuccess(p1, listOf(segB))
        assertEquals(2, cache.cachedTileCount())

        // 5. Return back near p0 -> reuses in-memory LRU cached tile without spamming Overpass!
        val backToP0 = cache.evaluate(GeoPoint(12.9003, 77.5000), isOnline = true, nowElapsedMs = 5_000L)
        assertNull(backToP0.shouldFetchCenter)
        assertEquals(listOf(segA), backToP0.segments)

        // 6. Drop offline -> immediately falls back to empty background streets (bgCount = 0)
        val offlineDrop = cache.evaluate(GeoPoint(12.9003, 77.5000), isOnline = false, nowElapsedMs = 6_000L)
        assertTrue(offlineDrop.segments.isEmpty())
        assertNull(offlineDrop.shouldFetchCenter)
    }

    @Test
    fun rollingRoadTileCache_fallsBackToEmptyAfterOverpassTimeoutAndFormatsJourneyLabels() {
        val cache = RollingRoadTileCache(retryCooldownMs = 10_000L)
        val p0 = GeoPoint(12.9500, 77.6000)

        assertNotNull(cache.evaluate(p0, isOnline = true, nowElapsedMs = 1_000L).shouldFetchCenter)
        cache.onFetchFailure(nowElapsedMs = 2_000L)

        // Immediate tick during cooldown returns empty route-only list & avoids spamming failed server
        val duringCooldown = cache.evaluate(p0, isOnline = true, nowElapsedMs = 3_000L)
        assertTrue(duringCooldown.segments.isEmpty())
        assertNull(duringCooldown.shouldFetchCenter)

        // After cooldown elapses -> eligible for retry cleanly
        val afterCooldown = cache.evaluate(p0, isOnline = true, nowElapsedMs = 12_500L)
        assertNotNull(afterCooldown.shouldFetchCenter)

        // Live tile Overpass query builds tight 5-decimal around:400 out geom qt query & 2 endpoints
        val liveQuery = OverpassRoadClient.buildNearbyRadiusQuery(p0)
        assertEquals(
            "[out:json][timeout:25];way[\"highway\"~\"^(motorway|trunk|primary|secondary|tertiary|unclassified|residential|service|living_street)$\"](around:400,12.95000,77.60000);out geom qt;",
            liveQuery
        )
        assertEquals(
            listOf(
                "https://api.overpass.ch/v1/interpreter",
                "https://overpass.private.coffee/api/interpreter"
            ),
            OverpassRoadClient.OVERPASS_ENDPOINTS
        )
        assertFalse(
            OverpassRoadClient.OVERPASS_ENDPOINTS.any {
                it.contains("overpass-api.de") || it.contains("kumi.systems")
            }
        )
        assertEquals("NavAT-HUD/1.0 (Android)", OverpassRoadClient.USER_AGENT)
        assertEquals("application/x-www-form-urlencoded; charset=UTF-8", OverpassRoadClient.FORM_CONTENT_TYPE)
        assertEquals(12_000, OverpassRoadClient.CONNECT_TIMEOUT_MS)
        assertEquals(30_000, OverpassRoadClient.READ_TIMEOUT_MS)

        assertEquals("850 m", OfflineTripRepository.formatDistanceLabel(850.0))
        assertEquals("24.6 km", OfflineTripRepository.formatDistanceLabel(24_620.0))
        assertEquals("42 min", OfflineTripRepository.formatDurationLabel(2_520.0))
        assertEquals("1 hr 15 min", OfflineTripRepository.formatDurationLabel(4_500.0))

        val bboxQuery = OverpassRoadClient.buildMajorRoadsBboxQuery(12.90, 77.50, 13.00, 77.60)
        assertEquals(
            "[out:json][timeout:25];way[\"highway\"][\"highway\"!~\"^(footway|path|steps|pedestrian|cycleway|bridleway|corridor|proposed|construction|elevator|platform)$\"](12.900000,77.500000,13.000000,77.600000);out geom qt;",
            bboxQuery
        )

        val padded = StaticRouteOverviewProjector.computePaddedBoundingBox(
            listOf(GeoPoint(12.900, 77.500), GeoPoint(13.000, 77.600))
        )!!
        assertEquals(12.897, padded.minLat, 1e-6)
        assertEquals(77.497, padded.minLng, 1e-6)
        assertEquals(13.003, padded.maxLat, 1e-6)
        assertEquals(77.603, padded.maxLng, 1e-6)

        // Null Island (0.0,0.0) route bounds must never produce a valid bbox
        assertNull(
            StaticRouteOverviewProjector.computePaddedBoundingBox(
                listOf(GeoPoint(0.0, 0.0), GeoPoint(0.0, 0.0))
            )
        )
        try {
            OverpassRoadClient.buildMajorRoadsBboxQuery(0.0, 0.0, 0.0, 0.0)
            fail("Expected IllegalArgumentException for Null Island bbox")
        } catch (_: IllegalArgumentException) {
            // Expected
        }

        // out geom qt; includes both `nodes` and `geometry` with empty nodeMap -> must prefer inline geometry
        val inlineGeomPoints = listOf(GeoPoint(12.950, 77.600), GeoPoint(12.951, 77.601))
        val resolvedFromInlineGeom = OverpassRoadClient.resolveWayPolylinePoints(
            inlineGeometry = inlineGeomPoints,
            nodeIds = listOf(101L, 102L, 103L),
            nodeMap = emptyMap()
        )
        assertEquals(inlineGeomPoints, resolvedFromInlineGeom)

        // Fallback to `nodes` + `nodeMap` when inline geometry is absent
        val fallbackNodeMap = mapOf(
            101L to GeoPoint(12.960, 77.610),
            102L to GeoPoint(12.961, 77.611)
        )
        val resolvedFromNodes = OverpassRoadClient.resolveWayPolylinePoints(
            inlineGeometry = emptyList(),
            nodeIds = listOf(101L, 102L),
            nodeMap = fallbackNodeMap
        )
        assertEquals(
            listOf(GeoPoint(12.960, 77.610), GeoPoint(12.961, 77.611)),
            resolvedFromNodes
        )

        // Seeded overview roads slice immediately around rider when online, merge with fine tile, and hide offline
        val seededCache = RollingRoadTileCache()
        val nearOverview = OsmRoadSegment(10L, "primary", 12.9000, 77.5000, 12.9010, 77.5005)
        val farOverview = OsmRoadSegment(20L, "secondary", 12.9500, 77.5500, 12.9510, 77.5505)
        val fineService = OsmRoadSegment(30L, "service", 12.9002, 77.5002, 12.9006, 77.5004)
        seededCache.seedTripRoads(listOf(nearOverview, farOverview))

        val offlineSeeded = seededCache.evaluate(GeoPoint(12.9000, 77.5000), isOnline = false, nowElapsedMs = 1_000L)
        assertTrue(offlineSeeded.segments.isEmpty())

        val initialOnline = seededCache.evaluate(GeoPoint(12.9000, 77.5000), isOnline = true, nowElapsedMs = 2_000L)
        assertNotNull(initialOnline.shouldFetchCenter)
        assertEquals(listOf(nearOverview), initialOnline.segments)

        seededCache.onFetchSuccess(GeoPoint(12.9000, 77.5000), listOf(fineService))
        val mergedOnline = seededCache.evaluate(GeoPoint(12.9000, 77.5000), isOnline = true, nowElapsedMs = 3_000L)
        assertEquals(listOf(fineService, nearOverview), mergedOnline.segments)
    }

    @Test
    fun overpassChPrimary_usesApiKeyHeaderFallbackOn5xxAndSurfaces429RetryAfter() = runBlocking {
        val query = OverpassRoadClient.buildMajorRoadsBboxQuery(12.90, 77.50, 12.95, 77.55)
        val expectedBody = "data=" + URLEncoder.encode(query, StandardCharsets.UTF_8.name())

        val primaryServer = ServerSocket(0, 4, InetAddress.getByName("127.0.0.1"))
        val fallbackServer = ServerSocket(0, 4, InetAddress.getByName("127.0.0.1"))
        val executor = Executors.newFixedThreadPool(4)

        fun readHttpRequest(sock: java.net.Socket): Triple<String, Map<String, String>, String> {
            val reader = sock.getInputStream()
            val headerBuf = StringBuilder()
            while (true) {
                val b = reader.read()
                if (b == -1) break
                headerBuf.append(b.toChar())
                if (headerBuf.endsWith("\r\n\r\n")) break
            }
            val headerLines = headerBuf.toString().split("\r\n").filter { it.isNotEmpty() }
            val methodLine = headerLines.firstOrNull().orEmpty()
            val headers = mutableMapOf<String, String>()
            var contentLen = 0
            for (line in headerLines.drop(1)) {
                val idx = line.indexOf(':')
                if (idx > 0) {
                    val name = line.substring(0, idx).trim().lowercase()
                    val value = line.substring(idx + 1).trim()
                    headers[name] = value
                    if (name == "content-length") {
                        contentLen = value.toIntOrNull() ?: 0
                    }
                }
            }
            val bodyBytes = ByteArray(contentLen)
            var readTotal = 0
            while (readTotal < contentLen) {
                val n = reader.read(bodyBytes, readTotal, contentLen - readTotal)
                if (n <= 0) break
                readTotal += n
            }
            return Triple(methodLine, headers, String(bodyBytes, 0, readTotal, StandardCharsets.UTF_8))
        }

        try {
            // 1. Primary overpass.ch receives X-API-Key and on 502 falls back once to private.coffee WITHOUT X-API-Key
            val primaryHeaders = mutableMapOf<String, String>()
            val fallbackHeaders = mutableMapOf<String, String>()
            var fallbackBody = ""

            executor.submit {
                primaryServer.accept().use { sock ->
                    val (_, headers, _) = readHttpRequest(sock)
                    primaryHeaders.putAll(headers)
                    val resp = "HTTP/1.1 502 Bad Gateway\r\nContent-Length: 11\r\nConnection: close\r\n\r\nBad Gateway"
                    sock.getOutputStream().write(resp.toByteArray(StandardCharsets.UTF_8))
                }
            }
            executor.submit {
                fallbackServer.accept().use { sock ->
                    val (_, headers, body) = readHttpRequest(sock)
                    fallbackHeaders.putAll(headers)
                    fallbackBody = body
                    val json = """{"elements":[{"type":"way","id":77}]}"""
                    val resp = "HTTP/1.1 200 OK\r\nContent-Type: application/json\r\nContent-Length: ${json.length}\r\nConnection: close\r\n\r\n$json"
                    sock.getOutputStream().write(resp.toByteArray(StandardCharsets.UTF_8))
                }
            }

            val fallbackSegs = OverpassRoadClient.executeWithConditionalFallback(
                query = query,
                apiKey = "secret-test-key",
                primaryEndpoint = "http://127.0.0.1:${primaryServer.localPort}/v1/interpreter",
                fallbackEndpoint = "http://127.0.0.1:${fallbackServer.localPort}/api/interpreter",
                parser = { listOf(OsmRoadSegment(77L, "residential", 12.91, 77.51, 12.92, 77.52)) }
            )
            assertEquals(1, fallbackSegs.size)
            assertEquals("secret-test-key", primaryHeaders["x-api-key"])
            assertNull(fallbackHeaders["x-api-key"])
            assertEquals(OverpassRoadClient.USER_AGENT, fallbackHeaders["user-agent"])
            assertEquals("*/*", fallbackHeaders["accept"])
            assertEquals(OverpassRoadClient.FORM_CONTENT_TYPE, fallbackHeaders["content-type"])
            assertEquals(expectedBody, fallbackBody)

            // 2. HTTP 429 on overpass.ch does NOT fall back and surfaces Retry-After + concurrency_limit
            val rateServer = ServerSocket(0, 2, InetAddress.getByName("127.0.0.1"))
            try {
                executor.submit {
                    rateServer.accept().use { sock ->
                        readHttpRequest(sock)
                        val body429 = """{"error":"concurrency_limit","message":"max 1 parallel query"}"""
                        val resp = "HTTP/1.1 429 Too Many Requests\r\nRetry-After: 7\r\nContent-Length: ${body429.length}\r\nConnection: close\r\n\r\n$body429"
                        sock.getOutputStream().write(resp.toByteArray(StandardCharsets.UTF_8))
                    }
                }
                try {
                    OverpassRoadClient.executeWithConditionalFallback(
                        query = query,
                        apiKey = "secret-test-key",
                        primaryEndpoint = "http://127.0.0.1:${rateServer.localPort}/v1/interpreter",
                        fallbackEndpoint = "http://127.0.0.1:${fallbackServer.localPort}/api/interpreter"
                    )
                    fail("Expected IOException on HTTP 429")
                } catch (e: IOException) {
                    val msg = e.message.orEmpty()
                    assertTrue("Expected concurrency_limit in '$msg'", msg.contains("concurrency_limit"))
                    assertTrue("Expected retry 7s in '$msg'", msg.contains("retry 7s"))
                    assertFalse("API key must never leak in error message", msg.contains("secret-test-key"))
                }
            } finally {
                rateServer.close()
            }

            // 3. Blank API key skips primary and calls fallback directly, serialized by overpassMutex
            val activeConcurrent = AtomicInteger(0)
            val maxConcurrent = AtomicInteger(0)
            repeat(2) {
                executor.submit {
                    fallbackServer.accept().use { sock ->
                        val cur = activeConcurrent.incrementAndGet()
                        maxConcurrent.updateAndGet { prev -> maxOf(prev, cur) }
                        Thread.sleep(40L)
                        readHttpRequest(sock)
                        val json = """{"elements":[]}"""
                        val resp = "HTTP/1.1 200 OK\r\nContent-Type: application/json\r\nContent-Length: ${json.length}\r\nConnection: close\r\n\r\n$json"
                        sock.getOutputStream().write(resp.toByteArray(StandardCharsets.UTF_8))
                        activeConcurrent.decrementAndGet()
                    }
                }
            }

            val call1 = async {
                OverpassRoadClient.executeSerializedOverpassQuery(
                    query = query,
                    apiKey = "",
                    primaryEndpoint = "http://127.0.0.1:${primaryServer.localPort}/v1/interpreter",
                    fallbackEndpoint = "http://127.0.0.1:${fallbackServer.localPort}/api/interpreter",
                    parser = { emptyList() }
                )
            }
            val call2 = async {
                OverpassRoadClient.executeSerializedOverpassQuery(
                    query = query,
                    apiKey = "",
                    primaryEndpoint = "http://127.0.0.1:${primaryServer.localPort}/v1/interpreter",
                    fallbackEndpoint = "http://127.0.0.1:${fallbackServer.localPort}/api/interpreter",
                    parser = { emptyList() }
                )
            }
            call1.await()
            call2.await()
            assertEquals("Expected overpassMutex to keep max concurrent queries == 1", 1, maxConcurrent.get())
        } finally {
            primaryServer.close()
            fallbackServer.close()
            executor.shutdownNow()
        }

        assertEquals("overpass.ch", OverpassRoadClient.shortMirrorLabel("https://api.overpass.ch/v1/interpreter"))
        assertEquals("private.coffee", OverpassRoadClient.shortMirrorLabel("https://overpass.private.coffee/api/interpreter"))
        assertEquals("concurrency_limit", OverpassRoadClient.classifyRateLimitReason("""{"error":"concurrency_limit"}"""))
        assertEquals("quota_exceeded", OverpassRoadClient.classifyRateLimitReason("""{"error":"quota_exceeded"}"""))
        assertEquals("rate_limited", OverpassRoadClient.classifyRateLimitReason("Too many requests"))
        assertEquals("parse error", OverpassRoadClient.extractShortOverpassPhrase("<p>parse error: line 1</p>", 200))
    }

    @Test
    fun roundedBoundsCache_persistsRoadsAndCoveredRouteBoundsSkipsOverpassRefetch() {
        val tempDir = Files.createTempDirectory("navat_bbox_cache_test").toFile()
        try {
            val bbox = RouteBoundingBox(12.90012, 77.50034, 12.95089, 77.55067)
            val key = OfflineTripRepository.buildRoundedBboxCacheKey(bbox)
            assertEquals("12.900_77.500_12.951_77.551", key)

            val segments = listOf(
                OsmRoadSegment(101L, "primary", 12.91, 77.51, 12.92, 77.52),
                OsmRoadSegment(102L, "living_street", 12.92, 77.52, 12.921, 77.521)
            )
            OfflineTripRepository.writeBboxCacheToDir(tempDir, key, segments)
            val loaded = OfflineTripRepository.readBboxCacheFromDir(tempDir, key)
            assertEquals(segments, loaded)

            // Writing 0 segments purges existing file and never persists empty cache entries
            OfflineTripRepository.writeBboxCacheToDir(tempDir, key, emptyList())
            assertFalse(java.io.File(tempDir, "bbox_$key.tsv").exists())

            // Reading an existing stale/empty cache file purges it automatically
            val staleKey = "12.910_77.510_12.920_77.520"
            val staleFile = java.io.File(tempDir, "bbox_$staleKey.tsv")
            staleFile.writeText("\n   \n")
            assertTrue(staleFile.exists())
            assertTrue(OfflineTripRepository.readBboxCacheFromDir(tempDir, staleKey).isEmpty())
            assertFalse("Empty bbox cache file must be deleted on read", staleFile.exists())

            val rollingCache = RollingRoadTileCache()
            rollingCache.seedCoveredRouteBounds(bbox, loaded)
            val insideEval = rollingCache.evaluate(
                position = GeoPoint(12.918, 77.518),
                isOnline = true,
                nowElapsedMs = 1_000L
            )
            assertNull(insideEval.shouldFetchCenter)
            assertEquals(2, insideEval.segments.size)

            val outsideEval = rollingCache.evaluate(
                position = GeoPoint(13.100, 77.700),
                isOnline = true,
                nowElapsedMs = 2_000L
            )
            assertNotNull(outsideEval.shouldFetchCenter)
        } finally {
            tempDir.deleteRecursively()
        }
    }

    @Test
    fun fullPreviewPolylineCache_preservesAllPolylinesWithout40SegmentTruncation() {
        val tempDir = Files.createTempDirectory("navat_full_poly_cache_test").toFile()
        try {
            val polylines = (1..80).map { i ->
                RoadPolyline(
                    osmWayId = 10_000L + i,
                    highwayType = if (i % 3 == 0) "residential" else "secondary",
                    points = listOf(
                        GeoPoint(12.9000 + i * 0.0004, 77.5000),
                        GeoPoint(12.9000 + i * 0.0004, 77.5015),
                        GeoPoint(12.9000 + i * 0.0004, 77.5030),
                        GeoPoint(12.9000 + i * 0.0004, 77.5045)
                    )
                )
            } // 80 ways * 3 segs = 240 segments (> 40 overview cap)
            val bbox = RouteBoundingBox(12.897, 77.497, 12.940, 77.510)
            val key = OfflineTripRepository.buildRoundedBboxCacheKey(bbox)

            OfflineTripRepository.writeBboxPolylineCacheToDir(tempDir, key, polylines)
            val restored = OfflineTripRepository.readBboxPolylineCacheFromDir(tempDir, key)

            assertEquals("Full Preview Journey polylines must not be truncated on save/load", 80, restored.size)
            assertEquals(240, restored.toOsmSegments().size)
            assertEquals(polylines, restored)

            // 40-segment cap applies ONLY when rendering zoomed-out overview MapPacket
            val route = listOf(GeoPoint(12.9000, 77.5000), GeoPoint(12.9350, 77.5045))
            val overviewPacket = StaticRouteOverviewProjector.project(
                primaryPolyline = route,
                surroundingRoads = restored.toOsmSegments()
            )!!
            assertEquals(StaticRouteOverviewProjector.MAX_BG_SEGS, overviewPacket.backgroundStreetLines.size)
        } finally {
            tempDir.deleteRecursively()
        }
    }

    @Test
    fun mergeRoadPolylines_deduplicatesByWayIdAndCoordHashIntoImmutableAtomicSnapshot() {
        val baseWayLowDetail = RoadPolyline(
            osmWayId = 501L,
            highwayType = "residential",
            points = listOf(GeoPoint(12.910, 77.510), GeoPoint(12.912, 77.510))
        )
        val baseAnonymous = RoadPolyline(
            osmWayId = 0L,
            highwayType = "service",
            points = listOf(GeoPoint(12.915, 77.512), GeoPoint(12.916, 77.512))
        )
        val snapshotRef = AtomicReference(listOf(baseWayLowDetail, baseAnonymous))
        val initialSnapshot = snapshotRef.get()

        val tileWayHighDetail = RoadPolyline(
            osmWayId = 501L,
            highwayType = "residential",
            points = listOf(
                GeoPoint(12.910, 77.510),
                GeoPoint(12.911, 77.510),
                GeoPoint(12.912, 77.510)
            )
        )
        val duplicateAnonymousReversed = RoadPolyline(
            osmWayId = 0L,
            highwayType = "service",
            points = listOf(GeoPoint(12.916, 77.512), GeoPoint(12.915, 77.512))
        )
        val newTileStreet = RoadPolyline(
            osmWayId = 777L,
            highwayType = "living_street",
            points = listOf(GeoPoint(12.913, 77.513), GeoPoint(12.914, 77.513))
        )

        val merged = mergeRoadPolylines(
            base = snapshotRef.get(),
            overlay = listOf(tileWayHighDetail, duplicateAnonymousReversed, newTileStreet)
        )
        snapshotRef.set(merged)

        // Prior snapshot remains untouched; new snapshot has 3 deduplicated ways with higher detail kept
        assertEquals(2, initialSnapshot.size)
        assertEquals(3, snapshotRef.get().size)
        val way501 = snapshotRef.get().first { it.osmWayId == 501L }
        assertEquals(3, way501.points.size)
        assertTrue(snapshotRef.get().any { it.osmWayId == 777L })
    }

    @Test
    fun localTileCacheAndFetchCoordinator_shortCircuitsOfflineEnforcesCooldownRetryAfterAnd30TileLru() {
        val tempDir = Files.createTempDirectory("navat_local_tile_lru_test").toFile()
        try {
            val cache = LocalRoadTileCache(cacheDir = tempDir, maxTiles = 30)

            // 1. Verify lookahead offset & exact +-0.0045 tile query formatting
            val p0 = GeoPoint(12.9000, 77.5000)
            val stationaryCenter = OverpassRoadClient.computeLookaheadTileCenter(p0, speedKmh = 0, headingDeg = 0f)
            assertEquals(p0, stationaryCenter)
            val movingNorthCenter = OverpassRoadClient.computeLookaheadTileCenter(p0, speedKmh = 30, headingDeg = 0f)
            assertTrue(movingNorthCenter.lat > p0.lat)

            val bounds = OverpassRoadClient.computeLocalTileBounds(p0)
            assertEquals(12.8955, bounds.minLat, 1e-6)
            assertEquals(77.4955, bounds.minLng, 1e-6)
            assertEquals(12.9045, bounds.maxLat, 1e-6)
            assertEquals(77.5045, bounds.maxLng, 1e-6)

            val tileQuery = OverpassRoadClient.buildLocalTileBboxQuery(
                bounds.minLat,
                bounds.minLng,
                bounds.maxLat,
                bounds.maxLng
            )
            assertEquals(
                "[out:json][timeout:20];way[\"highway\"~\"^(motorway|trunk|primary|secondary|tertiary|unclassified|residential|service|living_street|road|track|motorway_link|trunk_link|primary_link|secondary_link|tertiary_link)$\"](12.895500,77.495500,12.904500,77.504500);out geom qt;",
                tileQuery
            )

            // 2. Verify 30-tile LRU eviction & 0-road exclusion
            val emptyCell = LocalRoadTileCache.cellKeyFor(GeoPoint(12.999, 77.599))
            cache.put(emptyCell, emptyList())
            assertNull(cache.get(emptyCell))

            repeat(35) { idx ->
                val center = GeoPoint(12.900 + idx * 0.003, 77.500)
                val key = LocalRoadTileCache.cellKeyFor(center)
                cache.put(
                    key,
                    listOf(
                        RoadPolyline(
                            osmWayId = 8000L + idx,
                            highwayType = "residential",
                            points = listOf(center, GeoPoint(center.lat + 0.001, center.lng))
                        )
                    )
                )
            }
            assertEquals(30, cache.memorySize())
            val diskTileCount = tempDir.listFiles { f -> f.isFile && f.name.startsWith("tile_") && f.name.endsWith(".tsv") }?.size ?: 0
            assertEquals(30, diskTileCount)

            // 3. Coordinator offline short-circuiting, >250m movement, 10s cooldown, Retry-After, & cache reuse
            val freshCache = LocalRoadTileCache(cacheDir = tempDir, maxTiles = 30)
            val coordinator = LiveTileFetchCoordinator()
            val uncachedP0 = GeoPoint(13.2000, 77.6000)

            // Offline upfront -> immediate SkipOffline (0 network queries)
            val offlineStep = coordinator.evaluate(
                gpsPos = uncachedP0,
                lookaheadCenter = uncachedP0,
                isValidatedOnline = false,
                nowElapsedMs = 1_000L,
                tileCache = freshCache
            )
            assertTrue(offlineStep is TileFetchAction.SkipOffline)

            // Online -> fetches first tile
            val firstOnline = coordinator.evaluate(
                gpsPos = uncachedP0,
                lookaheadCenter = uncachedP0,
                isValidatedOnline = true,
                nowElapsedMs = 2_000L,
                tileCache = freshCache
            )
            assertTrue(firstOnline is TileFetchAction.FetchFromOverpass)
            val firstCell = (firstOnline as TileFetchAction.FetchFromOverpass).cellKey
            freshCache.put(
                firstCell,
                listOf(RoadPolyline(91L, "residential", listOf(uncachedP0, GeoPoint(13.201, 77.601))))
            )
            coordinator.onFetchSucceeded(firstCell, uncachedP0, nowElapsedMs = 2_500L)

            // Moved <= 250 m (~111 m) into adjacent uncached cell after cooldown -> still HoldExisting
            val p100m = GeoPoint(13.2010, 77.6000)
            val movedOnly100m = coordinator.evaluate(
                gpsPos = p100m,
                lookaheadCenter = GeoPoint(13.2035, 77.6000),
                isValidatedOnline = true,
                nowElapsedMs = 20_000L,
                tileCache = freshCache
            )
            assertEquals(TileFetchAction.HoldExisting, movedOnly100m)

            // Moved > 250 m (~390 m) at 5s after last fetch (< 10s cooldown) -> HoldExisting
            val p390m = GeoPoint(13.2035, 77.6000)
            val during10sCooldown = coordinator.evaluate(
                gpsPos = p390m,
                lookaheadCenter = GeoPoint(13.2045, 77.6000),
                isValidatedOnline = true,
                nowElapsedMs = 7_000L,
                tileCache = freshCache
            )
            assertEquals(TileFetchAction.HoldExisting, during10sCooldown)

            // After 10s cooldown -> fetches next tile
            val pastCooldown = coordinator.evaluate(
                gpsPos = p390m,
                lookaheadCenter = GeoPoint(13.2045, 77.6000),
                isValidatedOnline = true,
                nowElapsedMs = 13_000L,
                tileCache = freshCache
            )
            assertTrue(pastCooldown is TileFetchAction.FetchFromOverpass)
            val secondCell = (pastCooldown as TileFetchAction.FetchFromOverpass).cellKey
            freshCache.put(
                secondCell,
                listOf(RoadPolyline(92L, "secondary", listOf(p390m, GeoPoint(13.205, 77.601))))
            )
            coordinator.onFetchSucceeded(secondCell, p390m, nowElapsedMs = 13_100L)

            // Move > 250 m further to p700m (past 10s cooldown) -> fetches 3rd tile, then fails with 429 Retry-After: 25
            val p700m = GeoPoint(13.2070, 77.6000)
            val thirdFetch = coordinator.evaluate(
                gpsPos = p700m,
                lookaheadCenter = p700m,
                isValidatedOnline = true,
                nowElapsedMs = 24_000L,
                tileCache = freshCache
            )
            assertTrue(thirdFetch is TileFetchAction.FetchFromOverpass)

            // Simulate HTTP 429 Retry-After: 25 -> must respect 25s backoff even after 12s
            coordinator.onFetchFailed(nowElapsedMs = 24_500L, retryAfterSeconds = 25L)
            assertEquals(
                TileFetchAction.HoldExisting,
                coordinator.evaluate(p700m, p700m, isValidatedOnline = true, nowElapsedMs = 36_000L, tileCache = freshCache)
            )
            assertTrue(
                coordinator.evaluate(p700m, p700m, isValidatedOnline = true, nowElapsedMs = 50_000L, tileCache = freshCache)
                    is TileFetchAction.FetchFromOverpass
            )

            // Revisiting first cell even offline -> ReuseCachedTile with 0 Overpass quota
            val revisitOffline = coordinator.evaluate(
                gpsPos = uncachedP0,
                lookaheadCenter = uncachedP0,
                isValidatedOnline = false,
                nowElapsedMs = 51_000L,
                tileCache = freshCache
            )
            assertTrue(revisitOffline is TileFetchAction.ReuseCachedTile)
        } finally {
            tempDir.deleteRecursively()
        }
    }
}
