package com.example.navat

import android.Manifest
import android.annotation.SuppressLint
import android.app.Dialog
import android.content.Intent
import android.content.pm.PackageManager
import android.graphics.Color
import android.graphics.Rect
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.net.ConnectivityManager
import android.net.NetworkCapabilities
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.os.PowerManager
import android.os.SystemClock
import android.provider.Settings
import android.text.Editable
import android.text.TextWatcher
import android.util.Log
import android.util.TypedValue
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
import androidx.core.net.toUri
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
import com.example.navat.maps.OverpassRoadClient
import com.example.navat.maps.PlaceSearchResult
import com.example.navat.maps.ResolvedDestination
import android.widget.ScrollView
import com.example.navat.navigation.HudDisplayConfig
import com.example.navat.navigation.HudRepository
import com.example.navat.navigation.HybridHudPhase
import com.example.navat.navigation.StaticRouteOverviewProjector
import com.example.navat.navigation.toOsmSegments
import com.example.navat.service.NavigationForegroundService
import com.example.navat.streaming.Esp32HybridTransmitter
import com.example.navat.streaming.ScannedWifi
import com.example.navat.streaming.WifiScanResult
import com.google.android.gms.common.api.ResolvableApiException
import com.google.android.gms.location.LocationRequest
import com.google.android.gms.location.LocationServices
import com.google.android.gms.location.LocationSettingsRequest
import com.google.android.gms.location.Priority
import com.google.android.material.button.MaterialButton
import com.google.android.material.button.MaterialButtonToggleGroup
import com.google.android.material.card.MaterialCardView
import com.google.android.material.progressindicator.LinearProgressIndicator
import com.google.android.material.slider.Slider
import com.google.android.material.textfield.MaterialAutoCompleteTextView
import com.google.android.material.textfield.TextInputEditText
import com.google.android.material.textfield.TextInputLayout
import android.widget.ArrayAdapter
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.util.Locale
import java.util.concurrent.Executors

class MainActivity : AppCompatActivity() {

    companion object {
        private const val PREFS_NAME = "navat_prefs"
        private const val KEY_HOME_LAT = "home_lat"
        private const val KEY_HOME_LNG = "home_lng"
        private const val KEY_BATTERY_OPT_PROMPTED = "battery_opt_prompted"
        private const val KEY_DISPLAY_EXPANDED = "display_customization_expanded"
    }

    private lateinit var etOsmSearch: TextInputEditText
    private lateinit var btnOsmSearch: MaterialButton
    private lateinit var progressOsmSearch: LinearProgressIndicator
    private lateinit var osmSearchResultsContainer: LinearLayout

    private lateinit var etMapsLink: TextInputEditText
    private lateinit var etHomeCoords: TextInputEditText
    private lateinit var btnUseGpsHome: MaterialButton
    private lateinit var btnDownloadTrip: MaterialButton
    private lateinit var progressTripDownload: LinearProgressIndicator
    private lateinit var tvTripStatus: TextView

    private lateinit var btnPreviewJourney: MaterialButton
    private lateinit var btnToggleLiveNav: MaterialButton
    private lateinit var btnViewSimulatedScreen: MaterialButton

    private lateinit var layoutDisplayCustomizationHeader: View
    private lateinit var layoutDisplayCustomizationContent: View
    private lateinit var tvDisplayCustomizationSummary: TextView
    private lateinit var tvDisplayCustomizationToggle: TextView
    private lateinit var tvMapZoomValue: TextView
    private lateinit var tvRouteWidthValue: TextView
    private lateinit var tvArrowSizeValue: TextView
    private lateinit var sliderMapZoom: Slider
    private lateinit var sliderRouteWidth: Slider
    private lateinit var sliderArrowSize: Slider
    private lateinit var layoutRouteColorChips: LinearLayout

    private lateinit var cardBtStatusPill: MaterialCardView
    private lateinit var tvBtStatusPill: TextView

    private lateinit var tripRepository: OfflineTripRepository
    private val ioExecutor = Executors.newSingleThreadExecutor()
    private val searchExecutor = Executors.newSingleThreadExecutor()
    private val mainHandler = Handler(Looper.getMainLooper())

    private var isDownloading = false
    private var suppressSearchTextWatcher = false
    private var suppressDisplaySliderCallbacks = false
    private var isDisplayCardExpanded = true
    private var latestSearchSeq = 0
    private var pendingSearchRunnable: Runnable? = null
    private var activeTripSummary: SavedTripSummary? = null

    private var currentScaleMode: PreviewScaleMode = PreviewScaleMode.REAL_SIZE_1X
    private var currentPreviewPacket: MapPacket = MapPacket()

    private var simulatedScreenDialog: Dialog? = null
    private var dialogPreviewView: HardwareDisplayPreviewView? = null
    private var dialogDimensionsView: TextView? = null
    private var dialogStatusView: TextView? = null
    private var dialogCloseButton: MaterialButton? = null

    private var isStaticOverviewOpen = false
    private var staticOverviewTripId: Long = -1L
    private var staticOverviewPacket: MapPacket? = null
    private var staticOverviewStatusText: String? = null
    private var previewRoadsJob: Job? = null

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
    private var hasPromptedBackgroundLocationThisSession = false
    private var bgPermissionLaunchElapsedMs = 0L
    private var pendingHomeRequestId: Long = 0L
    private var passiveHomeFixMode = false
    private var pendingBtPermissionAction: (() -> Unit)? = null

    private val colorChipViews = mutableListOf<Pair<String, View>>()

    private val btPermissionLauncher = registerForActivityResult(
        ActivityResultContracts.RequestMultiplePermissions()
    ) {
        val granted = Esp32HybridTransmitter.hasBluetoothConnectPermission(this)
        val action = pendingBtPermissionAction
        pendingBtPermissionAction = null
        if (granted) {
            action?.invoke()
        } else {
            tvTripStatus.setText(R.string.bt_permission_needed)
        }
        renderHybridStatusPill()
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
            tvTripStatus.text = getString(R.string.status_missing_home)
        }
    }

    private val appSettingsLauncher = registerForActivityResult(
        ActivityResultContracts.StartActivityForResult()
    ) {
        if (hasLocationPermission()) {
            startLiveForegroundNavigation()
        }
    }

    private val backgroundLocationLauncher = registerForActivityResult(
        ActivityResultContracts.RequestPermission()
    ) { granted ->
        if (granted) {
            startLiveForegroundNavigation()
            return@registerForActivityResult
        }
        val elapsedSinceLaunch = SystemClock.elapsedRealtime() - bgPermissionLaunchElapsedMs
        if (elapsedSinceLaunch < 350L) {
            // System immediately ignored/rejected inline background request -> guide to App Settings.
            openAppPermissionSettings()
        } else if (hasLocationPermission()) {
            startLiveForegroundNavigation()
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
                ensureBackgroundLocationThenStartNav()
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
        HudRepository.loadDisplayConfig(this)
        Esp32HybridTransmitter.initConfig(this)
        Esp32HybridTransmitter.onUiSessionCreated(this)

        bindViews()
        setupRouteColorChips()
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
                        if (navigating && isStaticOverviewOpen) {
                            stopStaticOverviewPreview()
                        }
                        syncPreviewCanvasPauseState()
                    }
                }
                launch {
                    HudRepository.latestPacket.collect { packet ->
                        if (packet != null && !isStaticOverviewOpen && !isLiveEsp32StreamingActive()) {
                            applyPreviewPacket(packet)
                        }
                    }
                }
                launch {
                    HudRepository.displayConfig.collect { config ->
                        dialogPreviewView?.applyDisplayConfig(config)
                        renderDisplayCustomizationReadouts(config)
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
                    HudRepository.hybridStatus.collect {
                        renderHybridStatusPill()
                        syncPreviewCanvasPauseState()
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
        val inputs = listOf(etOsmSearch, etMapsLink, etHomeCoords)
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
        val rect = Rect()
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
        Esp32HybridTransmitter.setUiActive(this, true)
        if (isStaticOverviewOpen && simulatedScreenDialog?.isShowing == true) {
            Esp32HybridTransmitter.setStaticPreviewPacket(staticOverviewPacket)
        }
    }

    override fun onStop() {
        Esp32HybridTransmitter.setUiActive(this, false)
        super.onStop()
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        setIntent(intent)
        handleIncomingIntent(intent)
    }

    private fun bindViews() {
        etOsmSearch = findViewById(R.id.etOsmSearch)
        btnOsmSearch = findViewById(R.id.btnOsmSearch)
        progressOsmSearch = findViewById(R.id.progressOsmSearch)
        osmSearchResultsContainer = findViewById(R.id.osmSearchResultsContainer)

        etMapsLink = findViewById(R.id.etMapsLink)
        etHomeCoords = findViewById(R.id.etHomeCoords)
        btnUseGpsHome = findViewById(R.id.btnUseGpsHome)
        btnDownloadTrip = findViewById(R.id.btnDownloadTrip)
        progressTripDownload = findViewById(R.id.progressTripDownload)
        tvTripStatus = findViewById(R.id.tvTripStatus)

        btnPreviewJourney = findViewById(R.id.btnPreviewJourney)
        btnToggleLiveNav = findViewById(R.id.btnToggleLiveNav)
        btnViewSimulatedScreen = findViewById(R.id.btnViewSimulatedScreen)

        layoutDisplayCustomizationHeader = findViewById(R.id.layoutDisplayCustomizationHeader)
        layoutDisplayCustomizationContent = findViewById(R.id.layoutDisplayCustomizationContent)
        tvDisplayCustomizationSummary = findViewById(R.id.tvDisplayCustomizationSummary)
        tvDisplayCustomizationToggle = findViewById(R.id.tvDisplayCustomizationToggle)
        tvMapZoomValue = findViewById(R.id.tvMapZoomValue)
        tvRouteWidthValue = findViewById(R.id.tvRouteWidthValue)
        tvArrowSizeValue = findViewById(R.id.tvArrowSizeValue)
        sliderMapZoom = findViewById(R.id.sliderMapZoom)
        sliderRouteWidth = findViewById(R.id.sliderRouteWidth)
        sliderArrowSize = findViewById(R.id.sliderArrowSize)
        layoutRouteColorChips = findViewById(R.id.layoutRouteColorChips)

        cardBtStatusPill = findViewById(R.id.cardBtStatusPill)
        tvBtStatusPill = findViewById(R.id.tvBtStatusPill)
    }

    private fun setupRouteColorChips() {
        layoutRouteColorChips.removeAllViews()
        colorChipViews.clear()

        val density = resources.displayMetrics.density
        val sizePx = (36f * density).toInt()
        val marginEndPx = (12f * density).toInt()

        for (preset in HudRepository.ROUTE_COLOR_PRESETS) {
            val chip = View(this).apply {
                layoutParams = LinearLayout.LayoutParams(sizePx, sizePx).apply {
                    marginEnd = marginEndPx
                }
                contentDescription = preset.name
                isClickable = true
                isFocusable = true
                setOnClickListener {
                    val updated = HudRepository.displayConfig.value.copy(routeColorHex = preset.hex)
                    onDisplayCustomizationChanged(updated, reprojectPreview = false)
                }
            }
            layoutRouteColorChips.addView(chip)
            colorChipViews += preset.hex to chip
        }
    }

    private fun updateColorChipDrawables(selectedHex: String) {
        val density = resources.displayMetrics.density
        val selectedStrokePx = (3f * density).toInt().coerceAtLeast(3)
        val idleStrokePx = (1.5f * density).toInt().coerceAtLeast(1)

        for ((hex, chip) in colorChipViews) {
            val isSelected = hex.equals(selectedHex, ignoreCase = true)
            val fillColor = HudRepository.ROUTE_COLOR_PRESETS
                .firstOrNull { it.hex == hex }
                ?.colorInt()
                ?: Color.CYAN
            val drawable = GradientDrawable().apply {
                shape = GradientDrawable.OVAL
                setColor(fillColor)
                setStroke(
                    if (isSelected) selectedStrokePx else idleStrokePx,
                    if (isSelected) Color.WHITE else Color.DKGRAY
                )
            }
            chip.background = drawable
            chip.scaleX = if (isSelected) 1.15f else 1.0f
            chip.scaleY = if (isSelected) 1.15f else 1.0f
        }
    }

    private fun setupInitialState() {
        currentScaleMode = PreviewScaleMode.REAL_SIZE_1X

        val prefs = getSharedPreferences(PREFS_NAME, MODE_PRIVATE)
        isDisplayCardExpanded = prefs.getBoolean(KEY_DISPLAY_EXPANDED, true)
        applyDisplayExpansionUi()

        val savedConfig = HudRepository.loadDisplayConfig(this)
        suppressDisplaySliderCallbacks = true
        sliderMapZoom.value = savedConfig.mapZoom.coerceIn(0.5f, 2.5f)
        sliderRouteWidth.value = savedConfig.routeLineWidthPx.coerceIn(2f, 20f)
        sliderArrowSize.value = savedConfig.arrowScale.coerceIn(0.6f, 2.0f)
        suppressDisplaySliderCallbacks = false
        renderDisplayCustomizationReadouts(savedConfig)

        val activePacket = if (HudRepository.isNavigating.value) {
            HudRepository.latestPacket.value
        } else {
            null
        }
        applyPreviewPacket(activePacket ?: MapPacket())
        renderHybridStatusPill()
        updateLiveNavButtonState(HudRepository.isNavigating.value)
    }

    private fun setupListeners() {
        btnUseGpsHome.setOnClickListener {
            pendingDownloadAfterGps = null
            pendingDestinationAfterGps = null
            requestOrReadGpsHome()
        }

        btnDownloadTrip.setOnClickListener {
            val sharedText = etMapsLink.text?.toString().orEmpty().trim()
            if (sharedText.isNotEmpty()) {
                startOneWayRouteDownload(sharedText, subject = null)
            } else {
                val searchQuery = etOsmSearch.text?.toString().orEmpty().trim()
                if (searchQuery.length >= 2) {
                    triggerOsmSearch(searchQuery)
                } else {
                    tvTripStatus.text = getString(R.string.status_no_trip_saved)
                }
            }
        }

        btnPreviewJourney.setOnClickListener {
            openStaticRouteOverview()
        }

        btnToggleLiveNav.setOnClickListener {
            if (HudRepository.isNavigating.value) {
                startService(NavigationForegroundService.stopIntent(this))
                updateLiveNavButtonState(isRunning = false)
            } else {
                stopStaticOverviewPreview()
                requestPermissionsAndStartLiveNav()
            }
        }

        btnViewSimulatedScreen.setOnClickListener {
            showSimulatedScreenDialog(isStaticOverviewPreview = false)
        }

        layoutDisplayCustomizationHeader.setOnClickListener {
            isDisplayCardExpanded = !isDisplayCardExpanded
            getSharedPreferences(PREFS_NAME, MODE_PRIVATE).edit {
                putBoolean(KEY_DISPLAY_EXPANDED, isDisplayCardExpanded)
            }
            applyDisplayExpansionUi()
        }

        sliderMapZoom.addOnChangeListener { _, value, _ ->
            if (suppressDisplaySliderCallbacks) return@addOnChangeListener
            val updated = HudRepository.displayConfig.value.copy(mapZoom = value)
            onDisplayCustomizationChanged(updated, reprojectPreview = true)
        }

        sliderRouteWidth.addOnChangeListener { _, value, _ ->
            if (suppressDisplaySliderCallbacks) return@addOnChangeListener
            val updated = HudRepository.displayConfig.value.copy(routeLineWidthPx = value)
            onDisplayCustomizationChanged(updated, reprojectPreview = false)
        }

        sliderArrowSize.addOnChangeListener { _, value, _ ->
            if (suppressDisplaySliderCallbacks) return@addOnChangeListener
            val updated = HudRepository.displayConfig.value.copy(arrowScale = value)
            onDisplayCustomizationChanged(updated, reprojectPreview = false)
        }

        cardBtStatusPill.setOnClickListener {
            ensureBtPermissionsThen {
                showHudSetupDialog()
            }
        }

        setupOsmSearchBar()
    }

    private fun applyDisplayExpansionUi() {
        layoutDisplayCustomizationContent.visibility =
            if (isDisplayCardExpanded) View.VISIBLE else View.GONE
        tvDisplayCustomizationToggle.text = if (isDisplayCardExpanded) "Hide" else "Edit"
    }

    private fun onDisplayCustomizationChanged(
        newConfig: HudDisplayConfig,
        reprojectPreview: Boolean
    ) {
        val saved = HudRepository.saveDisplayConfig(this, newConfig)
        dialogPreviewView?.applyDisplayConfig(saved)
        renderDisplayCustomizationReadouts(saved)

        if (HudRepository.isNavigating.value) return

        if (isStaticOverviewOpen) {
            staticOverviewPacket?.let { overviewPkt ->
                Esp32HybridTransmitter.setStaticPreviewPacket(overviewPkt)
            }
            return
        }

        if (!reprojectPreview) {
            Esp32HybridTransmitter.sendHudFrame(currentPreviewPacket)
            return
        }

        val summary = activeTripSummary
        if (summary != null) {
            val tripId = summary.tripId
            val targetZoom = saved.mapZoom
            ioExecutor.execute {
                val packet = tripRepository.buildOfflinePreviewPacket(
                    tripId = tripId,
                    mapZoom = targetZoom
                )
                if (packet != null) {
                    runOnUiThread {
                        if (!HudRepository.isNavigating.value && !isStaticOverviewOpen) {
                            applyPreviewPacket(packet)
                            Esp32HybridTransmitter.sendHudFrame(packet)
                        }
                    }
                }
            }
        }
    }

    private fun renderDisplayCustomizationReadouts(config: HudDisplayConfig) {
        tvMapZoomValue.text = String.format(Locale.US, "%.2f×", config.mapZoom)
        tvRouteWidthValue.text = String.format(Locale.US, "%d px", config.routeLineWidthPx.toInt())
        tvArrowSizeValue.text = String.format(Locale.US, "%.1f×", config.arrowScale)

        val colorName = HudRepository.ROUTE_COLOR_PRESETS
            .firstOrNull { it.hex.equals(config.routeColorHex, ignoreCase = true) }
            ?.name ?: "Cyan"

        tvDisplayCustomizationSummary.text = String.format(
            Locale.US,
            "Zoom %.2f× • Line %d px • Arrow %.1f× • %s",
            config.mapZoom,
            config.routeLineWidthPx.toInt(),
            config.arrowScale,
            colorName
        )
        updateColorChipDrawables(config.routeColorHex)
    }

    private fun openStaticRouteOverview() {
        val summary = activeTripSummary ?: return
        stopStaticOverviewPreview()

        ensureBtPermissionsThen {
            Esp32HybridTransmitter.ensureConnectedIfConfigured(this)
        }

        previewRoadsJob = lifecycleScope.launch {
            val loaded = withContext(Dispatchers.IO) {
                tripRepository.loadTripLegForNavigation(summary.tripId, TripLeg.OUTBOUND)
            } ?: return@launch

            val totalDistanceM = loaded.distanceMeters.takeIf { it > 0.0 } ?: summary.distanceMeters
            val totalDurationS = loaded.durationSeconds.takeIf { it > 0.0 } ?: summary.durationSeconds
            val bbox = StaticRouteOverviewProjector.computePaddedBoundingBox(
                primaryPolyline = loaded.polyline,
                alternativePolylines = loaded.alternativePolylines
            )
            val bboxLabel = bbox?.let {
                OverpassRoadClient.formatBboxCoordinatesOrEmpty(it.minLat, it.minLng, it.maxLat, it.maxLng)
            }.orEmpty().ifBlank { "none" }
            val cachedPolylines = withContext(Dispatchers.IO) {
                tripRepository.loadCachedSurroundingPolylines(summary.tripId, bbox)
            }

            if (cachedPolylines.isNotEmpty()) {
                val cachedSegs = cachedPolylines.toOsmSegments()
                val cachedPacket = StaticRouteOverviewProjector.project(
                    primaryPolyline = loaded.polyline,
                    alternativePolylines = loaded.alternativePolylines,
                    surroundingRoads = cachedSegs,
                    destinationName = loaded.destinationName,
                    totalDistanceMeters = totalDistanceM,
                    totalDurationSeconds = totalDurationS
                ) ?: return@launch

                if (isFinishing || isDestroyed) return@launch

                val loadedSegs = cachedPacket.backgroundStreetLines.size
                Log.i(
                    OverpassRoadClient.LOG_TAG,
                    "bbox=$bboxLabel fromCache=true httpCode=0 rawElements=${cachedSegs.size} parsedWays=${cachedPolylines.size} finalSegments=$loadedSegs remark=none"
                )

                isStaticOverviewOpen = true
                staticOverviewTripId = summary.tripId
                staticOverviewPacket = cachedPacket
                staticOverviewStatusText = if (loadedSegs > 0) {
                    "Surrounding roads cached ($loadedSegs segs)"
                } else {
                    "Route preview ready (cached)"
                }

                applyPreviewPacket(cachedPacket)
                Esp32HybridTransmitter.setStaticPreviewPacket(cachedPacket)
                showSimulatedScreenDialog(isStaticOverviewPreview = true)
                return@launch
            }

            val initialPacket = StaticRouteOverviewProjector.project(
                primaryPolyline = loaded.polyline,
                alternativePolylines = loaded.alternativePolylines,
                surroundingRoads = emptyList(),
                destinationName = loaded.destinationName,
                totalDistanceMeters = totalDistanceM,
                totalDurationSeconds = totalDurationS
            ) ?: return@launch

            if (isFinishing || isDestroyed) return@launch

            isStaticOverviewOpen = true
            staticOverviewTripId = summary.tripId
            staticOverviewPacket = initialPacket

            val online = isNetworkOnline()
            staticOverviewStatusText = if (online) {
                "Fetching surrounding roads..."
            } else {
                "Offline — showing route only"
            }

            applyPreviewPacket(initialPacket)
            Esp32HybridTransmitter.setStaticPreviewPacket(initialPacket)
            showSimulatedScreenDialog(isStaticOverviewPreview = true)

            if (!online || bbox == null) {
                if (bbox == null) {
                    Log.w(
                        OverpassRoadClient.LOG_TAG,
                        "bbox=$bboxLabel fromCache=false httpCode=0 rawElements=0 parsedWays=0 finalSegments=0 remark=\"invalid_route_bounds\""
                    )
                    staticOverviewStatusText = "Invalid route bounds — showing route only"
                    updateDialogStatusText()
                }
                return@launch
            }

            var fetchErrorSummary: String? = null
            val majorPolylines = try {
                OverpassRoadClient.fetchMajorRoadPolylinesInBoundingBoxSuspend(
                    minLat = bbox.minLat,
                    minLng = bbox.minLng,
                    maxLat = bbox.maxLat,
                    maxLng = bbox.maxLng
                )
            } catch (ce: CancellationException) {
                throw ce
            } catch (e: Exception) {
                fetchErrorSummary = e.message?.takeIf { it.isNotBlank() }
                    ?: e.javaClass.simpleName
                null
            }

            if (!majorPolylines.isNullOrEmpty()) {
                withContext(NonCancellable + Dispatchers.IO) {
                    tripRepository.saveCachedSurroundingPolylines(summary.tripId, bbox, majorPolylines)
                }
            }

            if (!isStaticOverviewOpen || staticOverviewTripId != summary.tripId) {
                return@launch
            }

            if (majorPolylines == null) {
                staticOverviewStatusText = fetchErrorSummary ?: "Overpass unavailable"
                updateDialogStatusText()
                return@launch
            }

            if (majorPolylines.isEmpty()) {
                staticOverviewStatusText = "No surrounding roads in bounds — showing route only"
                updateDialogStatusText()
                return@launch
            }

            val fullSegs = majorPolylines.toOsmSegments()
            val enrichedPacket = StaticRouteOverviewProjector.project(
                primaryPolyline = loaded.polyline,
                alternativePolylines = loaded.alternativePolylines,
                surroundingRoads = fullSegs,
                destinationName = loaded.destinationName,
                totalDistanceMeters = totalDistanceM,
                totalDurationSeconds = totalDurationS
            ) ?: return@launch

            if (!isStaticOverviewOpen || staticOverviewTripId != summary.tripId) {
                return@launch
            }

            staticOverviewPacket = enrichedPacket
            val loadedSegs = enrichedPacket.backgroundStreetLines.size
            Log.i(
                OverpassRoadClient.LOG_TAG,
                "bbox=$bboxLabel fromCache=false storedWays=${majorPolylines.size} storedSegments=${fullSegs.size} overviewCapSegments=$loadedSegs"
            )
            staticOverviewStatusText = if (loadedSegs > 0) {
                "Surrounding roads loaded ($loadedSegs segs)"
            } else {
                "No surrounding roads in viewport — showing route only"
            }
            applyPreviewPacket(enrichedPacket)
            Esp32HybridTransmitter.setStaticPreviewPacket(enrichedPacket)
            updateDialogStatusText()
        }
    }

    private fun stopStaticOverviewPreview() {
        previewRoadsJob?.cancel()
        previewRoadsJob = null
        isStaticOverviewOpen = false
        staticOverviewTripId = -1L
        staticOverviewPacket = null
        staticOverviewStatusText = null
        Esp32HybridTransmitter.setStaticPreviewPacket(null)
        dialogCloseButton?.setText(R.string.btn_close_simulated_screen)
        updateDialogStatusText()
    }

    private fun isNetworkOnline(): Boolean {
        val cm = getSystemService(CONNECTIVITY_SERVICE) as? ConnectivityManager ?: return false
        val network = cm.activeNetwork ?: return false
        val caps = cm.getNetworkCapabilities(network) ?: return false
        return caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET) &&
            caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_VALIDATED)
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
                val typedValue = TypedValue()
                theme.resolveAttribute(android.R.attr.selectableItemBackground, typedValue, true)
                setBackgroundResource(typedValue.resourceId)
            }

            val titleView = TextView(this).apply {
                text = result.title
                textSize = 14f
                setTypeface(typeface, Typeface.BOLD)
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
                    setBackgroundColor(Color.GRAY)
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

    private fun renderHybridStatusPill() {
        val status = Esp32HybridTransmitter.getStatus()
        val hasPerm = Esp32HybridTransmitter.hasBluetoothConnectPermission(this)
        tvBtStatusPill.text = Esp32HybridTransmitter.buildStatusPillText(status, hasPerm)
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

    private fun showHudSetupDialog() {
        val dialogView = layoutInflater.inflate(R.layout.dialog_hud_setup, null)
        val tvStatus = dialogView.findViewById<TextView>(R.id.tvHudDialogStatus)
        val tilSsid = dialogView.findViewById<TextInputLayout>(R.id.tilHotspotSsid)
        val etSsid = dialogView.findViewById<TextInputEditText>(R.id.etHotspotSsid)
        val btnScanWifi = dialogView.findViewById<MaterialButton>(R.id.btnScanWifi)
        val layoutScanProgress = dialogView.findViewById<View>(R.id.layoutScanProgress)
        val tvScanEmptyHint = dialogView.findViewById<TextView>(R.id.tvScanEmptyHint)
        val cardScannedWifiList = dialogView.findViewById<MaterialCardView>(R.id.cardScannedWifiList)
        val svScannedWifiList = dialogView.findViewById<ScrollView>(R.id.svScannedWifiList)
        val llScannedWifiContainer = dialogView.findViewById<LinearLayout>(R.id.llScannedWifiContainer)
        val etPassword = dialogView.findViewById<TextInputEditText>(R.id.etHotspotPassword)
        val actvBtDevice = dialogView.findViewById<MaterialAutoCompleteTextView>(R.id.actvBtDevice)

        val status = Esp32HybridTransmitter.getStatus()
        val hasPerm = Esp32HybridTransmitter.hasBluetoothConnectPermission(this)
        tvStatus.text = Esp32HybridTransmitter.buildStatusPillText(status, hasPerm)

        etSsid.setText(Esp32HybridTransmitter.getHotspotSsid(this))
        etPassword.setText(Esp32HybridTransmitter.getHotspotPassword(this))

        val paired = Esp32HybridTransmitter.getPairedDevices(this)
        var pickedName = Esp32HybridTransmitter.getSelectedDeviceName(this)
        var pickedAddress = Esp32HybridTransmitter.getSelectedDeviceAddress(this)

        if (paired.isNotEmpty()) {
            val labels = paired.map { "${it.name} (${it.address})" }
            actvBtDevice.setAdapter(
                ArrayAdapter(this, android.R.layout.simple_list_item_1, labels)
            )
            var selectedIdx = paired.indexOfFirst {
                (pickedAddress.isNotEmpty() &&
                    it.address.equals(pickedAddress, ignoreCase = true)) ||
                    it.name.equals(pickedName, ignoreCase = true)
            }
            if (selectedIdx < 0) selectedIdx = 0
            pickedName = paired[selectedIdx].name
            pickedAddress = paired[selectedIdx].address
            actvBtDevice.setText(labels[selectedIdx], false)
            actvBtDevice.setOnItemClickListener { _, _, position, _ ->
                pickedName = paired[position].name
                pickedAddress = paired[position].address
            }
        } else {
            val fallbackLabel = "$pickedName (pair in Bluetooth Settings)"
            actvBtDevice.setAdapter(
                ArrayAdapter(this, android.R.layout.simple_list_item_1, listOf(fallbackLabel))
            )
            actvBtDevice.setText(fallbackLabel, false)
        }

        val builder = AlertDialog.Builder(this)
            .setTitle(R.string.hud_dialog_title)
            .setView(dialogView)
            .setPositiveButton(R.string.btn_connect_hud, null)
            .setNegativeButton(android.R.string.cancel, null)

        val showDisconnect = status.phase == HybridHudPhase.HOTSPOT_UDP_ONLY ||
            status.phase == HybridHudPhase.BT_HANDSHAKE ||
            status.phase == HybridHudPhase.JOINING_HOTSPOT
        if (showDisconnect) {
            builder.setNeutralButton(R.string.btn_disconnect_hud) { _, _ ->
                Esp32HybridTransmitter.disconnect()
                renderHybridStatusPill()
            }
        }

        val dialog = builder.create()
        var activeScanJob: Job? = null
        var dialogStatusJob: Job? = null
        var didConnect = false

        fun renderScannedNetworks(networks: List<ScannedWifi>) {
            llScannedWifiContainer.removeAllViews()
            if (networks.isEmpty()) {
                cardScannedWifiList.visibility = View.GONE
                tvScanEmptyHint.setText(R.string.hud_scan_empty_hint)
                tvScanEmptyHint.visibility = View.VISIBLE
                return
            }

            tvScanEmptyHint.visibility = View.GONE
            cardScannedWifiList.visibility = View.VISIBLE

            val density = resources.displayMetrics.density
            val maxListHeightPx = (168f * density).toInt()
            val lp = svScannedWifiList.layoutParams
            lp.height = if (networks.size > 3) maxListHeightPx else ViewGroup.LayoutParams.WRAP_CONTENT
            svScannedWifiList.layoutParams = lp

            val padH = (12f * density).toInt()
            val padV = (10f * density).toInt()

            networks.forEachIndexed { index, network ->
                val row = LinearLayout(this).apply {
                    orientation = LinearLayout.HORIZONTAL
                    gravity = android.view.Gravity.CENTER_VERTICAL
                    setPadding(padH, padV, padH, padV)
                    isClickable = true
                    isFocusable = true
                    val typedValue = TypedValue()
                    theme.resolveAttribute(android.R.attr.selectableItemBackground, typedValue, true)
                    setBackgroundResource(typedValue.resourceId)
                }

                val ssidView = TextView(this).apply {
                    layoutParams = LinearLayout.LayoutParams(
                        0,
                        LinearLayout.LayoutParams.WRAP_CONTENT,
                        1f
                    )
                    text = network.ssid
                    textSize = 14f
                    setTypeface(typeface, Typeface.BOLD)
                    maxLines = 1
                    ellipsize = android.text.TextUtils.TruncateAt.END
                }

                val rssiView = TextView(this).apply {
                    layoutParams = LinearLayout.LayoutParams(
                        LinearLayout.LayoutParams.WRAP_CONTENT,
                        LinearLayout.LayoutParams.WRAP_CONTENT
                    ).apply {
                        marginStart = (8f * density).toInt()
                    }
                    text = String.format(Locale.US, "%d dBm", network.rssi)
                    textSize = 12f
                    alpha = 0.75f
                }

                row.addView(ssidView)
                row.addView(rssiView)

                row.setOnClickListener {
                    etSsid.setText(network.ssid)
                    etSsid.setSelection(network.ssid.length)
                    tilSsid.error = null
                    if (etPassword.text.isNullOrEmpty()) {
                        etPassword.requestFocus()
                        etPassword.post {
                            val imm = getSystemService(INPUT_METHOD_SERVICE) as? InputMethodManager
                            imm?.showSoftInput(etPassword, 0)
                        }
                    }
                }

                llScannedWifiContainer.addView(row)

                if (index < networks.lastIndex) {
                    val divider = View(this).apply {
                        layoutParams = LinearLayout.LayoutParams(
                            LinearLayout.LayoutParams.MATCH_PARENT,
                            1
                        )
                        alpha = 0.15f
                        setBackgroundColor(Color.GRAY)
                    }
                    llScannedWifiContainer.addView(divider)
                }
            }
        }

        btnScanWifi.setOnClickListener {
            btnScanWifi.isEnabled = false
            layoutScanProgress.visibility = View.VISIBLE
            tvScanEmptyHint.visibility = View.GONE
            cardScannedWifiList.visibility = View.GONE
            llScannedWifiContainer.removeAllViews()

            activeScanJob?.cancel()
            activeScanJob = lifecycleScope.launch {
                val result = Esp32HybridTransmitter.scanWifiNetworks(
                    context = this@MainActivity,
                    deviceName = pickedName,
                    deviceAddress = pickedAddress
                )
                if (!dialog.isShowing) return@launch
                btnScanWifi.isEnabled = true
                layoutScanProgress.visibility = View.GONE
                when (result) {
                    is WifiScanResult.Success -> renderScannedNetworks(result.networks)
                    is WifiScanResult.Failure -> {
                        cardScannedWifiList.visibility = View.GONE
                        tvScanEmptyHint.text = result.message
                        tvScanEmptyHint.visibility = View.VISIBLE
                    }
                }
            }
        }

        dialog.setOnShowListener {
            dialogStatusJob = lifecycleScope.launch {
                repeatOnLifecycle(Lifecycle.State.STARTED) {
                    HudRepository.hybridStatus.collect { liveStatus ->
                        val perm = Esp32HybridTransmitter.hasBluetoothConnectPermission(
                            this@MainActivity
                        )
                        tvStatus.text = Esp32HybridTransmitter.buildStatusPillText(liveStatus, perm)
                    }
                }
            }
            dialog.getButton(AlertDialog.BUTTON_POSITIVE).setOnClickListener {
                val ssid = etSsid.text?.toString().orEmpty().trim()
                if (ssid.isEmpty()) {
                    tilSsid.error = "Enter your phone's Hotspot Name (SSID)"
                    return@setOnClickListener
                }
                tilSsid.error = null
                didConnect = true
                activeScanJob?.cancel()
                val password = etPassword.text?.toString().orEmpty()
                Esp32HybridTransmitter.saveConfigAndConnect(
                    context = this,
                    ssid = ssid,
                    password = password,
                    deviceName = pickedName,
                    deviceAddress = pickedAddress
                )
                renderHybridStatusPill()
                dialog.dismiss()
            }
        }

        dialog.setOnDismissListener {
            activeScanJob?.cancel()
            dialogStatusJob?.cancel()
            if (!didConnect) {
                Esp32HybridTransmitter.closeIdleScanSocket()
            }
        }
        dialog.show()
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
            ensureBackgroundLocationThenStartNav()
        }
    }

    private fun hasBackgroundLocationPermission(): Boolean {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.Q) return true
        return ContextCompat.checkSelfPermission(
            this,
            Manifest.permission.ACCESS_BACKGROUND_LOCATION
        ) == PackageManager.PERMISSION_GRANTED
    }

    private fun ensureBackgroundLocationThenStartNav() {
        if (hasBackgroundLocationPermission() || hasPromptedBackgroundLocationThisSession) {
            startLiveForegroundNavigation()
            return
        }
        hasPromptedBackgroundLocationThisSession = true
        AlertDialog.Builder(this)
            .setTitle(R.string.bg_location_dialog_title)
            .setMessage(R.string.bg_location_dialog_message)
            .setPositiveButton(R.string.bg_location_btn_allow) { _, _ ->
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                    bgPermissionLaunchElapsedMs = SystemClock.elapsedRealtime()
                    backgroundLocationLauncher.launch(Manifest.permission.ACCESS_BACKGROUND_LOCATION)
                } else {
                    startLiveForegroundNavigation()
                }
            }
            .setNeutralButton(R.string.bg_location_btn_settings) { _, _ ->
                openAppPermissionSettings()
            }
            .setNegativeButton(android.R.string.cancel) { _, _ ->
                startLiveForegroundNavigation()
            }
            .show()
    }

    private fun openAppPermissionSettings() {
        val intent = Intent(
            Settings.ACTION_APPLICATION_DETAILS_SETTINGS,
            "package:$packageName".toUri()
        )
        runCatching {
            appSettingsLauncher.launch(intent)
        }.onFailure {
            startLiveForegroundNavigation()
        }
    }

    private fun startLiveForegroundNavigation() {
        val summary = activeTripSummary ?: return
        ContextCompat.startForegroundService(
            this,
            NavigationForegroundService.startIntent(this, summary.tripId, TripLeg.OUTBOUND)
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
                    "package:$packageName".toUri()
                )
            )
        }
    }

    private fun updateLiveNavButtonState(isRunning: Boolean) {
        btnToggleLiveNav.setText(
            if (isRunning) R.string.btn_stop_navigation else R.string.btn_start_navigation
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
                if (latest != null && !HudRepository.isNavigating.value && !isStaticOverviewOpen) {
                    ioExecutor.execute {
                        val packet = tripRepository.buildOfflinePreviewPacket(
                            tripId = latest.tripId,
                            mapZoom = HudRepository.displayConfig.value.mapZoom
                        )
                        if (packet != null) {
                            runOnUiThread {
                                if (!HudRepository.isNavigating.value && !isStaticOverviewOpen) {
                                    applyPreviewPacket(packet)
                                }
                            }
                        }
                    }
                }
            }
        }
    }

    private fun handleIncomingIntent(incoming: Intent?) {
        if (incoming?.action != Intent.ACTION_SEND) return
        val sharedText = incoming.getStringExtra(Intent.EXTRA_TEXT) ?: return
        val subject = incoming.getStringExtra(Intent.EXTRA_SUBJECT)

        etMapsLink.setText(sharedText)
        startOneWayRouteDownload(sharedText, subject)
    }

    private fun startOneWayRouteDownload(sharedText: String, subject: String?) {
        if (isDownloading) return
        if (sharedText.isBlank()) {
            tvTripStatus.setText(R.string.status_no_trip_saved)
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
     * Unified destination entry point for both the OpenStreetMap search bar
     * and Google Maps link / Share -> NavAT intents. Downloads a single fast one-way route.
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
                val summary = tripRepository.downloadAndSaveOneWayRoute(
                    home = homePoint,
                    destination = resolved
                ) { statusMsg ->
                    runOnUiThread { tvTripStatus.text = statusMsg }
                }

                val routePreviewPacket = tripRepository.buildOfflinePreviewPacket(
                    tripId = summary.tripId,
                    mapZoom = HudRepository.displayConfig.value.mapZoom
                )

                runOnUiThread {
                    activeTripSummary = summary
                    updateSavedTripUi(summary)
                    if (routePreviewPacket != null && !isStaticOverviewOpen) {
                        applyPreviewPacket(routePreviewPacket)
                    }
                    if (HudRepository.isNavigating.value) {
                        ContextCompat.startForegroundService(
                            this,
                            NavigationForegroundService.startIntent(
                                this,
                                summary.tripId,
                                TripLeg.OUTBOUND
                            )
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

    private fun updateSavedTripUi(summary: SavedTripSummary?) {
        val hasTrip = summary != null
        btnPreviewJourney.isEnabled = hasTrip
        btnToggleLiveNav.isEnabled = hasTrip || HudRepository.isNavigating.value
        if (HudRepository.isNavigating.value) return

        if (summary != null) {
            val distLabel = OfflineTripRepository.formatDistanceLabel(summary.distanceMeters)
            val etaLabel = OfflineTripRepository.formatDurationLabel(
                summary.durationSeconds,
                summary.distanceMeters
            )
            tvTripStatus.text = String.format(
                Locale.US,
                "Route ready: %s • %s • ~%s",
                summary.destinationName,
                distLabel,
                etaLabel
            )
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
                        val intentSenderRequest =
                            IntentSenderRequest.Builder(exception.resolution).build()
                        locationSettingsLauncher.launch(intentSenderRequest)
                    }.onFailure {
                        requestHomeFixFromService(autoResumePendingDownload)
                    }
                } else {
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
            tvTripStatus.text =
                String.format(Locale.US, "Start set from GPS: %s", formatGeoPoint(point))
        }

        if (autoResumePendingDownload) {
            val pendingLink = pendingDownloadAfterGps
            pendingDownloadAfterGps = null
            if (pendingLink != null) {
                startOneWayRouteDownload(pendingLink.first, pendingLink.second)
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
        val coarse =
            ContextCompat.checkSelfPermission(this, Manifest.permission.ACCESS_COARSE_LOCATION)
        return fine == PackageManager.PERMISSION_GRANTED ||
            coarse == PackageManager.PERMISSION_GRANTED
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

    override fun onDestroy() {
        super.onDestroy()
        stopStaticOverviewPreview()
        if (!isChangingConfigurations) {
            Esp32HybridTransmitter.onUiSessionDestroyed()
        }
        simulatedScreenDialog?.dismiss()
        simulatedScreenDialog = null
        dialogPreviewView = null
        dialogDimensionsView = null
        dialogStatusView = null
        dialogCloseButton = null
        pendingSearchRunnable?.let { mainHandler.removeCallbacks(it) }
        pendingHomeRequestId = 0L
        ioExecutor.shutdownNow()
        searchExecutor.shutdownNow()
    }

    private fun isLiveEsp32StreamingActive(): Boolean =
        HudRepository.isNavigating.value &&
            HudRepository.hybridStatus.value.phase == HybridHudPhase.HOTSPOT_UDP_ONLY &&
            !HudRepository.hybridStatus.value.esp32Ip.isNullOrBlank()

    private fun syncPreviewCanvasPauseState() {
        dialogPreviewView?.isPausedForEsp32Stream = isLiveEsp32StreamingActive() && !isStaticOverviewOpen
    }

    private fun applyPreviewPacket(packet: MapPacket) {
        currentPreviewPacket = packet
        if (!HudRepository.isNavigating.value && HudRepository.latestPacket.value !== packet) {
            HudRepository.latestPacket.value = packet
        }
        dialogPreviewView?.mapPacket = packet
    }

    private fun updateDialogStatusText() {
        val statusView = dialogStatusView ?: return
        val status = staticOverviewStatusText
        if (isStaticOverviewOpen && !status.isNullOrBlank()) {
            statusView.text = status
            statusView.visibility = View.VISIBLE
        } else {
            statusView.text = ""
            statusView.visibility = View.GONE
        }
    }

    private fun showSimulatedScreenDialog(isStaticOverviewPreview: Boolean) {
        val existing = simulatedScreenDialog
        if (existing != null && existing.isShowing) {
            dialogCloseButton?.setText(
                if (isStaticOverviewPreview || isStaticOverviewOpen) {
                    R.string.btn_close_stop_preview
                } else {
                    R.string.btn_close_simulated_screen
                }
            )
            dialogPreviewView?.applyDisplayConfig(HudRepository.displayConfig.value)
            dialogPreviewView?.mapPacket = if (isStaticOverviewOpen) {
                staticOverviewPacket ?: currentPreviewPacket
            } else {
                HudRepository.latestPacket.value ?: currentPreviewPacket
            }
            updateDialogStatusText()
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
        val dlgStatus = dialog.findViewById<TextView>(R.id.tvDialogPreviewStatus)
        val dlgClose = dialog.findViewById<MaterialButton>(R.id.btnCloseSimulatedScreen)

        dlgPreview.scaleMode = currentScaleMode
        dlgPreview.applyDisplayConfig(HudRepository.displayConfig.value)
        dlgPreview.mapPacket = when {
            isStaticOverviewOpen -> staticOverviewPacket ?: currentPreviewPacket
            HudRepository.isNavigating.value -> HudRepository.latestPacket.value ?: currentPreviewPacket
            else -> currentPreviewPacket
        }
        dlgPreview.callAlertState = HudRepository.callState.value

        dlgClose.setText(
            if (isStaticOverviewPreview || isStaticOverviewOpen) {
                R.string.btn_close_stop_preview
            } else {
                R.string.btn_close_simulated_screen
            }
        )

        val checkedButtonId = when (currentScaleMode) {
            PreviewScaleMode.REAL_SIZE_1X -> R.id.btnDialogModeRealSize
            PreviewScaleMode.ZOOM_2X -> R.id.btnDialogModeZoom2x
            PreviewScaleMode.FIT_WIDTH -> R.id.btnDialogModeFit
        }
        dlgToggle.check(checkedButtonId)

        dialogPreviewView = dlgPreview
        dialogDimensionsView = dlgDimensions
        dialogStatusView = dlgStatus
        dialogCloseButton = dlgClose
        simulatedScreenDialog = dialog
        updateDialogDimensionLabel()
        updateDialogStatusText()

        val dialogCollectJob: Job = lifecycleScope.launch {
            repeatOnLifecycle(Lifecycle.State.STARTED) {
                launch {
                    HudRepository.latestPacket.collect { packet ->
                        if (packet != null && !isStaticOverviewOpen && !isLiveEsp32StreamingActive()) {
                            dlgPreview.isPausedForEsp32Stream = false
                            dlgPreview.mapPacket = packet
                        }
                    }
                }
                launch {
                    HudRepository.displayConfig.collect { config ->
                        dlgPreview.applyDisplayConfig(config)
                    }
                }
                launch {
                    HudRepository.isNavigating.collect { navigating ->
                        syncPreviewCanvasPauseState()
                        if (navigating && !isStaticOverviewOpen && !isLiveEsp32StreamingActive()) {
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

        syncPreviewCanvasPauseState()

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
            stopStaticOverviewPreview()
            if (simulatedScreenDialog == dialog) {
                simulatedScreenDialog = null
                dialogPreviewView = null
                dialogDimensionsView = null
                dialogStatusView = null
                dialogCloseButton = null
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
}
