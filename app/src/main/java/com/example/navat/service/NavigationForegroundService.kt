package com.example.navat.service

import android.Manifest
import android.annotation.SuppressLint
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
import android.net.Network
import android.net.NetworkCapabilities
import android.net.wifi.WifiManager
import android.os.Build
import android.os.Handler
import android.os.HandlerThread
import android.os.IBinder
import android.os.Looper
import android.os.PowerManager
import android.os.SystemClock
import android.util.Log
import androidx.core.app.NotificationCompat
import androidx.core.app.ServiceCompat
import androidx.core.content.ContextCompat
import com.example.navat.MainActivity
import com.example.navat.R
import com.example.navat.data.LoadedTripLegData
import com.example.navat.data.OfflineTripRepository
import com.example.navat.data.TripLeg
import com.example.navat.maps.GeoPoint
import com.example.navat.maps.OsrmRoutingClient
import com.example.navat.maps.OverpassRoadClient
import com.example.navat.navigation.HeadingFusionEngine
import com.example.navat.navigation.HomeFixResult
import com.example.navat.navigation.HudRepository
import com.example.navat.navigation.LiveNavigationTelemetry
import com.example.navat.navigation.LiveProjectionScratch
import com.example.navat.navigation.LiveTileFetchCoordinator
import com.example.navat.navigation.LocalRoadTileCache
import com.example.navat.navigation.NavigationLiveState
import com.example.navat.navigation.OffRouteRecoveryTracker
import com.example.navat.navigation.PrecomputedRoute
import com.example.navat.navigation.RecoveryMode
import com.example.navat.navigation.RoadPolyline
import com.example.navat.navigation.RoadProjector
import com.example.navat.navigation.RouteBoundingBox
import com.example.navat.navigation.RouteProgressMatch
import com.example.navat.navigation.RouteProgressTracker
import com.example.navat.navigation.StaticRouteOverviewProjector
import com.example.navat.navigation.StoredManeuver
import com.example.navat.navigation.TileFetchAction
import com.example.navat.navigation.mergeRoadPolylines
import com.example.navat.streaming.Esp32HybridTransmitter
import com.google.android.gms.location.FusedLocationProviderClient
import com.google.android.gms.location.Granularity
import com.google.android.gms.location.LocationCallback
import com.google.android.gms.location.LocationRequest
import com.google.android.gms.location.LocationResult
import com.google.android.gms.location.LocationServices
import com.google.android.gms.location.Priority
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeoutOrNull
import java.util.Locale
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong
import java.util.concurrent.atomic.AtomicReference

/**
 * Foreground Service (`FOREGROUND_SERVICE_TYPE_LOCATION`) that keeps GPS (1 Hz),
 * compass/gyroscope (`SENSOR_DELAY_GAME`), and the steady 30 Hz (33 ms) road projection + UDP
 * send loop running uninterrupted inside its own [serviceScope] even when the phone screen is
 * locked.
 */
class NavigationForegroundService : Service(), SensorEventListener {

    private data class NavLocationSnapshot(
        val location: Location,
        val position: GeoPoint,
        val progress: RouteProgressMatch,
        val speedKmh: Int
    )

    companion object {
        const val ACTION_START = "com.example.navat.action.START_NAV"
        const val ACTION_STOP = "com.example.navat.action.STOP_NAV"
        const val ACTION_FETCH_HOME_FIX = "com.example.navat.action.FETCH_HOME_FIX"
        const val EXTRA_TRIP_ID = "extra_trip_id"
        const val EXTRA_LEG = "extra_leg"
        const val EXTRA_HOME_REQUEST_ID = "extra_home_request_id"

        private const val LOCK_DIAG_TAG = "NavAT_LOCK"
        private const val PERF_LOG_TAG = "NavAT_PERF"
        private const val TILE_LOG_TAG = "NavAT_TILE"
        private const val CHANNEL_ID = "navat_navigation_channel"
        private const val NOTIFICATION_ID = 240320
        private const val ALERT_NOTIFICATION_ID = 240321

        private const val LOOP_PERIOD_MS = 33L // ~30 Hz fixed-rate pacing
        private const val NO_COMPASS_AZIMUTH_BITS = -1
        private const val DIAG_LOG_INTERVAL_MS = 1_000L
        private const val UI_STATUS_INTERVAL_STREAMING_MS = 1_000L
        private const val UI_STATUS_INTERVAL_SIMULATOR_MS = 500L
        private const val TILE_POLL_INTERVAL_MS = 1_500L
        private const val GPS_WAKE_THRESHOLD_METERS = 50.0
        private const val GPS_INTERVAL_MS = 1_000L // 1 Hz hardware GNSS cadence
        private const val GPS_PRIORITY_WINDOW_MS = 1_500L
        private const val WAKE_LOCK_TAG = "NavAT::NavWakeLock"
        private const val WIFI_LOCK_TAG = "NavAT::NavWifiLock"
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
    private lateinit var wifiManager: WifiManager
    private lateinit var notificationManager: NotificationManager

    private val wakeLockLock = Any()
    private var wakeLock: PowerManager.WakeLock? = null
    private var wifiLock: WifiManager.WifiLock? = null

    @Volatile
    private var isNavigationActive = false
    private var lastWakeLockCheckElapsedMs = 0L

    private val serviceScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val overpassScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private var navLoopJob: Job? = null
    private var diagnosticJob: Job? = null
    private var overpassFetchJob: Job? = null
    private var rerouteJob: Job? = null
    private var locationRegisterJob: Job? = null

    private var gpsThread: HandlerThread? = null
    private var gpsHandler: Handler? = null
    private var sensorThread: HandlerThread? = null
    private var sensorHandler: Handler? = null

    private val offRouteTracker = OffRouteRecoveryTracker()
    private val routeProgressTracker = RouteProgressTracker()
    private val headingEngine = HeadingFusionEngine()
    private val rerouteInFlight = AtomicBoolean(false)
    private val isValidatedOnline = AtomicBoolean(false)
    private val isNetworkCallbackRegistered = AtomicBoolean(false)
    private val compassEventCount = AtomicLong(0L)
    private val latestRawCompassAzimuthBits = AtomicInteger(NO_COMPASS_AZIMUTH_BITS)
    private val latestLocationSnapshot = AtomicReference<NavLocationSnapshot?>(null)
    private val roadSnapshotRef = AtomicReference<List<RoadPolyline>>(emptyList())
    private val lastVisibleBgSegsCount = AtomicInteger(0)
    private val lastPerfWaysTotal = AtomicInteger(0)
    private val lastPerfWaysCulled = AtomicInteger(0)
    private val perfProjCount = AtomicInteger(0)
    private val perfProjTotalNs = AtomicLong(0L)
    private val perfProjMaxNs = AtomicLong(0L)
    private val liveProjectionScratch = LiveProjectionScratch()
    private val tileWakeSignal = Channel<Unit>(Channel.CONFLATED)
    private val tileCoordinator = LiveTileFetchCoordinator()
    private val localTileCache: LocalRoadTileCache by lazy {
        OfflineTripRepository.getSharedLocalTileCache(this)
    }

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
    private var basePreviewPolylines: List<RoadPolyline> = emptyList()

    @Volatile
    private var overviewRouteBbox: RouteBoundingBox? = null

    @Volatile
    private var lastWakeGpsPos: GeoPoint? = null

    // Live GPS & hybrid heading state
    @Volatile
    private var lastGpsFixElapsedMs: Long = 0L

    @Volatile
    private var lastGpsAccuracyMeters: Float = 0f

    @Volatile
    private var lastAcceptedLocationElapsedNanos: Long = 0L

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
    private var lastTelemetryPublishElapsedMs = 0L
    private var lastPublishedRecoveryMode: RecoveryMode? = null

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

    private val defaultNetworkCallback = object : ConnectivityManager.NetworkCallback() {
        override fun onAvailable(network: Network) {
            updateValidatedConnectivity(connectivityManager.getNetworkCapabilities(network))
        }

        override fun onCapabilitiesChanged(network: Network, networkCapabilities: NetworkCapabilities) {
            updateValidatedConnectivity(networkCapabilities)
        }

        override fun onLost(network: Network) {
            val activeCaps = connectivityManager.activeNetwork?.let {
                connectivityManager.getNetworkCapabilities(it)
            }
            updateValidatedConnectivity(activeCaps)
        }

        override fun onUnavailable() {
            updateValidatedConnectivity(null)
        }
    }

    override fun onCreate() {
        super.onCreate()
        repository = OfflineTripRepository(this)
        sensorManager = getSystemService(SENSOR_SERVICE) as SensorManager
        locationManager = getSystemService(LOCATION_SERVICE) as LocationManager
        fusedLocationClient = LocationServices.getFusedLocationProviderClient(this)
        connectivityManager = getSystemService(CONNECTIVITY_SERVICE) as ConnectivityManager
        wifiManager = applicationContext.getSystemService(WIFI_SERVICE) as WifiManager
        notificationManager = getSystemService(NOTIFICATION_SERVICE) as NotificationManager

        createNotificationChannel()
        callStateMonitor = CallStateMonitor(this)
        HudRepository.loadDisplayConfig(this)
        Esp32HybridTransmitter.initConfig(this)
        ensureGpsLooper()
        ensureSensorHandler()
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

        val initialNotif = buildNotification("Starting navigation tracking…")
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
        return ServiceInfo.FOREGROUND_SERVICE_TYPE_LOCATION
    }

    override fun onBind(intent: Intent?): IBinder? = null

    private fun startNavigationSession(requestedTripId: Long, leg: TripLeg) {
        if (!hasLocationPermission()) {
            handleLocationPermissionRevoked()
            return
        }

        navLoopJob?.cancel()
        navLoopJob = null
        diagnosticJob?.cancel()
        diagnosticJob = null
        overpassFetchJob?.cancel()
        overpassFetchJob = null
        rerouteJob?.cancel()
        rerouteJob = null
        locationRegisterJob?.cancel()
        locationRegisterJob = null

        latestLocationSnapshot.set(null)
        latestRawCompassAzimuthBits.set(NO_COMPASS_AZIMUTH_BITS)
        headingEngine.reset()
        compassEventCount.set(0L)
        currentHeadingDeg = 0f
        lastGpsFixElapsedMs = 0L
        lastGpsAccuracyMeters = 0f
        lastAcceptedLocationElapsedNanos = 0L
        offRouteTracker.reset()
        tileCoordinator.reset()
        basePreviewPolylines = emptyList()
        overviewRouteBbox = null
        lastWakeGpsPos = null
        roadSnapshotRef.set(emptyList())
        lastVisibleBgSegsCount.set(0)
        lastPerfWaysTotal.set(0)
        lastPerfWaysCulled.set(0)
        perfProjCount.set(0)
        perfProjTotalNs.set(0L)
        perfProjMaxNs.set(0L)
        lastTelemetryPublishElapsedMs = 0L
        lastPublishedRecoveryMode = null
        registerConnectivityMonitor()

        val nowElapsed = SystemClock.elapsedRealtime()
        lastWakeLockCheckElapsedMs = nowElapsed
        lastValidLocationFixElapsedMs = nowElapsed
        lastPermissionCheckElapsedMs = nowElapsed
        isLocationSignalLost = false
        isNavigationActive = true
        notificationManager.cancel(ALERT_NOTIFICATION_ID)

        // Start compass sensors & locks immediately so TYPE_ROTATION_VECTOR warms up while trip loads.
        registerCompassSensors()
        acquirePowerAndWifiLocks()
        callStateMonitor.start()

        navLoopJob = serviceScope.launch {
            val loaded = loadTripFromSqlite(requestedTripId, leg)
            if (loaded == null) {
                NavigationLiveState.markStopped(
                    "No saved offline route in SQLite. Download a round trip first."
                )
                stopNavigationAndSelf()
                return@launch
            }
            if (!isActive || !isNavigationActive) return@launch

            activeTripId = loaded.tripId
            activeLeg = loaded.leg
            destinationName = loaded.destinationName
            legTarget = loaded.legTarget
            routePolyline = loaded.polyline
            routeManeuvers = loaded.maneuvers
            routeProgressTracker.setRoute(PrecomputedRoute.from(loaded.polyline, loaded.maneuvers))

            // Initialize roadSnapshotRef IMMEDIATELY from in-memory Preview Journey + warm tiles
            // so the 30 Hz UDP loop starts without waiting for disk I/O or network calls.
            val overviewBbox = StaticRouteOverviewProjector.computePaddedBoundingBox(
                primaryPolyline = loaded.polyline,
                alternativePolylines = loaded.alternativePolylines
            )
            overviewRouteBbox = overviewBbox
            val memPreview = repository.loadInMemorySurroundingPolylines(loaded.tripId, overviewBbox)
            val memTiles = localTileCache.snapshotAllMemoryTiles()
            basePreviewPolylines = memPreview
            roadSnapshotRef.set(mergeRoadPolylines(memPreview, memTiles))

            HudRepository.loadDisplayConfig(this@NavigationForegroundService)
            HudRepository.isNavigating.value = true
            Esp32HybridTransmitter.setNavigationActive(this@NavigationForegroundService, true)

            // Seed atomic Location + RouteProgress snapshot immediately without waiting for GPS,
            // disk road-cache I/O, or Overpass.
            seedInitialPosition(loaded.polyline.first())

            locationRegisterJob = serviceScope.launch {
                registerLocationUpdates()
            }
            startLockDiagnosticLoop()
            startAsyncTileCoordinator(
                tripId = loaded.tripId,
                bbox = overviewBbox
            )

            runSteady30HzLoop()
        }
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
                    ?: locationManager.getLastKnownLocation(LocationManager.PASSIVE_PROVIDER)
            }.getOrNull()
        } else {
            null
        }

        val lastValidPoint = lastKnown
            ?.let { GeoPoint(it.latitude, it.longitude) }
            ?.takeIf { it.isValid() }

        val initialPoint = lastValidPoint ?: routeStart
        val initialLocation = if (lastKnown != null && lastValidPoint != null) {
            lastKnown
        } else {
            Location("seed").apply {
                latitude = initialPoint.lat
                longitude = initialPoint.lng
                time = System.currentTimeMillis()
                elapsedRealtimeNanos = SystemClock.elapsedRealtimeNanos()
            }
        }

        val initialProgress = routeProgressTracker.updateProgress(initialPoint)
        latestLocationSnapshot.set(
            NavLocationSnapshot(
                location = initialLocation,
                position = initialPoint,
                progress = initialProgress,
                speedKmh = 0
            )
        )
    }

    private fun ensureSensorHandler(): Handler {
        val existingThread = sensorThread
        val existingHandler = sensorHandler
        if (existingThread != null && existingThread.isAlive && existingHandler != null) {
            return existingHandler
        }
        val created = HandlerThread("NavSensorThread").apply { start() }
        sensorThread = created
        return Handler(created.looper).also { sensorHandler = it }
    }

    private fun registerCompassSensors() {
        sensorManager.unregisterListener(this)
        lastAccelValues = null
        lastMagnetValues = null
        val handler = ensureSensorHandler()
        val rotationVector = sensorManager.getDefaultSensor(Sensor.TYPE_ROTATION_VECTOR)

        if (rotationVector != null) {
            sensorManager.registerListener(
                this,
                rotationVector,
                SensorManager.SENSOR_DELAY_GAME,
                0,
                handler
            )
        } else {
            val accel = sensorManager.getDefaultSensor(Sensor.TYPE_ACCELEROMETER)
            val mag = sensorManager.getDefaultSensor(Sensor.TYPE_MAGNETIC_FIELD)
            if (accel != null) {
                sensorManager.registerListener(
                    this,
                    accel,
                    SensorManager.SENSOR_DELAY_GAME,
                    0,
                    handler
                )
            }
            if (mag != null) {
                sensorManager.registerListener(
                    this,
                    mag,
                    SensorManager.SENSOR_DELAY_GAME,
                    0,
                    handler
                )
            }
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
            val fallback = pt ?: latestLocationSnapshot.get()?.position?.takeIf { it.isValid() }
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
                .setMinUpdateIntervalMillis(GPS_INTERVAL_MS)
                .setMaxUpdateDelayMillis(0L)
                .setMaxUpdateAgeMillis(0L)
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
        val locElapsedNanos = location.elapsedRealtimeNanos
        val isGpsProvider = location.provider == LocationManager.GPS_PROVIDER
        val gpsAgeMs = nowElapsed - lastGpsFixElapsedMs

        // Always pick the freshest fix between Fused and GPS_PROVIDER.
        if (locElapsedNanos > 0L && lastAcceptedLocationElapsedNanos > 0L) {
            if (locElapsedNanos < lastAcceptedLocationElapsedNanos) {
                return
            }
            if (locElapsedNanos == lastAcceptedLocationElapsedNanos && !isGpsProvider) {
                return
            }
        }

        if (!isGpsProvider && lastGpsFixElapsedMs > 0L && gpsAgeMs <= GPS_PRIORITY_WINDOW_MS) {
            val strictlyFresher = locElapsedNanos > 0L &&
                lastAcceptedLocationElapsedNanos > 0L &&
                (locElapsedNanos - lastAcceptedLocationElapsedNanos) > 500_000_000L
            val strictlyBetterFused = location.provider == "fused" &&
                location.hasAccuracy() &&
                location.accuracy <= 10f &&
                (lastGpsAccuracyMeters <= 0f || location.accuracy < lastGpsAccuracyMeters - 2f) &&
                location.hasSpeed() &&
                location.speed > HeadingFusionEngine.MIN_DOPPLER_SPEED_MPS
            if (!strictlyFresher && !strictlyBetterFused) {
                return
            }
        }

        if (locElapsedNanos > 0L) {
            lastAcceptedLocationElapsedNanos = locElapsedNanos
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
        val progress = routeProgressTracker.updateProgress(point)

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
        latestLocationSnapshot.set(
            NavLocationSnapshot(
                location = location,
                position = point,
                progress = progress,
                speedKmh = speedKmh
            )
        )
        currentHeadingDeg = headingDeg

        val prevWake = lastWakeGpsPos
        if (prevWake == null || OverpassRoadClient.haversineMeters(prevWake, point) >= GPS_WAKE_THRESHOLD_METERS) {
            lastWakeGpsPos = point
            tileWakeSignal.trySend(Unit)
        }
    }

    override fun onSensorChanged(event: SensorEvent) {
        when (event.sensor.type) {
            Sensor.TYPE_ROTATION_VECTOR -> {
                compassEventCount.incrementAndGet()
                SensorManager.getRotationMatrixFromVector(rotationMatrix, event.values)
                SensorManager.getOrientation(rotationMatrix, orientationAngles)
                updateRawCompassHeading(orientationAngles[0])
            }
            Sensor.TYPE_ACCELEROMETER -> {
                lastAccelValues = event.values.copyOf()
                computeAccelMagHeading()
            }
            Sensor.TYPE_MAGNETIC_FIELD -> {
                compassEventCount.incrementAndGet()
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
            updateRawCompassHeading(orientationAngles[0])
        }
    }

    private fun updateRawCompassHeading(azimuthRadians: Float) {
        val deg = ((Math.toDegrees(azimuthRadians.toDouble()) + 360.0) % 360.0).toFloat()
        if (deg.isFinite()) {
            latestRawCompassAzimuthBits.set(java.lang.Float.floatToRawIntBits(deg))
        }
    }

    private suspend fun runSteady30HzLoop() {
        val ctx = currentCoroutineContext()
        var nextTickElapsedMs = SystemClock.elapsedRealtime()
        while (ctx.isActive && isNavigationActive) {
            runCatching {
                runProjectionTick()
            }
            val nextDeadlineMs = nextTickElapsedMs + LOOP_PERIOD_MS
            val nowMs = SystemClock.elapsedRealtime()
            val sleepMs = nextDeadlineMs - nowMs
            if (sleepMs > 0L) {
                nextTickElapsedMs = nextDeadlineMs
                delay(sleepMs)
            } else {
                // Tick ran late: advance next deadline cleanly to now + 33 ms instead of bursting.
                nextTickElapsedMs = nowMs + LOOP_PERIOD_MS
                delay(LOOP_PERIOD_MS)
            }
        }
    }

    private fun startLockDiagnosticLoop() {
        diagnosticJob?.cancel()
        diagnosticJob = serviceScope.launch {
            var prevUdpTxCount = Esp32HybridTransmitter.getUdpTxCount()
            var prevCompassCount = compassEventCount.get()
            while (isActive && isNavigationActive) {
                delay(DIAG_LOG_INTERVAL_MS)
                if (!isActive || !isNavigationActive) break

                val nowMs = SystemClock.elapsedRealtime()
                val gpsAgeMs = if (lastValidLocationFixElapsedMs > 0L) {
                    (nowMs - lastValidLocationFixElapsedMs).coerceAtLeast(0L)
                } else {
                    -1L
                }
                val wakeHeld = synchronized(wakeLockLock) { wakeLock?.isHeld == true }

                val curTxCount = Esp32HybridTransmitter.getUdpTxCount()
                val txFps = (curTxCount - prevUdpTxCount).coerceAtLeast(0L).toInt()
                prevUdpTxCount = curTxCount

                val curCompassCount = compassEventCount.get()
                val compassHz = (curCompassCount - prevCompassCount).coerceAtLeast(0L).toInt()
                prevCompassCount = curCompassCount

                val projCount = perfProjCount.getAndSet(0)
                val projTotalNs = perfProjTotalNs.getAndSet(0L)
                val projMaxNs = perfProjMaxNs.getAndSet(0L)
                val projAvgMs = if (projCount > 0) (projTotalNs.toDouble() / projCount) / 1_000_000.0 else 0.0
                val projMaxMs = projMaxNs.toDouble() / 1_000_000.0

                Log.d(
                    LOCK_DIAG_TAG,
                    String.format(
                        Locale.US,
                        "gpsAgeMs=%d compassCount=%d heading=%.1f udpTxCount=%d btActive=%b wakeHeld=%b ip=%s",
                        gpsAgeMs,
                        curCompassCount,
                        currentHeadingDeg,
                        curTxCount,
                        Esp32HybridTransmitter.isBluetoothActive(),
                        wakeHeld,
                        Esp32HybridTransmitter.getEsp32Ip() ?: "none"
                    )
                )
                Log.i(
                    PERF_LOG_TAG,
                    String.format(
                        Locale.US,
                        "txFps=%d projAvgMs=%.2f projMaxMs=%.2f compassHz=%d heading=%.1f waysTotal=%d waysCulled=%d bgSent=%d",
                        txFps,
                        projAvgMs,
                        projMaxMs,
                        compassHz,
                        currentHeadingDeg,
                        lastPerfWaysTotal.get(),
                        lastPerfWaysCulled.get(),
                        lastVisibleBgSegsCount.get()
                    )
                )
            }
        }
    }

    private fun runProjectionTick() {
        val snapshot = latestLocationSnapshot.get() ?: return
        val pos = snapshot.position
        val tripId = activeTripId
        if (tripId <= 0L) return

        val nowMs = SystemClock.elapsedRealtime()
        val online = isValidatedOnline.get()
        val roadPolylines = roadSnapshotRef.get()
        val polyline = routePolyline

        val rawCompassBits = latestRawCompassAzimuthBits.get()
        if (rawCompassBits != NO_COMPASS_AZIMUTH_BITS) {
            headingEngine.onCompassAzimuth(java.lang.Float.intBitsToFloat(rawCompassBits))
        }
        val heading = headingEngine.currentHeadingDeg
        currentHeadingDeg = heading
        val speed = snapshot.speedKmh
        val progress = snapshot.progress
        if (nowMs - lastWakeLockCheckElapsedMs >= WAKE_LOCK_CHECK_INTERVAL_MS) {
            lastWakeLockCheckElapsedMs = nowMs
            acquirePowerAndWifiLocks()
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
        val recovery = offRouteTracker.evaluate(
            distanceToRouteMeters = progress.distanceToRouteMeters,
            nowMs = nowMs,
            isOnline = online
        )

        if (recovery.shouldTriggerOnlineReroute) {
            triggerSilentOnlineReroute(pos)
        }

        val nearestRoad = if (recovery.shouldPointToNearestRoad) {
            RoadProjector.findNearestRoadPointFromPolylines(pos, roadPolylines, polyline)
        } else {
            null
        }

        val projStartNs = System.nanoTime()
        RoadProjector.projectLiveIntoScratch(
            riderPosition = pos,
            compassHeadingDeg = heading,
            speedKmh = speed,
            routePolyline = polyline,
            roadPolylines = roadPolylines,
            precomputedProgress = progress,
            recoveryMatch = nearestRoad,
            isOfflineRecoveryActive = recovery.shouldPointToNearestRoad,
            mapZoom = HudRepository.liveMapZoom,
            scratch = liveProjectionScratch
        )
        val projElapsedNs = (System.nanoTime() - projStartNs).coerceAtLeast(0L)
        perfProjCount.incrementAndGet()
        perfProjTotalNs.addAndGet(projElapsedNs)
        var prevMax = perfProjMaxNs.get()
        while (projElapsedNs > prevMax) {
            if (perfProjMaxNs.compareAndSet(prevMax, projElapsedNs)) break
            prevMax = perfProjMaxNs.get()
        }

        lastVisibleBgSegsCount.set(liveProjectionScratch.outBgCount)
        lastPerfWaysTotal.set(liveProjectionScratch.outWaysTotal)
        lastPerfWaysCulled.set(liveProjectionScratch.outWaysCulled)

        val streamingToEsp32 = Esp32HybridTransmitter.isUdpStreamingToEsp32()
        if (streamingToEsp32) {
            Esp32HybridTransmitter.sendLiveScratchOnIo(liveProjectionScratch)
        }

        // Publish packet for in-app Simulator ONLY when NOT actively streaming to ESP32;
        // throttle heavy String.format UI status & notification updates off the 30 Hz critical path.
        val uiIntervalMs = if (streamingToEsp32) {
            UI_STATUS_INTERVAL_STREAMING_MS
        } else {
            UI_STATUS_INTERVAL_SIMULATOR_MS
        }
        val modeChanged = recovery.mode != lastPublishedRecoveryMode
        val shouldPublishUiStatus =
            modeChanged || (nowMs - lastTelemetryPublishElapsedMs) >= uiIntervalMs

        if (!streamingToEsp32 || shouldPublishUiStatus) {
            val packet = liveProjectionScratch.toMapPacket()
            if (!streamingToEsp32) {
                HudRepository.latestPacket.value = packet
            }
            if (shouldPublishUiStatus) {
                lastTelemetryPublishElapsedMs = nowMs
                lastPublishedRecoveryMode = recovery.mode
                val legLabel = "Route"
                val statusMsg = if (isLocationSignalLost) {
                    "Location signal lost — check location permission and GPS settings"
                } else {
                    when (recovery.mode) {
                        RecoveryMode.ON_ROUTE -> if (online) {
                            String.format(
                                Locale.US,
                                "Nav (%s) • Live • Online Tiles (%d segs) • Hdg %.0f°",
                                destinationName,
                                liveProjectionScratch.outBgCount,
                                heading
                            )
                        } else {
                            String.format(
                                Locale.US,
                                "Nav (%s) • Live • Offline Cache (%d segs) • Hdg %.0f°",
                                destinationName,
                                liveProjectionScratch.outBgCount,
                                heading
                            )
                        }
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
            }
        }

        val sysNowMs = SystemClock.elapsedRealtime()
        if (sysNowMs - lastNotificationUpdateMs >= 1_000L) {
            lastNotificationUpdateMs = sysNowMs
            val currentCall = HudRepository.callState.value
            val notifSummary = when {
                currentCall.isRinging -> "Incoming call: ${currentCall.callerLabel}"
                isLocationSignalLost -> "Location signal lost — check location permission and GPS settings"
                liveProjectionScratch.outRecoveryBearingDeg != null ->
                    "${speed} km/h • Rejoin saved road (${liveProjectionScratch.outTurnDistanceMeters} m)"
                else -> String.format(
                    Locale.US,
                    "%d km/h • %s in %d m • %.1f km left",
                    speed,
                    liveProjectionScratch.outTurnArrowType.label,
                    liveProjectionScratch.outTurnDistanceMeters,
                    liveProjectionScratch.outTotalRemainingDistanceKm
                )
            }
            notificationManager.notify(NOTIFICATION_ID, buildNotification(notifSummary))
        }
    }

    /**
     * Runs strictly inside [overpassScope] (independent `SupervisorJob() + Dispatchers.IO`),
     * completely decoupled from the 30 Hz UDP loop and [Esp32HybridTransmitter].
     *
     * Hydrates the full saved Preview Journey polylines on background I/O (if not already warm in
     * memory) and fetches ~500 m local high-detail tiles via `OverpassRoadClient` (serialized by
     * `overpassMutex`) only when validated online, displaced > 250 m, and >= 10 s elapsed.
     */
    private fun startAsyncTileCoordinator(
        tripId: Long,
        bbox: RouteBoundingBox?
    ) {
        overpassFetchJob?.cancel()
        overpassFetchJob = overpassScope.launch {
            if (basePreviewPolylines.isEmpty()) {
                val diskPreview = runCatching {
                    repository.loadCachedSurroundingPolylines(tripId, bbox)
                }.getOrDefault(emptyList())
                if (diskPreview.isNotEmpty() && isNavigationActive && activeTripId == tripId) {
                    basePreviewPolylines = diskPreview
                    val merged = mergeRoadPolylines(diskPreview, localTileCache.snapshotAllMemoryTiles())
                    roadSnapshotRef.set(merged)
                    logTileEvent(
                        mode = if (isValidatedOnline.get()) "online" else "offline",
                        cellKey = "preview",
                        cache = "hit",
                        fetchedWays = 0,
                        mergedTotal = merged.size
                    )
                }
            }

            var lastLoggedOfflineCell: String? = null
            while (isActive && isNavigationActive && activeTripId == tripId) {
                val snap = latestLocationSnapshot.get()
                if (snap != null) {
                    val gpsPos = snap.position
                    val online = isValidatedOnline.get()
                    val nowMs = SystemClock.elapsedRealtime()
                    val lookaheadCenter = OverpassRoadClient.computeLookaheadTileCenter(
                        position = gpsPos,
                        speedKmh = snap.speedKmh,
                        headingDeg = currentHeadingDeg
                    )
                    when (
                        val action = tileCoordinator.evaluate(
                            gpsPos = gpsPos,
                            lookaheadCenter = lookaheadCenter,
                            isValidatedOnline = online,
                            nowElapsedMs = nowMs,
                            tileCache = localTileCache
                        )
                    ) {
                        is TileFetchAction.SkipOffline -> {
                            if (lastLoggedOfflineCell != action.cellKey) {
                                lastLoggedOfflineCell = action.cellKey
                                logTileEvent(
                                    mode = "offline",
                                    cellKey = action.cellKey,
                                    cache = "miss",
                                    fetchedWays = 0,
                                    mergedTotal = roadSnapshotRef.get().size
                                )
                            }
                        }

                        is TileFetchAction.ReuseCachedTile -> {
                            lastLoggedOfflineCell = null
                            val merged = mergeRoadPolylines(
                                base = basePreviewPolylines,
                                overlay = localTileCache.snapshotAllMemoryTiles()
                            )
                            roadSnapshotRef.set(merged)
                            logTileEvent(
                                mode = if (online) "online" else "offline",
                                cellKey = action.cellKey,
                                cache = "hit",
                                fetchedWays = 0,
                                mergedTotal = merged.size
                            )
                        }

                        is TileFetchAction.FetchFromOverpass -> {
                            lastLoggedOfflineCell = null
                            try {
                                val fetched = OverpassRoadClient.fetchLocalTilePolylinesSuspend(action.fetchCenter)
                                val doneMs = SystemClock.elapsedRealtime()
                                tileCoordinator.onFetchSucceeded(action.cellKey, gpsPos, doneMs)
                                if (fetched.isNotEmpty()) {
                                    localTileCache.put(action.cellKey, fetched)
                                }
                                if (isNavigationActive && activeTripId == tripId) {
                                    val merged = mergeRoadPolylines(
                                        base = basePreviewPolylines,
                                        overlay = localTileCache.snapshotAllMemoryTiles()
                                    )
                                    if (merged.isNotEmpty()) {
                                        roadSnapshotRef.set(merged)
                                    }
                                    logTileEvent(
                                        mode = "online",
                                        cellKey = action.cellKey,
                                        cache = "miss",
                                        fetchedWays = fetched.size,
                                        mergedTotal = roadSnapshotRef.get().size
                                    )
                                }
                            } catch (ce: CancellationException) {
                                throw ce
                            } catch (e: Exception) {
                                val failMs = SystemClock.elapsedRealtime()
                                val retryAfterSec = OverpassRoadClient.extractRetryAfterSeconds(e)
                                tileCoordinator.onFetchFailed(failMs, retryAfterSec)
                                logTileEvent(
                                    mode = if (isValidatedOnline.get()) "online" else "offline",
                                    cellKey = action.cellKey,
                                    cache = "miss",
                                    fetchedWays = 0,
                                    mergedTotal = roadSnapshotRef.get().size,
                                    error = e.javaClass.simpleName
                                )
                            }
                        }

                        TileFetchAction.HoldExisting -> Unit
                    }
                }

                withTimeoutOrNull(TILE_POLL_INTERVAL_MS) {
                    tileWakeSignal.receive()
                }
            }
        }
    }

    private fun logTileEvent(
        mode: String,
        cellKey: String,
        cache: String,
        fetchedWays: Int,
        mergedTotal: Int,
        error: String? = null
    ) {
        val visible = lastVisibleBgSegsCount.get()
        val msg = if (error.isNullOrBlank()) {
            "mode=$mode cell=$cellKey cache=$cache fetchedWays=$fetchedWays mergedTotal=$mergedTotal visibleClipped=$visible"
        } else {
            "mode=$mode cell=$cellKey cache=$cache fetchedWays=$fetchedWays mergedTotal=$mergedTotal visibleClipped=$visible error=$error"
        }
        runCatching { Log.i(TILE_LOG_TAG, msg) }
    }

    private fun registerConnectivityMonitor() {
        updateValidatedConnectivity(
            connectivityManager.activeNetwork?.let { connectivityManager.getNetworkCapabilities(it) }
        )
        if (isNetworkCallbackRegistered.compareAndSet(false, true)) {
            runCatching {
                connectivityManager.registerDefaultNetworkCallback(defaultNetworkCallback)
            }.onFailure {
                isNetworkCallbackRegistered.set(false)
            }
        }
    }

    private fun unregisterConnectivityMonitor() {
        if (isNetworkCallbackRegistered.compareAndSet(true, false)) {
            runCatching {
                connectivityManager.unregisterNetworkCallback(defaultNetworkCallback)
            }
        }
    }

    private fun updateValidatedConnectivity(caps: NetworkCapabilities?) {
        val validated = hasValidatedInternet(caps)
        val prev = isValidatedOnline.getAndSet(validated)
        if (prev != validated) {
            runCatching {
                Log.i(
                    TILE_LOG_TAG,
                    "mode=${if (validated) "online" else "offline"} connectivity_changed mergedTotal=${roadSnapshotRef.get().size} visibleClipped=${lastVisibleBgSegsCount.get()}"
                )
            }
            if (validated) {
                tileWakeSignal.trySend(Unit)
            }
        }
    }

    private fun hasValidatedInternet(caps: NetworkCapabilities?): Boolean {
        return caps != null &&
            caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET) &&
            caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_VALIDATED)
    }

    private fun triggerSilentOnlineReroute(fromPosition: GeoPoint) {
        if (!rerouteInFlight.compareAndSet(false, true)) return
        val targetTripId = activeTripId
        val targetLeg = activeLeg
        val targetDest = legTarget

        rerouteJob = serviceScope.launch {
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
                    latestLocationSnapshot.updateAndGet { cur ->
                        cur?.copy(progress = routeProgressTracker.updateProgress(cur.position))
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

    @SuppressLint("WakelockTimeout")
    private fun acquirePowerAndWifiLocks() {
        synchronized(wakeLockLock) {
            if (!isNavigationActive) return
            val existingWake = wakeLock
            if (existingWake == null || !existingWake.isHeld) {
                val lock = existingWake ?: run {
                    val pm = getSystemService(POWER_SERVICE) as PowerManager
                    pm.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, WAKE_LOCK_TAG).apply {
                        setReferenceCounted(false)
                    }.also { wakeLock = it }
                }
                lock.acquire()
            }

            val existingWifi = wifiLock
            if (existingWifi == null || !existingWifi.isHeld) {
                val wLock = existingWifi ?: run {
                    val mode = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                        WifiManager.WIFI_MODE_FULL_LOW_LATENCY
                    } else {
                        @Suppress("DEPRECATION")
                        WifiManager.WIFI_MODE_FULL_HIGH_PERF
                    }
                    wifiManager.createWifiLock(mode, WIFI_LOCK_TAG).apply {
                        setReferenceCounted(false)
                    }.also { wifiLock = it }
                }
                runCatching { wLock.acquire() }
            }
        }
    }

    private fun releasePowerAndWifiLocks() {
        synchronized(wakeLockLock) {
            wakeLock?.let {
                if (it.isHeld) it.release()
            }
            wakeLock = null

            wifiLock?.let {
                if (it.isHeld) runCatching { it.release() }
            }
            wifiLock = null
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
        unregisterConnectivityMonitor()
        navLoopJob?.cancel()
        navLoopJob = null
        diagnosticJob?.cancel()
        diagnosticJob = null
        overpassFetchJob?.cancel()
        overpassFetchJob = null
        rerouteJob?.cancel()
        rerouteJob = null
        locationRegisterJob?.cancel()
        locationRegisterJob = null
        latestLocationSnapshot.set(null)
        latestRawCompassAzimuthBits.set(NO_COMPASS_AZIMUTH_BITS)
        tileCoordinator.reset()
        basePreviewPolylines = emptyList()
        overviewRouteBbox = null
        lastWakeGpsPos = null
        roadSnapshotRef.set(emptyList())
        lastVisibleBgSegsCount.set(0)
        callStateMonitor.stop()
        sensorManager.unregisterListener(this)
        runCatching {
            fusedLocationClient.removeLocationUpdates(fusedLocationCallback)
            locationManager.removeUpdates(gpsListener)
            locationManager.removeUpdates(networkListener)
        }
        releasePowerAndWifiLocks()
        Esp32HybridTransmitter.setNavigationActive(this, false)
        NavigationLiveState.markStopped()
        ServiceCompat.stopForeground(this, ServiceCompat.STOP_FOREGROUND_REMOVE)
        stopSelf()
    }

    override fun onDestroy() {
        isNavigationActive = false
        unregisterConnectivityMonitor()
        navLoopJob?.cancel()
        navLoopJob = null
        diagnosticJob?.cancel()
        diagnosticJob = null
        overpassFetchJob?.cancel()
        overpassFetchJob = null
        rerouteJob?.cancel()
        rerouteJob = null
        locationRegisterJob?.cancel()
        locationRegisterJob = null
        latestLocationSnapshot.set(null)
        latestRawCompassAzimuthBits.set(NO_COMPASS_AZIMUTH_BITS)
        tileCoordinator.reset()
        serviceScope.cancel()
        overpassScope.cancel()
        basePreviewPolylines = emptyList()
        overviewRouteBbox = null
        lastWakeGpsPos = null
        roadSnapshotRef.set(emptyList())
        lastVisibleBgSegsCount.set(0)
        callStateMonitor.dispose()
        sensorManager.unregisterListener(this)
        runCatching {
            fusedLocationClient.removeLocationUpdates(fusedLocationCallback)
            locationManager.removeUpdates(gpsListener)
            locationManager.removeUpdates(networkListener)
        }
        releasePowerAndWifiLocks()
        gpsThread?.quitSafely()
        gpsThread = null
        gpsHandler = null
        sensorThread?.quitSafely()
        sensorThread = null
        sensorHandler = null
        Esp32HybridTransmitter.setNavigationActive(this, false)
        if (NavigationLiveState.isRunning()) {
            NavigationLiveState.markStopped()
        }
        super.onDestroy()
    }
}
