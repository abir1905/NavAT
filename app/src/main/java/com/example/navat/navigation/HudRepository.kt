package com.example.navat.navigation

import android.content.Context
import androidx.core.content.edit
import com.example.navat.MapPacket
import com.example.navat.maps.GeoPoint
import kotlinx.coroutines.flow.MutableStateFlow

/**
 * Ringing-only call alert state projected onto the 240 x 320 HUD while a call is ringing.
 */
data class CallAlertState(
    val isRinging: Boolean = false,
    val callerLabel: String = "Incoming Call"
)

/**
 * One-shot Home GPS fix status emitted by [com.example.navat.service.NavigationForegroundService]
 * so [com.example.navat.MainActivity] never hosts any location or sensor listeners directly.
 */
data class HomeFixResult(
    val requestId: Long = 0L,
    val point: GeoPoint? = null,
    val errorMessage: String? = null
)

/**
 * Active telemetry transport target to the ESP32 HUD or desktop visualizer.
 */
enum class HudTransportMode(val prefValue: String) {
    BLUETOOTH_SPP("BLUETOOTH_SPP"),
    WIFI_UDP("WIFI_UDP");

    companion object {
        fun fromPref(value: String?): HudTransportMode {
            return entries.firstOrNull { it.prefValue == value } ?: BLUETOOTH_SPP
        }
    }
}

/**
 * Snapshot of Classic Bluetooth SPP streaming status and metrics.
 */
data class BtLinkStatus(
    val connectionState: String = "BT Disconnected",
    val deviceName: String = "DisplayESP",
    val deviceAddress: String = "",
    val isConnected: Boolean = false,
    val packetsPerSec: Int = 0,
    val lastPacketBytes: Int = 0,
    val detailMessage: String = ""
)

/**
 * Phases of the hybrid Bluetooth-to-Hotspot Wi-Fi UDP transport.
 */
enum class HybridHudPhase {
    IDLE,
    BT_HANDSHAKE,
    JOINING_HOTSPOT,
    HOTSPOT_UDP_ONLY,
    WIFI_FAIL,
    DISCONNECTED
}

/**
 * Live status snapshot of [com.example.navat.streaming.Esp32HybridTransmitter].
 */
data class HybridLinkStatus(
    val phase: HybridHudPhase = HybridHudPhase.IDLE,
    val esp32Ip: String? = null,
    val deviceName: String = "DisplayESP",
    val deviceAddress: String = "",
    val hotspotSsid: String = "",
    val packetsPerSec: Int = 0,
    val lastPacketBytes: Int = 0,
    val detailMessage: String = ""
)

const val DEFAULT_ROUTE_COLOR_ARGB: Int = 0xFF00E8FF.toInt()

/** Pure Kotlin `#RRGGBB` / `#AARRGGBB` parser (safe in JVM unit tests without Android Color mocks). */
fun parseHexColorArgb(hex: String, fallback: Int = DEFAULT_ROUTE_COLOR_ARGB): Int {
    val clean = hex.trim().removePrefix("#")
    if (clean.length == 6) {
        val rgb = clean.toLongOrNull(16) ?: return fallback
        return (0xFF000000L or rgb).toInt()
    }
    if (clean.length == 8) {
        val argb = clean.toLongOrNull(16) ?: return fallback
        return argb.toInt()
    }
    return fallback
}

/**
 * Lock-free immutable snapshot of HUD styling read by the 30 Hz loop and packet serializer.
 */
data class LiveDisplayStyle(
    val mapZoom: Float = 1.0f,
    val routeWidthPx: Float = 8f,
    val arrowScale: Float = 1.0f,
    val routeColorArgb: Int = DEFAULT_ROUTE_COLOR_ARGB
)

data class RouteColorPreset(
    val name: String,
    val hex: String,
    val argbInt: Int = parseHexColorArgb(hex)
) {
    fun colorInt(): Int = argbInt
}

/**
 * Persisted HUD rendering preferences shared between Simulated Screen and the 240 x 320 stream.
 */
data class HudDisplayConfig(
    val mapZoom: Float = 1.0f,
    val routeLineWidthPx: Float = 8f,
    val arrowScale: Float = 1.0f,
    val routeColorHex: String = "#00E8FF"
) {
    fun routeColorInt(): Int = parseHexColorArgb(routeColorHex)

    fun toLiveDisplayStyle(): LiveDisplayStyle = LiveDisplayStyle(
        mapZoom = mapZoom,
        routeWidthPx = routeLineWidthPx,
        arrowScale = arrowScale,
        routeColorArgb = routeColorInt()
    )
}

/**
 * Process-wide singleton state holder shared between [com.example.navat.service.NavigationForegroundService],
 * [com.example.navat.streaming.Esp32BluetoothTransmitter],
 * [com.example.navat.streaming.Esp32UdpTransmitter], and UI components without holding any
 * Activity or Dialog references.
 */
object HudRepository {
    private const val PREFS_NAME = "navat_prefs"
    private const val KEY_MAP_ZOOM = "hud_map_zoom"
    private const val KEY_ROUTE_WIDTH_PX = "hud_route_width_px"
    private const val KEY_ARROW_SCALE = "hud_arrow_scale"
    private const val KEY_ROUTE_COLOR_HEX = "hud_route_color_hex"

    val ROUTE_COLOR_PRESETS = listOf(
        RouteColorPreset("Cyan", "#00E8FF"),
        RouteColorPreset("Neon Green", "#00FF88"),
        RouteColorPreset("Amber", "#FFD600"),
        RouteColorPreset("Orange", "#FF6D00"),
        RouteColorPreset("Magenta", "#FF2E93")
    )

    const val DEFAULT_ROUTE_COLOR_565: Int = 0x075F

    val isNavigating = MutableStateFlow(false)
    val latestPacket = MutableStateFlow<MapPacket?>(null)
    val udpStats = MutableStateFlow("Idle")
    val transportMode = MutableStateFlow(HudTransportMode.BLUETOOTH_SPP)
    val btConnectionState = MutableStateFlow("BT Disconnected")
    val btStats = MutableStateFlow(BtLinkStatus())
    val hybridStatus = MutableStateFlow(HybridLinkStatus())
    val displayConfig = MutableStateFlow(HudDisplayConfig())

    @Volatile
    var liveMapZoom: Float = 1.0f
        private set

    @Volatile
    var liveRouteWidthPx: Float = 8f
        private set

    @Volatile
    var liveArrowScale: Float = 1.0f
        private set

    @Volatile
    var liveRouteColorArgb: Int = DEFAULT_ROUTE_COLOR_ARGB
        private set

    @Volatile
    var liveRouteColor565: Int = DEFAULT_ROUTE_COLOR_565
        private set

    @Volatile
    var liveDisplayStyle: LiveDisplayStyle = LiveDisplayStyle()
        private set

    val statusText = MutableStateFlow("")
    val callState = MutableStateFlow(CallAlertState())
    val homeFixResult = MutableStateFlow(HomeFixResult())

    fun argbToRgb565(argb: Int): Int {
        val r = (argb ushr 16) and 0xFF
        val g = (argb ushr 8) and 0xFF
        val b = argb and 0xFF
        return ((r and 0xF8) shl 8) or ((g and 0xFC) shl 3) or (b ushr 3)
    }

    fun loadDisplayConfig(context: Context): HudDisplayConfig {
        val prefs = context.applicationContext.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
        val loaded = HudDisplayConfig(
            mapZoom = prefs.getFloat(KEY_MAP_ZOOM, 1.0f).coerceIn(0.4f, 3.0f),
            routeLineWidthPx = prefs.getFloat(KEY_ROUTE_WIDTH_PX, 8f).coerceIn(2f, 20f),
            arrowScale = prefs.getFloat(KEY_ARROW_SCALE, 1.0f).coerceIn(0.6f, 2.0f),
            routeColorHex = prefs.getString(KEY_ROUTE_COLOR_HEX, "#00E8FF")
                ?.takeIf { hex -> ROUTE_COLOR_PRESETS.any { it.hex.equals(hex, ignoreCase = true) } }
                ?: "#00E8FF"
        )
        publishDisplayConfig(loaded)
        return loaded
    }

    fun saveDisplayConfig(context: Context, config: HudDisplayConfig): HudDisplayConfig {
        val sanitized = HudDisplayConfig(
            mapZoom = config.mapZoom.coerceIn(0.4f, 3.0f),
            routeLineWidthPx = config.routeLineWidthPx.coerceIn(2f, 20f),
            arrowScale = config.arrowScale.coerceIn(0.6f, 2.0f),
            routeColorHex = ROUTE_COLOR_PRESETS
                .firstOrNull { it.hex.equals(config.routeColorHex, ignoreCase = true) }
                ?.hex ?: "#00E8FF"
        )
        context.applicationContext.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE).edit {
            putFloat(KEY_MAP_ZOOM, sanitized.mapZoom)
            putFloat(KEY_ROUTE_WIDTH_PX, sanitized.routeLineWidthPx)
            putFloat(KEY_ARROW_SCALE, sanitized.arrowScale)
            putString(KEY_ROUTE_COLOR_HEX, sanitized.routeColorHex)
        }
        publishDisplayConfig(sanitized)
        return sanitized
    }

    internal fun publishDisplayConfig(config: HudDisplayConfig) {
        val style = config.toLiveDisplayStyle()
        liveMapZoom = style.mapZoom
        liveRouteWidthPx = style.routeWidthPx
        liveArrowScale = style.arrowScale
        liveRouteColorArgb = style.routeColorArgb
        liveRouteColor565 = argbToRgb565(style.routeColorArgb)
        liveDisplayStyle = style
        displayConfig.value = config
    }
}
