package com.example.navat

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class FakeRouteSimulatorTest {

    @Test
    fun initialPreviewPacket_hasStreetsRouteAndTurnInfo() {
        val simulator = FakeRouteSimulator()
        val packet = simulator.resetToInitialPreview()

        assertTrue(packet.backgroundStreetLines.isNotEmpty())
        assertTrue(packet.activeRouteLines.isNotEmpty())
        assertTrue(packet.currentSpeedKmh > 0)
        assertTrue(packet.distanceToNextTurnMeters > 0)
        assertTrue(packet.totalRemainingDistanceKm > 0f)
        assertEquals(TurnArrowType.LEFT, packet.turnArrowType)
    }

    @Test
    fun jumpBeforeTurn_producesEveryTurnArrowType() {
        val simulator = FakeRouteSimulator()
        for (turnType in TurnArrowType.entries) {
            val packet = simulator.jumpBeforeTurn(turnType)
            assertEquals("Expected turn arrow $turnType", turnType, packet.turnArrowType)
            assertTrue(packet.activeRouteLines.isNotEmpty())
        }
    }

    @Test
    fun steppingFullLoop_encountersAllTurnTypes() {
        val simulator = FakeRouteSimulator()
        val seenTurns = mutableSetOf<TurnArrowType>()

        repeat(600) {
            val packet = simulator.step(0.1f)
            seenTurns += packet.turnArrowType
        }

        assertEquals(TurnArrowType.entries.toSet(), seenTurns)
    }
}
