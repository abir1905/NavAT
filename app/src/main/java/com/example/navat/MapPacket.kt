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
 * A 2D point in the 240 x 320 display coordinate space (origin top-left).
 */
data class MapPoint(
    val x: Float,
    val y: Float
)

/**
 * Shared data packet sent to the 240 x 320 hardware display and rendered identically
 * by [HardwareDisplayPreviewView].
 *
 * When [recoveryBearingDeg] is non-null (offline off-route recovery), the top banner arrow
 * rotates directly toward the nearest saved road (degrees clockwise from screen-UP).
 *
 * When [isStaticOverview] is true, [HardwareDisplayPreviewView] renders the static north-up
 * full-route overview (hiding the moving rider arrow, showing start/end markers, alternate
 * routes, and total distance / ETA). In both static overview and live navigation,
 * [overviewStartPoint] and [overviewEndPoint] carry the projected Start and Destination screen
 * coordinates for HUD marker rendering and the `"ST"` trailer.
 */
data class MapPacket(
    val currentSpeedKmh: Int = 0,
    val distanceToNextTurnMeters: Int = 0,
    val totalRemainingDistanceKm: Float = 0f,
    val turnArrowType: TurnArrowType = TurnArrowType.STRAIGHT,
    val backgroundStreetLines: List<MapLine> = emptyList(),
    val activeRouteLines: List<MapLine> = emptyList(),
    val recoveryBearingDeg: Float? = null,
    val bannerLabelOverride: String? = null,
    val bakedZoom: Float = 1.0f,
    val isStaticOverview: Boolean = false,
    val alternateRouteLines: List<MapLine> = emptyList(),
    val overviewStartPoint: MapPoint? = null,
    val overviewEndPoint: MapPoint? = null,
    val overviewSubtitle: String? = null,
    val overviewDistanceText: String? = null,
    val overviewDurationText: String? = null
)
