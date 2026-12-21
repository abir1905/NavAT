package com.example.navat

import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import com.example.navat.data.NavAtDatabaseHelper
import com.example.navat.data.OfflineTripRepository
import com.example.navat.data.TripLeg
import com.example.navat.maps.GeoPoint
import com.example.navat.maps.OsrmRoutingClient
import com.example.navat.maps.OverpassRoadClient
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class OfflineTripRepositoryInstrumentedTest {

    private val context = InstrumentationRegistry.getInstrumentation().targetContext

    @Before
    fun cleanDatabase() {
        context.deleteDatabase(NavAtDatabaseHelper.DATABASE_NAME)
    }

    @Test
    fun parseAndPersistRoundTrip_readsOfflinePreviewPacketFromSqlite() {
        val osrmJson = """
            {
              "code": "Ok",
              "routes": [
                {
                  "distance": 18500.0,
                  "duration": 1620.0,
                  "geometry": {
                    "coordinates": [
                      [77.5946, 12.9716],
                      [77.5956, 12.9730],
                      [77.5966, 12.9750]
                    ]
                  },
                  "legs": [
                    {
                      "steps": [
                        {
                          "distance": 500.0,
                          "name": "MG Road",
                          "maneuver": {
                            "type": "turn",
                            "modifier": "left",
                            "location": [77.5956, 12.9730]
                          }
                        }
                      ]
                    }
                  ]
                }
              ]
            }
        """.trimIndent()

        val overpassJson = """
            {
              "elements": [
                { "type": "node", "id": 10, "lat": 12.9715, "lon": 77.5945 },
                { "type": "node", "id": 11, "lat": 12.9725, "lon": 77.5955 },
                {
                  "type": "way",
                  "id": 1001,
                  "tags": { "highway": "service" },
                  "nodes": [10, 11]
                }
              ]
            }
        """.trimIndent()

        val outbound = OsrmRoutingClient.parseOsrmJson(osrmJson)
        val returnLeg = OsrmRoutingClient.parseOsrmJson(osrmJson)
        val roads = OverpassRoadClient.parseOverpassWays(overpassJson)

        val repo = OfflineTripRepository(context)
        val summary = repo.saveRoundTrip(
            destinationName = "Test Destination",
            sharedUrl = "https://maps.app.goo.gl/test",
            home = GeoPoint(12.9716, 77.5946),
            destination = GeoPoint(12.9750, 77.5966),
            outbound = outbound,
            returnLeg = returnLeg,
            roadSegments = roads
        )

        assertEquals(18500.0, summary.outboundDistanceMeters, 0.1)
        assertEquals(1, summary.roadSegmentCount)

        val latest = repo.getLatestTripSummary()
        assertNotNull(latest)
        assertEquals("Test Destination", latest!!.destinationName)

        val outboundPacket = repo.buildOfflinePreviewPacket(summary.tripId, TripLeg.OUTBOUND)
        assertNotNull(outboundPacket)
        assertTrue(outboundPacket!!.activeRouteLines.isNotEmpty())
        assertTrue(outboundPacket.backgroundStreetLines.isNotEmpty())

        val photonGeoJson = """
            {
              "type": "FeatureCollection",
              "features": [
                {
                  "type": "Feature",
                  "geometry": { "type": "Point", "coordinates": [77.6835, 13.3702] },
                  "properties": { "name": "Nandi Hills", "city": "Chikkaballapur", "state": "Karnataka", "country": "India" }
                }
              ]
            }
        """.trimIndent()
        val parsedResults = com.example.navat.maps.OsmPlaceSearchClient.parsePhotonGeoJson(200, photonGeoJson)
        assertEquals(1, parsedResults.size)
        assertEquals("Nandi Hills", parsedResults[0].title)
        assertEquals(13.3702, parsedResults[0].lat, 0.0001)
        assertEquals(77.6835, parsedResults[0].lng, 0.0001)

        val monitor = com.example.navat.service.CallStateMonitor(context)
        monitor.start()
        monitor.stop()
        monitor.start()
        monitor.handleCallStateChange(android.telephony.TelephonyManager.CALL_STATE_RINGING, "+919876543210")
        assertTrue(com.example.navat.navigation.HudRepository.callState.value.isRinging)
        monitor.handleCallStateChange(android.telephony.TelephonyManager.CALL_STATE_OFFHOOK, null)
        assertEquals(false, com.example.navat.navigation.HudRepository.callState.value.isRinging)
        monitor.dispose()
        monitor.dispose()
    }
}
