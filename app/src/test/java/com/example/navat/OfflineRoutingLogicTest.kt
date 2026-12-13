package com.example.navat

import com.example.navat.maps.GeoPoint
import com.example.navat.maps.NominatimClient
import com.example.navat.maps.OsmPlaceSearchClient
import com.example.navat.maps.OsrmRoutingClient
import com.example.navat.maps.OverpassRoadClient
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test
import java.io.IOException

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
}
