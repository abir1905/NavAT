package com.example.navat

import android.Manifest
import android.annotation.SuppressLint
import android.app.Dialog
import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.os.PowerManager
import android.provider.Settings
import android.text.Editable
import android.text.TextWatcher
import android.view.Choreographer
import android.view.View
import android.view.ViewGroup
import android.view.Window
import android.view.inputmethod.EditorInfo
import android.view.inputmethod.InputMethodManager
import android.widget.HorizontalScrollView
import android.widget.LinearLayout
import android.widget.TextView
import androidx.activity.enableEdgeToEdge
import androidx.activity.result.IntentSenderRequest
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AlertDialog
import androidx.appcompat.app.AppCompatActivity
import androidx.core.content.ContextCompat
import androidx.core.content.edit
import androidx.core.view.ViewCompat
import androidx.core.view.WindowInsetsCompat
import androidx.core.widget.NestedScrollView
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.lifecycleScope
import androidx.lifecycle.repeatOnLifecycle
import com.example.navat.data.OfflineTripRepository
import com.example.navat.data.SavedTripSummary
import com.example.navat.data.TripLeg
import com.example.navat.maps.GeoPoint
import com.example.navat.maps.GoogleMapsLinkExtractor
import com.example.navat.maps.OsmPlaceSearchClient
import com.example.navat.maps.PlaceSearchResult
import com.example.navat.maps.ResolvedDestination
import com.example.navat.navigation.BtLinkStatus
import com.example.navat.navigation.CallAlertState
import com.example.navat.navigation.HudRepository
import com.example.navat.navigation.HudTransportMode
import com.example.navat.service.NavigationForegroundService
import com.example.navat.streaming.Esp32BluetoothTransmitter
import com.example.navat.streaming.Esp32UdpTransmitter
import com.example.navat.streaming.UdpLinkStatus
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import com.google.android.gms.common.api.ResolvableApiException
import com.google.android.gms.location.LocationRequest
import com.google.android.gms.location.LocationServices
import com.google.android.gms.location.LocationSettingsRequest
import com.google.android.gms.location.Priority
import com.google.android.material.button.MaterialButton
import com.google.android.material.button.MaterialButtonToggleGroup
import com.google.android.material.materialswitch.MaterialSwitch
import com.google.android.material.progressindicator.LinearProgressIndicator
import com.google.android.material.slider.Slider
import com.google.android.material.textfield.TextInputEditText
import java.util.Locale
import java.util.concurrent.Executors
import java.util.concurrent.ScheduledExecutorService
import java.util.concurrent.ScheduledFuture
import java.util.concurrent.TimeUnit

class MainActivity : AppCompatActivity() {

    companion object {
        private const val PREFS_NAME = "navat_prefs"
        private const val KEY_HOME_LAT = "home_lat"
        private const val KEY_HOME_LNG = "home_lng"
        private const val KEY_BATTERY_OPT_PROMPTED = "battery_opt_prompted"
        private const val FAKE_ROUTE_UDP_PERIOD_MS = 20L // 50 Hz desk test stream
        private const val UDP_METRICS_REFRESH_MS = 500L
    }

    private lateinit var btnViewSimulatedScreen: MaterialButton
    private lateinit var tvCyanThicknessValue: TextView
    private lateinit var tvMapZoomValue: TextView
    private lateinit var tvSpecsSummary: TextView
    private lateinit var btnPlayPauseRoute: MaterialButton
    private lateinit var btnCycleTurn: MaterialButton
    private lateinit var btnTestCallAlert: MaterialButton
    private lateinit var sliderCyanThickness: Slider
    private lateinit var sliderMapZoom: Slider

    private lateinit var etOsmSearch: TextInputEditText
    private lateinit var btnOsmSearch: MaterialButton
    private lateinit var progressOsmSearch: LinearProgressIndicator
    private lateinit var osmSearchResultsContainer: LinearLayout

    private lateinit var etHomeCoords: TextInputEditText
    private lateinit var etMapsLink: TextInputEditText
    private lateinit var btnUseGpsHome: MaterialButton
    private lateinit var btnDownloadTrip: MaterialButton
    private lateinit var btnPreviewSavedOutbound: MaterialButton
    private lateinit var btnPreviewSavedReturn: MaterialButton
    private lateinit var btnToggleLiveNav: MaterialButton
    private lateinit var progressTripDownload: LinearProgressIndicator
    private lateinit var tvTripStatus: TextView

    private lateinit var toggleTransportMode: MaterialButtonToggleGroup
    private lateinit var layoutBtTransportControls: View
    private lateinit var layoutWifiTransportControls: View
    private lateinit var tvSelectedBtDevice: TextView
    private lateinit var btnPickBtDevice: MaterialButton
    private lateinit var btnReconnectBt: MaterialButton
    private lateinit var tvEsp32ConnectionState: TextView
    private lateinit var tvEsp32Metrics: TextView
    private lateinit var etEsp32Ip: TextInputEditText
    private lateinit var etEsp32Port: TextInputEditText
    private lateinit var btnApplyEsp32: MaterialButton
    private lateinit var switchAllowAnyWifi: MaterialSwitch

    private lateinit var tripRepository: OfflineTripRepository
    private val ioExecutor = Executors.newSingleThreadExecutor()
    private val searchExecutor = Executors.newSingleThreadExecutor()
    private val fakeUdpExecutor: ScheduledExecutorService = Executors.newSingleThreadScheduledExecutor()
    private var fakeUdpFuture: ScheduledFuture<*>? = null

    private val mainHandler = Handler(Looper.getMainLooper())
    private val simulator = FakeRouteSimulator()
    private val turnOrder = TurnArrowType.entries
    private var turnCycleIndex = 1 // Start at LEFT to match initial preview

    private var isRoutePlaying = false
    private var lastFrameNanos = 0L
    private var isDownloading = false
    private var suppressSearchTextWatcher = false
    private var latestSearchSeq = 0
    private var pendingSearchRunnable: Runnable? = null
    private var activeTripSummary: SavedTripSummary? = null
    private var selectedLiveLeg: TripLeg = TripLeg.OUTBOUND

    private var currentScaleMode: PreviewScaleMode = PreviewScaleMode.REAL_SIZE_1X
    private var currentCyanThicknessPx: Float = HardwareDisplayPreviewView.DEFAULT_CYAN_LINE_PX
    private var currentMapZoom: Float = HardwareDisplayPreviewView.DEFAULT_MAP_ZOOM
    private var currentPreviewPacket: MapPacket = MapPacket()

    private var simulatedScreenDialog: Dialog? = null
    private var dialogPreviewView: HardwareDisplayPreviewView? = null
    private var dialogDimensionsView: TextView? = null

    private data class SelectedDestination(
        val lat: Double,
        val lng: Double,
        val title: String,
        val sharedUrl: String = ""
    )

    private var pendingDownloadAfterGps: Pair<String, String?>? = null
    private var pendingDestinationAfterGps: SelectedDestination? = null
    private var pendingAutoResumeAfterSettings = false
    private var pendingStartLiveNavAfterPermission = false
    private var hasPromptedBatteryOptimization = false
    private var pendingHomeRequestId: Long = 0L
    private var passiveHomeFixMode = false
    private var testCallAlertJob: Job? = null
    private var pendingBtPermissionAction: (() -> Unit)? = null

    private val udpMetricsDecayTicker = object : Runnable {
        override fun run() {
            renderActiveTransportUi()
            mainHandler.postDelayed(this, UDP_METRICS_REFRESH_MS)
        }
    }

    private val btPermissionLauncher = registerForActivityResult(
        ActivityResultContracts.RequestMultiplePermissions()
    ) {
        val granted = Esp32BluetoothTransmitter.hasBluetoothConnectPermission(this)
        val action = pendingBtPermissionAction
        pendingBtPermissionAction = null
        if (granted) {
            Esp32BluetoothTransmitter.reconnectNow(this)
            action?.invoke()
        } else {
            tvTripStatus.text = "Bluetooth permission needed to connect to DisplayESP."
            renderActiveTransportUi()
        }
    }

    private val locationSettingsLauncher = registerForActivityResult(
        ActivityResultContracts.StartIntentSenderForResult()
    ) { result ->
        if (result.resultCode == RESULT_OK) {
            requestHomeFixFromService(pendingAutoResumeAfterSettings)
        } else {
            pendingAutoResumeAfterSettings = false
            pendingDownloadAfterGps = null
            pendingDestinationAfterGps = null
            tvTripStatus.text = "Device location remained off. Tap Use GPS or enter Home Lat, Lng manually."
        }
    }

    private val locationPermissionLauncher = registerForActivityResult(
        ActivityResultContracts.RequestMultiplePermissions()
    ) { grants ->
        val locationGranted = grants[Manifest.permission.ACCESS_FINE_LOCATION] == true ||
            grants[Manifest.permission.ACCESS_COARSE_LOCATION] == true
        if (pendingStartLiveNavAfterPermission) {
            pendingStartLiveNavAfterPermission = false
            if (locationGranted) {
                if (Esp32BluetoothTransmitter.hasBluetoothConnectPermission(this) &&
                    HudRepository.transportMode.value == HudTransportMode.BLUETOOTH_SPP
                ) {
                    Esp32BluetoothTransmitter.reconnectNow(this)
                }
                startLiveForegroundNavigation()
            } else {
                tvTripStatus.setText(R.string.status_location_denied)
            }
            return@registerForActivityResult
        }

        if (locationGranted) {
            val shouldResume = pendingDownloadAfterGps != null || pendingDestinationAfterGps != null
            checkLocationSettingsAndFetchGps(autoResumePendingDownload = shouldResume)
        } else {
            pendingDownloadAfterGps = null
            pendingDestinationAfterGps = null
            pendingAutoResumeAfterSettings = false
            tvTripStatus.setText(R.string.status_location_denied)
        }
    }

    private val frameCallback = object : Choreographer.FrameCallback {
        override fun doFrame(frameTimeNanos: Long) {
            if (!isRoutePlaying) return
            if (lastFrameNanos != 0L) {
                val deltaSeconds = (frameTimeNanos - lastFrameNanos) / 1_000_000_000f
                val packet = simulator.step(deltaSeconds)
                applyPreviewPacket(packet)
            }
            lastFrameNanos = frameTimeNanos
            Choreographer.getInstance().postFrameCallback(this)
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        enableEdgeToEdge()
        setContentView(R.layout.activity_main)

        val rootView = findViewById<View>(R.id.main)
        val scrollView = findViewById<NestedScrollView>(R.id.mainScrollView)
        val initialPaddingLeft = rootView.paddingLeft
        val initialPaddingTop = rootView.paddingTop
        val initialPaddingRight = rootView.paddingRight
        val initialPaddingBottom = rootView.paddingBottom

        ViewCompat.setOnApplyWindowInsetsListener(rootView) { v, insets ->
            val systemBars = insets.getInsets(WindowInsetsCompat.Type.systemBars())
            val ime = insets.getInsets(WindowInsetsCompat.Type.ime())
            v.setPadding(
                initialPaddingLeft + systemBars.left,
                initialPaddingTop + systemBars.top,
                initialPaddingRight + systemBars.right,
                initialPaddingBottom + maxOf(systemBars.bottom, ime.bottom)
            )
            if (ime.bottom > 0) {
                currentFocus?.let { focused ->
                    scrollView.postDelayed({ scrollInputAboveKeyboard(scrollView, focused) }, 180L)
                }
            }
            insets
        }

        tripRepository = OfflineTripRepository(this)
        Esp32UdpTransmitter.initConfig(this)
        Esp32BluetoothTransmitter.initConfig(this)
        bindViews()
        setupInitialState()
        setupListeners()
        setupInputFocusScrolling(scrollView)
        observeHudRepository()
        loadSavedHomeAndTrip()
        handleIncomingIntent(intent)
    }

    private fun observeHudRepository() {
        lifecycleScope.launch {
            repeatOnLifecycle(Lifecycle.State.STARTED) {
                launch {
                    HudRepository.isNavigating.collect { navigating ->
                        updateLiveNavButtonState(navigating)
                        btnToggleLiveNav.isEnabled = navigating || activeTripSummary != null
                        if (navigating) {
                            stopRouteAnimation()
                        }
                    }
                }
                launch {
                    HudRepository.latestPacket.collect { packet ->
                        if (packet != null && (HudRepository.isNavigating.value || !isRoutePlaying)) {
                            applyPreviewPacket(packet)
                        }
                    }
                }
                launch {
                    HudRepository.statusText.collect { status ->
                        if (HudRepository.isNavigating.value && status.isNotBlank()) {
                            tvTripStatus.text = status
                        }
                    }
                }
                launch {
                    HudRepository.udpStats.collect {
                        renderActiveTransportUi()
                    }
                }
                launch {
                    HudRepository.transportMode.collect {
                        renderActiveTransportUi()
                    }
                }
                launch {
                    HudRepository.btConnectionState.collect {
                        renderActiveTransportUi()
                    }
                }
                launch {
                    HudRepository.btStats.collect {
                        renderActiveTransportUi()
                    }
                }
                launch {
                    HudRepository.callState.collect { callAlert ->
                        dialogPreviewView?.callAlertState = callAlert
                    }
                }
                launch {
                    HudRepository.homeFixResult.collect { result ->
                        val expectedId = pendingHomeRequestId
                        if (expectedId == 0L || result.requestId != expectedId) {
                            return@collect
                        }
                        pendingHomeRequestId = 0L
                        val shouldResume = pendingAutoResumeAfterSettings
                        val isPassive = passiveHomeFixMode
                        pendingAutoResumeAfterSettings = false
                        passiveHomeFixMode = false
                        val point = result.point?.takeIf { it.isValid() }
                        if (point != null) {
                            onHomeGpsAcquired(point, shouldResume, showStatusText = !isPassive)
                        } else if (!isPassive) {
                            pendingDownloadAfterGps = null
                            pendingDestinationAfterGps = null
                            val errorMsg = result.errorMessage
                            if (!errorMsg.isNullOrBlank()) {
                                tvTripStatus.text = errorMsg
                            } else {
                                tvTripStatus.setText(R.string.status_missing_home)
                            }
                        }
                    }
                }
            }
        }
    }

    private fun setupInputFocusScrolling(scrollView: NestedScrollView) {
        val scheduleScroll = { target: View ->
            scrollView.postDelayed({ scrollInputAboveKeyboard(scrollView, target) }, 180L)
        }
        val inputs = listOf(etOsmSearch, etHomeCoords, etMapsLink, etEsp32Ip, etEsp32Port)
        for (editText in inputs) {
            editText.setOnFocusChangeListener { view, hasFocus ->
                if (hasFocus) scheduleScroll(view)
            }
            editText.setOnClickListener { view ->
                scheduleScroll(view)
            }
        }
    }

    private fun scrollInputAboveKeyboard(scrollView: NestedScrollView, target: View) {
        val rect = android.graphics.Rect()
        target.getDrawingRect(rect)
        scrollView.offsetDescendantRectToMyCoords(target, rect)
        val extraMargin = (20 * resources.displayMetrics.density).toInt()
        val visibleHeight = scrollView.height - scrollView.paddingTop - scrollView.paddingBottom
        if (visibleHeight <= 0) {
            scrollView.smoothScrollTo(0, rect.bottom)
            return
        }
        val desiredScrollY = (rect.bottom + extraMargin - visibleHeight).coerceAtLeast(0)
        if (rect.bottom + extraMargin > scrollView.scrollY + visibleHeight) {
            scrollView.smoothScrollTo(0, desiredScrollY)
        } else if (rect.top - extraMargin < scrollView.scrollY) {
            scrollView.smoothScrollTo(0, (rect.top - extraMargin).coerceAtLeast(0))
        }
    }

    override fun onStart() {
        super.onStart()
        Esp32BluetoothTransmitter.setUiActive(this, true)
        mainHandler.post(udpMetricsDecayTicker)
    }

    override fun onStop() {
        mainHandler.removeCallbacks(udpMetricsDecayTicker)
        Esp32BluetoothTransmitter.setUiActive(this, false)
        super.onStop()
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        setIntent(intent)
        handleIncomingIntent(intent)
    }

    private fun bindViews() {
        btnViewSimulatedScreen = findViewById(R.id.btnViewSimulatedScreen)
        tvCyanThicknessValue = findViewById(R.id.tvCyanThicknessValue)
        tvMapZoomValue = findViewById(R.id.tvMapZoomValue)
        tvSpecsSummary = findViewById(R.id.tvSpecsSummary)
        btnPlayPauseRoute = findViewById(R.id.btnPlayPauseRoute)
        btnCycleTurn = findViewById(R.id.btnCycleTurn)
        btnTestCallAlert = findViewById(R.id.btnTestCallAlert)
        sliderCyanThickness = findViewById(R.id.sliderCyanThickness)
        sliderMapZoom = findViewById(R.id.sliderMapZoom)

        etOsmSearch = findViewById(R.id.etOsmSearch)
        btnOsmSearch = findViewById(R.id.btnOsmSearch)
        progressOsmSearch = findViewById(R.id.progressOsmSearch)
        osmSearchResultsContainer = findViewById(R.id.osmSearchResultsContainer)

        etHomeCoords = findViewById(R.id.etHomeCoords)
        etMapsLink = findViewById(R.id.etMapsLink)
        btnUseGpsHome = findViewById(R.id.btnUseGpsHome)
        btnDownloadTrip = findViewById(R.id.btnDownloadTrip)
        btnPreviewSavedOutbound = findViewById(R.id.btnPreviewSavedOutbound)
        btnPreviewSavedReturn = findViewById(R.id.btnPreviewSavedReturn)
        btnToggleLiveNav = findViewById(R.id.btnToggleLiveNav)
        progressTripDownload = findViewById(R.id.progressTripDownload)
        tvTripStatus = findViewById(R.id.tvTripStatus)

        toggleTransportMode = findViewById(R.id.toggleTransportMode)
        layoutBtTransportControls = findViewById(R.id.layoutBtTransportControls)
        layoutWifiTransportControls = findViewById(R.id.layoutWifiTransportControls)
        tvSelectedBtDevice = findViewById(R.id.tvSelectedBtDevice)
        btnPickBtDevice = findViewById(R.id.btnPickBtDevice)
        btnReconnectBt = findViewById(R.id.btnReconnectBt)
        tvEsp32ConnectionState = findViewById(R.id.tvEsp32ConnectionState)
        tvEsp32Metrics = findViewById(R.id.tvEsp32Metrics)
        etEsp32Ip = findViewById(R.id.etEsp32Ip)
        etEsp32Port = findViewById(R.id.etEsp32Port)
        btnApplyEsp32 = findViewById(R.id.btnApplyEsp32)
        switchAllowAnyWifi = findViewById(R.id.switchAllowAnyWifi)
    }

    private fun setupInitialState() {
        currentScaleMode = PreviewScaleMode.REAL_SIZE_1X
        currentCyanThicknessPx = HardwareDisplayPreviewView.DEFAULT_CYAN_LINE_PX
        currentMapZoom = HardwareDisplayPreviewView.DEFAULT_MAP_ZOOM

        val activePacket = if (HudRepository.isNavigating.value) {
            HudRepository.latestPacket.value
        } else {
            null
        }
        applyPreviewPacket(activePacket ?: simulator.resetToInitialPreview())

        sliderCyanThickness.value = HardwareDisplayPreviewView.DEFAULT_CYAN_LINE_PX
        sliderMapZoom.value = HardwareDisplayPreviewView.DEFAULT_MAP_ZOOM

        val udpStatus = Esp32UdpTransmitter.getStatus()
        etEsp32Ip.setText(udpStatus.targetIp)
        etEsp32Port.setText(udpStatus.targetPort.toString())
        switchAllowAnyWifi.isChecked = udpStatus.allowAnyWifi

        val modeButtonId = if (HudRepository.transportMode.value == HudTransportMode.WIFI_UDP) {
            R.id.btnTransportWifiUdp
        } else {
            R.id.btnTransportBluetooth
        }
        toggleTransportMode.check(modeButtonId)
        renderActiveTransportUi()

        updateControlReadouts()
        updateLiveNavButtonState(HudRepository.isNavigating.value)
    }

    private fun setupListeners() {
        btnViewSimulatedScreen.setOnClickListener {
            showSimulatedScreenDialog()
        }

        btnPlayPauseRoute.setOnClickListener {
            if (isRoutePlaying) {
                stopRouteAnimation()
            } else {
                startRouteAnimation()
            }
        }

        btnCycleTurn.setOnClickListener {
            turnCycleIndex = (turnCycleIndex + 1) % turnOrder.size
            val packet = simulator.jumpBeforeTurn(turnOrder[turnCycleIndex])
            applyPreviewPacket(packet)
            Esp32BluetoothTransmitter.sendHudFrame(packet)
        }

        btnTestCallAlert.setOnClickListener {
            triggerTestCallAlert5s()
        }

        sliderCyanThickness.addOnChangeListener { _, value, _ ->
            currentCyanThicknessPx = value
            dialogPreviewView?.cyanLineThicknessPx = value
            updateControlReadouts()
        }

        sliderMapZoom.addOnChangeListener { _, value, _ ->
            currentMapZoom = value
            dialogPreviewView?.mapZoom = value
            updateControlReadouts()
        }

        btnUseGpsHome.setOnClickListener {
            pendingDownloadAfterGps = null
            pendingDestinationAfterGps = null
            requestOrReadGpsHome()
        }

        btnDownloadTrip.setOnClickListener {
            val sharedText = etMapsLink.text?.toString().orEmpty()
            startOfflineRoundTripDownload(sharedText, subject = null)
        }

        btnPreviewSavedOutbound.setOnClickListener {
            selectedLiveLeg = TripLeg.OUTBOUND
            previewSavedLeg(TripLeg.OUTBOUND)
        }

        btnPreviewSavedReturn.setOnClickListener {
            selectedLiveLeg = TripLeg.RETURN
            previewSavedLeg(TripLeg.RETURN)
        }

        btnToggleLiveNav.setOnClickListener {
            if (HudRepository.isNavigating.value) {
                startService(NavigationForegroundService.stopIntent(this))
                updateLiveNavButtonState(isRunning = false)
            } else {
                requestPermissionsAndStartLiveNav()
            }
        }

        toggleTransportMode.addOnButtonCheckedListener { _, checkedId, isChecked ->
            if (!isChecked) return@addOnButtonCheckedListener
            val chosenMode = if (checkedId == R.id.btnTransportWifiUdp) {
                HudTransportMode.WIFI_UDP
            } else {
                HudTransportMode.BLUETOOTH_SPP
            }
            if (HudRepository.transportMode.value != chosenMode) {
                Esp32BluetoothTransmitter.setTransportMode(this, chosenMode)
                if (chosenMode == HudTransportMode.BLUETOOTH_SPP) {
                    ensureBtPermissionsThen(onReady = {})
                }
            }
            renderActiveTransportUi()
        }

        btnPickBtDevice.setOnClickListener {
            ensureBtPermissionsThen {
                showPairedBluetoothDevicePicker()
            }
        }

        btnReconnectBt.setOnClickListener {
            ensureBtPermissionsThen {
                Esp32BluetoothTransmitter.reconnectNow(this)
            }
        }

        btnApplyEsp32.setOnClickListener {
            applyEsp32SettingsFromUi()
        }

        switchAllowAnyWifi.setOnCheckedChangeListener { _, _ ->
            applyEsp32SettingsFromUi()
        }

        setupOsmSearchBar()
    }

    private fun setupOsmSearchBar() {
        btnOsmSearch.setOnClickListener {
            triggerOsmSearch(etOsmSearch.text?.toString().orEmpty())
        }

        etOsmSearch.setOnEditorActionListener { _, actionId, _ ->
            if (actionId == EditorInfo.IME_ACTION_SEARCH) {
                triggerOsmSearch(etOsmSearch.text?.toString().orEmpty())
                true
            } else {
                false
            }
        }

        etOsmSearch.addTextChangedListener(object : TextWatcher {
            override fun beforeTextChanged(s: CharSequence?, start: Int, count: Int, after: Int) = Unit
            override fun onTextChanged(s: CharSequence?, start: Int, before: Int, count: Int) = Unit
            override fun afterTextChanged(s: Editable?) {
                if (suppressSearchTextWatcher) return
                pendingSearchRunnable?.let { mainHandler.removeCallbacks(it) }
                val query = s?.toString().orEmpty().trim()
                if (query.length < 2) {
                    progressOsmSearch.visibility = View.GONE
                    osmSearchResultsContainer.visibility = View.GONE
                    osmSearchResultsContainer.removeAllViews()
                    return
                }
                val runnable = Runnable { triggerOsmSearch(query) }
                pendingSearchRunnable = runnable
                mainHandler.postDelayed(runnable, 350L)
            }
        })
    }

    private fun triggerOsmSearch(rawQuery: String) {
        val query = rawQuery.trim()
        if (query.length < 2) {
            osmSearchResultsContainer.visibility = View.GONE
            osmSearchResultsContainer.removeAllViews()
            return
        }

        val seq = ++latestSearchSeq
        progressOsmSearch.visibility = View.VISIBLE

        searchExecutor.execute {
            try {
                val results = OsmPlaceSearchClient.search(query, limit = 6)
                runOnUiThread {
                    if (seq != latestSearchSeq) return@runOnUiThread
                    progressOsmSearch.visibility = View.GONE
                    renderOsmSearchResults(results)
                }
            } catch (e: Exception) {
                runOnUiThread {
                    if (seq != latestSearchSeq) return@runOnUiThread
                    progressOsmSearch.visibility = View.GONE
                    osmSearchResultsContainer.visibility = View.GONE
                    tvTripStatus.text = String.format(
                        Locale.US,
                        "Search failed: %s",
                        e.message ?: e.javaClass.simpleName
                    )
                }
            }
        }
    }

    private fun renderOsmSearchResults(results: List<PlaceSearchResult>) {
        osmSearchResultsContainer.removeAllViews()
        if (results.isEmpty()) {
            osmSearchResultsContainer.visibility = View.GONE
            return
        }

        osmSearchResultsContainer.visibility = View.VISIBLE
        val padH = (10 * resources.displayMetrics.density).toInt()
        val padV = (8 * resources.displayMetrics.density).toInt()

        results.forEachIndexed { index, result ->
            val row = LinearLayout(this).apply {
                orientation = LinearLayout.VERTICAL
                setPadding(padH, padV, padH, padV)
                isClickable = true
                isFocusable = true
                val typedValue = android.util.TypedValue()
                theme.resolveAttribute(android.R.attr.selectableItemBackground, typedValue, true)
                setBackgroundResource(typedValue.resourceId)
            }

            val titleView = TextView(this).apply {
                text = result.title
                textSize = 14f
                setTypeface(typeface, android.graphics.Typeface.BOLD)
            }
            row.addView(titleView)

            if (result.subtitle.isNotEmpty()) {
                val subView = TextView(this).apply {
                    text = result.subtitle
                    textSize = 12f
                    alpha = 0.75f
                }
                row.addView(subView)
            }

            row.setOnClickListener {
                hideKeyboard(etOsmSearch)
                suppressSearchTextWatcher = true
                etOsmSearch.setText(result.title)
                etOsmSearch.setSelection(result.title.length)
                suppressSearchTextWatcher = false
                osmSearchResultsContainer.visibility = View.GONE
                osmSearchResultsContainer.removeAllViews()
                onDestinationSelected(result.lat, result.lng, result.title)
            }

            osmSearchResultsContainer.addView(row)

            if (index < results.lastIndex) {
                val divider = View(this).apply {
                    layoutParams = LinearLayout.LayoutParams(
                        LinearLayout.LayoutParams.MATCH_PARENT,
                        1
                    )
                    alpha = 0.15f
                    setBackgroundColor(android.graphics.Color.GRAY)
                }
                osmSearchResultsContainer.addView(divider)
            }
        }
    }

    private fun hideKeyboard(target: View) {
        val imm = getSystemService(INPUT_METHOD_SERVICE) as? InputMethodManager
        imm?.hideSoftInputFromWindow(target.windowToken, 0)
        target.clearFocus()
    }

    private fun applyEsp32SettingsFromUi() {
        val ip = etEsp32Ip.text?.toString().orEmpty().trim()
            .ifEmpty { Esp32UdpTransmitter.DEFAULT_ESP32_IP }
        val port = etEsp32Port.text?.toString()?.trim()?.toIntOrNull()
            ?.coerceIn(1, 65_535)
            ?: Esp32UdpTransmitter.DEFAULT_UDP_PORT
        etEsp32Ip.setText(ip)
        etEsp32Port.setText(port.toString())
        Esp32UdpTransmitter.updateConfig(
            context = this,
            ip = ip,
            port = port,
            allowAnyWifiMode = switchAllowAnyWifi.isChecked
        )
    }

    private fun renderActiveTransportUi() {
        val mode = HudRepository.transportMode.value
        if (mode == HudTransportMode.BLUETOOTH_SPP) {
            layoutBtTransportControls.visibility = View.VISIBLE
            layoutWifiTransportControls.visibility = View.GONE
            val btStatus: BtLinkStatus = Esp32BluetoothTransmitter.getStatus()
            tvEsp32ConnectionState.text = btStatus.connectionState
            val targetLabel = if (btStatus.deviceAddress.isNotEmpty()) {
                "${btStatus.deviceName} (${btStatus.deviceAddress})"
            } else {
                btStatus.deviceName
            }
            tvSelectedBtDevice.text = if (btStatus.detailMessage.isNotEmpty()) {
                "Paired Target: $targetLabel • ${btStatus.detailMessage}"
            } else {
                "Paired Target: $targetLabel"
            }
            tvEsp32Metrics.text = String.format(
                Locale.US,
                "SPP: %s  |  Rate: %d pkt/s (20 Hz max)  |  Last: %d B",
                btStatus.deviceName,
                btStatus.packetsPerSec,
                btStatus.lastPacketBytes
            )
        } else {
            layoutBtTransportControls.visibility = View.GONE
            layoutWifiTransportControls.visibility = View.VISIBLE
            renderUdpLinkStatus(Esp32UdpTransmitter.getStatus())
        }
    }

    private fun ensureBtPermissionsThen(onReady: () -> Unit) {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.S) {
            onReady()
            return
        }
        val missing = mutableListOf<String>()
        if (ContextCompat.checkSelfPermission(this, Manifest.permission.BLUETOOTH_CONNECT) !=
            PackageManager.PERMISSION_GRANTED
        ) {
            missing += Manifest.permission.BLUETOOTH_CONNECT
        }
        if (ContextCompat.checkSelfPermission(this, Manifest.permission.BLUETOOTH_SCAN) !=
            PackageManager.PERMISSION_GRANTED
        ) {
            missing += Manifest.permission.BLUETOOTH_SCAN
        }
        if (missing.isEmpty()) {
            onReady()
        } else {
            pendingBtPermissionAction = onReady
            btPermissionLauncher.launch(missing.toTypedArray())
        }
    }

    private fun showPairedBluetoothDevicePicker() {
        val paired = Esp32BluetoothTransmitter.getPairedDevices(this)
        if (paired.isEmpty()) {
            AlertDialog.Builder(this)
                .setTitle("No Paired Bluetooth Devices")
                .setMessage(
                    "Pair your ESP32 (\"DisplayESP\") in Android Bluetooth Settings first, then tap Reconnect."
                )
                .setPositiveButton("OK", null)
                .show()
            return
        }

        val currentStatus = Esp32BluetoothTransmitter.getStatus()
        val labels = paired.map { "${it.name} (${it.address})" }.toTypedArray()
        var selectedIdx = paired.indexOfFirst {
            (currentStatus.deviceAddress.isNotEmpty() &&
                it.address.equals(currentStatus.deviceAddress, ignoreCase = true)) ||
                it.name.equals(currentStatus.deviceName, ignoreCase = true)
        }
        if (selectedIdx < 0) selectedIdx = 0

        AlertDialog.Builder(this)
            .setTitle("Select Paired ESP32 Bluetooth")
            .setSingleChoiceItems(labels, selectedIdx) { dialog, which ->
                val picked = paired[which]
                Esp32BluetoothTransmitter.selectDevice(this, picked.name, picked.address)
                renderActiveTransportUi()
                dialog.dismiss()
            }
            .setNeutralButton("Use \"DisplayESP\" Default") { dialog, _ ->
                Esp32BluetoothTransmitter.selectDevice(
                    this,
                    Esp32BluetoothTransmitter.DEFAULT_DEVICE_NAME,
                    ""
                )
                renderActiveTransportUi()
                dialog.dismiss()
            }
            .setNegativeButton("Cancel", null)
            .show()
    }

    private fun renderUdpLinkStatus(status: UdpLinkStatus) {
        tvEsp32ConnectionState.text = status.connectionHeadline()
        tvEsp32Metrics.text = String.format(
            Locale.US,
            "Target: %s:%d  |  Rate: %d pkt/s  |  Last: %d B",
            status.targetIp,
            status.targetPort,
            status.packetsPerSec,
            status.lastPacketBytes
        )
    }

    private fun triggerTestCallAlert5s() {
        testCallAlertJob?.cancel()
        HudRepository.callState.value = CallAlertState(
            isRinging = true,
            callerLabel = "Rider Buddy"
        )
        Esp32BluetoothTransmitter.sendHudFrame(currentPreviewPacket)
        tvTripStatus.text = "Test Call Alert active (5s): Rider Buddy"

        testCallAlertJob = lifecycleScope.launch {
            delay(5_000L)
            HudRepository.callState.value = CallAlertState(isRinging = false)
            Esp32BluetoothTransmitter.sendHudFrame(currentPreviewPacket)
            if (!HudRepository.isNavigating.value) {
                updateSavedTripUi(activeTripSummary)
            }
        }
    }

    private fun requestPermissionsAndStartLiveNav() {
        val missingPermissions = mutableListOf<String>()
        if (!hasLocationPermission()) {
            missingPermissions += Manifest.permission.ACCESS_FINE_LOCATION
            missingPermissions += Manifest.permission.ACCESS_COARSE_LOCATION
        }
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU &&
            ContextCompat.checkSelfPermission(this, Manifest.permission.POST_NOTIFICATIONS) !=
            PackageManager.PERMISSION_GRANTED
        ) {
            missingPermissions += Manifest.permission.POST_NOTIFICATIONS
        }
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            if (ContextCompat.checkSelfPermission(this, Manifest.permission.BLUETOOTH_CONNECT) !=
                PackageManager.PERMISSION_GRANTED
            ) {
                missingPermissions += Manifest.permission.BLUETOOTH_CONNECT
            }
            if (ContextCompat.checkSelfPermission(this, Manifest.permission.BLUETOOTH_SCAN) !=
                PackageManager.PERMISSION_GRANTED
            ) {
                missingPermissions += Manifest.permission.BLUETOOTH_SCAN
            }
        }
        val callPermissions = listOf(
            Manifest.permission.READ_PHONE_STATE,
            Manifest.permission.READ_CALL_LOG,
            Manifest.permission.READ_CONTACTS
        )
        for (perm in callPermissions) {
            if (ContextCompat.checkSelfPermission(this, perm) != PackageManager.PERMISSION_GRANTED) {
                missingPermissions += perm
            }
        }

        if (missingPermissions.isNotEmpty()) {
            pendingStartLiveNavAfterPermission = true
            locationPermissionLauncher.launch(missingPermissions.toTypedArray())
        } else {
            startLiveForegroundNavigation()
        }
    }

    private fun startLiveForegroundNavigation() {
        val summary = activeTripSummary ?: return
        if (HudRepository.transportMode.value == HudTransportMode.WIFI_UDP) {
            applyEsp32SettingsFromUi()
        }
        stopRouteAnimation()
        ContextCompat.startForegroundService(
            this,
            NavigationForegroundService.startIntent(this, summary.tripId, selectedLiveLeg)
        )
        updateLiveNavButtonState(isRunning = true)
        maybePromptIgnoreBatteryOptimizationsOnce()
    }

    @SuppressLint("BatteryLife")
    private fun maybePromptIgnoreBatteryOptimizationsOnce() {
        val pm = getSystemService(POWER_SERVICE) as? PowerManager ?: return
        if (pm.isIgnoringBatteryOptimizations(packageName) || hasPromptedBatteryOptimization) {
            return
        }
        val prefs = getSharedPreferences(PREFS_NAME, MODE_PRIVATE)
        if (prefs.getBoolean(KEY_BATTERY_OPT_PROMPTED, false)) {
            hasPromptedBatteryOptimization = true
            return
        }
        hasPromptedBatteryOptimization = true
        prefs.edit { putBoolean(KEY_BATTERY_OPT_PROMPTED, true) }
        runCatching {
            startActivity(
                Intent(
                    Settings.ACTION_REQUEST_IGNORE_BATTERY_OPTIMIZATIONS,
                    Uri.parse("package:$packageName")
                )
            )
        }
    }

    private fun updateLiveNavButtonState(isRunning: Boolean) {
        btnToggleLiveNav.setText(
            if (isRunning) R.string.btn_stop_live_hud else R.string.btn_start_live_hud
        )
    }

    private fun loadSavedHomeAndTrip() {
        val savedHome = readSavedHome()
        if (savedHome != null) {
            etHomeCoords.setText(formatGeoPoint(savedHome))
        } else if (hasLocationPermission()) {
            requestHomeFixFromService(autoResumePendingDownload = false, silentOnError = true)
        }

        ioExecutor.execute {
            val latest = tripRepository.getLatestTripSummary()
            runOnUiThread {
                activeTripSummary = latest
                updateSavedTripUi(latest)
            }
        }
    }

    private fun handleIncomingIntent(incoming: Intent?) {
        if (incoming?.action != Intent.ACTION_SEND) return
        val sharedText = incoming.getStringExtra(Intent.EXTRA_TEXT) ?: return
        val subject = incoming.getStringExtra(Intent.EXTRA_SUBJECT)

        etMapsLink.setText(sharedText)
        startOfflineRoundTripDownload(sharedText, subject)
    }

    private fun startOfflineRoundTripDownload(sharedText: String, subject: String?) {
        if (isDownloading) return
        if (sharedText.isBlank()) {
            tvTripStatus.text = "Share a destination from Google Maps or paste its link first."
            return
        }

        val homePoint = resolveOrRequestHomeForPendingLink(sharedText, subject) ?: return

        isDownloading = true
        progressTripDownload.visibility = View.VISIBLE
        btnDownloadTrip.isEnabled = false
        tvTripStatus.text = "Following Google Maps link..."

        ioExecutor.execute {
            try {
                val resolved = GoogleMapsLinkExtractor.resolveAndExtract(sharedText, subject)
                runOnUiThread {
                    isDownloading = false
                    onDestinationSelected(
                        lat = resolved.coordinate.lat,
                        lng = resolved.coordinate.lng,
                        title = resolved.name,
                        sharedUrl = resolved.sharedUrl,
                        preValidatedHome = homePoint
                    )
                }
            } catch (e: Exception) {
                val detail = e.message ?: e.javaClass.simpleName
                runOnUiThread {
                    isDownloading = false
                    progressTripDownload.visibility = View.GONE
                    btnDownloadTrip.isEnabled = true
                    tvTripStatus.text = getString(R.string.status_download_failed, detail)
                }
            }
        }
    }

    /**
     * Unified destination entry point for both the top OpenStreetMap Photon/Nominatim search bar
     * and Google Maps link / Share -> NavAT intents.
     */
    private fun onDestinationSelected(
        lat: Double,
        lng: Double,
        title: String,
        sharedUrl: String = "",
        preValidatedHome: GeoPoint? = null
    ) {
        if (isDownloading) return
        val destPoint = GeoPoint(lat, lng)
        if (!destPoint.isValid()) {
            progressTripDownload.visibility = View.GONE
            btnDownloadTrip.isEnabled = true
            tvTripStatus.text = "Selected destination has invalid coordinates."
            return
        }

        val homePoint = preValidatedHome ?: resolveOrRequestHomeForDestination(
            SelectedDestination(lat, lng, title, sharedUrl)
        ) ?: return

        if (!homePoint.isValid()) {
            tvTripStatus.setText(R.string.status_invalid_home)
            return
        }

        isDownloading = true
        progressTripDownload.visibility = View.VISIBLE
        btnDownloadTrip.isEnabled = false
        tvTripStatus.text = String.format(Locale.US, "Routing to %s…", title)

        val resolved = ResolvedDestination(
            name = title,
            sharedUrl = sharedUrl,
            resolvedUrl = sharedUrl,
            coordinate = destPoint
        )

        ioExecutor.execute {
            try {
                saveHome(homePoint)
                val summary = tripRepository.downloadAndSaveRoundTrip(
                    home = homePoint,
                    destination = resolved
                ) { statusMsg ->
                    runOnUiThread { tvTripStatus.text = statusMsg }
                }

                val outboundPacket = tripRepository.buildOfflinePreviewPacket(
                    tripId = summary.tripId,
                    leg = TripLeg.OUTBOUND
                )

                runOnUiThread {
                    activeTripSummary = summary
                    selectedLiveLeg = TripLeg.OUTBOUND
                    updateSavedTripUi(summary)
                    if (outboundPacket != null) {
                        stopRouteAnimation()
                        applyPreviewPacket(outboundPacket)
                    }
                    if (HudRepository.isNavigating.value) {
                        ContextCompat.startForegroundService(
                            this,
                            NavigationForegroundService.startIntent(this, summary.tripId, TripLeg.OUTBOUND)
                        )
                    }
                }
            } catch (e: Exception) {
                val detail = e.message ?: e.javaClass.simpleName
                runOnUiThread {
                    tvTripStatus.text = getString(R.string.status_download_failed, detail)
                }
            } finally {
                runOnUiThread {
                    isDownloading = false
                    progressTripDownload.visibility = View.GONE
                    btnDownloadTrip.isEnabled = true
                }
            }
        }
    }

    private fun resolveOrRequestHomeForPendingLink(sharedText: String, subject: String?): GeoPoint? {
        val rawHomeInput = etHomeCoords.text?.toString().orEmpty().trim()
        if (rawHomeInput.isNotEmpty()) {
            val parsed = GoogleMapsLinkExtractor.parseLatLngInput(rawHomeInput)
            if (parsed == null) {
                tvTripStatus.setText(R.string.status_invalid_home)
                return null
            }
            return parsed
        }
        if (hasLocationPermission()) {
            pendingDownloadAfterGps = sharedText to subject
            checkLocationSettingsAndFetchGps(autoResumePendingDownload = true)
            return null
        }
        tvTripStatus.setText(R.string.status_missing_home)
        return null
    }

    private fun resolveOrRequestHomeForDestination(dest: SelectedDestination): GeoPoint? {
        val rawHomeInput = etHomeCoords.text?.toString().orEmpty().trim()
        if (rawHomeInput.isNotEmpty()) {
            val parsed = GoogleMapsLinkExtractor.parseLatLngInput(rawHomeInput)
            if (parsed == null) {
                tvTripStatus.setText(R.string.status_invalid_home)
                return null
            }
            return parsed
        }
        if (hasLocationPermission()) {
            pendingDestinationAfterGps = dest
            checkLocationSettingsAndFetchGps(autoResumePendingDownload = true)
            return null
        }
        tvTripStatus.setText(R.string.status_missing_home)
        return null
    }

    private fun previewSavedLeg(leg: TripLeg) {
        val summary = activeTripSummary ?: return
        ioExecutor.execute {
            val packet = tripRepository.buildOfflinePreviewPacket(summary.tripId, leg)
            runOnUiThread {
                if (packet != null) {
                    stopRouteAnimation()
                    applyPreviewPacket(packet)
                    val legLabel = if (leg == TripLeg.OUTBOUND) "Home → Dest" else "Dest → Home"
                    tvTripStatus.text = String.format(
                        Locale.US,
                        "Offline Preview ($legLabel): %s • %d road lines loaded from SQLite",
                        summary.destinationName,
                        packet.backgroundStreetLines.size
                    )
                }
            }
        }
    }

    private fun updateSavedTripUi(summary: SavedTripSummary?) {
        val hasTrip = summary != null
        btnPreviewSavedOutbound.isEnabled = hasTrip
        btnPreviewSavedReturn.isEnabled = hasTrip
        btnToggleLiveNav.isEnabled = hasTrip || HudRepository.isNavigating.value
        if (HudRepository.isNavigating.value) return

        if (summary != null) {
            val outboundKm = summary.outboundDistanceMeters / 1000.0
            val returnKm = summary.returnDistanceMeters / 1000.0
            val totalKm = outboundKm + returnKm
            tvTripStatus.text = if (summary.backgroundStreetsError != null || summary.roadSegmentCount == 0) {
                String.format(
                    Locale.US,
                    "Route saved (background streets unavailable) • %s • %.1f km round trip (%.1f + %.1f km)",
                    summary.destinationName,
                    totalKm,
                    outboundKm,
                    returnKm
                )
            } else {
                String.format(
                    Locale.US,
                    "Saved offline: %s • %.1f km round trip (%.1f + %.1f km) • %d road lines (%dm buffer)",
                    summary.destinationName,
                    totalKm,
                    outboundKm,
                    returnKm,
                    summary.roadSegmentCount,
                    summary.bufferMeters
                )
            }
        } else if (tvTripStatus.text.isNullOrBlank()) {
            tvTripStatus.setText(R.string.status_no_trip_saved)
        }
    }

    private fun requestOrReadGpsHome() {
        if (hasLocationPermission()) {
            checkLocationSettingsAndFetchGps(autoResumePendingDownload = false)
        } else {
            pendingStartLiveNavAfterPermission = false
            locationPermissionLauncher.launch(
                arrayOf(
                    Manifest.permission.ACCESS_FINE_LOCATION,
                    Manifest.permission.ACCESS_COARSE_LOCATION
                )
            )
        }
    }

    private fun checkLocationSettingsAndFetchGps(autoResumePendingDownload: Boolean) {
        pendingAutoResumeAfterSettings = autoResumePendingDownload
        val locationRequest = LocationRequest.Builder(Priority.PRIORITY_HIGH_ACCURACY, 1_000L)
            .build()
        val settingsRequest = LocationSettingsRequest.Builder()
            .addLocationRequest(locationRequest)
            .setAlwaysShow(true)
            .build()

        LocationServices.getSettingsClient(this)
            .checkLocationSettings(settingsRequest)
            .addOnSuccessListener {
                requestHomeFixFromService(autoResumePendingDownload)
            }
            .addOnFailureListener { exception ->
                if (exception is ResolvableApiException) {
                    runCatching {
                        val intentSenderRequest = IntentSenderRequest.Builder(exception.resolution).build()
                        locationSettingsLauncher.launch(intentSenderRequest)
                    }.onFailure {
                        requestHomeFixFromService(autoResumePendingDownload)
                    }
                } else {
                    // Fallback when Google Play Services location settings check isn't available
                    requestHomeFixFromService(autoResumePendingDownload)
                }
            }
    }

    private fun requestHomeFixFromService(
        autoResumePendingDownload: Boolean,
        silentOnError: Boolean = false
    ) {
        if (!hasLocationPermission()) return
        pendingAutoResumeAfterSettings = autoResumePendingDownload
        passiveHomeFixMode = silentOnError
        if (!silentOnError) {
            tvTripStatus.setText(R.string.status_fetching_gps)
        }
        val requestId = System.nanoTime().let { now ->
            if (now <= 0L || now == pendingHomeRequestId) pendingHomeRequestId + 1L else now
        }
        pendingHomeRequestId = requestId
        runCatching {
            startService(NavigationForegroundService.fetchHomeFixIntent(this, requestId))
        }.onFailure {
            pendingHomeRequestId = 0L
            pendingAutoResumeAfterSettings = false
            passiveHomeFixMode = false
            if (!silentOnError) {
                pendingDownloadAfterGps = null
                pendingDestinationAfterGps = null
                tvTripStatus.setText(R.string.status_missing_home)
            }
        }
    }

    private fun onHomeGpsAcquired(
        point: GeoPoint,
        autoResumePendingDownload: Boolean,
        showStatusText: Boolean = true
    ) {
        saveHome(point)
        etHomeCoords.setText(formatGeoPoint(point))
        if (showStatusText) {
            tvTripStatus.text = String.format(Locale.US, "Home set from GPS: %s", formatGeoPoint(point))
        }

        if (autoResumePendingDownload) {
            val pendingLink = pendingDownloadAfterGps
            pendingDownloadAfterGps = null
            if (pendingLink != null) {
                startOfflineRoundTripDownload(pendingLink.first, pendingLink.second)
                return
            }

            val pendingDest = pendingDestinationAfterGps
            pendingDestinationAfterGps = null
            if (pendingDest != null) {
                onDestinationSelected(
                    lat = pendingDest.lat,
                    lng = pendingDest.lng,
                    title = pendingDest.title,
                    sharedUrl = pendingDest.sharedUrl,
                    preValidatedHome = point
                )
            }
        }
    }

    private fun hasLocationPermission(): Boolean {
        val fine = ContextCompat.checkSelfPermission(this, Manifest.permission.ACCESS_FINE_LOCATION)
        val coarse = ContextCompat.checkSelfPermission(this, Manifest.permission.ACCESS_COARSE_LOCATION)
        return fine == PackageManager.PERMISSION_GRANTED || coarse == PackageManager.PERMISSION_GRANTED
    }

    private fun saveHome(home: GeoPoint) {
        getSharedPreferences(PREFS_NAME, MODE_PRIVATE).edit {
            putString(KEY_HOME_LAT, home.lat.toString())
            putString(KEY_HOME_LNG, home.lng.toString())
        }
    }

    private fun readSavedHome(): GeoPoint? {
        val prefs = getSharedPreferences(PREFS_NAME, MODE_PRIVATE)
        val lat = prefs.getString(KEY_HOME_LAT, null)?.toDoubleOrNull() ?: return null
        val lng = prefs.getString(KEY_HOME_LNG, null)?.toDoubleOrNull() ?: return null
        return GeoPoint(lat, lng).takeIf { it.isValid() }
    }

    private fun formatGeoPoint(point: GeoPoint): String {
        return String.format(Locale.US, "%.6f, %.6f", point.lat, point.lng)
    }

    private fun startRouteAnimation() {
        if (isRoutePlaying) return
        if (HudRepository.transportMode.value == HudTransportMode.WIFI_UDP) {
            applyEsp32SettingsFromUi()
        } else {
            ensureBtPermissionsThen(onReady = {})
        }
        isRoutePlaying = true
        lastFrameNanos = 0L
        btnPlayPauseRoute.setText(R.string.btn_pause_route)
        Choreographer.getInstance().postFrameCallback(frameCallback)
        fakeUdpFuture?.cancel(false)
        fakeUdpFuture = fakeUdpExecutor.scheduleWithFixedDelay(
            {
                if (isRoutePlaying) {
                    Esp32BluetoothTransmitter.sendHudFrame(simulator.latestPacket)
                }
            },
            0L,
            FAKE_ROUTE_UDP_PERIOD_MS,
            TimeUnit.MILLISECONDS
        )
    }

    private fun stopRouteAnimation() {
        isRoutePlaying = false
        lastFrameNanos = 0L
        btnPlayPauseRoute.setText(R.string.btn_play_route)
        Choreographer.getInstance().removeFrameCallback(frameCallback)
        fakeUdpFuture?.cancel(false)
        fakeUdpFuture = null
    }

    override fun onResume() {
        super.onResume()
        if (isRoutePlaying) {
            lastFrameNanos = 0L
            Choreographer.getInstance().postFrameCallback(frameCallback)
            if (fakeUdpFuture == null) {
                fakeUdpFuture = fakeUdpExecutor.scheduleWithFixedDelay(
                    {
                        if (isRoutePlaying) {
                            Esp32BluetoothTransmitter.sendHudFrame(simulator.latestPacket)
                        }
                    },
                    0L,
                    FAKE_ROUTE_UDP_PERIOD_MS,
                    TimeUnit.MILLISECONDS
                )
            }
        }
    }

    override fun onPause() {
        super.onPause()
        Choreographer.getInstance().removeFrameCallback(frameCallback)
        fakeUdpFuture?.cancel(false)
        fakeUdpFuture = null
    }

    override fun onDestroy() {
        super.onDestroy()
        simulatedScreenDialog?.dismiss()
        simulatedScreenDialog = null
        dialogPreviewView = null
        dialogDimensionsView = null
        pendingSearchRunnable?.let { mainHandler.removeCallbacks(it) }
        pendingHomeRequestId = 0L
        ioExecutor.shutdownNow()
        searchExecutor.shutdownNow()
        fakeUdpExecutor.shutdownNow()
    }

    private fun applyPreviewPacket(packet: MapPacket) {
        currentPreviewPacket = packet
        simulator.feedLivePacket(packet)
        if (!HudRepository.isNavigating.value && HudRepository.latestPacket.value !== packet) {
            HudRepository.latestPacket.value = packet
        }
        dialogPreviewView?.mapPacket = packet
    }

    private fun showSimulatedScreenDialog() {
        val existing = simulatedScreenDialog
        if (existing != null && existing.isShowing) {
            dialogPreviewView?.mapPacket = HudRepository.latestPacket.value ?: currentPreviewPacket
            return
        }

        val dialog = Dialog(this)
        dialog.requestWindowFeature(Window.FEATURE_NO_TITLE)
        dialog.setContentView(R.layout.dialog_simulated_screen)
        dialog.window?.apply {
            setBackgroundDrawableResource(android.R.color.transparent)
            val widthPx = (resources.displayMetrics.widthPixels * 0.94f).toInt()
            setLayout(widthPx, ViewGroup.LayoutParams.WRAP_CONTENT)
        }

        val dlgPreview = dialog.findViewById<HardwareDisplayPreviewView>(R.id.dialogHardwarePreviewView)
        val dlgDimensions = dialog.findViewById<TextView>(R.id.tvDialogPreviewDimensions)
        val dlgToggle = dialog.findViewById<MaterialButtonToggleGroup>(R.id.dialogToggleViewMode)
        val dlgScroll = dialog.findViewById<HorizontalScrollView>(R.id.dialogPreviewScrollContainer)
        val dlgClose = dialog.findViewById<MaterialButton>(R.id.btnCloseSimulatedScreen)

        dlgPreview.scaleMode = currentScaleMode
        dlgPreview.cyanLineThicknessPx = currentCyanThicknessPx
        dlgPreview.mapZoom = currentMapZoom
        dlgPreview.mapPacket = if (HudRepository.isNavigating.value) {
            HudRepository.latestPacket.value ?: currentPreviewPacket
        } else {
            currentPreviewPacket
        }
        dlgPreview.callAlertState = HudRepository.callState.value

        val checkedButtonId = when (currentScaleMode) {
            PreviewScaleMode.REAL_SIZE_1X -> R.id.btnDialogModeRealSize
            PreviewScaleMode.ZOOM_2X -> R.id.btnDialogModeZoom2x
            PreviewScaleMode.FIT_WIDTH -> R.id.btnDialogModeFit
        }
        dlgToggle.check(checkedButtonId)

        dialogPreviewView = dlgPreview
        dialogDimensionsView = dlgDimensions
        simulatedScreenDialog = dialog
        updateDialogDimensionLabel()

        val dialogCollectJob: Job = lifecycleScope.launch {
            repeatOnLifecycle(Lifecycle.State.STARTED) {
                launch {
                    HudRepository.latestPacket.collect { packet ->
                        if (packet != null) {
                            dlgPreview.mapPacket = packet
                        }
                    }
                }
                launch {
                    HudRepository.isNavigating.collect { navigating ->
                        if (navigating) {
                            HudRepository.latestPacket.value?.let { dlgPreview.mapPacket = it }
                        }
                    }
                }
                launch {
                    HudRepository.callState.collect { callAlert ->
                        dlgPreview.callAlertState = callAlert
                    }
                }
            }
        }

        dlgToggle.addOnButtonCheckedListener { _, checkedId, isChecked ->
            if (!isChecked) return@addOnButtonCheckedListener
            currentScaleMode = when (checkedId) {
                R.id.btnDialogModeRealSize -> PreviewScaleMode.REAL_SIZE_1X
                R.id.btnDialogModeZoom2x -> PreviewScaleMode.ZOOM_2X
                R.id.btnDialogModeFit -> PreviewScaleMode.FIT_WIDTH
                else -> PreviewScaleMode.REAL_SIZE_1X
            }
            dlgPreview.scaleMode = currentScaleMode
            updateDialogDimensionLabel()
            dlgScroll.post {
                val extraWidth = (dlgPreview.width - dlgScroll.width).coerceAtLeast(0)
                dlgScroll.scrollTo(extraWidth / 2, 0)
            }
        }

        dlgClose.setOnClickListener {
            dialog.dismiss()
        }

        dialog.setOnDismissListener {
            dialogCollectJob.cancel()
            if (simulatedScreenDialog == dialog) {
                simulatedScreenDialog = null
                dialogPreviewView = null
                dialogDimensionsView = null
            }
        }

        dialog.show()
    }

    private fun updateDialogDimensionLabel() {
        val dlgPreview = dialogPreviewView ?: return
        val dlgDimensions = dialogDimensionsView ?: return
        val (targetW, targetH) = dlgPreview.getTargetPixelDimensions()
        val modeLabel = when (currentScaleMode) {
            PreviewScaleMode.REAL_SIZE_1X -> String.format(
                Locale.US,
                "1:1 Real Size • %.1f × %.1f mm (%d × %d screen px)",
                HardwareDisplayPreviewView.PHYSICAL_WIDTH_MM,
                HardwareDisplayPreviewView.PHYSICAL_HEIGHT_MM,
                targetW,
                targetH
            )
            PreviewScaleMode.ZOOM_2X -> String.format(
                Locale.US,
                "2× Zoom • %.1f × %.1f mm (%d × %d screen px)",
                HardwareDisplayPreviewView.PHYSICAL_WIDTH_MM * 2f,
                HardwareDisplayPreviewView.PHYSICAL_HEIGHT_MM * 2f,
                targetW,
                targetH
            )
            PreviewScaleMode.FIT_WIDTH ->
                "Fit Width • 240 × 320 grid (nearest-neighbor)"
        }
        dlgDimensions.text = modeLabel
    }

    private fun updateControlReadouts() {
        val cyanPx = currentCyanThicknessPx.toInt()
        val greyPx = HardwareDisplayPreviewView.DEFAULT_GREY_LINE_PX.toInt()
        val zoom = currentMapZoom

        tvCyanThicknessValue.text = String.format(Locale.US, "%d px", cyanPx)
        tvMapZoomValue.text = String.format(Locale.US, "%.2f×", zoom)

        tvSpecsSummary.text = String.format(
            Locale.US,
            "Canvas: %d × %d px (%.1f × %.1f mm)\n" +
                "Cyan Route: %d px  |  Grey Street: %d px  |  Map Zoom: %.2f×\n" +
                "Top Banner: %d px (Turn: %d px, Label: %d px)\n" +
                "Bottom Bar: %d px (Speed/Km: %d px, Unit: %d px)",
            HardwareDisplayPreviewView.DISPLAY_WIDTH_PX,
            HardwareDisplayPreviewView.DISPLAY_HEIGHT_PX,
            HardwareDisplayPreviewView.PHYSICAL_WIDTH_MM,
            HardwareDisplayPreviewView.PHYSICAL_HEIGHT_MM,
            cyanPx,
            greyPx,
            zoom,
            HardwareDisplayPreviewView.TOP_BANNER_HEIGHT_PX.toInt(),
            HardwareDisplayPreviewView.TURN_DISTANCE_TEXT_PX.toInt(),
            HardwareDisplayPreviewView.TURN_LABEL_TEXT_PX.toInt(),
            HardwareDisplayPreviewView.BOTTOM_BAR_HEIGHT_PX.toInt(),
            HardwareDisplayPreviewView.BOTTOM_VALUE_TEXT_PX.toInt(),
            HardwareDisplayPreviewView.BOTTOM_UNIT_TEXT_PX.toInt()
        )
    }
}
