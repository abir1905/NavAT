package com.example.navat

import com.example.navat.navigation.CallAlertState
import com.example.navat.navigation.HudTransportMode
import com.example.navat.streaming.Esp32BluetoothTransmitter
import com.example.navat.streaming.UdpMapSerializer
import org.junit.Assert.assertEquals
import org.junit.Test
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.UUID

class Esp32BluetoothTransmitterTest {

    @Test
    fun sppUuid_matchesStandardClassicSerialPortProfile() {
        assertEquals(
            UUID.fromString("00001101-0000-1000-8000-00805F9B34FB"),
            Esp32BluetoothTransmitter.SPP_UUID
        )
        assertEquals("DisplayESP", Esp32BluetoothTransmitter.DEFAULT_DEVICE_NAME)
        assertEquals(50L, Esp32BluetoothTransmitter.BT_FRAME_INTERVAL_MS)
        assertEquals(2_000L, Esp32BluetoothTransmitter.BT_RECONNECT_DELAY_MS)
    }

    @Test
    fun framePayload_prependsSyncBytesAndLittleEndianLengthBeforeMpPayload() {
        val packet = MapPacket(
            currentSpeedKmh = 48,
            distanceToNextTurnMeters = 240,
            totalRemainingDistanceKm = 12.6f,
            turnArrowType = TurnArrowType.RIGHT,
            backgroundStreetLines = listOf(MapLine(10f, 20f, 110f, 220f)),
            activeRouteLines = listOf(MapLine(120f, 270f, 120f, 140f))
        )

        val mpPayload = UdpMapSerializer.serialize(packet, sequenceNumber = 42)
        val framed = Esp32BluetoothTransmitter.framePayload(mpPayload)

        assertEquals(4 + mpPayload.size, framed.size)
        assertEquals(0xAA.toByte(), framed[0])
        assertEquals(0x55.toByte(), framed[1])
        assertEquals((mpPayload.size and 0xFF).toByte(), framed[2])
        assertEquals(((mpPayload.size shr 8) and 0xFF).toByte(), framed[3])

        // Verify payload immediately follows untouched ("MP" magic + sequence 42)
        assertEquals(UdpMapSerializer.MAGIC_BYTE_0, framed[4])
        assertEquals(UdpMapSerializer.MAGIC_BYTE_1, framed[5])
        val payloadBuf = ByteBuffer.wrap(framed, 4, mpPayload.size)
            .slice()
            .order(ByteOrder.LITTLE_ENDIAN)
        assertEquals(UdpMapSerializer.MAGIC_BYTE_0, payloadBuf.get())
        assertEquals(UdpMapSerializer.MAGIC_BYTE_1, payloadBuf.get())
        assertEquals(42.toShort(), payloadBuf.short)
        assertEquals(48.toByte(), payloadBuf.get())
    }

    @Test
    fun framePayload_handlesLargeLengthsAbove255BytesAndIncomingCallAlert() {
        // 40 bg + 25 rt segments + 15-byte ST trailer => 12 + 65*8 + 15 = 547 bytes (> 255 to verify MSB byte 3!)
        val bg = (0 until 40).map { MapLine(0f, it.toFloat(), 100f, it.toFloat()) }
        val rt = (0 until 25).map { MapLine(120f, it.toFloat(), 120f, (it + 10).toFloat()) }
        val bigPayload = UdpMapSerializer.serialize(
            MapPacket(backgroundStreetLines = bg, activeRouteLines = rt),
            sequenceNumber = 7
        )
        assertEquals(547, bigPayload.size)

        val framedBig = Esp32BluetoothTransmitter.framePayload(bigPayload)
        assertEquals(0xAA.toByte(), framedBig[0])
        assertEquals(0x55.toByte(), framedBig[1])
        assertEquals((547 and 0xFF).toByte(), framedBig[2]) // 0x23
        assertEquals(((547 shr 8) and 0xFF).toByte(), framedBig[3]) // 0x02

        // Incoming call alert keeps MP + turn_icon=6 untouched inside 0xAA 0x55 frame
        val callPayload = UdpMapSerializer.serialize(
            MapPacket(currentSpeedKmh = 35),
            sequenceNumber = 9,
            callState = CallAlertState(isRinging = true, callerLabel = "Rider Buddy")
        )
        val framedCall = Esp32BluetoothTransmitter.framePayload(callPayload)
        assertEquals(4 + callPayload.size, framedCall.size)
        assertEquals(0xAA.toByte(), framedCall[0])
        assertEquals(0x55.toByte(), framedCall[1])
        assertEquals(UdpMapSerializer.MAGIC_BYTE_0, framedCall[4])
        assertEquals(UdpMapSerializer.MAGIC_BYTE_1, framedCall[5])
        assertEquals(UdpMapSerializer.ICON_INCOMING_CALL, framedCall[4 + 9])
    }

    @Test
    fun transportMode_defaultsToBluetoothSppAndParsesStoredValues() {
        assertEquals(HudTransportMode.BLUETOOTH_SPP, HudTransportMode.fromPref(null))
        assertEquals(HudTransportMode.BLUETOOTH_SPP, HudTransportMode.fromPref("UNKNOWN"))
        assertEquals(HudTransportMode.WIFI_UDP, HudTransportMode.fromPref("WIFI_UDP"))
        assertEquals(HudTransportMode.BLUETOOTH_SPP, HudTransportMode.fromPref("BLUETOOTH_SPP"))
    }
}
