package com.example.navat.streaming

import com.example.navat.HardwareDisplayPreviewView
import com.example.navat.MapLine
import com.example.navat.MapPacket
import com.example.navat.MapPoint
import com.example.navat.TurnArrowType
import com.example.navat.navigation.CallAlertState
import com.example.navat.navigation.HudRepository
import com.example.navat.navigation.LiveDisplayStyle
import com.example.navat.navigation.LiveProjectionScratch
import kotlin.math.roundToInt

/**
 * Serializes a 240 x 320 [MapPacket] frame (or zero-allocation [LiveProjectionScratch])
 * into a compact little-endian binary UDP datagram matching the ESP32 receiver struct layout,
 * followed by the backward-compatible 15-byte `'S','T'` style and Start/Destination marker trailer.
 */
object UdpMapSerializer {

    const val MAGIC_BYTE_0: Byte = 0x4D // 'M'
    const val MAGIC_BYTE_1: Byte = 0x50 // 'P'
    const val HEADER_BYTES = 12
    const val BYTES_PER_SEGMENT = 8
    const val MAX_BG_SEGMENTS = 40
    const val MAX_RT_SEGMENTS = 25
    const val MAX_CALLER_ASCII_BYTES = 24
    const val MAX_PACKET_BUFFER_BYTES = 600

    const val STYLE_TRAILER_BYTES = 15
    const val STYLE_TAG_0: Byte = 0x53 // 'S'
    const val STYLE_TAG_1: Byte = 0x54 // 'T'
    const val FLAG_HAS_START = 0x01
    const val FLAG_HAS_DEST = 0x02
    const val FLAG_IS_PREVIEW = 0x04

    const val MARKER_VISIBLE_MIN_X = -8
    const val MARKER_VISIBLE_MAX_X = 247
    const val MARKER_VISIBLE_MIN_Y = 47
    const val MARKER_VISIBLE_MAX_Y = 283

    const val ICON_STRAIGHT: Byte = 0
    const val ICON_LEFT: Byte = 1
    const val ICON_RIGHT: Byte = 2
    const val ICON_U_TURN: Byte = 3
    const val ICON_ROUNDABOUT: Byte = 4
    const val ICON_OFF_ROUTE_COMPASS: Byte = 5
    const val ICON_INCOMING_CALL: Byte = 6

    fun serialize(
        packet: MapPacket,
        sequenceNumber: Int,
        callState: CallAlertState = CallAlertState(),
        displayStyle: LiveDisplayStyle? = null
    ): ByteArray {
        val exactLen = computeSerializedLength(packet, callState)
        val out = ByteArray(exactLen)
        val written = serializeInto(packet, sequenceNumber, callState, out, displayStyle)
        return if (written == out.size) out else out.copyOf(written)
    }

    /**
     * Zero-allocation live 30 Hz path: writes header, scratch segments, and 15-byte `'S','T'` trailer
     * directly into caller-provided [outBuffer] (must be >= [MAX_PACKET_BUFFER_BYTES]) and returns byte count.
     */
    fun serializeScratchInto(
        scratch: LiveProjectionScratch,
        sequenceNumber: Int,
        callState: CallAlertState = CallAlertState(),
        outBuffer: ByteArray,
        displayStyle: LiveDisplayStyle? = null
    ): Int {
        if (callState.isRinging) {
            return serializeIncomingCallInto(
                speedKmh = scratch.outSpeedKmh,
                distanceToNextTurnMeters = scratch.outTurnDistanceMeters,
                totalRemainingDistanceKm = scratch.outTotalRemainingDistanceKm,
                sequenceNumber = sequenceNumber,
                callerLabel = callState.callerLabel,
                outBuffer = outBuffer
            )
        }

        val bgCount = scratch.outBgCount.coerceAtMost(MAX_BG_SEGMENTS)
        val rtCount = scratch.outRtCount.coerceAtMost(MAX_RT_SEGMENTS)
        val turnIcon = encodeTurnIconFromFields(scratch.outRecoveryBearingDeg, scratch.outTurnArrowType)

        var pos = writeHeaderInto(
            buf = outBuffer,
            sequenceNumber = sequenceNumber,
            speedKmh = scratch.outSpeedKmh,
            distanceToNextTurnMeters = scratch.outTurnDistanceMeters,
            totalRemainingDistanceKm = scratch.outTotalRemainingDistanceKm,
            turnIcon = turnIcon,
            bgSegCount = bgCount,
            rtSegCount = rtCount
        )

        for (i in 0 until bgCount) {
            pos = writeSegmentFloatsInto(
                outBuffer,
                pos,
                scratch.outBgStartX[i],
                scratch.outBgStartY[i],
                scratch.outBgEndX[i],
                scratch.outBgEndY[i]
            )
        }
        for (i in 0 until rtCount) {
            pos = writeSegmentFloatsInto(
                outBuffer,
                pos,
                scratch.outRtStartX[i],
                scratch.outRtStartY[i],
                scratch.outRtEndX[i],
                scratch.outRtEndY[i]
            )
        }

        return writeStyleTrailerFieldsInto(
            buf = outBuffer,
            offset = pos,
            isStaticOverview = false,
            hasStartPoint = scratch.outHasStartMarker,
            rawStartX = scratch.outStartX,
            rawStartY = scratch.outStartY,
            hasDestPoint = scratch.outHasDestMarker,
            rawDestX = scratch.outDestX,
            rawDestY = scratch.outDestY,
            displayStyle = displayStyle
        )
    }

    /** Writes a [MapPacket] into [outBuffer] with zero intermediate [ByteBuffer] allocations. */
    fun serializeInto(
        packet: MapPacket,
        sequenceNumber: Int,
        callState: CallAlertState = CallAlertState(),
        outBuffer: ByteArray,
        displayStyle: LiveDisplayStyle? = null
    ): Int {
        if (callState.isRinging) {
            return serializeIncomingCallInto(
                speedKmh = packet.currentSpeedKmh,
                distanceToNextTurnMeters = packet.distanceToNextTurnMeters,
                totalRemainingDistanceKm = packet.totalRemainingDistanceKm,
                sequenceNumber = sequenceNumber,
                callerLabel = callState.callerLabel,
                outBuffer = outBuffer
            )
        }

        val bgSegments = if (packet.alternateRouteLines.isNotEmpty()) {
            (packet.alternateRouteLines + packet.backgroundStreetLines).take(MAX_BG_SEGMENTS)
        } else {
            selectClosestSegments(packet.backgroundStreetLines, MAX_BG_SEGMENTS)
        }
        val rtSegments = packet.activeRouteLines.take(MAX_RT_SEGMENTS)

        var pos = writeHeaderInto(
            buf = outBuffer,
            sequenceNumber = sequenceNumber,
            speedKmh = packet.currentSpeedKmh,
            distanceToNextTurnMeters = packet.distanceToNextTurnMeters,
            totalRemainingDistanceKm = packet.totalRemainingDistanceKm,
            turnIcon = encodeTurnIcon(packet),
            bgSegCount = bgSegments.size,
            rtSegCount = rtSegments.size
        )

        for (i in bgSegments.indices) {
            val seg = bgSegments[i]
            pos = writeSegmentFloatsInto(outBuffer, pos, seg.startX, seg.startY, seg.endX, seg.endY)
        }
        for (i in rtSegments.indices) {
            val seg = rtSegments[i]
            pos = writeSegmentFloatsInto(outBuffer, pos, seg.startX, seg.startY, seg.endX, seg.endY)
        }

        val startPt = packet.overviewStartPoint
        val destPt = packet.overviewEndPoint
        return writeStyleTrailerFieldsInto(
            buf = outBuffer,
            offset = pos,
            isStaticOverview = packet.isStaticOverview,
            hasStartPoint = startPt != null,
            rawStartX = startPt?.x ?: 0f,
            rawStartY = startPt?.y ?: 0f,
            hasDestPoint = destPt != null,
            rawDestX = destPt?.x ?: 0f,
            rawDestY = destPt?.y ?: 0f,
            displayStyle = displayStyle
        )
    }

    private fun computeSerializedLength(packet: MapPacket, callState: CallAlertState): Int {
        if (callState.isRinging) {
            val clean = callState.callerLabel.trim().ifEmpty { "Incoming Call" }
            val callerLen = clean.length.coerceAtMost(MAX_CALLER_ASCII_BYTES)
            return HEADER_BYTES + 1 + callerLen
        }
        val bgCount = if (packet.alternateRouteLines.isNotEmpty()) {
            (packet.alternateRouteLines.size + packet.backgroundStreetLines.size).coerceAtMost(MAX_BG_SEGMENTS)
        } else {
            packet.backgroundStreetLines.size.coerceAtMost(MAX_BG_SEGMENTS)
        }
        val rtCount = packet.activeRouteLines.size.coerceAtMost(MAX_RT_SEGMENTS)
        return HEADER_BYTES + (bgCount + rtCount) * BYTES_PER_SEGMENT + STYLE_TRAILER_BYTES
    }

    /** Converts 32-bit ARGB color to 16-bit RGB565 (`R5 G6 B5`). */
    fun argbToRgb565(argb: Int): Int = HudRepository.argbToRgb565(argb)

    /** Returns true if a projected marker point lies inside the visible HUD map bounds (`-8..247`, `47..283`). */
    fun isMarkerInVisibleBounds(point: MapPoint?): Boolean {
        if (point == null) return false
        return isMarkerInVisibleBoundsCoords(point.x, point.y)
    }

    fun isMarkerInVisibleBoundsCoords(x: Float, y: Float): Boolean {
        if (!x.isFinite() || !y.isFinite()) return false
        val sx = x.roundToInt()
        val sy = y.roundToInt()
        return sx in MARKER_VISIBLE_MIN_X..MARKER_VISIBLE_MAX_X &&
            sy in MARKER_VISIBLE_MIN_Y..MARKER_VISIBLE_MAX_Y
    }

    private fun writeStyleTrailerFieldsInto(
        buf: ByteArray,
        offset: Int,
        isStaticOverview: Boolean,
        hasStartPoint: Boolean,
        rawStartX: Float,
        rawStartY: Float,
        hasDestPoint: Boolean,
        rawDestX: Float,
        rawDestY: Float,
        displayStyle: LiveDisplayStyle?
    ): Int {
        val routeWidthPx = displayStyle?.routeWidthPx ?: HudRepository.liveRouteWidthPx
        val arrowScale = displayStyle?.arrowScale ?: HudRepository.liveArrowScale
        val color565 = if (displayStyle != null) {
            argbToRgb565(displayStyle.routeColorArgb)
        } else {
            HudRepository.liveRouteColor565
        }

        val widthByte = routeWidthPx.roundToInt().coerceIn(1, 10).toByte()
        val arrowScale10Byte = (arrowScale * 10f).roundToInt().coerceIn(3, 25).toByte()

        val hasStart = hasStartPoint && isMarkerInVisibleBoundsCoords(rawStartX, rawStartY)
        val hasDest = hasDestPoint && isMarkerInVisibleBoundsCoords(rawDestX, rawDestY)

        var flags = 0
        if (hasStart) flags = flags or FLAG_HAS_START
        if (hasDest) flags = flags or FLAG_HAS_DEST
        if (isStaticOverview) flags = flags or FLAG_IS_PREVIEW

        val startX = if (hasStartPoint && rawStartX.isFinite()) toClampedInt16(rawStartX) else 0
        val startY = if (hasStartPoint && rawStartY.isFinite()) toClampedInt16(rawStartY) else 0
        val destX = if (hasDestPoint && rawDestX.isFinite()) toClampedInt16(rawDestX) else 0
        val destY = if (hasDestPoint && rawDestY.isFinite()) toClampedInt16(rawDestY) else 0

        var pos = offset
        buf[pos++] = STYLE_TAG_0
        buf[pos++] = STYLE_TAG_1
        buf[pos++] = widthByte
        buf[pos++] = arrowScale10Byte
        pos = putShortLe(buf, pos, color565)
        buf[pos++] = flags.toByte()
        pos = putShortLe(buf, pos, startX)
        pos = putShortLe(buf, pos, startY)
        pos = putShortLe(buf, pos, destX)
        pos = putShortLe(buf, pos, destY)
        return pos
    }

    private fun serializeIncomingCallInto(
        speedKmh: Int,
        distanceToNextTurnMeters: Int,
        totalRemainingDistanceKm: Float,
        sequenceNumber: Int,
        callerLabel: String,
        outBuffer: ByteArray
    ): Int {
        var pos = writeHeaderInto(
            buf = outBuffer,
            sequenceNumber = sequenceNumber,
            speedKmh = speedKmh,
            distanceToNextTurnMeters = distanceToNextTurnMeters,
            totalRemainingDistanceKm = totalRemainingDistanceKm,
            turnIcon = ICON_INCOMING_CALL,
            bgSegCount = 0,
            rtSegCount = 0
        )
        val clean = callerLabel.trim().ifEmpty { "Incoming Call" }
        val cappedLen = clean.length.coerceAtMost(MAX_CALLER_ASCII_BYTES)
        outBuffer[pos++] = cappedLen.toByte()
        for (i in 0 until cappedLen) {
            val code = clean[i].code
            outBuffer[pos++] = if (code in 0x20..0x7E) code.toByte() else '?'.code.toByte()
        }
        return pos
    }

    private fun writeHeaderInto(
        buf: ByteArray,
        sequenceNumber: Int,
        speedKmh: Int,
        distanceToNextTurnMeters: Int,
        totalRemainingDistanceKm: Float,
        turnIcon: Byte,
        bgSegCount: Int,
        rtSegCount: Int
    ): Int {
        var pos = 0
        buf[pos++] = MAGIC_BYTE_0
        buf[pos++] = MAGIC_BYTE_1
        pos = putShortLe(buf, pos, sequenceNumber and 0xFFFF)
        buf[pos++] = speedKmh.coerceIn(0, 255).toByte()
        pos = putShortLe(buf, pos, distanceToNextTurnMeters.coerceIn(0, 65_535))
        pos = putShortLe(
            buf,
            pos,
            (totalRemainingDistanceKm * 10f).roundToInt().coerceIn(0, 65_535)
        )
        buf[pos++] = turnIcon
        buf[pos++] = bgSegCount.toByte()
        buf[pos++] = rtSegCount.toByte()
        return pos
    }

    fun toAsciiBytes(label: String, maxLen: Int = MAX_CALLER_ASCII_BYTES): ByteArray {
        val clean = label.trim().ifEmpty { "Incoming Call" }
        val cappedLen = clean.length.coerceAtMost(maxLen)
        val out = ByteArray(cappedLen)
        for (i in 0 until cappedLen) {
            val code = clean[i].code
            out[i] = if (code in 0x20..0x7E) code.toByte() else '?'.code.toByte()
        }
        return out
    }

    fun encodeTurnIcon(packet: MapPacket): Byte =
        encodeTurnIconFromFields(packet.recoveryBearingDeg, packet.turnArrowType)

    private fun encodeTurnIconFromFields(recoveryBearingDeg: Float?, turnArrowType: TurnArrowType): Byte {
        if (recoveryBearingDeg != null) {
            return ICON_OFF_ROUTE_COMPASS
        }
        return when (turnArrowType) {
            TurnArrowType.STRAIGHT -> ICON_STRAIGHT
            TurnArrowType.LEFT -> ICON_LEFT
            TurnArrowType.RIGHT -> ICON_RIGHT
            TurnArrowType.U_TURN -> ICON_U_TURN
            TurnArrowType.ROUNDABOUT -> ICON_ROUNDABOUT
        }
    }

    private fun selectClosestSegments(lines: List<MapLine>, limit: Int): List<MapLine> {
        if (lines.size <= limit) return lines
        val anchorX = HardwareDisplayPreviewView.RIDER_ANCHOR_X_PX
        val anchorY = HardwareDisplayPreviewView.RIDER_ANCHOR_Y_PX
        return lines
            .sortedBy { seg ->
                val midX = (seg.startX + seg.endX) * 0.5f - anchorX
                val midY = (seg.startY + seg.endY) * 0.5f - anchorY
                midX * midX + midY * midY
            }
            .take(limit)
    }

    private fun writeSegmentFloatsInto(
        buf: ByteArray,
        offset: Int,
        startX: Float,
        startY: Float,
        endX: Float,
        endY: Float
    ): Int {
        var pos = offset
        pos = putShortLe(buf, pos, toClampedInt16(startX))
        pos = putShortLe(buf, pos, toClampedInt16(startY))
        pos = putShortLe(buf, pos, toClampedInt16(endX))
        pos = putShortLe(buf, pos, toClampedInt16(endY))
        return pos
    }

    private fun putShortLe(buf: ByteArray, offset: Int, value: Int): Int {
        buf[offset] = (value and 0xFF).toByte()
        buf[offset + 1] = ((value ushr 8) and 0xFF).toByte()
        return offset + 2
    }

    private fun toClampedInt16(value: Float): Int =
        value.roundToInt().coerceIn(Short.MIN_VALUE.toInt(), Short.MAX_VALUE.toInt())
}
