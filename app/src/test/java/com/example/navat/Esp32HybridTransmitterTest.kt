package com.example.navat

import com.example.navat.navigation.HybridHudPhase
import com.example.navat.navigation.HybridLinkStatus
import com.example.navat.streaming.Esp32HybridTransmitter
import com.example.navat.streaming.HandshakeResponse
import com.example.navat.streaming.ScannedWifi
import com.example.navat.streaming.UdpMapSerializer
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.net.DatagramPacket
import java.net.DatagramSocket
import java.net.InetAddress
import java.util.UUID

class Esp32HybridTransmitterTest {

    @Test
    fun constants_matchHybridProtocolSpec() {
        assertEquals(
            UUID.fromString("00001101-0000-1000-8000-00805F9B34FB"),
            Esp32HybridTransmitter.SPP_UUID
        )
        assertEquals("DisplayESP", Esp32HybridTransmitter.DEFAULT_DEVICE_NAME)
        assertEquals(4210, Esp32HybridTransmitter.DEFAULT_UDP_PORT)
        assertEquals(33L, Esp32HybridTransmitter.UDP_FRAME_INTERVAL_MS)
        assertEquals(15_000L, Esp32HybridTransmitter.HANDSHAKE_READ_TIMEOUT_MS)
        assertEquals(10_000L, Esp32HybridTransmitter.SCAN_READ_TIMEOUT_MS)
        assertEquals("SCAN\n", Esp32HybridTransmitter.CMD_SCAN)
        assertEquals("BYE", Esp32HybridTransmitter.CMD_BYE)
        assertEquals("KA", Esp32HybridTransmitter.CMD_KEEPALIVE)
        assertEquals(3, Esp32HybridTransmitter.BYE_REPEAT_COUNT)
        assertEquals(30L, Esp32HybridTransmitter.BYE_RETRY_INTERVAL_MS)
        assertEquals(1_500L, Esp32HybridTransmitter.KEEPALIVE_INTERVAL_MS)
        assertEquals(1_200L, Esp32HybridTransmitter.DISCONNECT_COOLDOWN_MS)
        assertEquals("Resetting ESP32...", Esp32HybridTransmitter.STATUS_RESETTING_ESP32)
    }

    @Test
    fun byeAndKeepalivePackets_matchExactAsciiBytes() {
        assertArrayEquals(
            byteArrayOf(0x42, 0x59, 0x45),
            Esp32HybridTransmitter.buildByePacket()
        )
        assertArrayEquals(
            byteArrayOf(0x4B, 0x41),
            Esp32HybridTransmitter.buildKeepalivePacket()
        )
    }

    @Test
    fun sendByeDatagramsOnIo_sendsThreeAsciiByePacketsOverUdp() = runBlocking {
        val receiver = DatagramSocket(0, InetAddress.getByName("127.0.0.1")).apply {
            soTimeout = 2_000
        }
        val sender = DatagramSocket()
        try {
            val addr = InetAddress.getByName("127.0.0.1")
            val port = receiver.localPort
            val startNs = System.nanoTime()
            Esp32HybridTransmitter.sendByeDatagramsOnIo(sender, addr, port)
            val elapsedMs = (System.nanoTime() - startNs) / 1_000_000L

            val received = mutableListOf<ByteArray>()
            val buf = ByteArray(16)
            repeat(3) {
                val packet = DatagramPacket(buf, buf.size)
                receiver.receive(packet)
                received += packet.data.copyOf(packet.length)
            }

            assertEquals(3, received.size)
            received.forEach { bytes ->
                assertArrayEquals(byteArrayOf(0x42, 0x59, 0x45), bytes)
            }
            assertTrue("Expected >= 50ms total spacing for 3 packets at 30ms", elapsedMs >= 50L)
        } finally {
            sender.close()
            receiver.close()
        }
    }

    @Test
    fun sendKeepaliveDatagramOnIo_sendsTwoByteKaPacketOverUdp() {
        val receiver = DatagramSocket(0, InetAddress.getByName("127.0.0.1")).apply {
            soTimeout = 2_000
        }
        val sender = DatagramSocket()
        try {
            val addr = InetAddress.getByName("127.0.0.1")
            assertTrue(
                Esp32HybridTransmitter.sendKeepaliveDatagramOnIo(
                    sender,
                    addr,
                    receiver.localPort
                )
            )
            val buf = ByteArray(16)
            val packet = DatagramPacket(buf, buf.size)
            receiver.receive(packet)
            assertArrayEquals(byteArrayOf(0x4B, 0x41), packet.data.copyOf(packet.length))
        } finally {
            sender.close()
            receiver.close()
        }
    }

    @Test
    fun formatWifiCredentialsLine_encodesSingleUtf8TabDelimitedLine() {
        assertEquals(
            "WIFI:MyPhoneHotspot\tsecretPass123\n",
            Esp32HybridTransmitter.formatWifiCredentialsLine("MyPhoneHotspot", "secretPass123")
        )
        assertEquals(
            "WIFI:Rider Net\tpass\n",
            Esp32HybridTransmitter.formatWifiCredentialsLine("  Rider\tNet\r\n", "pass\n")
        )
        assertEquals(
            "WIFI:OpenHotspot\t\n",
            Esp32HybridTransmitter.formatWifiCredentialsLine("OpenHotspot", "")
        )
    }

    @Test
    fun parseHandshakeResponse_handlesIpWifiFailAndNoiseLines() {
        assertEquals(
            HandshakeResponse.IpAssigned("192.168.43.128"),
            Esp32HybridTransmitter.parseHandshakeResponse("IP:192.168.43.128\r\n")
        )
        assertEquals(
            HandshakeResponse.WifiFailed,
            Esp32HybridTransmitter.parseHandshakeResponse("ERR:WIFI_FAIL")
        )
        assertEquals(
            HandshakeResponse.Unknown,
            Esp32HybridTransmitter.parseHandshakeResponse("ESP32 booting...")
        )
        assertEquals(
            HandshakeResponse.Unknown,
            Esp32HybridTransmitter.parseHandshakeResponse("IP:")
        )
        assertEquals(
            HandshakeResponse.Unknown,
            Esp32HybridTransmitter.parseHandshakeResponse("IP:not valid ip")
        )
    }

    @Test
    fun parseScannedWifiLine_andScanDone_handleValidAndInvalidLines() {
        assertEquals(
            ScannedWifi("Rider Hotspot", -52),
            Esp32HybridTransmitter.parseScannedWifiLine("NET:Rider Hotspot\t-52\r\n")
        )
        assertNull(Esp32HybridTransmitter.parseScannedWifiLine("NET:\t-60"))
        assertNull(Esp32HybridTransmitter.parseScannedWifiLine("NET:NoRssi"))
        assertNull(Esp32HybridTransmitter.parseScannedWifiLine("NET:BadRssi\tabc"))
        assertNull(Esp32HybridTransmitter.parseScannedWifiLine("SCAN_DONE"))

        assertTrue(Esp32HybridTransmitter.isScanDoneLine("SCAN_DONE\r\n"))
        assertFalse(Esp32HybridTransmitter.isScanDoneLine("NET:Home\t-45"))
    }

    @Test
    fun deduplicateAndSortScannedNetworks_keepsStrongestRssiAndSortsStrongestFirst() {
        val raw = listOf(
            ScannedWifi("WeakNet", -82),
            ScannedWifi("HomeMesh", -71),
            ScannedWifi("PixelHotspot", -38),
            ScannedWifi("HomeMesh", -49),
            ScannedWifi("CafeWifi", -64)
        )
        val sorted = Esp32HybridTransmitter.deduplicateAndSortScannedNetworks(raw)
        assertEquals(
            listOf(
                ScannedWifi("PixelHotspot", -38),
                ScannedWifi("HomeMesh", -49),
                ScannedWifi("CafeWifi", -64),
                ScannedWifi("WeakNet", -82)
            ),
            sorted
        )
    }

    @Test
    fun buildStatusPillText_matchesRequiredLiveStates() {
        assertEquals(
            "HUD: Tap to Connect (BT -> Hotspot)",
            Esp32HybridTransmitter.buildStatusPillText(
                HybridLinkStatus(phase = HybridHudPhase.IDLE),
                hasBtPermission = true
            )
        )
        assertEquals(
            "BT Handshake...",
            Esp32HybridTransmitter.buildStatusPillText(
                HybridLinkStatus(phase = HybridHudPhase.BT_HANDSHAKE),
                hasBtPermission = true
            )
        )
        assertEquals(
            "ESP32 Joining Hotspot...",
            Esp32HybridTransmitter.buildStatusPillText(
                HybridLinkStatus(phase = HybridHudPhase.JOINING_HOTSPOT),
                hasBtPermission = true
            )
        )
        assertEquals(
            "HUD Live: 192.168.43.99 (30Hz UDP)",
            Esp32HybridTransmitter.buildStatusPillText(
                HybridLinkStatus(phase = HybridHudPhase.HOTSPOT_UDP_ONLY, esp32Ip = "192.168.43.99"),
                hasBtPermission = true
            )
        )
        assertEquals(
            "Hotspot not found — turn on 2.4GHz Hotspot",
            Esp32HybridTransmitter.buildStatusPillText(
                HybridLinkStatus(phase = HybridHudPhase.WIFI_FAIL),
                hasBtPermission = true
            )
        )
        assertEquals(
            "HUD Disconnected",
            Esp32HybridTransmitter.buildStatusPillText(
                HybridLinkStatus(phase = HybridHudPhase.DISCONNECTED),
                hasBtPermission = true
            )
        )
        assertEquals(
            "Resetting ESP32...",
            Esp32HybridTransmitter.buildStatusPillText(
                HybridLinkStatus(
                    phase = HybridHudPhase.DISCONNECTED,
                    detailMessage = Esp32HybridTransmitter.STATUS_RESETTING_ESP32
                ),
                hasBtPermission = true
            )
        )
    }

    @Test
    fun rawUdpPayload_startsDirectlyWithMpMagicWithoutBluetoothHeader() {
        val raw = UdpMapSerializer.serialize(
            MapPacket(currentSpeedKmh = 55, distanceToNextTurnMeters = 120),
            sequenceNumber = 1
        )
        assertEquals(UdpMapSerializer.MAGIC_BYTE_0, raw[0])
        assertEquals(UdpMapSerializer.MAGIC_BYTE_1, raw[1])
        assertTrue(raw[0] != 0xAA.toByte())
    }

    @Test
    fun bluetoothActive_defaultsToFalseBeforeHandshake() {
        assertFalse(Esp32HybridTransmitter.isBluetoothActive())
    }

    @Test
    fun phase2UdpSocket_setsLowLatencyDscpConstantAndBindsCleanly() {
        assertEquals(0xB8, Esp32HybridTransmitter.UDP_DSCP_EF_TRAFFIC_CLASS)
        val socket = Esp32HybridTransmitter.createPhase2UdpSocket()
        try {
            assertFalse(socket.isClosed)
            assertTrue(socket.isBound)
            assertTrue(socket.reuseAddress)
            assertTrue(socket.localPort > 0)
        } finally {
            socket.close()
        }
    }
}
