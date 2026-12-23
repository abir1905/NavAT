package com.example.navat

import android.content.Context
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.Path
import android.graphics.Rect
import android.graphics.RectF
import android.graphics.Typeface
import android.util.AttributeSet
import android.view.View
import androidx.core.graphics.toColorInt
import com.example.navat.navigation.CallAlertState
import com.example.navat.navigation.HudDisplayConfig
import java.util.Locale
import kotlin.math.roundToInt

/**
 * Preview scaling modes for the 240 x 320 hardware display canvas.
 */
enum class PreviewScaleMode {
    /** Exact physical 36.7 mm x 49.0 mm size of a 2.4" JioPhone display. */
    REAL_SIZE_1X,

    /** 2x magnification using nearest-neighbor sampling to inspect pixel sharpness. */
    ZOOM_2X,

    /** Fits cleanly to the available preview width while keeping 3:4 aspect ratio. */
    FIT_WIDTH
}

/**
 * Custom View that renders [MapPacket] onto an exact 240 x 320 offscreen pixel grid
 * and blits it with nearest-neighbor scaling (no blurry bilinear upscaling).
 */
class HardwareDisplayPreviewView @JvmOverloads constructor(
    context: Context,
    attrs: AttributeSet? = null,
    defStyleAttr: Int = 0
) : View(context, attrs, defStyleAttr) {

    companion object {
        const val DISPLAY_WIDTH_PX = 240
        const val DISPLAY_HEIGHT_PX = 320

        const val PHYSICAL_WIDTH_MM = 36.7f
        const val PHYSICAL_HEIGHT_MM = 49.0f

        const val TOP_BANNER_HEIGHT_PX = 56f
        const val BOTTOM_BAR_HEIGHT_PX = 44f
        const val RIDER_ANCHOR_X_PX = 120f
        const val RIDER_ANCHOR_Y_PX = 236f

        const val DEFAULT_GREY_LINE_PX = 3f
        const val DEFAULT_CYAN_LINE_PX = 8f
        const val DEFAULT_MAP_ZOOM = 1.0f
        const val DEFAULT_ARROW_SCALE = 1.0f
        val DEFAULT_ROUTE_COLOR = "#00E8FF".toColorInt()

        const val TURN_DISTANCE_TEXT_PX = 26f
        const val TURN_LABEL_TEXT_PX = 11f
        const val BOTTOM_VALUE_TEXT_PX = 22f
        const val BOTTOM_UNIT_TEXT_PX = 11f
    }

    @Volatile
    var isPausedForEsp32Stream: Boolean = false

    var mapPacket: MapPacket = MapPacket()
        set(value) {
            field = value
            if (isPausedForEsp32Stream && !value.isStaticOverview && !callAlertState.isRinging) {
                return
            }
            dirtyBuffer = true
            invalidate()
        }

    var callAlertState: CallAlertState = CallAlertState()
        set(value) {
            if (field != value) {
                field = value
                dirtyBuffer = true
                invalidate()
            }
        }

    var scaleMode: PreviewScaleMode = PreviewScaleMode.REAL_SIZE_1X
        set(value) {
            if (field != value) {
                field = value
                requestLayout()
                invalidate()
            }
        }

    var cyanLineThicknessPx: Float = DEFAULT_CYAN_LINE_PX
        set(value) {
            val clamped = value.coerceIn(1f, 24f)
            if (field != clamped) {
                field = clamped
                dirtyBuffer = true
                invalidate()
            }
        }

    var greyLineThicknessPx: Float = DEFAULT_GREY_LINE_PX
        set(value) {
            val clamped = value.coerceIn(1f, 12f)
            if (field != clamped) {
                field = clamped
                dirtyBuffer = true
                invalidate()
            }
        }

    var mapZoom: Float = DEFAULT_MAP_ZOOM
        set(value) {
            val clamped = value.coerceIn(0.4f, 3.0f)
            if (field != clamped) {
                field = clamped
                dirtyBuffer = true
                invalidate()
            }
        }

    var riderArrowScale: Float = DEFAULT_ARROW_SCALE
        set(value) {
            val clamped = value.coerceIn(0.6f, 2.0f)
            if (field != clamped) {
                field = clamped
                rebuildRiderPath()
                dirtyBuffer = true
                invalidate()
            }
        }

    var routeLineColor: Int = DEFAULT_ROUTE_COLOR
        set(value) {
            if (field != value) {
                field = value
                routePaint.color = value
                dirtyBuffer = true
                invalidate()
            }
        }

    fun applyDisplayConfig(config: HudDisplayConfig) {
        mapZoom = config.mapZoom
        cyanLineThicknessPx = config.routeLineWidthPx
        riderArrowScale = config.arrowScale
        routeLineColor = config.routeColorInt()
    }

    // Exact 240 x 320 hardware pixel buffer.
    private val pixelBuffer: Bitmap = Bitmap.createBitmap(
        DISPLAY_WIDTH_PX,
        DISPLAY_HEIGHT_PX,
        Bitmap.Config.ARGB_8888
    )
    private val bufferCanvas = Canvas(pixelBuffer)
    private var dirtyBuffer = true

    private val srcRect = Rect(0, 0, DISPLAY_WIDTH_PX, DISPLAY_HEIGHT_PX)
    private val dstRect = Rect()
    private val mapClipRect = RectF(
        0f,
        TOP_BANNER_HEIGHT_PX,
        DISPLAY_WIDTH_PX.toFloat(),
        DISPLAY_HEIGHT_PX - BOTTOM_BAR_HEIGHT_PX
    )

    // Nearest-neighbor blit paint (zero blur when scaling 240x320 up).
    private val blitPaint = Paint().apply {
        isFilterBitmap = false
        isAntiAlias = false
        isDither = false
    }

    private val streetPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.rgb(86, 94, 107)
        style = Paint.Style.STROKE
        strokeCap = Paint.Cap.ROUND
        strokeJoin = Paint.Join.ROUND
    }

    private val overviewRoadPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.rgb(72, 82, 96)
        style = Paint.Style.STROKE
        strokeWidth = 1.5f
        strokeCap = Paint.Cap.ROUND
        strokeJoin = Paint.Join.ROUND
    }

    private val alternateRoutePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.rgb(88, 126, 162)
        style = Paint.Style.STROKE
        strokeWidth = 3f
        strokeCap = Paint.Cap.ROUND
        strokeJoin = Paint.Join.ROUND
    }

    private val routePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = DEFAULT_ROUTE_COLOR
        style = Paint.Style.STROKE
        strokeCap = Paint.Cap.ROUND
        strokeJoin = Paint.Join.ROUND
    }

    private val startMarkerOuterPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.WHITE
        style = Paint.Style.FILL
    }

    private val startMarkerInnerPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.rgb(229, 57, 53) // Red Start dot
        style = Paint.Style.FILL
    }

    private val endMarkerOuterPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.WHITE
        style = Paint.Style.FILL
    }

    private val endMarkerInnerPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.rgb(33, 150, 243) // Blue Destination dot
        style = Paint.Style.FILL
    }

    private val markerLetterPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.WHITE
        textSize = 9.0f
        typeface = Typeface.DEFAULT_BOLD
        textAlign = Paint.Align.CENTER
    }

    private val overviewNorthArrowPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.rgb(33, 150, 243)
        style = Paint.Style.FILL
    }

    private val riderFillPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.rgb(255, 214, 0)
        style = Paint.Style.FILL
    }

    private val riderOutlinePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.BLACK
        style = Paint.Style.STROKE
        strokeWidth = 2f
        strokeJoin = Paint.Join.ROUND
    }

    private val riderPath = Path()

    init {
        rebuildRiderPath()
    }

    private fun rebuildRiderPath() {
        val s = riderArrowScale
        riderPath.reset()
        riderPath.moveTo(RIDER_ANCHOR_X_PX, RIDER_ANCHOR_Y_PX - 12f * s)
        riderPath.lineTo(RIDER_ANCHOR_X_PX + 10f * s, RIDER_ANCHOR_Y_PX + 10f * s)
        riderPath.lineTo(RIDER_ANCHOR_X_PX, RIDER_ANCHOR_Y_PX + 4f * s)
        riderPath.lineTo(RIDER_ANCHOR_X_PX - 10f * s, RIDER_ANCHOR_Y_PX + 10f * s)
        riderPath.close()
        riderOutlinePaint.strokeWidth = (2f * s).coerceIn(1.5f, 3.5f)
    }

    private val hudBackgroundPaint = Paint().apply {
        color = Color.rgb(16, 20, 26)
        style = Paint.Style.FILL
    }

    private val hudDividerPaint = Paint().apply {
        color = Color.rgb(44, 53, 66)
        style = Paint.Style.STROKE
        strokeWidth = 1f
    }

    private val turnArrowPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.WHITE
        style = Paint.Style.STROKE
        strokeWidth = 4f
        strokeCap = Paint.Cap.ROUND
        strokeJoin = Paint.Join.ROUND
    }

    private val turnArrowHeadPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.WHITE
        style = Paint.Style.FILL
    }

    private val turnDistancePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.WHITE
        textSize = TURN_DISTANCE_TEXT_PX
        typeface = Typeface.DEFAULT_BOLD
    }

    private val turnLabelPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.rgb(152, 168, 184)
        textSize = TURN_LABEL_TEXT_PX
        typeface = Typeface.DEFAULT_BOLD
    }

    private val bottomPrimaryPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.WHITE
        textSize = BOTTOM_VALUE_TEXT_PX
        typeface = Typeface.DEFAULT_BOLD
    }

    private val overviewTitlePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.WHITE
        textSize = 15.5f
        typeface = Typeface.DEFAULT_BOLD
    }

    private val overviewSubtitlePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.rgb(152, 168, 184)
        textSize = 11.5f
        typeface = Typeface.DEFAULT
    }

    private val overviewNorthPillPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.rgb(34, 44, 58)
        style = Paint.Style.FILL
    }

    private val overviewNorthTextPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.WHITE
        textSize = 10f
        typeface = Typeface.DEFAULT_BOLD
        textAlign = Paint.Align.CENTER
    }

    private val overviewBottomLeftPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.WHITE
        textSize = 17f
        typeface = Typeface.DEFAULT_BOLD
    }

    private val overviewBottomRightPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.CYAN
        textSize = 16f
        typeface = Typeface.DEFAULT_BOLD
        textAlign = Paint.Align.RIGHT
    }

    private val bottomRemainingPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.CYAN
        textSize = BOTTOM_VALUE_TEXT_PX
        typeface = Typeface.DEFAULT_BOLD
    }

    private val bottomUnitPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.rgb(152, 168, 184)
        textSize = BOTTOM_UNIT_TEXT_PX
        typeface = Typeface.DEFAULT
    }

    private val reusablePath = Path()
    private val roundaboutArcRect = RectF()

    private val callHeaderPaint = Paint().apply {
        color = Color.rgb(5, 150, 105) // Emerald green
        style = Paint.Style.FILL
    }

    private val callHeaderAccentPaint = Paint().apply {
        color = Color.rgb(52, 211, 153)
        style = Paint.Style.STROKE
        strokeWidth = 1.5f
    }

    private val callHeaderTextPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.WHITE
        textSize = 17f
        typeface = Typeface.DEFAULT_BOLD
    }

    private val callPhoneIconPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.WHITE
        style = Paint.Style.STROKE
        strokeWidth = 3.5f
        strokeCap = Paint.Cap.ROUND
        strokeJoin = Paint.Join.ROUND
    }

    private val callSubLabelPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.rgb(52, 211, 153)
        textSize = 12f
        typeface = Typeface.create(Typeface.MONOSPACE, Typeface.BOLD)
        textAlign = Paint.Align.CENTER
    }

    private val callCallerPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.WHITE
        textSize = 23f
        typeface = Typeface.create(Typeface.MONOSPACE, Typeface.BOLD)
        textAlign = Paint.Align.CENTER
    }

    private val callBottomSpeedPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.WHITE
        textSize = 20f
        typeface = Typeface.DEFAULT_BOLD
    }

    /**
     * Returns the exact target width and height in screen pixels for the current [scaleMode].
     */
    fun getTargetPixelDimensions(): Pair<Int, Int> {
        val metrics = resources.displayMetrics
        val realWidthPx = (PHYSICAL_WIDTH_MM / 25.4f * metrics.xdpi).roundToInt().coerceAtLeast(120)
        val realHeightPx = (PHYSICAL_HEIGHT_MM / 25.4f * metrics.ydpi).roundToInt().coerceAtLeast(160)

        return when (scaleMode) {
            PreviewScaleMode.REAL_SIZE_1X -> realWidthPx to realHeightPx
            PreviewScaleMode.ZOOM_2X -> {
                val zoomWidth = (realWidthPx * 2).coerceAtLeast(DISPLAY_WIDTH_PX * 2)
                val zoomHeight = (realHeightPx * 2).coerceAtLeast(DISPLAY_HEIGHT_PX * 2)
                zoomWidth to zoomHeight
            }
            PreviewScaleMode.FIT_WIDTH -> {
                val fallbackWidth = (metrics.widthPixels * 0.88f).roundToInt().coerceAtLeast(DISPLAY_WIDTH_PX)
                val fallbackHeight = (fallbackWidth * DISPLAY_HEIGHT_PX / DISPLAY_WIDTH_PX.toFloat()).roundToInt()
                fallbackWidth to fallbackHeight
            }
        }
    }

    override fun onMeasure(widthMeasureSpec: Int, heightMeasureSpec: Int) {
        val (targetW, targetH) = getTargetPixelDimensions()

        if (scaleMode == PreviewScaleMode.FIT_WIDTH) {
            val specWidthMode = MeasureSpec.getMode(widthMeasureSpec)
            val specWidthSize = MeasureSpec.getSize(widthMeasureSpec)
            val measuredW = when (specWidthMode) {
                MeasureSpec.EXACTLY, MeasureSpec.AT_MOST -> specWidthSize.coerceAtLeast(DISPLAY_WIDTH_PX)
                else -> targetW
            }
            val measuredH = (measuredW * DISPLAY_HEIGHT_PX / DISPLAY_WIDTH_PX.toFloat()).roundToInt()
            setMeasuredDimension(measuredW, measuredH)
            return
        }

        val finalW = resolveUnconstrainedOrExact(targetW, widthMeasureSpec)
        val finalH = resolveUnconstrainedOrExact(targetH, heightMeasureSpec)
        setMeasuredDimension(finalW, finalH)
    }

    private fun resolveUnconstrainedOrExact(desired: Int, measureSpec: Int): Int {
        return when (MeasureSpec.getMode(measureSpec)) {
            MeasureSpec.EXACTLY -> MeasureSpec.getSize(measureSpec)
            else -> desired
        }
    }

    override fun onDraw(canvas: Canvas) {
        super.onDraw(canvas)
        if (dirtyBuffer) {
            renderOffscreenBuffer()
            dirtyBuffer = false
        }
        dstRect.set(0, 0, width, height)
        canvas.drawBitmap(pixelBuffer, srcRect, dstRect, blitPaint)
    }

    private fun renderOffscreenBuffer() {
        val packet = mapPacket
        bufferCanvas.drawColor(Color.BLACK)

        if (callAlertState.isRinging) {
            drawIncomingCallScreen(bufferCanvas, packet, callAlertState)
            return
        }

        drawMapViewport(bufferCanvas, packet)
        drawTopBanner(bufferCanvas, packet)
        drawBottomBar(bufferCanvas, packet)
    }

    private fun drawMapViewport(canvas: Canvas, packet: MapPacket) {
        val saveCount = canvas.save()
        canvas.clipRect(mapClipRect)

        if (packet.isStaticOverview) {
            for (line in packet.backgroundStreetLines) {
                canvas.drawLine(line.startX, line.startY, line.endX, line.endY, overviewRoadPaint)
            }

            for (line in packet.alternateRouteLines) {
                canvas.drawLine(line.startX, line.startY, line.endX, line.endY, alternateRoutePaint)
            }

            routePaint.strokeWidth = (cyanLineThicknessPx * 0.6f).coerceIn(2.5f, 7f)
            for (line in packet.activeRouteLines) {
                canvas.drawLine(line.startX, line.startY, line.endX, line.endY, routePaint)
            }

            drawStartDestMarkers(
                canvas = canvas,
                startPt = packet.overviewStartPoint,
                destPt = packet.overviewEndPoint,
                zoomFactor = 1.0f
            )

            canvas.restoreToCount(saveCount)
            return
        }

        // If coordinates were already projected at packet.bakedZoom (e.g. for ESP32 stream),
        // only apply any residual delta so we never double-zoom on the simulated canvas.
        val effectiveZoom = (mapZoom / packet.bakedZoom.coerceIn(0.4f, 3.0f)).coerceIn(0.25f, 4.0f)

        streetPaint.strokeWidth = greyLineThicknessPx
        for (line in packet.backgroundStreetLines) {
            canvas.drawLine(
                zoomX(line.startX, effectiveZoom),
                zoomY(line.startY, effectiveZoom),
                zoomX(line.endX, effectiveZoom),
                zoomY(line.endY, effectiveZoom),
                streetPaint
            )
        }

        routePaint.strokeWidth = cyanLineThicknessPx
        for (line in packet.activeRouteLines) {
            canvas.drawLine(
                zoomX(line.startX, effectiveZoom),
                zoomY(line.startY, effectiveZoom),
                zoomX(line.endX, effectiveZoom),
                zoomY(line.endY, effectiveZoom),
                routePaint
            )
        }

        drawStartDestMarkers(
            canvas = canvas,
            startPt = packet.overviewStartPoint,
            destPt = packet.overviewEndPoint,
            zoomFactor = effectiveZoom
        )

        // Draw yellow rider arrow at bottom-center on top of route lines and markers.
        canvas.drawPath(riderPath, riderFillPaint)
        canvas.drawPath(riderPath, riderOutlinePaint)

        canvas.restoreToCount(saveCount)
    }

    private fun drawStartDestMarkers(
        canvas: Canvas,
        startPt: MapPoint?,
        destPt: MapPoint?,
        zoomFactor: Float
    ) {
        val textBaselineOffset = -(markerLetterPaint.descent() + markerLetterPaint.ascent()) * 0.5f

        fun drawLabeledDot(
            point: MapPoint?,
            outerPaint: Paint,
            innerPaint: Paint,
            label: String
        ) {
            if (point == null || !point.x.isFinite() || !point.y.isFinite()) return
            val cx = if (zoomFactor == 1.0f) point.x else zoomX(point.x, zoomFactor)
            val cy = if (zoomFactor == 1.0f) point.y else zoomY(point.y, zoomFactor)
            if (cx < -8f || cx > 247f || cy < 47f || cy > 283f) return
            canvas.drawCircle(cx, cy, 7.5f, outerPaint)
            canvas.drawCircle(cx, cy, 6.0f, innerPaint)
            canvas.drawText(label, cx, cy + textBaselineOffset, markerLetterPaint)
        }

        drawLabeledDot(startPt, startMarkerOuterPaint, startMarkerInnerPaint, "S")
        drawLabeledDot(destPt, endMarkerOuterPaint, endMarkerInnerPaint, "D")
    }

    private fun zoomX(x: Float, zoomFactor: Float): Float =
        RIDER_ANCHOR_X_PX + (x - RIDER_ANCHOR_X_PX) * zoomFactor

    private fun zoomY(y: Float, zoomFactor: Float): Float =
        RIDER_ANCHOR_Y_PX + (y - RIDER_ANCHOR_Y_PX) * zoomFactor

    private fun drawTopBanner(canvas: Canvas, packet: MapPacket) {
        canvas.drawRect(0f, 0f, DISPLAY_WIDTH_PX.toFloat(), TOP_BANNER_HEIGHT_PX, hudBackgroundPaint)
        canvas.drawLine(
            0f,
            TOP_BANNER_HEIGHT_PX - 0.5f,
            DISPLAY_WIDTH_PX.toFloat(),
            TOP_BANNER_HEIGHT_PX - 0.5f,
            hudDividerPaint
        )

        if (packet.isStaticOverview) {
            // Compact North-Up badge on the left
            canvas.drawCircle(22f, 28f, 12f, overviewNorthPillPaint)
            reusablePath.reset()
            reusablePath.moveTo(22f, 18f)
            reusablePath.lineTo(25.5f, 25f)
            reusablePath.lineTo(18.5f, 25f)
            reusablePath.close()
            canvas.drawPath(reusablePath, overviewNorthArrowPaint)
            canvas.drawText("N", 22f, 36f, overviewNorthTextPaint)

            val title = packet.bannerLabelOverride ?: "ROUTE PREVIEW"
            canvas.drawText(title, 42f, 25f, overviewTitlePaint)

            val subtitleRaw = packet.overviewSubtitle?.trim().orEmpty().ifEmpty { "Full Route Overview" }
            val subtitle = ellipsizeToWidth(subtitleRaw, overviewSubtitlePaint, DISPLAY_WIDTH_PX - 52f)
            canvas.drawText(subtitle, 42f, 43f, overviewSubtitlePaint)
            return
        }

        val recoveryBearing = packet.recoveryBearingDeg
        if (recoveryBearing != null) {
            drawRotatedRecoveryArrow(canvas, recoveryBearing)
        } else {
            drawTurnArrowIcon(canvas, packet.turnArrowType)
        }

        val distanceText = if (packet.distanceToNextTurnMeters >= 1000) {
            String.format(Locale.US, "%.1f km", packet.distanceToNextTurnMeters / 1000f)
        } else {
            "${packet.distanceToNextTurnMeters} m"
        }
        val labelText = packet.bannerLabelOverride ?: packet.turnArrowType.label
        canvas.drawText(distanceText, 64f, 31f, turnDistancePaint)
        canvas.drawText(labelText, 64f, 47f, turnLabelPaint)
    }

    private fun drawRotatedRecoveryArrow(canvas: Canvas, bearingDeg: Float) {
        val centerX = 30f
        val centerY = 28f
        val saveCount = canvas.save()
        canvas.rotate(bearingDeg, centerX, centerY)
        canvas.drawLine(centerX, centerY + 14f, centerX, centerY - 7f, turnArrowPaint)
        drawArrowHead(canvas, tipX = centerX, tipY = centerY - 15f, dirX = 0f, dirY = -1f)
        canvas.restoreToCount(saveCount)
    }

    private fun drawTurnArrowIcon(
        canvas: Canvas,
        type: TurnArrowType
    ) {
        val centerX = 30f
        val centerY = 28f
        reusablePath.reset()
        when (type) {
            TurnArrowType.STRAIGHT -> {
                canvas.drawLine(centerX, centerY + 14f, centerX, centerY - 7f, turnArrowPaint)
                drawArrowHead(canvas, tipX = centerX, tipY = centerY - 15f, dirX = 0f, dirY = -1f)
            }
            TurnArrowType.LEFT -> {
                reusablePath.moveTo(centerX + 6f, centerY + 14f)
                reusablePath.lineTo(centerX + 6f, centerY - 2f)
                reusablePath.lineTo(centerX - 6f, centerY - 2f)
                canvas.drawPath(reusablePath, turnArrowPaint)
                drawArrowHead(canvas, tipX = centerX - 15f, tipY = centerY - 2f, dirX = -1f, dirY = 0f)
            }
            TurnArrowType.RIGHT -> {
                reusablePath.moveTo(centerX - 6f, centerY + 14f)
                reusablePath.lineTo(centerX - 6f, centerY - 2f)
                reusablePath.lineTo(centerX + 6f, centerY - 2f)
                canvas.drawPath(reusablePath, turnArrowPaint)
                drawArrowHead(canvas, tipX = centerX + 15f, tipY = centerY - 2f, dirX = 1f, dirY = 0f)
            }
            TurnArrowType.U_TURN -> {
                reusablePath.moveTo(centerX + 8f, centerY + 14f)
                reusablePath.lineTo(centerX + 8f, centerY - 4f)
                roundaboutArcRect.set(centerX - 8f, centerY - 12f, centerX + 8f, centerY + 4f)
                reusablePath.arcTo(roundaboutArcRect, 0f, -180f, false)
                reusablePath.lineTo(centerX - 8f, centerY + 5f)
                canvas.drawPath(reusablePath, turnArrowPaint)
                drawArrowHead(canvas, tipX = centerX - 8f, tipY = centerY + 14f, dirX = 0f, dirY = 1f)
            }
            TurnArrowType.ROUNDABOUT -> {
                // Entry stem from bottom into ring, then right exit arrow.
                canvas.drawLine(centerX - 2f, centerY + 15f, centerX - 2f, centerY + 6f, turnArrowPaint)
                roundaboutArcRect.set(centerX - 10f, centerY - 10f, centerX + 6f, centerY + 6f)
                canvas.drawOval(roundaboutArcRect, turnArrowPaint)
                canvas.drawLine(centerX + 6f, centerY - 2f, centerX + 10f, centerY - 2f, turnArrowPaint)
                drawArrowHead(canvas, tipX = centerX + 17f, tipY = centerY - 2f, dirX = 1f, dirY = 0f)
            }
        }
    }

    private fun drawArrowHead(
        canvas: Canvas,
        tipX: Float,
        tipY: Float,
        dirX: Float,
        dirY: Float
    ) {
        val length = 9f
        val halfWidth = 6.5f
        val baseX = tipX - dirX * length
        val baseY = tipY - dirY * length
        val perpX = -dirY
        val perpY = dirX

        reusablePath.reset()
        reusablePath.moveTo(tipX, tipY)
        reusablePath.lineTo(baseX + perpX * halfWidth, baseY + perpY * halfWidth)
        reusablePath.lineTo(baseX - perpX * halfWidth, baseY - perpY * halfWidth)
        reusablePath.close()
        canvas.drawPath(reusablePath, turnArrowHeadPaint)
    }

    private fun drawBottomBar(canvas: Canvas, packet: MapPacket) {
        val topY = DISPLAY_HEIGHT_PX - BOTTOM_BAR_HEIGHT_PX
        canvas.drawRect(0f, topY, DISPLAY_WIDTH_PX.toFloat(), DISPLAY_HEIGHT_PX.toFloat(), hudBackgroundPaint)
        canvas.drawLine(0f, topY + 0.5f, DISPLAY_WIDTH_PX.toFloat(), topY + 0.5f, hudDividerPaint)

        val baselineY = topY + 29f

        if (packet.isStaticOverview) {
            val distText = packet.overviewDistanceText
                ?: String.format(Locale.US, "%.1f km", packet.totalRemainingDistanceKm)
            canvas.drawText(distText, 10f, baselineY, overviewBottomLeftPaint)

            val etaText = packet.overviewDurationText?.takeIf { it.isNotBlank() }?.let { "~$it" }
            if (etaText != null) {
                canvas.drawText(etaText, DISPLAY_WIDTH_PX - 10f, baselineY, overviewBottomRightPaint)
            }
            return
        }

        // Left: current speed + km/h
        val speedValue = "${packet.currentSpeedKmh}"
        val speedX = 10f
        canvas.drawText(speedValue, speedX, baselineY, bottomPrimaryPaint)
        val speedWidth = bottomPrimaryPaint.measureText(speedValue)
        canvas.drawText(" km/h", speedX + speedWidth, baselineY, bottomUnitPaint)

        // Right: remaining distance + km
        val remainingValue = String.format(Locale.US, "%.1f", packet.totalRemainingDistanceKm)
        val unitText = " km"
        val unitWidth = bottomUnitPaint.measureText(unitText)
        val valueWidth = bottomRemainingPaint.measureText(remainingValue)
        val rightEdge = DISPLAY_WIDTH_PX - 10f

        canvas.drawText(unitText, rightEdge - unitWidth, baselineY, bottomUnitPaint)
        canvas.drawText(remainingValue, rightEdge - unitWidth - valueWidth, baselineY, bottomRemainingPaint)
    }

    private fun drawIncomingCallScreen(
        canvas: Canvas,
        packet: MapPacket,
        callState: CallAlertState
    ) {
        val widthF = DISPLAY_WIDTH_PX.toFloat()
        val heightF = DISPLAY_HEIGHT_PX.toFloat()
        val headerHeight = 52f
        val footerHeight = 36f
        val footerTop = heightF - footerHeight

        // 1. Top emerald-green header banner (52 px) with phone icon + "INCOMING CALL"
        canvas.drawRect(0f, 0f, widthF, headerHeight, callHeaderPaint)
        canvas.drawLine(0f, headerHeight - 0.5f, widthF, headerHeight - 0.5f, callHeaderAccentPaint)
        drawPhoneHandsetIcon(canvas, centerX = 25f, centerY = 26f)
        canvas.drawText("INCOMING CALL", 46f, 32f, callHeaderTextPaint)

        // 2. Center panel with large bold white monospace caller label (auto-wrapped to max 2 lines)
        val label = callState.callerLabel.trim().ifEmpty { "Incoming Call" }
        val maxTextWidth = widthF - 24f
        val lines = wrapTextToTwoLines(label, callCallerPaint, maxTextWidth)
        val centerAreaMidY = headerHeight + (footerTop - headerHeight) * 0.5f

        canvas.drawText("RINGING", widthF * 0.5f, centerAreaMidY - 38f, callSubLabelPaint)

        if (lines.size == 1) {
            canvas.drawText(lines[0], widthF * 0.5f, centerAreaMidY + 8f, callCallerPaint)
        } else {
            canvas.drawText(lines[0], widthF * 0.5f, centerAreaMidY - 6f, callCallerPaint)
            canvas.drawText(lines[1], widthF * 0.5f, centerAreaMidY + 24f, callCallerPaint)
        }

        // 3. Bottom status bar (36 px) preserving current rider speed
        canvas.drawRect(0f, footerTop, widthF, heightF, hudBackgroundPaint)
        canvas.drawLine(0f, footerTop + 0.5f, widthF, footerTop + 0.5f, hudDividerPaint)

        val speedText = "${packet.currentSpeedKmh}"
        val unitText = " km/h"
        val speedWidth = callBottomSpeedPaint.measureText(speedText)
        val unitWidth = bottomUnitPaint.measureText(unitText)
        val totalWidth = speedWidth + unitWidth
        val startX = (widthF - totalWidth) * 0.5f
        val baselineY = footerTop + 25f

        canvas.drawText(speedText, startX, baselineY, callBottomSpeedPaint)
        canvas.drawText(unitText, startX + speedWidth, baselineY, bottomUnitPaint)
    }

    private fun drawPhoneHandsetIcon(canvas: Canvas, centerX: Float, centerY: Float) {
        reusablePath.reset()
        // Bold curved phone handset silhouette
        reusablePath.moveTo(centerX - 8f, centerY - 7f)
        reusablePath.lineTo(centerX - 4f, centerY - 9f)
        reusablePath.quadTo(centerX - 5f, centerY + 5f, centerX + 9f, centerY + 4f)
        reusablePath.lineTo(centerX + 7f, centerY + 8f)
        reusablePath.quadTo(centerX - 10f, centerY + 10f, centerX - 8f, centerY - 7f)
        canvas.drawPath(reusablePath, callPhoneIconPaint)
    }

    private fun wrapTextToTwoLines(text: String, paint: Paint, maxWidth: Float): List<String> {
        if (paint.measureText(text) <= maxWidth) return listOf(text)

        val words = text.split(Regex("""\s+""")).filter { it.isNotEmpty() }
        if (words.size > 1) {
            var line1 = words[0]
            var nextIdx = 1
            while (nextIdx < words.size) {
                val candidate = "$line1 ${words[nextIdx]}"
                if (paint.measureText(candidate) <= maxWidth) {
                    line1 = candidate
                    nextIdx++
                } else {
                    break
                }
            }
            if (nextIdx < words.size) {
                val rest = words.subList(nextIdx, words.size).joinToString(" ")
                val line2 = ellipsizeToWidth(rest, paint, maxWidth)
                return listOf(ellipsizeToWidth(line1, paint, maxWidth), line2)
            }
        }

        // Single long token (e.g. phone number without spaces): split by character count
        val breakIdx = paint.breakText(text, true, maxWidth, null).coerceAtLeast(1)
        val firstLine = text.substring(0, breakIdx)
        val remaining = text.substring(breakIdx).trimStart()
        return if (remaining.isEmpty()) {
            listOf(firstLine)
        } else {
            listOf(firstLine, ellipsizeToWidth(remaining, paint, maxWidth))
        }
    }

    private fun ellipsizeToWidth(text: String, paint: Paint, maxWidth: Float): String {
        if (paint.measureText(text) <= maxWidth) return text
        val ellipsis = "..."
        val avail = (maxWidth - paint.measureText(ellipsis)).coerceAtLeast(0f)
        val count = paint.breakText(text, true, avail, null).coerceAtLeast(0)
        return text.substring(0, count) + ellipsis
    }
}
