package com.example.navat

import com.example.navat.navigation.CallAlertState
import com.example.navat.navigation.LiveDisplayStyle
import com.example.navat.navigation.LiveProjectionScratch
import com.example.navat.streaming.UdpLinkStatus
import com.example.navat.streaming.UdpMapSerializer
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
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
        assertEquals(12 + (1 + 2) * 8 + 15, bytes.size)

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
    fun serialize_capsSegmentsUnder547BytesAndEncodesAllTurnIcons() {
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
        assertTrue("Expected <= 547 bytes, got ${bytes.size}", bytes.size <= 547)
        assertEquals(12 + 40 * 8 + 25 * 8 + 15, bytes.size)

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

        // When call ends, normal map packet resumes with 15-byte ST trailer
        val resumedBytes = UdpMapSerializer.serialize(
            packet = packet,
            sequenceNumber = 43,
            callState = CallAlertState(isRinging = false)
        )
        assertEquals(12 + 2 * 8 + 15, resumedBytes.size)
        assertEquals(2, resumedBytes[9].toInt() and 0xFF) // turn_icon = 2 (RIGHT)
        assertEquals(1, resumedBytes[10].toInt() and 0xFF) // bg_seg_count = 1
        assertEquals(1, resumedBytes[11].toInt() and 0xFF) // rt_seg_count = 1
    }

    @Test
    fun serialize_appendsExact15ByteStyleAndMarkerTrailerWithRgb565AndFlags() {
        // Check exact ARGB -> RGB565 conversion: (((r & 0xF8) << 8) | ((g & 0xFC) << 3) | (b >>> 3))
        assertEquals(0x075F, UdpMapSerializer.argbToRgb565(0xFF00E8FF.toInt())) // Cyan
        assertEquals(0xFB60, UdpMapSerializer.argbToRgb565(0xFFFF6D00.toInt())) // Orange
        assertEquals(0xF800, UdpMapSerializer.argbToRgb565(0xFFFF0000.toInt())) // Pure Red
        assertEquals(0x07E0, UdpMapSerializer.argbToRgb565(0xFF00FF00.toInt())) // Pure Green
        assertEquals(0x001F, UdpMapSerializer.argbToRgb565(0xFF0000FF.toInt())) // Pure Blue

        // Preview Journey packet with visible Start and Dest markers
        val previewPacket = MapPacket(
            backgroundStreetLines = listOf(MapLine(15f, 70f, 120f, 140f)),
            activeRouteLines = listOf(MapLine(20f, 260f, 210f, 80f)),
            isStaticOverview = true,
            overviewStartPoint = MapPoint(20.4f, 260.2f),
            overviewEndPoint = MapPoint(210.6f, 79.8f)
        )
        val previewStyle = LiveDisplayStyle(
            mapZoom = 1.0f,
            routeWidthPx = 7f,
            arrowScale = 1.3f,
            routeColorArgb = 0xFFFF6D00.toInt()
        )
        val previewBytes = UdpMapSerializer.serialize(previewPacket, sequenceNumber = 99, displayStyle = previewStyle)
        val trailerOffset = 12 + (1 + 1) * 8
        assertEquals(trailerOffset + 15, previewBytes.size)
        assertTrue(previewBytes.size <= 547)

        val buf = ByteBuffer.wrap(previewBytes).order(ByteOrder.LITTLE_ENDIAN)
        buf.position(trailerOffset)
        assertEquals(0x53.toByte(), buf.get()) // +0: 'S'
        assertEquals(0x54.toByte(), buf.get()) // +1: 'T'
        assertEquals(7, buf.get().toInt() and 0xFF) // +2: routeWidthPx
        assertEquals(13, buf.get().toInt() and 0xFF) // +3: arrowScale10 = round(1.3 * 10)
        assertEquals(0xFB60, buf.short.toInt() and 0xFFFF) // +4..+5: RGB565 LE
        assertEquals(0x07, buf.get().toInt() and 0xFF) // +6: flags (hasStart | hasDest | isPreview)
        assertEquals(20.toShort(), buf.short) // +7..+8: startX
        assertEquals(260.toShort(), buf.short) // +9..+10: startY
        assertEquals(211.toShort(), buf.short) // +11..+12: destX
        assertEquals(80.toShort(), buf.short) // +13..+14: destY

        // Clamping extremes & off-screen Dest marker in live navigation (isPreview = false)
        val clampedStyle = LiveDisplayStyle(
            mapZoom = 1.0f,
            routeWidthPx = 18f, // clamped to 10
            arrowScale = 3.2f, // clamped *10 to 25
            routeColorArgb = 0xFF00FF88.toInt()
        )
        val liveOffscreenDest = MapPacket(
            isStaticOverview = false,
            overviewStartPoint = MapPoint(-8.0f, 283.0f), // exact visible edge (-8..247, 47..283)
            overviewEndPoint = MapPoint(248.0f, 120.0f) // just outside x > 247 -> hasDest = 0
        )
        val liveBytes = UdpMapSerializer.serialize(liveOffscreenDest, sequenceNumber = 100, displayStyle = clampedStyle)
        assertEquals(12 + 15, liveBytes.size)
        val liveBuf = ByteBuffer.wrap(liveBytes).order(ByteOrder.LITTLE_ENDIAN)
        liveBuf.position(12)
        assertEquals('S'.code.toByte(), liveBuf.get())
        assertEquals('T'.code.toByte(), liveBuf.get())
        assertEquals(10, liveBuf.get().toInt() and 0xFF)
        assertEquals(25, liveBuf.get().toInt() and 0xFF)
        assertEquals(UdpMapSerializer.argbToRgb565(0xFF00FF88.toInt()), liveBuf.short.toInt() and 0xFFFF)
        assertEquals(0x01, liveBuf.get().toInt() and 0xFF) // only hasStart=1; hasDest=0; isPreview=0
        assertEquals((-8).toShort(), liveBuf.short)
        assertEquals(283.toShort(), liveBuf.short)
        assertEquals(248.toShort(), liveBuf.short)
        assertEquals(120.toShort(), liveBuf.short)

        // Floor clamps & visibility boundary checks
        assertTrue(UdpMapSerializer.isMarkerInVisibleBounds(MapPoint(0f, 47f)))
        assertTrue(UdpMapSerializer.isMarkerInVisibleBounds(MapPoint(247f, 283f)))
        assertFalse(UdpMapSerializer.isMarkerInVisibleBounds(MapPoint(-9f, 100f)))
        assertFalse(UdpMapSerializer.isMarkerInVisibleBounds(MapPoint(100f, 46f)))
        assertFalse(UdpMapSerializer.isMarkerInVisibleBounds(MapPoint(100f, 284f)))

        val minClampedBytes = UdpMapSerializer.serialize(
            MapPacket(isStaticOverview = false),
            sequenceNumber = 1,
            displayStyle = LiveDisplayStyle(routeWidthPx = 0f, arrowScale = 0.1f, routeColorArgb = 0xFF00E8FF.toInt())
        )
        assertEquals(1, minClampedBytes[12 + 2].toInt() and 0xFF) // width clamped min 1
        assertEquals(3, minClampedBytes[12 + 3].toInt() and 0xFF) // arrowScale10 clamped min 3
        assertEquals(0x00, minClampedBytes[12 + 6].toInt() and 0xFF) // flags = 0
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

    @Test
    fun serializeScratchInto_matchesSerializeByteForByteForLiveAndCallAlert() {
        val scratch = LiveProjectionScratch().apply {
            outSpeedKmh = 64
            outTurnDistanceMeters = 285
            outTotalRemainingDistanceKm = 8.4f
            outTurnArrowType = TurnArrowType.RIGHT
            outRecoveryBearingDeg = null
            outBgCount = 2
            outBgStartX[0] = 10f; outBgStartY[0] = 70f; outBgEndX[0] = 200f; outBgEndY[0] = 160f
            outBgStartX[1] = 45f; outBgStartY[1] = 90f; outBgEndX[1] = 130f; outBgEndY[1] = 210f
            outRtCount = 2
            outRtStartX[0] = 120f; outRtStartY[0] = 236f; outRtEndX[0] = 120f; outRtEndY[0] = 140f
            outRtStartX[1] = 120f; outRtStartY[1] = 140f; outRtEndX[1] = 195f; outRtEndY[1] = 140f
            outHasStartMarker = true
            outStartX = 120f
            outStartY = 236f
            outHasDestMarker = true
            outDestX = 195f
            outDestY = 140f
        }
        val style = LiveDisplayStyle(
            mapZoom = 1.25f,
            routeWidthPx = 7f,
            arrowScale = 1.4f,
            routeColorArgb = 0xFFFF6D00.toInt()
        )
        val scratchPacket = scratch.toMapPacket()
        val expected = UdpMapSerializer.serialize(scratchPacket, sequenceNumber = 42, displayStyle = style)
        val actualBuf = ByteArray(UdpMapSerializer.MAX_PACKET_BUFFER_BYTES)
        val written = UdpMapSerializer.serializeScratchInto(
            scratch = scratch,
            sequenceNumber = 42,
            outBuffer = actualBuf,
            displayStyle = style
        )
        assertEquals(expected.size, written)
        assertTrue(expected.contentEquals(actualBuf.copyOf(written)))

        // Also verify Incoming Call mode byte parity
        val callState = CallAlertState(isRinging = true, callerLabel = "Dad")
        val expectedCall = UdpMapSerializer.serialize(scratchPacket, sequenceNumber = 43, callState = callState, displayStyle = style)
        val writtenCall = UdpMapSerializer.serializeScratchInto(
            scratch = scratch,
            sequenceNumber = 43,
            callState = callState,
            outBuffer = actualBuf,
            displayStyle = style
        )
        assertEquals(expectedCall.size, writtenCall)
        assertTrue(expectedCall.contentEquals(actualBuf.copyOf(writtenCall)))
    }
}
