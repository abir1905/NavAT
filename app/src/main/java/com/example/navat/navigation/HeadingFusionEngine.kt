package com.example.navat.navigation

import com.example.navat.maps.GeoPoint
import com.example.navat.maps.OverpassRoadClient
import kotlin.math.PI
import kotlin.math.atan2
import kotlin.math.cos
import kotlin.math.roundToInt

/**
 * Computes smoothed speed and hybrid GPS-bearing heading immune to camera OIS magnets
 * and scooter electrical/steel interference:
 * - When smoothed speed >= 6.0 km/h, uses GPS course heading exclusively (`location.bearing`
 *   or bearing computed from displacement >= 3.0 m) and ignores magnetometer/rotation-vector.
 * - When speed < 6.0 km/h, holds the last valid GPS heading once acquired (falling back gently
 *   to `TYPE_ROTATION_VECTOR` only before any valid GPS bearing has been seen).
 * - Smooths heading transitions via shortest-arc circular interpolation across 0°/360°.
 */
class HeadingFusionEngine {

    companion object {
        const val GPS_HEADING_SPEED_THRESHOLD_KMH = 6.0f
        const val MIN_BEARING_DISPLACEMENT_METERS = 3.0
        const val MIN_DOPPLER_SPEED_MPS = 0.3f
        const val MIN_DISPLACEMENT_SPEED_METERS = 2.0
        const val MIN_DISPLACEMENT_DELTA_SEC = 0.4
        const val MAX_DISPLACEMENT_DELTA_SEC = 25.0
        const val MAX_DISPLACEMENT_ACCURACY_METERS = 35f
        const val STATIONARY_DISPLACEMENT_METERS = 1.5
        const val STATIONARY_DECAY_DELAY_MS = 4_000L
        const val SPEED_SMOOTHING_ALPHA = 0.45f
        private const val GPS_HEADING_SMOOTHING_ALPHA = 0.35f
        private const val COMPASS_HEADING_SMOOTHING_ALPHA = 0.20f
        private const val EARTH_METERS_PER_LAT_DEG = 111_320.0

        fun normalizeDegrees(deg: Float): Float = ((deg % 360f) + 360f) % 360f

        fun shortestArcDeltaDeg(fromDeg: Float, toDeg: Float): Float {
            var delta = (toDeg - fromDeg) % 360f
            if (delta > 180f) delta -= 360f
            if (delta < -180f) delta += 360f
            return delta
        }

        fun interpolateHeadingDeg(currentDeg: Float, targetDeg: Float, alpha: Float): Float {
            val delta = shortestArcDeltaDeg(currentDeg, targetDeg)
            return normalizeDegrees(currentDeg + delta * alpha)
        }

        fun bearingDegrees(from: GeoPoint, to: GeoPoint): Float {
            val metersPerLngDeg =
                EARTH_METERS_PER_LAT_DEG * cos(Math.toRadians(from.lat)).coerceAtLeast(0.1)
            val east = (to.lng - from.lng) * metersPerLngDeg
            val north = (to.lat - from.lat) * EARTH_METERS_PER_LAT_DEG
            return normalizeDegrees((atan2(east, north) * 180.0 / PI).toFloat())
        }
    }

    private val lock = Any()

    var smoothedSpeedKmh: Float = 0f
        private set

    var currentHeadingDeg: Float = 0f
        private set

    var hasValidGpsHeading: Boolean = false
        private set

    private var hasAnyHeading: Boolean = false
    private var lastValidGpsHeadingDeg: Float = 0f
    private var lastFixPoint: GeoPoint? = null
    private var lastFixElapsedMs: Long = 0L
    private var stationaryAnchorPoint: GeoPoint? = null
    private var stationarySinceElapsedMs: Long = 0L
    private var lastBearingAnchorPoint: GeoPoint? = null

    fun reset() {
        synchronized(lock) {
            smoothedSpeedKmh = 0f
            currentHeadingDeg = 0f
            hasValidGpsHeading = false
            hasAnyHeading = false
            lastValidGpsHeadingDeg = 0f
            lastFixPoint = null
            lastFixElapsedMs = 0L
            stationaryAnchorPoint = null
            stationarySinceElapsedMs = 0L
            lastBearingAnchorPoint = null
        }
    }

    /**
     * Updates speed and GPS course heading from a new location fix.
     * Uses Doppler speed when > 0.3 m/s, otherwise falls back to displacement / time
     * (for deltaSec 0.4..25.0s, deltaMeters >= 2.0m, and accuracy <= 35m), and only
     * decays speed toward 0 after staying within < 1.5m for > 4.0s.
     * Returns the rounded integer speed (km/h) and smoothed heading (degrees 0..360).
     */
    fun onLocationFix(
        point: GeoPoint,
        hasSpeed: Boolean,
        speedMps: Float,
        hasBearing: Boolean,
        bearingDeg: Float,
        elapsedMs: Long,
        hasAccuracy: Boolean = false,
        accuracyMeters: Float = 0f
    ): Pair<Int, Float> {
        synchronized(lock) {
            val prevPoint = lastFixPoint
            val dtSeconds = if (lastFixElapsedMs > 0L) {
                (elapsedMs - lastFixElapsedMs) / 1000.0
            } else {
                0.0
            }

            val hasDopplerSpeed = hasSpeed && speedMps.isFinite() && speedMps > MIN_DOPPLER_SPEED_MPS
            val deltaMeters = if (prevPoint != null) {
                OverpassRoadClient.haversineMeters(prevPoint, point)
            } else {
                0.0
            }
            val accuracyOk = !hasAccuracy || accuracyMeters <= MAX_DISPLACEMENT_ACCURACY_METERS

            when {
                hasDopplerSpeed -> {
                    val rawSpeedKmh = (speedMps * 3.6f).coerceAtLeast(0f)
                    smoothedSpeedKmh = if (prevPoint == null) {
                        rawSpeedKmh
                    } else {
                        SPEED_SMOOTHING_ALPHA * rawSpeedKmh +
                            (1f - SPEED_SMOOTHING_ALPHA) * smoothedSpeedKmh
                    }
                    stationaryAnchorPoint = point
                    stationarySinceElapsedMs = elapsedMs
                }
                prevPoint != null &&
                    dtSeconds in MIN_DISPLACEMENT_DELTA_SEC..MAX_DISPLACEMENT_DELTA_SEC &&
                    deltaMeters >= MIN_DISPLACEMENT_SPEED_METERS &&
                    accuracyOk -> {
                    val rawSpeedKmh = ((deltaMeters / dtSeconds) * 3.6).toFloat().coerceAtLeast(0f)
                    smoothedSpeedKmh = if (smoothedSpeedKmh == 0f) {
                        SPEED_SMOOTHING_ALPHA * rawSpeedKmh
                    } else {
                        SPEED_SMOOTHING_ALPHA * rawSpeedKmh +
                            (1f - SPEED_SMOOTHING_ALPHA) * smoothedSpeedKmh
                    }
                    stationaryAnchorPoint = point
                    stationarySinceElapsedMs = elapsedMs
                }
                prevPoint == null -> {
                    smoothedSpeedKmh = 0f
                    stationaryAnchorPoint = point
                    stationarySinceElapsedMs = elapsedMs
                }
                else -> {
                    val anchor = stationaryAnchorPoint ?: prevPoint
                    val anchorDisplacement = OverpassRoadClient.haversineMeters(anchor, point)
                    if (anchorDisplacement < STATIONARY_DISPLACEMENT_METERS) {
                        if (stationarySinceElapsedMs == 0L) {
                            stationaryAnchorPoint = anchor
                            stationarySinceElapsedMs = elapsedMs
                        } else if ((elapsedMs - stationarySinceElapsedMs) > STATIONARY_DECAY_DELAY_MS) {
                            val decayed = (1f - SPEED_SMOOTHING_ALPHA) * smoothedSpeedKmh
                            smoothedSpeedKmh = if (decayed < 0.5f) 0f else decayed
                        }
                    } else {
                        stationaryAnchorPoint = point
                        stationarySinceElapsedMs = elapsedMs
                    }
                }
            }

            lastFixPoint = point
            lastFixElapsedMs = elapsedMs

            val anchor = lastBearingAnchorPoint
            val gpsCourseDeg: Float? = when {
                hasBearing && bearingDeg.isFinite() -> {
                    lastBearingAnchorPoint = point
                    normalizeDegrees(bearingDeg)
                }
                anchor != null &&
                    OverpassRoadClient.haversineMeters(anchor, point) >= MIN_BEARING_DISPLACEMENT_METERS -> {
                    val computed = bearingDegrees(anchor, point)
                    lastBearingAnchorPoint = point
                    computed
                }
                anchor == null -> {
                    lastBearingAnchorPoint = point
                    null
                }
                else -> null
            }

            if (smoothedSpeedKmh >= GPS_HEADING_SPEED_THRESHOLD_KMH && gpsCourseDeg != null) {
                hasValidGpsHeading = true
                lastValidGpsHeadingDeg = gpsCourseDeg
                currentHeadingDeg = if (!hasAnyHeading) {
                    hasAnyHeading = true
                    gpsCourseDeg
                } else {
                    interpolateHeadingDeg(
                        currentDeg = currentHeadingDeg,
                        targetDeg = gpsCourseDeg,
                        alpha = GPS_HEADING_SMOOTHING_ALPHA
                    )
                }
            } else if (hasValidGpsHeading) {
                // Stopped or below 6 km/h: hold last valid GPS heading, immune to magnetic interference.
                currentHeadingDeg = interpolateHeadingDeg(
                    currentDeg = currentHeadingDeg,
                    targetDeg = lastValidGpsHeadingDeg,
                    alpha = GPS_HEADING_SMOOTHING_ALPHA
                )
            }

            return smoothedSpeedKmh.roundToInt().coerceAtLeast(0) to currentHeadingDeg
        }
    }

    /**
     * Blends gently with rotation-vector compass ONLY when speed < 6.0 km/h AND
     * no valid GPS bearing has been acquired yet. Ignored once riding or after GPS bearing is set.
     */
    fun onCompassAzimuth(azimuthDeg: Float): Float {
        synchronized(lock) {
            if (hasValidGpsHeading || smoothedSpeedKmh >= GPS_HEADING_SPEED_THRESHOLD_KMH) {
                return currentHeadingDeg
            }
            val target = normalizeDegrees(azimuthDeg)
            currentHeadingDeg = if (!hasAnyHeading) {
                hasAnyHeading = true
                target
            } else {
                interpolateHeadingDeg(
                    currentDeg = currentHeadingDeg,
                    targetDeg = target,
                    alpha = COMPASS_HEADING_SMOOTHING_ALPHA
                )
            }
            return currentHeadingDeg
        }
    }
}
