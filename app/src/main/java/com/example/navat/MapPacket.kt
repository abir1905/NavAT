package com.example.navat

/**
 * Navigation maneuver arrow types supported by the 240 x 320 hardware display.
 */
enum class TurnArrowType(val label: String) {
    STRAIGHT("STRAIGHT"),
    LEFT("TURN LEFT"),
    RIGHT("TURN RIGHT"),
    U_TURN("U-TURN"),
    ROUNDABOUT("ROUNDABOUT")
}

/**
 * A 2D line segment in the 240 x 320 display coordinate space (origin top-left).
 */
data class MapLine(
    val startX: Float,
    val startY: Float,
    val endX: Float,
    val endY: Float
)

/**
 * Shared data packet sent to the 240 x 320 hardware display and rendered identically
 * by [HardwareDisplayPreviewView].
 *
 * When [recoveryBearingDeg] is non-null (offline off-route recovery), the top banner arrow
 * rotates directly toward the nearest saved road (degrees clockwise from screen-UP).
 */
data class MapPacket(
    val currentSpeedKmh: Int = 0,
    val distanceToNextTurnMeters: Int = 0,
    val totalRemainingDistanceKm: Float = 0f,
    val turnArrowType: TurnArrowType = TurnArrowType.STRAIGHT,
    val backgroundStreetLines: List<MapLine> = emptyList(),
    val activeRouteLines: List<MapLine> = emptyList(),
    val recoveryBearingDeg: Float? = null,
    val bannerLabelOverride: String? = null
)
