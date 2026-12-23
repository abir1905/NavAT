package com.example.navat

import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import com.example.navat.data.NavAtDatabaseHelper
import com.example.navat.data.OfflineTripRepository
import com.example.navat.data.TripLeg
import com.example.navat.maps.GeoPoint
import com.example.navat.maps.OsrmRoutingClient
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
    fun parseAndPersistOneWayRoute_readsPreviewAndPolylineFromSqlite() {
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
                },
                {
                  "distance": 19200.0,
                  "duration": 1740.0,
                  "geometry": {
                    "coordinates": [
                      [77.5946, 12.9716],
                      [77.5980, 12.9735],
                      [77.5966, 12.9750]
                    ]
                  },
                  "legs": []
                }
              ]
            }
        """.trimIndent()

        val route = OsrmRoutingClient.parseOsrmJson(osrmJson)
        assertEquals(1, route.alternativePolylines.size)
        val repo = OfflineTripRepository(context)
        val summary = repo.saveOneWayRoute(
            destinationName = "Test Destination",
            sharedUrl = "https://maps.app.goo.gl/test",
            home = GeoPoint(12.9716, 77.5946),
            destination = GeoPoint(12.9750, 77.5966),
            route = route
        )

        assertEquals(18500.0, summary.distanceMeters, 0.1)
        assertEquals(1620.0, summary.durationSeconds, 0.1)
        assertEquals(3, summary.routePointCount)

        val loadedForNav = repo.loadTripLegForNavigation(summary.tripId, TripLeg.OUTBOUND)
        assertNotNull(loadedForNav)
        assertEquals(1, loadedForNav!!.alternativePolylines.size)
        assertEquals(3, loadedForNav.alternativePolylines[0].size)

        val latest = repo.getLatestTripSummary()
        assertNotNull(latest)
        assertEquals("Test Destination", latest!!.destinationName)
        assertEquals(1620.0, latest.durationSeconds, 0.1)

        val loadedPolyline = repo.loadTripPolyline(summary.tripId)
        assertEquals(3, loadedPolyline.size)

        val routePreviewPacket = repo.buildOfflinePreviewPacket(summary.tripId, TripLeg.OUTBOUND)
        assertNotNull(routePreviewPacket)
        assertTrue(routePreviewPacket!!.activeRouteLines.isNotEmpty())
        assertTrue(routePreviewPacket.backgroundStreetLines.isEmpty())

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

        val outGeomWithNodesOverpassJson = """
            {
              "remark": "partial memory notice",
              "elements": [
                {
                  "type": "way",
                  "id": 9991,
                  "nodes": [101, 102],
                  "tags": { "highway": "residential" },
                  "geometry": [
                    { "lat": 12.9500, "lon": 77.6000 },
                    { "lat": 12.9510, "lon": 77.6010 }
                  ]
                },
                {
                  "type": "node",
                  "id": 201,
                  "lat": 12.9520,
                  "lon": 77.6020
                },
                {
                  "type": "node",
                  "id": 202,
                  "lat": 12.9530,
                  "lon": 77.6030
                },
                {
                  "type": "way",
                  "id": 9992,
                  "nodes": [201, 202],
                  "tags": { "highway": "service" }
                }
              ]
            }
        """.trimIndent()
        val parsedOutGeom = com.example.navat.maps.OverpassRoadClient.parseOverpassWays(outGeomWithNodesOverpassJson)
        assertEquals(2, parsedOutGeom.size)
        assertEquals("residential", parsedOutGeom[0].highwayType)
        assertEquals("service", parsedOutGeom[1].highwayType)

        repo.saveTripRoadSegments(summary.tripId, parsedOutGeom)
        val cachedRoads = repo.loadTripRoadSegments(summary.tripId)
        assertEquals(2, cachedRoads.size)
        assertEquals(9991L, cachedRoads[0].osmWayId)
    }
}
