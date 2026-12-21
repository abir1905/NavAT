package com.example.navat.service

import android.Manifest
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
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
import android.os.Handler
import android.os.HandlerThread
import android.os.IBinder
import android.os.Looper
import android.os.PowerManager
import android.os.SystemClock
import androidx.core.app.NotificationCompat
import androidx.core.app.ServiceCompat
import androidx.core.content.ContextCompat
import com.example.navat.MainActivity
import com.example.navat.R
import com.example.navat.data.LoadedTripLegData
import com.example.navat.data.OfflineTripRepository
import com.example.navat.data.TripLeg
import com.example.navat.maps.GeoPoint
import com.example.navat.maps.OsmRoadSegment
import com.example.navat.maps.OsrmRoutingClient
import com.example.navat.maps.OverpassRoadClient
import com.example.navat.navigation.HeadingFusionEngine
import com.example.navat.navigation.HomeFixResult
import com.example.navat.navigation.HudRepository
import com.example.navat.navigation.LiveNavigationTelemetry
import com.example.navat.navigation.NavigationLiveState
import com.example.navat.navigation.OffRouteRecoveryTracker
import com.example.navat.navigation.PrecomputedRoute
import com.example.navat.navigation.RecoveryMode
import com.example.navat.navigation.RoadProjector
import com.example.navat.navigation.RouteProgressMatch
import com.example.navat.navigation.RouteProgressTracker
import com.example.navat.navigation.StoredManeuver
import com.example.navat.streaming.Esp32BluetoothTransmitter
import com.google.android.gms.location.FusedLocationProviderClient
import com.google.android.gms.location.Granularity
import com.google.android.gms.location.LocationCallback
import com.google.android.gms.location.LocationRequest
import com.google.android.gms.location.LocationResult
import com.google.android.gms.location.LocationServices
import com.google.android.gms.location.Priority
import java.util.Locale
import java.util.concurrent.ExecutorService
import java.util.concurrent.Executors
import java.util.concurrent.ScheduledExecutorService
import java.util.concurrent.ScheduledFuture
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean

/**
 * Foreground Service (`FOREGROUND_SERVICE_TYPE_LOCATION`) that keeps GPS (1-5 Hz),
 * compass/gyroscope (50 Hz), and the 50 Hz (20 ms) road projection + hybrid off-route
 * recovery loop running uninterrupted even when the phone screen is locked in a pocket.
 */
class NavigationForegroundService : Service(), SensorEventListener {

    companion object {
        const val ACTION_START = "com.example.navat.action.START_NAV"
        const val ACTION_STOP = "com.example.navat.action.STOP_NAV"
        const val ACTION_FETCH_HOME_FIX = "com.example.navat.action.FETCH_HOME_FIX"
        const val EXTRA_TRIP_ID = "extra_trip_id"
        const val EXTRA_LEG = "extra_leg"
        const val EXTRA_HOME_REQUEST_ID = "extra_home_request_id"

        private const val CHANNEL_ID = "navat_navigation_channel"
        private const val NOTIFICATION_ID = 240320
        private const val ALERT_NOTIFICATION_ID = 240321

        private const val LOOP_PERIOD_MS = 20L // 50 Hz
        private const val GPS_INTERVAL_MS = 1_000L // 1 Hz hardware GNSS cadence
        private const val GPS_MIN_INTERVAL_MS = 500L
        private const val GPS_PRIORITY_WINDOW_MS = 3_000L
        private const val SENSOR_PERIOD_US = 20_000 // 50 updates/sec
        private const val WAKE_LOCK_TAG = "NavAT:PocketNavGpsLock"
        private const val SQLITE_CACHE_RADIUS_METERS = 550.0
        private const val SQLITE_REFRESH_MOVE_METERS = 65.0
        private const val WAKE_LOCK_TIMEOUT_MS = 4 * 60 * 60 * 1000L
        private const val WAKE_LOCK_CHECK_INTERVAL_MS = 60_000L
        private const val LOCATION_WATCHDOG_TIMEOUT_MS = 60_000L
        private const val PERMISSION_RECHECK_INTERVAL_MS = 5_000L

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

        fun fetchHomeFixIntent(context: Context, requestId: Long): Intent {
            return Intent(context, NavigationForegroundService::class.java).apply {
                action = ACTION_FETCH_HOME_FIX
                putExtra(EXTRA_HOME_REQUEST_ID, requestId)
            }
        }
    }

    private lateinit var repository: OfflineTripRepository
    private lateinit var callStateMonitor: CallStateMonitor
    private lateinit var sensorManager: SensorManager
    private lateinit var locationManager: LocationManager
    private lateinit var fusedLocationClient: FusedLocationProviderClient
    private lateinit var connectivityManager: ConnectivityManager
    private lateinit var notificationManager: NotificationManager

    private val wakeLockLock = Any()
    private var wakeLock: PowerManager.WakeLock? = null
    @Volatile
    private var isNavigationActive = false
    private var lastWakeLockCheckElapsedMs = 0L
    private var loopExecutor: ScheduledExecutorService? = null
    private var loopFuture: ScheduledFuture<*>? = null
    private var rerouteExecutor: ExecutorService? = null
    private var gpsThread: HandlerThread? = null
    private var gpsHandler: Handler? = null

    private val offRouteTracker = OffRouteRecoveryTracker()
    private val routeProgressTracker = RouteProgressTracker()
    private val headingEngine = HeadingFusionEngine()
    private val rerouteInFlight = AtomicBoolean(false)

    @Volatile
    private var latestProgressMatch: RouteProgressMatch? = null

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

    // Live GPS & hybrid heading state
    @Volatile
    private var currentPosition: GeoPoint? = null

    @Volatile
    private var currentSpeedKmh: Int = 0

    @Volatile
    private var lastGpsFixElapsedMs: Long = 0L

    @Volatile
    private var lastGpsAccuracyMeters: Float = 0f

    @Volatile
    private var lastValidLocationFixElapsedMs: Long = 0L

    @Volatile
    private var isLocationSignalLost: Boolean = false

    private var lastPermissionCheckElapsedMs: Long = 0L

    @Volatile
    private var currentHeadingDeg: Float = 0f

    private var lastAccelValues: FloatArray? = null
    private var lastMagnetValues: FloatArray? = null
    private val rotationMatrix = FloatArray(9)
    private val orientationAngles = FloatArray(3)

    private var lastNotificationUpdateMs = 0L

    private val fusedLocationCallback = object : LocationCallback() {
        override fun onLocationResult(result: LocationResult) {
            val loc = result.lastLocation ?: return
            onLocationFix(loc)
        }
    }

    private val gpsListener = LocationListener { location ->
        onLocationFix(location)
    }

    private val networkListener = LocationListener { location ->
        onLocationFix(location)
    }

    override fun onCreate() {
        super.onCreate()
        repository = OfflineTripRepository(this)
        sensorManager = getSystemService(SENSOR_SERVICE) as SensorManager
        locationManager = getSystemService(LOCATION_SERVICE) as LocationManager
        fusedLocationClient = LocationServices.getFusedLocationProviderClient(this)
        connectivityManager = getSystemService(CONNECTIVITY_SERVICE) as ConnectivityManager
        notificationManager = getSystemService(NOTIFICATION_SERVICE) as NotificationManager

        createNotificationChannel()
        callStateMonitor = CallStateMonitor(this)
        Esp32BluetoothTransmitter.initConfig(this)
        ensureGpsLooper()
        loopExecutor = Executors.newSingleThreadScheduledExecutor()
        rerouteExecutor = Executors.newSingleThreadExecutor()
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        if (intent?.action == ACTION_STOP) {
            stopNavigationAndSelf()
            return START_NOT_STICKY
        }

        if (intent?.action == ACTION_FETCH_HOME_FIX) {
            val requestId = intent.getLongExtra(EXTRA_HOME_REQUEST_ID, System.currentTimeMillis())
            handleOneShotHomeFix(requestId, startId)
            return START_NOT_STICKY
        }

        val tripId = intent?.getLongExtra(EXTRA_TRIP_ID, -1L) ?: -1L
        val legName = intent?.getStringExtra(EXTRA_LEG) ?: TripLeg.OUTBOUND.dbValue
        val leg = runCatching { TripLeg.valueOf(legName) }.getOrDefault(TripLeg.OUTBOUND)

        val initialNotif = buildNotification("Starting 50 Hz GPS & heading tracking…")
        ServiceCompat.startForeground(
            this,
            NOTIFICATION_ID,
            initialNotif,
            foregroundServiceTypes()
        )

        startNavigationSession(tripId, leg)
        return START_STICKY
    }

    private fun foregroundServiceTypes(): Int {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.Q) return 0
        val hasBtConnect = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            ContextCompat.checkSelfPermission(
                this,
                Manifest.permission.BLUETOOTH_CONNECT
            ) == PackageManager.PERMISSION_GRANTED
        } else {
            ContextCompat.checkSelfPermission(
                this,
                Manifest.permission.BLUETOOTH
            ) == PackageManager.PERMISSION_GRANTED
        }
        return if (hasBtConnect) {
            ServiceInfo.FOREGROUND_SERVICE_TYPE_LOCATION or
                ServiceInfo.FOREGROUND_SERVICE_TYPE_CONNECTED_DEVICE
        } else {
            ServiceInfo.FOREGROUND_SERVICE_TYPE_LOCATION
        }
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
        routeProgressTracker.setRoute(PrecomputedRoute.from(loaded.polyline, loaded.maneuvers))
        latestProgressMatch = null
        headingEngine.reset()
        currentSpeedKmh = 0
        currentHeadingDeg = 0f
        lastGpsFixElapsedMs = 0L
        lastGpsAccuracyMeters = 0f
        offRouteTracker.reset()
        lastDbQueryCenter = null
        isNavigationActive = true
        val nowElapsed = SystemClock.elapsedRealtime()
        lastWakeLockCheckElapsedMs = nowElapsed
        lastValidLocationFixElapsedMs = nowElapsed
        lastPermissionCheckElapsedMs = nowElapsed
        isLocationSignalLost = false
        notificationManager.cancel(ALERT_NOTIFICATION_ID)
        HudRepository.isNavigating.value = true
        Esp32BluetoothTransmitter.setNavigationActive(this, true)

        acquirePartialWakeLock()
        callStateMonitor.start()
        seedInitialPosition(loaded.polyline.first())
        registerSensors50Hz()
        if (!registerLocationUpdates()) {
            return
        }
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

    private fun hasLocationPermission(): Boolean {
        val fine = ContextCompat.checkSelfPermission(this, Manifest.permission.ACCESS_FINE_LOCATION)
        val coarse = ContextCompat.checkSelfPermission(this, Manifest.permission.ACCESS_COARSE_LOCATION)
        return fine == PackageManager.PERMISSION_GRANTED || coarse == PackageManager.PERMISSION_GRANTED
    }

    private fun seedInitialPosition(routeStart: GeoPoint) {
        val hasFine = ContextCompat.checkSelfPermission(
            this,
            Manifest.permission.ACCESS_FINE_LOCATION
        ) == PackageManager.PERMISSION_GRANTED
        val hasCoarse = ContextCompat.checkSelfPermission(
            this,
            Manifest.permission.ACCESS_COARSE_LOCATION
        ) == PackageManager.PERMISSION_GRANTED

        val lastKnown = if (hasFine || hasCoarse) {
            runCatching {
                locationManager.getLastKnownLocation(LocationManager.GPS_PROVIDER)
                    ?: locationManager.getLastKnownLocation(LocationManager.NETWORK_PROVIDER)
            }.getOrNull()
        } else {
            null
        }

        val initialPoint = lastKnown
            ?.let { GeoPoint(it.latitude, it.longitude) }
            ?.takeIf { it.isValid() }
            ?: routeStart

        currentPosition = initialPoint
        latestProgressMatch = routeProgressTracker.updateProgress(initialPoint)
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

    private fun handleOneShotHomeFix(requestId: Long, startId: Int) {
        val hasFine = ContextCompat.checkSelfPermission(
            this,
            Manifest.permission.ACCESS_FINE_LOCATION
        ) == PackageManager.PERMISSION_GRANTED
        val hasCoarse = ContextCompat.checkSelfPermission(
            this,
            Manifest.permission.ACCESS_COARSE_LOCATION
        ) == PackageManager.PERMISSION_GRANTED

        if (!hasFine && !hasCoarse) {
            HudRepository.homeFixResult.value = HomeFixResult(
                requestId = requestId,
                point = null,
                errorMessage = "Location permission missing."
            )
            if (!isNavigationActive) stopSelfResult(startId)
            return
        }

        val emitResult = { pt: GeoPoint? ->
            val fallback = pt ?: currentPosition?.takeIf { it.isValid() }
            HudRepository.homeFixResult.value = if (fallback != null) {
                HomeFixResult(requestId = requestId, point = fallback)
            } else {
                HomeFixResult(
                    requestId = requestId,
                    point = null,
                    errorMessage = "No GPS fix available yet. Enter Home Lat, Lng manually."
                )
            }
            if (!isNavigationActive) {
                stopSelfResult(startId)
            }
        }

        fusedLocationClient.getCurrentLocation(Priority.PRIORITY_HIGH_ACCURACY, null)
            .addOnSuccessListener { location ->
                val point = location?.let { GeoPoint(it.latitude, it.longitude) }?.takeIf { it.isValid() }
                if (point != null) {
                    emitResult(point)
                } else {
                    fusedLocationClient.lastLocation
                        .addOnSuccessListener { lastLoc ->
                            val lastPt = lastLoc
                                ?.let { GeoPoint(it.latitude, it.longitude) }
                                ?.takeIf { it.isValid() }
                            emitResult(lastPt ?: readLastKnownLocationManagerPoint())
                        }
                        .addOnFailureListener {
                            emitResult(readLastKnownLocationManagerPoint())
                        }
                }
            }
            .addOnFailureListener {
                emitResult(readLastKnownLocationManagerPoint())
            }
    }

    private fun readLastKnownLocationManagerPoint(): GeoPoint? {
        val hasFine = ContextCompat.checkSelfPermission(
            this,
            Manifest.permission.ACCESS_FINE_LOCATION
        ) == PackageManager.PERMISSION_GRANTED
        val hasCoarse = ContextCompat.checkSelfPermission(
            this,
            Manifest.permission.ACCESS_COARSE_LOCATION
        ) == PackageManager.PERMISSION_GRANTED
        if (!hasFine && !hasCoarse) return null

        val lastKnown = runCatching {
            locationManager.getLastKnownLocation(LocationManager.GPS_PROVIDER)
                ?: locationManager.getLastKnownLocation(LocationManager.NETWORK_PROVIDER)
        }.getOrNull()
        return lastKnown?.let { GeoPoint(it.latitude, it.longitude) }?.takeIf { it.isValid() }
    }

    private fun ensureGpsLooper(): Looper {
        val existing = gpsThread
        if (existing != null && existing.isAlive) {
            return existing.looper
        }
        val created = HandlerThread("NavGpsThread").apply { start() }
        gpsThread = created
        gpsHandler = Handler(created.looper)
        return created.looper
    }

    private fun registerLocationUpdates(): Boolean {
        val hasFine = ContextCompat.checkSelfPermission(
            this,
            Manifest.permission.ACCESS_FINE_LOCATION
        ) == PackageManager.PERMISSION_GRANTED
        val hasCoarse = ContextCompat.checkSelfPermission(
            this,
            Manifest.permission.ACCESS_COARSE_LOCATION
        ) == PackageManager.PERMISSION_GRANTED

        if (!hasFine && !hasCoarse) {
            handleLocationPermissionRevoked()
            return false
        }

        val gpsLooper = ensureGpsLooper()

        return try {
            fusedLocationClient.removeLocationUpdates(fusedLocationCallback)
            locationManager.removeUpdates(gpsListener)
            locationManager.removeUpdates(networkListener)

            if (locationManager.allProviders.contains(LocationManager.GPS_PROVIDER) &&
                locationManager.isProviderEnabled(LocationManager.GPS_PROVIDER)
            ) {
                locationManager.requestLocationUpdates(
                    LocationManager.GPS_PROVIDER,
                    GPS_INTERVAL_MS,
                    0f,
                    gpsListener,
                    gpsLooper
                )
            }

            val fusedRequest = LocationRequest.Builder(Priority.PRIORITY_HIGH_ACCURACY, GPS_INTERVAL_MS)
                .setMinUpdateIntervalMillis(GPS_MIN_INTERVAL_MS)
                .setMaxUpdateDelayMillis(0L)
                .setGranularity(Granularity.GRANULARITY_FINE)
                .setWaitForAccurateLocation(false)
                .build()
            fusedLocationClient.requestLocationUpdates(
                fusedRequest,
                fusedLocationCallback,
                gpsLooper
            )

            if (locationManager.allProviders.contains(LocationManager.NETWORK_PROVIDER) &&
                locationManager.isProviderEnabled(LocationManager.NETWORK_PROVIDER)
            ) {
                locationManager.requestLocationUpdates(
                    LocationManager.NETWORK_PROVIDER,
                    GPS_INTERVAL_MS,
                    0f,
                    networkListener,
                    gpsLooper
                )
            }
            true
        } catch (_: SecurityException) {
            handleLocationPermissionRevoked()
            false
        }
    }

    private fun handleLocationPermissionRevoked() {
        val message = "Navigation stopped: location permission revoked"
        notificationManager.notify(
            ALERT_NOTIFICATION_ID,
            buildNotification(message, ongoing = false)
        )
        NavigationLiveState.markStopped(message)
        stopNavigationAndSelf()
    }

    private fun onLocationFix(location: Location) {
        val point = GeoPoint(location.latitude, location.longitude)
        if (!point.isValid()) return

        val nowElapsed = SystemClock.elapsedRealtime()
        val isGpsProvider = location.provider == LocationManager.GPS_PROVIDER
        val gpsAgeMs = nowElapsed - lastGpsFixElapsedMs

        if (!isGpsProvider && lastGpsFixElapsedMs > 0L && gpsAgeMs <= GPS_PRIORITY_WINDOW_MS) {
            val strictlyBetterFused = location.provider == "fused" &&
                location.hasAccuracy() &&
                location.accuracy <= 10f &&
                (lastGpsAccuracyMeters <= 0f || location.accuracy < lastGpsAccuracyMeters - 2f) &&
                location.hasSpeed() &&
                location.speed > HeadingFusionEngine.MIN_DOPPLER_SPEED_MPS
            if (!strictlyBetterFused) {
                return
            }
        }

        lastValidLocationFixElapsedMs = nowElapsed
        if (isLocationSignalLost) {
            isLocationSignalLost = false
            lastNotificationUpdateMs = 0L
        }
        if (isGpsProvider) {
            lastGpsFixElapsedMs = nowElapsed
            lastGpsAccuracyMeters = if (location.hasAccuracy()) location.accuracy else 0f
        }
        currentPosition = point
        latestProgressMatch = routeProgressTracker.updateProgress(point)

        val (speedKmh, headingDeg) = headingEngine.onLocationFix(
            point = point,
            hasSpeed = location.hasSpeed(),
            speedMps = location.speed,
            hasBearing = location.hasBearing(),
            bearingDeg = location.bearing,
            elapsedMs = nowElapsed,
            hasAccuracy = location.hasAccuracy(),
            accuracyMeters = location.accuracy
        )
        currentSpeedKmh = speedKmh
        currentHeadingDeg = headingDeg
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
        val deg = ((Math.toDegrees(azimuthRadians.toDouble()) + 360.0) % 360.0).toFloat()
        currentHeadingDeg = headingEngine.onCompassAzimuth(deg)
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

        val progress = latestProgressMatch ?: routeProgressTracker.updateProgress(pos)
        val nowMs = SystemClock.elapsedRealtime()
        if (nowMs - lastWakeLockCheckElapsedMs >= WAKE_LOCK_CHECK_INTERVAL_MS) {
            lastWakeLockCheckElapsedMs = nowMs
            acquirePartialWakeLock()
        }
        if (nowMs - lastPermissionCheckElapsedMs >= PERMISSION_RECHECK_INTERVAL_MS) {
            lastPermissionCheckElapsedMs = nowMs
            if (!hasLocationPermission()) {
                handleLocationPermissionRevoked()
                return
            }
        }
        val signalLostNow = (nowMs - lastValidLocationFixElapsedMs) > LOCATION_WATCHDOG_TIMEOUT_MS
        if (signalLostNow != isLocationSignalLost) {
            isLocationSignalLost = signalLostNow
            if (signalLostNow) {
                lastNotificationUpdateMs = nowMs
                notificationManager.notify(
                    NOTIFICATION_ID,
                    buildNotification("Location signal lost — check location permission and GPS settings")
                )
            } else {
                lastNotificationUpdateMs = 0L
            }
        }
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
            isOfflineRecoveryActive = recovery.shouldPointToNearestRoad,
            precomputedProgress = progress
        )

        Esp32BluetoothTransmitter.sendHudFrame(packet)
        HudRepository.latestPacket.value = packet

        val legLabel = if (activeLeg == TripLeg.OUTBOUND) "Outbound" else "Return"
        val statusMsg = if (isLocationSignalLost) {
            "Location signal lost — check location permission and GPS settings"
        } else {
            when (recovery.mode) {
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
                isLocationSignalLost -> "Location signal lost — check location permission and GPS settings"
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
                    val rerouteManeuvers = freshRoute.maneuvers.map {
                        StoredManeuver(it.location, it.turnType, it.distanceMeters, it.streetName)
                    }
                    routePolyline = freshRoute.polyline
                    routeManeuvers = rerouteManeuvers
                    routeProgressTracker.setRoute(PrecomputedRoute.from(freshRoute.polyline, rerouteManeuvers))
                    latestProgressMatch = routeProgressTracker.updateProgress(fromPosition)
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

    private fun acquirePartialWakeLock() {
        synchronized(wakeLockLock) {
            if (!isNavigationActive) return
            val existing = wakeLock
            if (existing != null && existing.isHeld) return
            val lock = existing ?: run {
                val pm = getSystemService(POWER_SERVICE) as PowerManager
                pm.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, WAKE_LOCK_TAG).apply {
                    setReferenceCounted(false)
                }.also { wakeLock = it }
            }
            lock.acquire(WAKE_LOCK_TIMEOUT_MS)
        }
    }

    private fun releasePartialWakeLock() {
        synchronized(wakeLockLock) {
            wakeLock?.let {
                if (it.isHeld) it.release()
            }
            wakeLock = null
        }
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

    private fun buildNotification(contentText: String, ongoing: Boolean = true): Notification {
        val openIntent = PendingIntent.getActivity(
            this,
            0,
            Intent(this, MainActivity::class.java).apply {
                flags = Intent.FLAG_ACTIVITY_SINGLE_TOP or Intent.FLAG_ACTIVITY_CLEAR_TOP
            },
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )

        val builder = NotificationCompat.Builder(this, CHANNEL_ID)
            .setSmallIcon(R.mipmap.ic_launcher)
            .setContentTitle(getString(R.string.app_name))
            .setContentText(contentText)
            .setOngoing(ongoing)
            .setAutoCancel(!ongoing)
            .setOnlyAlertOnce(true)
            .setCategory(NotificationCompat.CATEGORY_NAVIGATION)
            .setContentIntent(openIntent)

        if (ongoing) {
            val stopPendingIntent = PendingIntent.getService(
                this,
                1,
                stopIntent(this),
                PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
            )
            builder.addAction(0, getString(R.string.notif_action_stop), stopPendingIntent)
        }
        return builder.build()
    }

    private fun stopNavigationAndSelf() {
        isNavigationActive = false
        loopFuture?.cancel(true)
        loopFuture = null
        callStateMonitor.stop()
        sensorManager.unregisterListener(this)
        runCatching {
            fusedLocationClient.removeLocationUpdates(fusedLocationCallback)
            locationManager.removeUpdates(gpsListener)
            locationManager.removeUpdates(networkListener)
        }
        releasePartialWakeLock()
        Esp32BluetoothTransmitter.setNavigationActive(this, false)
        NavigationLiveState.markStopped()
        ServiceCompat.stopForeground(this, ServiceCompat.STOP_FOREGROUND_REMOVE)
        stopSelf()
    }

    override fun onDestroy() {
        isNavigationActive = false
        loopFuture?.cancel(true)
        loopFuture = null
        callStateMonitor.dispose()
        sensorManager.unregisterListener(this)
        runCatching {
            fusedLocationClient.removeLocationUpdates(fusedLocationCallback)
            locationManager.removeUpdates(gpsListener)
            locationManager.removeUpdates(networkListener)
        }
        releasePartialWakeLock()
        loopExecutor?.shutdownNow()
        rerouteExecutor?.shutdownNow()
        gpsThread?.quitSafely()
        gpsThread = null
        gpsHandler = null
        Esp32BluetoothTransmitter.setNavigationActive(this, false)
        if (NavigationLiveState.isRunning()) {
            NavigationLiveState.markStopped()
        }
        super.onDestroy()
    }
}
