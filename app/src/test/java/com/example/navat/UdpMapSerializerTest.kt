package com.example.navat

import com.example.navat.navigation.CallAlertState
import com.example.navat.streaming.UdpLinkStatus
import com.example.navat.streaming.UdpMapSerializer
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.nio.charset.StandardCharsets

class UdpMapSerializerTest {

    @Test
    fun serialize_encodesExactLittleEndianHeaderAndSegments() {
        val packet = MapPacket(
            currentSpeedKmh = 48,
            distanceToNextTurnMeters = 320,
            totalRemainingDistanceKm = 12.6f, // 126 in 0.1 km units
            turnArrowType = TurnArrowType.ROUNDABOUT,
            backgroundStreetLines = listOf(
                MapLine(-10.2f, 20.6f, 100.4f, 150.1f)
            ),
            activeRouteLines = listOf(
                MapLine(120f, 236f, 120f, 10f),
                MapLine(120f, 10f, 40f, 10f)
            )
        )

        val bytes = UdpMapSerializer.serialize(packet, sequenceNumber = 0x1234)
        assertEquals(12 + (1 + 2) * 8, bytes.size)

        val buf = ByteBuffer.wrap(bytes).order(ByteOrder.LITTLE_ENDIAN)
        assertEquals(0x4D.toByte(), buf.get()) // 'M'
        assertEquals(0x50.toByte(), buf.get()) // 'P'
        assertEquals(0x1234.toShort(), buf.short) // seq
        assertEquals(48, buf.get().toInt() and 0xFF) // speed_kmh
        assertEquals(320, buf.short.toInt() and 0xFFFF) // dist_next_m
        assertEquals(126, buf.short.toInt() and 0xFFFF) // dist_rem_km10
        assertEquals(4, buf.get().toInt() and 0xFF) // turn_icon (4 = roundabout)
        assertEquals(1, buf.get().toInt() and 0xFF) // bg_seg_count
        assertEquals(2, buf.get().toInt() and 0xFF) // rt_seg_count

        // bg_segment[0]: (-10, 21, 100, 150)
        assertEquals((-10).toShort(), buf.short)
        assertEquals(21.toShort(), buf.short)
        assertEquals(100.toShort(), buf.short)
        assertEquals(150.toShort(), buf.short)

        // rt_segment[0]: (120, 236, 120, 10)
        assertEquals(120.toShort(), buf.short)
        assertEquals(236.toShort(), buf.short)
        assertEquals(120.toShort(), buf.short)
        assertEquals(10.toShort(), buf.short)
    }

    @Test
    fun serialize_capsSegmentsUnder550BytesAndEncodesAllTurnIcons() {
        val manyBg = (0 until 75).map { i -> MapLine(i.toFloat(), 0f, i.toFloat(), 50f) }
        val manyRt = (0 until 45).map { i -> MapLine(0f, i.toFloat(), 50f, i.toFloat()) }

        val packet = MapPacket(
            currentSpeedKmh = 300, // clamped to 255
            distanceToNextTurnMeters = 80_000, // clamped to 65535
            totalRemainingDistanceKm = 5.0f,
            turnArrowType = TurnArrowType.LEFT,
            backgroundStreetLines = manyBg,
            activeRouteLines = manyRt,
            recoveryBearingDeg = 45f // forces icon 5 (off-route compass)
        )

        val bytes = UdpMapSerializer.serialize(packet, sequenceNumber = 65_535)
        assertTrue("Expected <= 532 bytes (< 550), got ${bytes.size}", bytes.size <= 532)
        assertEquals(12 + 40 * 8 + 25 * 8, bytes.size)

        val buf = ByteBuffer.wrap(bytes).order(ByteOrder.LITTLE_ENDIAN)
        buf.position(4) // skip magic + seq
        assertEquals(255, buf.get().toInt() and 0xFF)
        assertEquals(65_535, buf.short.toInt() and 0xFFFF)
        assertEquals(50, buf.short.toInt() and 0xFFFF)
        assertEquals(5, buf.get().toInt() and 0xFF) // 5 = off-route compass
        assertEquals(40, buf.get().toInt() and 0xFF)
        assertEquals(25, buf.get().toInt() and 0xFF)

        // Check standard turn icon encodings 0..4
        assertEquals(0.toByte(), UdpMapSerializer.encodeTurnIcon(MapPacket(turnArrowType = TurnArrowType.STRAIGHT)))
        assertEquals(1.toByte(), UdpMapSerializer.encodeTurnIcon(MapPacket(turnArrowType = TurnArrowType.LEFT)))
        assertEquals(2.toByte(), UdpMapSerializer.encodeTurnIcon(MapPacket(turnArrowType = TurnArrowType.RIGHT)))
        assertEquals(3.toByte(), UdpMapSerializer.encodeTurnIcon(MapPacket(turnArrowType = TurnArrowType.U_TURN)))
        assertEquals(4.toByte(), UdpMapSerializer.encodeTurnIcon(MapPacket(turnArrowType = TurnArrowType.ROUNDABOUT)))
    }

    @Test
    fun serialize_whenIncomingCallRinging_writesIcon6AndMax24AsciiCallerBytes() {
        val packet = MapPacket(
            currentSpeedKmh = 37,
            distanceToNextTurnMeters = 200,
            totalRemainingDistanceKm = 4.2f,
            turnArrowType = TurnArrowType.RIGHT,
            backgroundStreetLines = listOf(MapLine(0f, 0f, 10f, 10f)),
            activeRouteLines = listOf(MapLine(10f, 10f, 20f, 20f))
        )

        val longCaller = "Very Long Rider Buddy Name 123456"
        val ringingBytes = UdpMapSerializer.serialize(
            packet = packet,
            sequenceNumber = 42,
            callState = CallAlertState(isRinging = true, callerLabel = longCaller)
        )

        // Header (12) + caller_len (1) + 24 ASCII bytes = 37 bytes
        assertEquals(12 + 1 + 24, ringingBytes.size)
        val buf = ByteBuffer.wrap(ringingBytes).order(ByteOrder.LITTLE_ENDIAN)
        assertEquals(0x4D.toByte(), buf.get())
        assertEquals(0x50.toByte(), buf.get())
        assertEquals(42.toShort(), buf.short)
        assertEquals(37, buf.get().toInt() and 0xFF)
        assertEquals(200, buf.short.toInt() and 0xFFFF)
        assertEquals(42, buf.short.toInt() and 0xFFFF)
        assertEquals(6, buf.get().toInt() and 0xFF) // turn_icon = 6 (INCOMING_CALL)
        assertEquals(0, buf.get().toInt() and 0xFF) // bg_seg_count = 0
        assertEquals(0, buf.get().toInt() and 0xFF) // rt_seg_count = 0

        val callerLen = buf.get().toInt() and 0xFF
        assertEquals(24, callerLen)
        val callerPayload = ByteArray(callerLen)
        buf.get(callerPayload)
        assertEquals(longCaller.take(24), String(callerPayload, StandardCharsets.US_ASCII))

        // When call ends, normal map packet resumes
        val resumedBytes = UdpMapSerializer.serialize(
            packet = packet,
            sequenceNumber = 43,
            callState = CallAlertState(isRinging = false)
        )
        assertEquals(12 + 2 * 8, resumedBytes.size)
        assertEquals(2, resumedBytes[9].toInt() and 0xFF) // turn_icon = 2 (RIGHT)
        assertEquals(1, resumedBytes[10].toInt() and 0xFF) // bg_seg_count = 1
        assertEquals(1, resumedBytes[11].toInt() and 0xFF) // rt_seg_count = 1
    }

    @Test
    fun udpLinkStatus_reportsEsp32BoundAndHotspotTestModes() {
        assertEquals(
            "Waiting for ESP32 Wi-Fi",
            UdpLinkStatus(isWifiBound = false, isStreaming = false, allowAnyWifi = false).connectionHeadline()
        )
        assertEquals(
            "Wi-Fi Bound • Streaming 50 Hz",
            UdpLinkStatus(isWifiBound = true, isStreaming = true, allowAnyWifi = false).connectionHeadline()
        )
        assertEquals(
            "Hotspot / Any Wi-Fi • Ready",
            UdpLinkStatus(isWifiBound = true, isStreaming = false, allowAnyWifi = true).connectionHeadline()
        )
        assertEquals(
            "Hotspot / Any Wi-Fi • Streaming 50 Hz",
            UdpLinkStatus(isWifiBound = true, isStreaming = true, allowAnyWifi = true).connectionHeadline()
        )
    }
}
