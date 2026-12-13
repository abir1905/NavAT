package com.example.navat.service

import android.annotation.SuppressLint
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.hardware.Sensor
import android.hardware.SensorEvent
import android.hardware.SensorEventListener
import android.hardware.SensorManager
import android.location.Location
import android.location.LocationListener
import android.location.LocationManager
import android.net.ConnectivityManager
import android.net.NetworkCapabilities
import android.os.Build
import android.os.IBinder
import android.os.Looper
import android.os.PowerManager
import android.os.SystemClock
import androidx.core.app.NotificationCompat
import androidx.core.app.ServiceCompat
import com.example.navat.MainActivity
import com.example.navat.R
import com.example.navat.data.LoadedTripLegData
import com.example.navat.data.OfflineTripRepository
import com.example.navat.data.TripLeg
import com.example.navat.maps.GeoPoint
import com.example.navat.maps.OsmRoadSegment
import com.example.navat.maps.OsrmRoutingClient
import com.example.navat.maps.OverpassRoadClient
import com.example.navat.navigation.HudRepository
import com.example.navat.navigation.LiveNavigationTelemetry
import com.example.navat.navigation.NavigationLiveState
import com.example.navat.navigation.OffRouteRecoveryTracker
import com.example.navat.navigation.RecoveryMode
import com.example.navat.navigation.RoadProjector
import com.example.navat.navigation.StoredManeuver
import com.example.navat.streaming.Esp32UdpTransmitter
import java.util.Locale
import java.util.concurrent.ExecutorService
import java.util.concurrent.Executors
import java.util.concurrent.ScheduledExecutorService
import java.util.concurrent.ScheduledFuture
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.math.PI
import kotlin.math.atan2
import kotlin.math.cos
import kotlin.math.roundToInt
import kotlin.math.sin

/**
 * Foreground Service (`FOREGROUND_SERVICE_TYPE_LOCATION`) that keeps GPS (1-5 Hz),
 * compass/gyroscope (50 Hz), and the 50 Hz (20 ms) road projection + hybrid off-route
 * recovery loop running uninterrupted even when the phone screen is locked in a pocket.
 */
class NavigationForegroundService : Service(), SensorEventListener {

    companion object {
        const val ACTION_START = "com.example.navat.action.START_NAV"
        const val ACTION_STOP = "com.example.navat.action.STOP_NAV"
        const val EXTRA_TRIP_ID = "extra_trip_id"
        const val EXTRA_LEG = "extra_leg"

        private const val CHANNEL_ID = "navat_navigation_channel"
        private const val NOTIFICATION_ID = 240320

        private const val LOOP_PERIOD_MS = 20L // 50 Hz
        private const val GPS_INTERVAL_MS = 250L // ~4 updates/sec (within 1-5 updates/sec)
        private const val SENSOR_PERIOD_US = 20_000 // 50 updates/sec
        private const val SQLITE_CACHE_RADIUS_METERS = 550.0
        private const val SQLITE_REFRESH_MOVE_METERS = 65.0
        private const val COMPASS_SMOOTHING_ALPHA = 0.25

        fun startIntent(context: Context, tripId: Long, leg: TripLeg): Intent {
            return Intent(context, NavigationForegroundService::class.java).apply {
                action = ACTION_START
                putExtra(EXTRA_TRIP_ID, tripId)
                putExtra(EXTRA_LEG, leg.dbValue)
            }
        }

        fun stopIntent(context: Context): Intent {
            return Intent(context, NavigationForegroundService::class.java).apply {
                action = ACTION_STOP
            }
        }
    }

    private lateinit var repository: OfflineTripRepository
    private lateinit var callStateMonitor: CallStateMonitor
    private lateinit var sensorManager: SensorManager
    private lateinit var locationManager: LocationManager
    private lateinit var connectivityManager: ConnectivityManager
    private lateinit var notificationManager: NotificationManager

    private var wakeLock: PowerManager.WakeLock? = null
    private var loopExecutor: ScheduledExecutorService? = null
    private var loopFuture: ScheduledFuture<*>? = null
    private var rerouteExecutor: ExecutorService? = null

    private val offRouteTracker = OffRouteRecoveryTracker()
    private val rerouteInFlight = AtomicBoolean(false)

    // Active trip state loaded from local SQLite
    @Volatile
    private var activeTripId: Long = -1L

    @Volatile
    private var activeLeg: TripLeg = TripLeg.OUTBOUND

    @Volatile
    private var destinationName: String = "Destination"

    @Volatile
    private var legTarget: GeoPoint = GeoPoint(0.0, 0.0)

    @Volatile
    private var routePolyline: List<GeoPoint> = emptyList()

    @Volatile
    private var routeManeuvers: List<StoredManeuver> = emptyList()

    @Volatile
    private var cachedRoadSegments: List<OsmRoadSegment> = emptyList()
    private var lastDbQueryCenter: GeoPoint? = null

    // Live GPS & 50 Hz compass state
    @Volatile
    private var currentPosition: GeoPoint? = null

    @Volatile
    private var currentSpeedKmh: Int = 0

    @Volatile
    private var lastGpsFixElapsedMs: Long = 0L

    private var smoothedSin = 0.0
    private var smoothedCos = 1.0
    private var hasCompassSample = false

    @Volatile
    private var currentHeadingDeg: Float = 0f

    private var lastAccelValues: FloatArray? = null
    private var lastMagnetValues: FloatArray? = null
    private val rotationMatrix = FloatArray(9)
    private val orientationAngles = FloatArray(3)

    private var lastNotificationUpdateMs = 0L

    private val gpsListener = LocationListener { location ->
        onLocationUpdate(location, isGpsProvider = true)
    }

    private val networkListener = LocationListener { location ->
        val gpsAgeMs = SystemClock.elapsedRealtime() - lastGpsFixElapsedMs
        if (lastGpsFixElapsedMs == 0L || gpsAgeMs > 3_500L) {
            onLocationUpdate(location, isGpsProvider = false)
        }
    }

    override fun onCreate() {
        super.onCreate()
        repository = OfflineTripRepository(this)
        sensorManager = getSystemService(SENSOR_SERVICE) as SensorManager
        locationManager = getSystemService(LOCATION_SERVICE) as LocationManager
        connectivityManager = getSystemService(CONNECTIVITY_SERVICE) as ConnectivityManager
        notificationManager = getSystemService(NOTIFICATION_SERVICE) as NotificationManager

        createNotificationChannel()
        callStateMonitor = CallStateMonitor(this)
        Esp32UdpTransmitter.acquire(this)
        loopExecutor = Executors.newSingleThreadScheduledExecutor()
        rerouteExecutor = Executors.newSingleThreadExecutor()
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        if (intent?.action == ACTION_STOP) {
            stopNavigationAndSelf()
            return START_NOT_STICKY
        }

        val tripId = intent?.getLongExtra(EXTRA_TRIP_ID, -1L) ?: -1L
        val legName = intent?.getStringExtra(EXTRA_LEG) ?: TripLeg.OUTBOUND.dbValue
        val leg = runCatching { TripLeg.valueOf(legName) }.getOrDefault(TripLeg.OUTBOUND)

        val initialNotif = buildNotification("Starting 50 Hz GPS & compass tracking…")
        ServiceCompat.startForeground(
            this,
            NOTIFICATION_ID,
            initialNotif,
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                ServiceInfo.FOREGROUND_SERVICE_TYPE_LOCATION
            } else {
                0
            }
        )

        startNavigationSession(tripId, leg)
        return START_STICKY
    }

    override fun onBind(intent: Intent?): IBinder? = null

    private fun startNavigationSession(requestedTripId: Long, leg: TripLeg) {
        val loaded = loadTripFromSqlite(requestedTripId, leg)
        if (loaded == null) {
            NavigationLiveState.markStopped("No saved offline route in SQLite. Download a round trip first.")
            stopNavigationAndSelf()
            return
        }

        activeTripId = loaded.tripId
        activeLeg = loaded.leg
        destinationName = loaded.destinationName
        legTarget = loaded.legTarget
        routePolyline = loaded.polyline
        routeManeuvers = loaded.maneuvers
        offRouteTracker.reset()
        lastDbQueryCenter = null
        HudRepository.isNavigating.value = true

        acquirePartialWakeLock()
        callStateMonitor.start()
        seedInitialPosition(loaded.polyline.first())
        registerSensors50Hz()
        registerLocationUpdates()
        start50HzLoop()
    }

    private fun loadTripFromSqlite(requestedTripId: Long, leg: TripLeg): LoadedTripLegData? {
        val resolvedId = if (requestedTripId > 0L) {
            requestedTripId
        } else {
            repository.getLatestTripSummary()?.tripId ?: -1L
        }
        if (resolvedId <= 0L) return null
        return repository.loadTripLegForNavigation(resolvedId, leg)
    }

    @SuppressLint("MissingPermission")
    private fun seedInitialPosition(routeStart: GeoPoint) {
        val lastKnown = runCatching {
            locationManager.getLastKnownLocation(LocationManager.GPS_PROVIDER)
                ?: locationManager.getLastKnownLocation(LocationManager.NETWORK_PROVIDER)
        }.getOrNull()

        val initialPoint = lastKnown
            ?.let { GeoPoint(it.latitude, it.longitude) }
            ?.takeIf { it.isValid() }
            ?: routeStart

        currentPosition = initialPoint
        refreshRoadCacheIfNeeded(initialPoint, force = true)
    }

    private fun registerSensors50Hz() {
        sensorManager.unregisterListener(this)
        val rotationVector = sensorManager.getDefaultSensor(Sensor.TYPE_ROTATION_VECTOR)
            ?: sensorManager.getDefaultSensor(Sensor.TYPE_GAME_ROTATION_VECTOR)

        if (rotationVector != null) {
            sensorManager.registerListener(this, rotationVector, SENSOR_PERIOD_US)
        } else {
            val accel = sensorManager.getDefaultSensor(Sensor.TYPE_ACCELEROMETER)
            val mag = sensorManager.getDefaultSensor(Sensor.TYPE_MAGNETIC_FIELD)
            if (accel != null) sensorManager.registerListener(this, accel, SENSOR_PERIOD_US)
            if (mag != null) sensorManager.registerListener(this, mag, SENSOR_PERIOD_US)
        }
    }

    @SuppressLint("MissingPermission")
    private fun registerLocationUpdates() {
        try {
            locationManager.removeUpdates(gpsListener)
            locationManager.removeUpdates(networkListener)

            if (locationManager.isProviderEnabled(LocationManager.GPS_PROVIDER)) {
                locationManager.requestLocationUpdates(
                    LocationManager.GPS_PROVIDER,
                    GPS_INTERVAL_MS,
                    0f,
                    gpsListener,
                    Looper.getMainLooper()
                )
            }
            if (locationManager.isProviderEnabled(LocationManager.NETWORK_PROVIDER)) {
                locationManager.requestLocationUpdates(
                    LocationManager.NETWORK_PROVIDER,
                    1_000L,
                    0f,
                    networkListener,
                    Looper.getMainLooper()
                )
            }
        } catch (_: SecurityException) {
            NavigationLiveState.markStopped("Location permission missing for foreground service.")
            stopNavigationAndSelf()
        }
    }

    private fun onLocationUpdate(location: Location, isGpsProvider: Boolean) {
        val point = GeoPoint(location.latitude, location.longitude)
        if (!point.isValid()) return

        if (isGpsProvider) {
            lastGpsFixElapsedMs = SystemClock.elapsedRealtime()
        }
        currentPosition = point
        currentSpeedKmh = if (location.hasSpeed()) {
            (location.speed * 3.6f).roundToInt().coerceAtLeast(0)
        } else {
            currentSpeedKmh
        }

        // Fallback heading if device has no working magnetometer/rotation sensor
        if (!hasCompassSample && location.hasBearing() && location.speed > 1.5f) {
            currentHeadingDeg = location.bearing
        }
    }

    override fun onSensorChanged(event: SensorEvent) {
        when (event.sensor.type) {
            Sensor.TYPE_ROTATION_VECTOR, Sensor.TYPE_GAME_ROTATION_VECTOR -> {
                SensorManager.getRotationMatrixFromVector(rotationMatrix, event.values)
                SensorManager.getOrientation(rotationMatrix, orientationAngles)
                updateSmoothedHeading(orientationAngles[0])
            }
            Sensor.TYPE_ACCELEROMETER -> {
                lastAccelValues = event.values.copyOf()
                computeAccelMagHeading()
            }
            Sensor.TYPE_MAGNETIC_FIELD -> {
                lastMagnetValues = event.values.copyOf()
                computeAccelMagHeading()
            }
        }
    }

    override fun onAccuracyChanged(sensor: Sensor?, accuracy: Int) = Unit

    private fun computeAccelMagHeading() {
        val accel = lastAccelValues ?: return
        val mag = lastMagnetValues ?: return
        if (SensorManager.getRotationMatrix(rotationMatrix, null, accel, mag)) {
            SensorManager.getOrientation(rotationMatrix, orientationAngles)
            updateSmoothedHeading(orientationAngles[0])
        }
    }

    private fun updateSmoothedHeading(azimuthRadians: Float) {
        val deg = ((Math.toDegrees(azimuthRadians.toDouble()) + 360.0) % 360.0)
        val rad = deg * PI / 180.0
        val sampleSin = sin(rad)
        val sampleCos = cos(rad)

        if (!hasCompassSample) {
            smoothedSin = sampleSin
            smoothedCos = sampleCos
            hasCompassSample = true
        } else {
            smoothedSin += COMPASS_SMOOTHING_ALPHA * (sampleSin - smoothedSin)
            smoothedCos += COMPASS_SMOOTHING_ALPHA * (sampleCos - smoothedCos)
        }

        val smoothedDeg = ((Math.toDegrees(atan2(smoothedSin, smoothedCos)) + 360.0) % 360.0).toFloat()
        currentHeadingDeg = smoothedDeg
    }

    private fun start50HzLoop() {
        loopFuture?.cancel(false)
        loopFuture = loopExecutor?.scheduleWithFixedDelay(
            { runProjectionTick() },
            0L,
            LOOP_PERIOD_MS,
            TimeUnit.MILLISECONDS
        )
    }

    private fun runProjectionTick() {
        val pos = currentPosition ?: return
        val tripId = activeTripId
        if (tripId <= 0L) return

        refreshRoadCacheIfNeeded(pos, force = false)

        val streets = cachedRoadSegments
        val polyline = routePolyline
        val maneuvers = routeManeuvers
        val heading = currentHeadingDeg
        val speed = currentSpeedKmh

        val progress = RoadProjector.computeRouteProgress(pos, polyline)
        val nowMs = SystemClock.elapsedRealtime()
        val online = isOnline()
        val recovery = offRouteTracker.evaluate(
            distanceToRouteMeters = progress.distanceToRouteMeters,
            nowMs = nowMs,
            isOnline = online
        )

        if (recovery.shouldTriggerOnlineReroute) {
            triggerSilentOnlineReroute(pos)
        }

        val nearestRoad = if (recovery.shouldPointToNearestRoad) {
            RoadProjector.findNearestRoadPoint(pos, streets, polyline)
        } else {
            null
        }

        val (packet, _) = RoadProjector.projectFrame(
            riderPosition = pos,
            compassHeadingDeg = heading,
            speedKmh = speed,
            routePolyline = polyline,
            routeManeuvers = maneuvers,
            nearbyRoadSegments = streets,
            recoveryMatch = nearestRoad,
            isOfflineRecoveryActive = recovery.shouldPointToNearestRoad
        )

        Esp32UdpTransmitter.sendFrame(packet)
        HudRepository.latestPacket.value = packet

        val legLabel = if (activeLeg == TripLeg.OUTBOUND) "Outbound" else "Return"
        val statusMsg = when (recovery.mode) {
            RecoveryMode.ON_ROUTE -> String.format(
                Locale.US,
                "50Hz Pocket Nav ($legLabel • %s) • %d roads within 300m • Hdg %.0f°",
                destinationName,
                packet.backgroundStreetLines.size,
                heading
            )
            RecoveryMode.OFF_ROUTE_GRACE_PERIOD -> String.format(
                Locale.US,
                "Off-route %.0fm (%.1fs)…",
                progress.distanceToRouteMeters,
                recovery.offRouteDurationMs / 1000.0
            )
            RecoveryMode.REROUTING_ONLINE -> String.format(
                Locale.US,
                "Off-route %.0fm • Online rerouting silently…",
                progress.distanceToRouteMeters
            )
            RecoveryMode.OFFLINE_POINT_TO_NEAREST_ROAD -> String.format(
                Locale.US,
                "Offline off-route (%.0fm) • Arrow pointing to nearest saved road (%dm)",
                progress.distanceToRouteMeters,
                packet.distanceToNextTurnMeters
            )
        }

        NavigationLiveState.publish(
            LiveNavigationTelemetry(
                isRunning = true,
                tripId = tripId,
                legLabel = legLabel,
                compassHeadingDeg = heading,
                speedKmh = speed,
                distanceToRouteMeters = progress.distanceToRouteMeters,
                recoveryMode = recovery.mode,
                statusText = statusMsg,
                latestPacket = packet
            )
        )

        val sysNowMs = SystemClock.elapsedRealtime()
        if (sysNowMs - lastNotificationUpdateMs >= 1_000L) {
            lastNotificationUpdateMs = sysNowMs
            val currentCall = HudRepository.callState.value
            val notifSummary = when {
                currentCall.isRinging -> "Incoming call: ${currentCall.callerLabel}"
                packet.recoveryBearingDeg != null ->
                    "${speed} km/h • Rejoin saved road (${packet.distanceToNextTurnMeters} m)"
                else -> String.format(
                    Locale.US,
                    "%d km/h • %s in %d m • %.1f km left",
                    speed,
                    packet.turnArrowType.label,
                    packet.distanceToNextTurnMeters,
                    packet.totalRemainingDistanceKm
                )
            }
            notificationManager.notify(NOTIFICATION_ID, buildNotification(notifSummary))
        }
    }

    private fun refreshRoadCacheIfNeeded(center: GeoPoint, force: Boolean) {
        val lastCenter = lastDbQueryCenter
        val movedEnough = lastCenter == null ||
            OverpassRoadClient.haversineMeters(lastCenter, center) >= SQLITE_REFRESH_MOVE_METERS
        if (!force && !movedEnough) return

        val loaded = repository.queryNearbyRoadSegments(
            tripId = activeTripId,
            center = center,
            radiusMeters = SQLITE_CACHE_RADIUS_METERS
        )
        cachedRoadSegments = loaded
        lastDbQueryCenter = center
    }

    private fun triggerSilentOnlineReroute(fromPosition: GeoPoint) {
        if (!rerouteInFlight.compareAndSet(false, true)) return
        val targetTripId = activeTripId
        val targetLeg = activeLeg
        val targetDest = legTarget

        rerouteExecutor?.execute {
            try {
                val freshRoute = OsrmRoutingClient.fetchRoute(fromPosition, targetDest)
                if (activeTripId == targetTripId && activeLeg == targetLeg && freshRoute.polyline.size >= 2) {
                    repository.replaceRouteLeg(targetTripId, targetLeg, freshRoute)
                    routePolyline = freshRoute.polyline
                    routeManeuvers = freshRoute.maneuvers.map {
                        StoredManeuver(it.location, it.turnType, it.distanceMeters, it.streetName)
                    }
                    offRouteTracker.reset()
                }
            } catch (_: Exception) {
                // Keep offline local-first navigation running uninterrupted if mobile signal drops mid-fetch.
            } finally {
                rerouteInFlight.set(false)
            }
        }
    }

    private fun isOnline(): Boolean {
        val network = connectivityManager.activeNetwork ?: return false
        val caps = connectivityManager.getNetworkCapabilities(network) ?: return false
        return caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET)
    }

    @SuppressLint("WakelockTimeout")
    private fun acquirePartialWakeLock() {
        val current = wakeLock
        if (current != null && current.isHeld) return
        val pm = getSystemService(POWER_SERVICE) as PowerManager
        wakeLock = pm.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "NavAT::Pocket50HzLock").apply {
            setReferenceCounted(false)
            acquire(4 * 60 * 60 * 1000L)
        }
    }

    private fun releasePartialWakeLock() {
        wakeLock?.let {
            if (it.isHeld) it.release()
        }
        wakeLock = null
    }

    private fun createNotificationChannel() {
        val channel = NotificationChannel(
            CHANNEL_ID,
            getString(R.string.notif_channel_name),
            NotificationManager.IMPORTANCE_LOW
        ).apply {
            description = getString(R.string.notif_channel_desc)
            setShowBadge(false)
        }
        notificationManager.createNotificationChannel(channel)
    }

    private fun buildNotification(contentText: String): Notification {
        val openIntent = PendingIntent.getActivity(
            this,
            0,
            Intent(this, MainActivity::class.java).apply {
                flags = Intent.FLAG_ACTIVITY_SINGLE_TOP or Intent.FLAG_ACTIVITY_CLEAR_TOP
            },
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )

        val stopPendingIntent = PendingIntent.getService(
            this,
            1,
            stopIntent(this),
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )

        return NotificationCompat.Builder(this, CHANNEL_ID)
            .setSmallIcon(R.mipmap.ic_launcher)
            .setContentTitle(getString(R.string.app_name))
            .setContentText(contentText)
            .setOngoing(true)
            .setOnlyAlertOnce(true)
            .setCategory(NotificationCompat.CATEGORY_NAVIGATION)
            .setContentIntent(openIntent)
            .addAction(0, getString(R.string.notif_action_stop), stopPendingIntent)
            .build()
    }

    private fun stopNavigationAndSelf() {
        loopFuture?.cancel(true)
        loopFuture = null
        callStateMonitor.stop()
        sensorManager.unregisterListener(this)
        runCatching {
            locationManager.removeUpdates(gpsListener)
            locationManager.removeUpdates(networkListener)
        }
        releasePartialWakeLock()
        NavigationLiveState.markStopped()
        ServiceCompat.stopForeground(this, ServiceCompat.STOP_FOREGROUND_REMOVE)
        stopSelf()
    }

    override fun onDestroy() {
        loopFuture?.cancel(true)
        loopFuture = null
        callStateMonitor.stop()
        sensorManager.unregisterListener(this)
        runCatching {
            locationManager.removeUpdates(gpsListener)
            locationManager.removeUpdates(networkListener)
        }
        releasePartialWakeLock()
        loopExecutor?.shutdownNow()
        rerouteExecutor?.shutdownNow()
        Esp32UdpTransmitter.release()
        if (NavigationLiveState.isRunning()) {
            NavigationLiveState.markStopped()
        }
        super.onDestroy()
    }
}
