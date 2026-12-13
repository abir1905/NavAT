package com.example.navat

import com.example.navat.maps.GoogleMapsLinkExtractor
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Test

class GoogleMapsLinkExtractorTest {

    @Test
    fun extractFirstUrl_parsesShareTextWithTitleAndShortLink() {
        val shared = "Nandi Hills\nhttps://maps.app.goo.gl/XyZ123AbC"
        assertEquals(
            "https://maps.app.goo.gl/XyZ123AbC",
            GoogleMapsLinkExtractor.extractFirstUrl(shared)
        )
        assertEquals(
            "Nandi Hills",
            GoogleMapsLinkExtractor.extractSharedLabel(shared, null)
        )
    }

    @Test
    fun extractCoordinatesFromUrl_prioritizesExactPinOverViewportCenter() {
        val url = "https://www.google.com/maps/place/India+Gate/@28.6150000,77.2310000,15z/data=!3m1!4b1!4m6!3m5!1s0x390ce2daa9eb4d0b:0x717971125923e5d!8m2!3d28.612912!4d77.2295097"
        val point = GoogleMapsLinkExtractor.extractCoordinatesFromUrl(url)
        assertNotNull(point)
        assertEquals(28.612912, point!!.lat, 0.000001)
        assertEquals(77.2295097, point.lng, 0.000001)
    }

    @Test
    fun extractCoordinatesFromUrl_handlesQueryParamsAndConsentWrapper() {
        val wrapped = "https://consent.google.com/m?continue=https%3A%2F%2Fmaps.google.com%2F%3Fq%3D13.3702%2C77.6835"
        val point = GoogleMapsLinkExtractor.extractCoordinatesFromUrl(wrapped)
        assertNotNull(point)
        assertEquals(13.3702, point!!.lat, 0.0001)
        assertEquals(77.6835, point.lng, 0.0001)
    }

    @Test
    fun extractCoordinatesFromUrl_handlesAtCoordsAndRejectsOutOfBounds() {
        val url = "https://www.google.com/maps/@12.9715987,77.5945627,16z"
        val point = GoogleMapsLinkExtractor.extractCoordinatesFromUrl(url)
        assertNotNull(point)
        assertEquals(12.9715987, point!!.lat, 0.000001)
        assertEquals(77.5945627, point.lng, 0.000001)

        val invalid = "https://www.google.com/maps/@120.0,220.0,16z"
        assertNull(GoogleMapsLinkExtractor.extractCoordinatesFromUrl(invalid))
    }

    @Test
    fun parseLatLngInput_parsesValidAndRejectsInvalid() {
        val parsed = GoogleMapsLinkExtractor.parseLatLngInput("12.9716, 77.5946")
        assertNotNull(parsed)
        assertEquals(12.9716, parsed!!.lat, 0.0001)
        assertEquals(77.5946, parsed.lng, 0.0001)

        assertNull(GoogleMapsLinkExtractor.parseLatLngInput("not a coord"))
        assertNull(GoogleMapsLinkExtractor.parseLatLngInput("NaN, 77.5946"))
        assertNull(GoogleMapsLinkExtractor.parseLatLngInput(""))
    }
}
