package com.example.navat.streaming

import com.example.navat.HardwareDisplayPreviewView
import com.example.navat.MapLine
import com.example.navat.MapPacket
import com.example.navat.TurnArrowType
import com.example.navat.navigation.CallAlertState
import java.nio.ByteBuffer
import java.nio.ByteOrder
import kotlin.math.roundToInt

/**
 * Serializes a 240 x 320 [MapPacket] frame (or an active [CallAlertState] ringing overlay)
 * into a compact little-endian binary UDP datagram matching the ESP32 receiver struct layout.
 */
object UdpMapSerializer {

    const val MAGIC_BYTE_0: Byte = 0x4D // 'M'
    const val MAGIC_BYTE_1: Byte = 0x50 // 'P'
    const val HEADER_BYTES = 12
    const val BYTES_PER_SEGMENT = 8
    const val MAX_BG_SEGMENTS = 40
    const val MAX_RT_SEGMENTS = 25
    const val MAX_CALLER_ASCII_BYTES = 24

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
        callState: CallAlertState = CallAlertState()
    ): ByteArray {
        if (callState.isRinging) {
            return serializeIncomingCall(packet, sequenceNumber, callState.callerLabel)
        }

        val bgSegments = if (packet.alternateRouteLines.isNotEmpty()) {
            (packet.alternateRouteLines + packet.backgroundStreetLines).take(MAX_BG_SEGMENTS)
        } else {
            selectClosestSegments(packet.backgroundStreetLines, MAX_BG_SEGMENTS)
        }
        val rtSegments = packet.activeRouteLines.take(MAX_RT_SEGMENTS)

        val totalBytes = HEADER_BYTES + (bgSegments.size + rtSegments.size) * BYTES_PER_SEGMENT
        val buffer = ByteBuffer.allocate(totalBytes).order(ByteOrder.LITTLE_ENDIAN)

        writeCommonHeader(
            buffer = buffer,
            packet = packet,
            sequenceNumber = sequenceNumber,
            turnIcon = encodeTurnIcon(packet),
            bgSegCount = bgSegments.size,
            rtSegCount = rtSegments.size
        )

        for (seg in bgSegments) {
            writeSegment(buffer, seg)
        }
        for (seg in rtSegments) {
            writeSegment(buffer, seg)
        }

        return buffer.array()
    }

    private fun serializeIncomingCall(
        packet: MapPacket,
        sequenceNumber: Int,
        callerLabel: String
    ): ByteArray {
        val callerBytes = toAsciiBytes(callerLabel, MAX_CALLER_ASCII_BYTES)
        val totalBytes = HEADER_BYTES + 1 + callerBytes.size
        val buffer = ByteBuffer.allocate(totalBytes).order(ByteOrder.LITTLE_ENDIAN)

        writeCommonHeader(
            buffer = buffer,
            packet = packet,
            sequenceNumber = sequenceNumber,
            turnIcon = ICON_INCOMING_CALL,
            bgSegCount = 0,
            rtSegCount = 0
        )
        buffer.put(callerBytes.size.toByte())
        buffer.put(callerBytes)
        return buffer.array()
    }

    private fun writeCommonHeader(
        buffer: ByteBuffer,
        packet: MapPacket,
        sequenceNumber: Int,
        turnIcon: Byte,
        bgSegCount: Int,
        rtSegCount: Int
    ) {
        buffer.put(MAGIC_BYTE_0)
        buffer.put(MAGIC_BYTE_1)
        buffer.putShort((sequenceNumber and 0xFFFF).toShort())
        buffer.put(packet.currentSpeedKmh.coerceIn(0, 255).toByte())
        buffer.putShort(packet.distanceToNextTurnMeters.coerceIn(0, 65_535).toShort())
        buffer.putShort(
            (packet.totalRemainingDistanceKm * 10f)
                .roundToInt()
                .coerceIn(0, 65_535)
                .toShort()
        )
        buffer.put(turnIcon)
        buffer.put(bgSegCount.toByte())
        buffer.put(rtSegCount.toByte())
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

    fun encodeTurnIcon(packet: MapPacket): Byte {
        if (packet.recoveryBearingDeg != null) {
            return ICON_OFF_ROUTE_COMPASS
        }
        return when (packet.turnArrowType) {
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

    private fun writeSegment(buffer: ByteBuffer, seg: MapLine) {
        buffer.putShort(toClampedShort(seg.startX))
        buffer.putShort(toClampedShort(seg.startY))
        buffer.putShort(toClampedShort(seg.endX))
        buffer.putShort(toClampedShort(seg.endY))
    }

    private fun toClampedShort(value: Float): Short {
        return value.roundToInt()
            .coerceIn(Short.MIN_VALUE.toInt(), Short.MAX_VALUE.toInt())
            .toShort()
    }
}
