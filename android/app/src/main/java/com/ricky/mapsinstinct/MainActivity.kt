package com.ricky.mapsinstinct

import android.Manifest
import android.annotation.SuppressLint
import android.content.ActivityNotFoundException
import android.content.ClipData
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.location.Location
import android.location.LocationListener
import android.location.LocationManager
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.CancellationSignal
import android.os.Looper
import android.os.SystemClock
import android.provider.Settings
import android.view.WindowInsets
import android.view.inputmethod.EditorInfo
import android.content.res.ColorStateList
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.view.Gravity
import android.view.View
import android.widget.EditText
import android.widget.FrameLayout
import android.widget.ImageView
import android.widget.ScrollView
import android.widget.LinearLayout
import android.widget.TextView
import androidx.core.content.FileProvider
import java.io.File
import java.net.HttpURLConnection
import java.net.URL
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executor
import java.util.concurrent.TimeUnit
import java.text.SimpleDateFormat
import java.security.SecureRandom
import java.util.Date
import androidx.activity.OnBackPressedCallback
import androidx.appcompat.app.AlertDialog
import androidx.appcompat.app.AppCompatActivity
import com.google.android.material.button.MaterialButton
import com.google.android.material.button.MaterialButtonToggleGroup
import com.google.android.material.card.MaterialCardView
import com.google.android.material.color.MaterialColors
import com.google.android.material.dialog.MaterialAlertDialogBuilder
import com.google.android.material.textfield.TextInputEditText
import com.google.android.material.textfield.TextInputLayout
import java.util.Locale
import java.util.TimeZone
import java.util.concurrent.atomic.AtomicReference
import kotlin.concurrent.thread

class MainActivity : AppCompatActivity() {

    private lateinit var status: TextView
    private lateinit var searchInput: EditText
    private lateinit var layersButton: MaterialButton

    /** Trip status card views (issue #140), built with the entry screen. */
    private lateinit var tripHeader: TextView
    private lateinit var tripTitle: TextView
    private lateinit var tripMeta: TextView
    private lateinit var tripPreview: TripMapPreviewView
    private lateinit var tripBanner: TextView
    private var lastTrip: TripSnapshot? = null
    // Created in onCreate: the activity is not attached yet during
    // field initialization, so applicationContext is unavailable.
    private lateinit var sender: GarminRouteSender

    /**
     * Debug-only mock injection for this share, if any (#100).
     * Always null in release builds: the release DebugMockSeam
     * stub never returns one.
     */
    private var mockInjection: MockInjection? = null

    /** True while [sender] is a debug mock sender. */
    private var senderIsMock = false

    /** Latest-share gate so stale background work cannot send (#59). */
    private val shareGate = ShareGenerationGate()

    /** Shared text waiting for the location-permission result, if any. */
    private var pendingSharedText: String? = null

    /** Surrounding-map send waiting for location permission (#107). */
    private var pendingSurroundingMap = false

    /** Share currently in the activity picker, for recreation (#60). */
    private var pickerSharedText: String? = null

    /** GPX route currently in the activity picker (#106). */
    private var pickerGpxRoute: GpxRoute? = null

    /** True when the picker GPX route uses go-to-start (#114). */
    private var pickerGpxGoToStart = false

    /** GPX go-to-start waiting for location permission (#114). */
    private var pendingGpxGoToStart: GpxRoute? = null

    /** GPX send-mode dialog currently shown, if any (#114). */
    private var gpxModeDialog: AlertDialog? = null

    /** True while route processing/sending is in flight (#60). */
    private var processingInFlight = false

    /** Activity picker currently shown, if any (issue #23). */
    private var activityPicker: AlertDialog? = null

    /** Permission explanation dialog currently shown, if any (issue #57). */
    private var permissionDialog: AlertDialog? = null

    /** Place candidate dialog, if any (issue #105). */
    private var searchDialog: AlertDialog? = null

    /** Entry screen, kept so the place confirmation can return to it. */
    private var entryScreen: View? = null

    /** Place confirmation screen while shown (issue #150). */
    private var placeConfirmScreen: View? = null

    /** Back action while the place confirmation is shown (#150). */
    private var placeConfirmBack: (() -> Unit)? = null

    /** Latest preview fetch; stale results never repaint (#150). */
    private var placePreviewGeneration = 0

    /** Activity pre-selection kept across the permission gate. */
    private var pendingInitialActivity: ActivityType? = null

    /** True while the system permission dialog result is still pending. */
    private var locationPermissionRequestInFlight = false

    /** Plan B course server / notifier, while a course is offered. */
    private var courseServer: CourseServer? = null
    private var courseNotifier: CourseWatchNotifier? = null

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        sender = ConnectIqGarminRouteSender(this)
        entryScreen = buildEntryScreen()
        setContentView(entryScreen)
        // System back on the place confirmation returns to the
        // candidate list instead of leaving the app (issue #150);
        // everywhere else the default back behaviour applies.
        onBackPressedDispatcher.addCallback(
            this,
            object : OnBackPressedCallback(true) {
                override fun handleOnBackPressed() {
                    val back = placeConfirmBack
                    if (back != null) {
                        back()
                    } else {
                        isEnabled = false
                        onBackPressedDispatcher.onBackPressed()
                    }
                }
            },
        )
        // targetSdk 35 enforces edge-to-edge on Android 15+: the content
        // view is laid out from the top of the screen, behind the status
        // bar. Without insets padding the headline is drawn underneath
        // it and the screen looks blank (seen on a real Pixel 9a,
        // issue #17). The Material 3 theme has no action bar, so only
        // the system bar insets are added.
        findViewById<View>(android.R.id.content).setOnApplyWindowInsetsListener {
            view, insets ->
            val (insetTop, insetBottom) = systemBarInsets(insets)
            view.setPadding(
                0,
                edgeToEdgePaddingPx(0, insetTop, 0, Build.VERSION.SDK_INT),
                0,
                edgeToEdgePaddingPx(0, insetBottom, 0, Build.VERSION.SDK_INT),
            )
            insets
        }
        if (savedInstanceState == null) {
            handleIntent(intent)
        } else {
            restoreShareState(savedInstanceState)
        }
    }


    private fun dp(value: Int): Int =
        (value * resources.displayMetrics.density).toInt()

    /**
     * Material 3 card entry screen (issue #123): the face shown when
     * launched from the launcher. Each card is one way to get a route
     * or map onto the watch; the Google Maps share flow is unchanged
     * and only adds its dialogs on top of this screen. Card order
     * matches the features behind them: place search (#105),
     * surrounding map (#107), GPX follow (#106), then settings.
     */
    private fun buildEntryScreen(): View {
        status = TextView(this).apply {
            textSize = 15f
            text = entryPrompt()
        }
        // Minimal in-app place search entry (issue #105), now inside
        // its card: a query field plus a pill button. Candidates are
        // always confirmed before anything is routed or sent.
        searchInput = TextInputEditText(this).apply {
            imeOptions = EditorInfo.IME_ACTION_SEARCH
            setSingleLine(true)
            setOnEditorActionListener { _, actionId, _ ->
                if (actionId == EditorInfo.IME_ACTION_SEARCH) {
                    startPlaceSearch()
                    true
                } else {
                    false
                }
            }
        }
        val searchField = TextInputLayout(this).apply {
            hint = "駅・店・住所"
            boxBackgroundMode = TextInputLayout.BOX_BACKGROUND_OUTLINE
            addView(searchInput)
        }
        val searchButton = pillButton("探す") { startPlaceSearch() }
        val surroundingMapButton = pillButton("周辺地図を送る") {
            requestSurroundingMap()
        }
        // GPX import entry point (issue #106): system file picker.
        // Files can also arrive through the VIEW / SEND intent
        // filters in the manifest.
        val gpxButton = pillButton("GPXファイルを開く") { openGpxFile() }
        val settingsButton = pillButton("アプリ設定を開く", filled = false) {
            openAppSettings()
        }
        // Detailed-map layer selection (issue #112): chosen on
        // the phone, generated there, only the result is sent.
        // Changing the selection takes effect on the next send
        // (a re-send to the watch), which the dialog states.
        layersButton = pillButton(
            layersButtonText(selectedLayers()), filled = false,
        ) { showLayerPicker() }

        // Trip status card (issue #140): most recent send, its
        // map preview and transfer state, with layer / update /
        // wide-map actions. Shown above the status card.
        tripHeader = TextView(this).apply { textSize = 14f }
        tripTitle = TextView(this).apply {
            textSize = 24f
            setTypeface(typeface, Typeface.BOLD)
        }
        tripMeta = TextView(this).apply {
            textSize = 15f
            setPadding(0, dp(2), 0, dp(12))
        }
        tripPreview = TripMapPreviewView(this)
        tripBanner = TextView(this).apply {
            textSize = 15f
            setPadding(dp(16), dp(14), dp(16), dp(14))
        }
        val tripLayersButton = pillButton("地図レイヤー", filled = false) {
            showLayerPicker()
        }
        val tripUpdateButton = pillButton("現在地で更新", filled = false) {
            requestSurroundingMap()
        }
        val tripButtonRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            addView(
                tripLayersButton,
                LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f)
                    .apply { marginEnd = dp(8) },
            )
            addView(
                tripUpdateButton,
                LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f)
                    .apply { marginStart = dp(8) },
            )
        }
        val tripWideButton = pillButton(
            "広い地図を送る（約1.6km四方）", filled = false,
        ) { requestSurroundingMap() }

        val content = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(20), dp(24), dp(20), dp(24))
            addView(TextView(this@MainActivity).apply {
                text = "Maps to Instinct"
                textSize = 28f
                setTypeface(typeface, Typeface.BOLD)
            })
            addView(TextView(this@MainActivity).apply {
                text = "目的地や地図を、Instinctへ送る"
                textSize = 16f
                setPadding(0, dp(4), 0, dp(16))
            })
            addView(
                entryCard(
                    "entry-trip-status",
                    null, null, null,
                    tripHeader,
                    tripTitle,
                    tripMeta,
                    tripPreview,
                    tripBanner,
                    tripButtonRow,
                    tripWideButton,
                ),
            )
            addView(entryCard("entry-status", null, null, null, status))
            addView(
                entryCard(
                    "entry-place-search",
                    android.R.drawable.ic_menu_search,
                    "場所を探す",
                    "駅・店・住所を検索して、現在地からのルートを時計へ送ります。",
                    searchField,
                    searchButton,
                ),
            )
            addView(
                entryCard(
                    "entry-surrounding-map",
                    android.R.drawable.ic_menu_mapmode,
                    "周辺地図を送る",
                    "目的地なしで、いまいる場所のまわりの地図を時計へ送ります。",
                    surroundingMapButton,
                ),
            )
            addView(
                entryCard(
                    "entry-gpx",
                    android.R.drawable.ic_menu_directions,
                    "GPXを追う",
                    "GPXファイルのルートを、時計の地図で追います。",
                    gpxButton,
                ),
            )
            addView(
                entryCard(
                    "entry-map-layers",
                    android.R.drawable.ic_menu_mapmode,
                    "地図レイヤー",
                    "等高線・鉄道・川・山頂などを選んで、ルートや周辺地図に重ねます。変更は次回送信から反映されます。",
                    layersButton,
                ),
            )
            addView(
                entryCard(
                    "entry-settings",
                    android.R.drawable.ic_menu_manage,
                    "設定",
                    "位置情報の許可など、アプリの設定を開きます。",
                    settingsButton,
                ),
            )
            addView(TextView(this@MainActivity).apply {
                text = "Maps to Instinct ${BuildConfig.VERSION_NAME} " +
                    "(${BuildConfig.GIT_COMMIT})\n" +
                    MapAttribution.TEXT
                textSize = 12f
                setPadding(dp(4), dp(8), dp(4), 0)
            })
        }
        lastTrip = loadTrip()
        refreshTripCard()
        return ScrollView(this).apply {
            isFillViewport = true
            addView(
                content,
                LinearLayout.LayoutParams(
                    LinearLayout.LayoutParams.MATCH_PARENT,
                    LinearLayout.LayoutParams.WRAP_CONTENT,
                ),
            )
        }
    }

    /** Idle prompt shown in the status card on the entry screen. */
    private fun entryPrompt(): String =
        "Googleマップから目的地を共有するか、下のカードから始めてください。"

    // -- Trip status card (issue #140) ---------------------------

    private fun loadTrip(): TripSnapshot? =
        TripSnapshot.decode(
            getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
                .getString(PREF_TRIP, null),
        )

    private fun saveTrip(trip: TripSnapshot) {
        lastTrip = trip
        getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
            .edit()
            .putString(PREF_TRIP, trip.encode())
            .apply()
        refreshTripCard()
    }

    /** Records a send that is about to start, as pending. */
    private fun recordTrip(
        kind: TripKind,
        routePoints: List<GeoPoint>,
        roads: List<RoadWay>,
        distanceMeters: Double = 0.0,
        radiusMeters: Int = 0,
    ) {
        saveTrip(
            TripSnapshot(
                kind = kind,
                sentAtMs = System.currentTimeMillis(),
                state = TripTransferState.PENDING,
                routePoints = routePoints,
                roads = roads,
                distanceMeters = distanceMeters,
                radiusMeters = radiusMeters,
            ),
        )
    }

    /** Updates the card from a sender progress/final message. */
    private fun updateTripState(message: String) {
        val trip = lastTrip ?: return
        val newState = classifyTransferMessage(message)
        if (newState != trip.state) {
            saveTrip(trip.withState(newState))
        }
    }

    private fun refreshTripCard() {
        if (!::tripHeader.isInitialized) return
        val trip = lastTrip
        if (trip == null) {
            tripHeader.text = "直近の送信"
            tripTitle.text = "まだ送信していません"
            tripMeta.text = "ルートや周辺地図を送ると、ここに範囲と状態が出ます。"
            tripPreview.snapshot = null
            setTripBanner(
                "時計へ送ると、ここで確認できます",
                "Googleマップから共有するか、下のカードから始めてください。",
                0xFFE8EAF6.toInt(), 0xFF1A237E.toInt(),
            )
            return
        }
        tripHeader.text =
            "直近の送信　${tripAgeText(trip.sentAtMs, System.currentTimeMillis())}"
        tripTitle.text = when (trip.kind) {
            TripKind.ROUTE -> "目的地へのルート"
            TripKind.GPX -> "GPXルート"
            TripKind.SURROUNDING_MAP -> "いまいる場所のまわり"
        }
        tripMeta.text = trip.summaryText() +
            "・明るい範囲が時計で使えます"
        tripPreview.snapshot = trip
        val (headline, guidance) = tripStateText(trip.state)
        val (background, foreground) = when (trip.state) {
            TripTransferState.COMPLETE ->
                0xFFDFF2E3.toInt() to 0xFF14532D.toInt()
            TripTransferState.PENDING ->
                0xFFE8EAF6.toInt() to 0xFF1A237E.toInt()
            TripTransferState.SENT_UNCONFIRMED,
            TripTransferState.FAILED,
            -> 0xFFF3E2C7.toInt() to 0xFF5D3A00.toInt()
        }
        setTripBanner(headline, guidance, background, foreground)
    }

    private fun setTripBanner(
        headline: String,
        guidance: String,
        background: Int,
        foreground: Int,
    ) {
        tripBanner.text = "$headline\n$guidance"
        tripBanner.setTextColor(foreground)
        tripBanner.background = GradientDrawable().apply {
            cornerRadius = dp(20).toFloat()
            setColor(background)
        }
    }

    /** Large pill-shaped Material 3 button, full card width. */
    private fun pillButton(
        label: String,
        filled: Boolean = true,
        onClick: () -> Unit,
    ): MaterialButton = MaterialButton(
        this,
        null,
        if (filled) {
            com.google.android.material.R.attr.materialButtonStyle
        } else {
            com.google.android.material.R.attr.materialButtonOutlinedStyle
        },
    ).apply {
        text = label
        textSize = 16f
        minHeight = dp(56)
        cornerRadius = dp(28)
        insetTop = 0
        insetBottom = 0
        setOnClickListener { onClick() }
    }

    /**
     * One entry card: optional icon + headline, a short Japanese
     * description, then the card's controls stacked full width.
     */
    private fun entryCard(
        tag: String,
        iconRes: Int?,
        title: String?,
        description: String?,
        vararg controls: View,
    ): MaterialCardView {
        val inner = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(20), dp(20), dp(20), dp(20))
            if (title != null) {
                addView(LinearLayout(this@MainActivity).apply {
                    orientation = LinearLayout.HORIZONTAL
                    gravity = Gravity.CENTER_VERTICAL
                    if (iconRes != null) {
                        addView(ImageView(this@MainActivity).apply {
                            setImageResource(iconRes)
                            imageTintList = ColorStateList.valueOf(
                                MaterialColors.getColor(
                                    this@MainActivity,
                                    com.google.android.material.R.attr.colorPrimary,
                                    0,
                                ),
                            )
                            contentDescription = null
                        }, LinearLayout.LayoutParams(dp(28), dp(28)))
                    }
                    addView(TextView(this@MainActivity).apply {
                        text = title
                        textSize = 20f
                        setTypeface(typeface, Typeface.BOLD)
                        setPadding(dp(12), 0, 0, 0)
                    })
                })
            }
            if (description != null) {
                addView(TextView(this@MainActivity).apply {
                    text = description
                    textSize = 14f
                    setPadding(0, dp(8), 0, dp(16))
                })
            }
            controls.forEachIndexed { index, control ->
                addView(
                    control,
                    LinearLayout.LayoutParams(
                        LinearLayout.LayoutParams.MATCH_PARENT,
                        LinearLayout.LayoutParams.WRAP_CONTENT,
                    ).apply {
                        if (index > 0) topMargin = dp(12)
                    },
                )
            }
        }
        return MaterialCardView(this).apply {
            this.tag = tag
            radius = dp(24).toFloat()
            cardElevation = 0f
            strokeWidth = dp(1)
            strokeColor = MaterialColors.getColor(
                this@MainActivity,
                com.google.android.material.R.attr.colorOutlineVariant,
                0,
            )
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT,
            ).apply { bottomMargin = dp(16) }
            addView(inner)
        }
    }

    override fun onSaveInstanceState(outState: Bundle) {
        super.onSaveInstanceState(outState)
        outState.putString(STATE_PENDING_SHARED, pendingSharedText)
        outState.putString(STATE_PICKER_SHARED, pickerSharedText)
        // The parsed GPX route itself is not put in the bundle
        // (it can be large); recreation asks for the file again
        // instead of silently sending something stale (#106).
        outState.putBoolean(STATE_PICKER_GPX, pickerGpxRoute != null)
        outState.putBoolean(STATE_PICKER_GPX_GO_TO_START, pickerGpxGoToStart)
        outState.putBoolean(STATE_PROCESSING, processingInFlight)
    }

    /**
     * Activity recreation must not reprocess the original share
     * intent (#60): restore the picker once, keep a permission-pending
     * share, or fail safely and ask for a re-share if processing was
     * interrupted. Rotation itself is handled by configChanges.
     */
    private fun restoreShareState(savedInstanceState: Bundle) {
        pendingSharedText = savedInstanceState.getString(STATE_PENDING_SHARED)
        val pickerShared = savedInstanceState.getString(STATE_PICKER_SHARED)
        val pickerWasGpx = savedInstanceState.getBoolean(STATE_PICKER_GPX)
        val wasProcessing = savedInstanceState.getBoolean(STATE_PROCESSING)
        when {
            wasProcessing -> status.text =
                "Share processing was interrupted. Share the destination again."
            pickerWasGpx -> status.text =
                "GPX import was interrupted. Open the GPX file again; " +
                    "nothing was sent to the watch."
            pickerShared != null -> showActivityPicker(pickerShared)
            pendingSharedText != null -> status.text =
                "Location permission is needed to route from your current location."
            else -> status.text = entryPrompt()
        }
    }

    /** Status/navigation bar insets as (top, bottom) in pixels. */
    private fun systemBarInsets(insets: WindowInsets): Pair<Int, Int> {
        return if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            val bars = insets.getInsets(
                WindowInsets.Type.systemBars() or WindowInsets.Type.displayCutout(),
            )
            bars.top to bars.bottom
        } else {
            @Suppress("DEPRECATION")
            insets.systemWindowInsetTop to insets.systemWindowInsetBottom
        }
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        setIntent(intent)
        handleIntent(intent)
    }

    private fun handleIntent(intent: Intent?) {
        showEntryScreen()
        val shared = intent?.getStringExtra(Intent.EXTRA_TEXT)
        val gpxUri = gpxUriFromIntent(intent)
        // A new share supersedes any picker, processing, or sending
        // still open for the previous one. Invalidate first so an old
        // background thread cannot start a send after this point.
        stopPreviousShare()
        activityPicker?.dismiss()
        activityPicker = null
        permissionDialog?.dismiss()
        permissionDialog = null
        // Debug builds may inject recorded responses / location /
        // transport for simulator E2E tests (#100); release
        // builds always get null here and take the path below
        // unchanged.
        mockInjection = DebugMockSeam.fromIntent(intent)
        searchDialog?.dismiss()
        searchDialog = null
        gpxModeDialog?.dismiss()
        gpxModeDialog = null
        pendingGpxGoToStart = null
        if (gpxUri != null) {
            // A GPX file opened/shared into the app (#106). The
            // file is parsed before any picker or send, so a
            // broken file shows its reason and starts nothing.
            pendingSharedText = null
            handleGpxUri(gpxUri)
            return
        }
        if (shared.isNullOrBlank()) {
            // A debug mock without a share still drives the search
            // entry (recorded Places response, issue #105); a plain
            // launch has no mock and clears any previous one.
            if (mockInjection?.placesResponseJson == null &&
                mockInjection?.origin == null
            ) {
                mockInjection = null
            }
            pendingSharedText = null
            status.text = entryPrompt()
            return
        }
        handleSharedText(shared)
    }

    /**
     * Entry shared by Google Maps shares and a confirmed place
     * search candidate (issue #105, passed as a coordinate pair):
     * permission gate, then the activity picker. Nothing is routed
     * or sent before the picker choice.
     */
    private fun handleSharedText(
        shared: String,
        initialActivity: ActivityType? = null,
    ) {
        if (mockInjection?.origin != null) {
            // An injected origin needs no location permission.
            proceedWithShare(shared, initialActivity)
            return
        }
        when (locationPermissionState()) {
            LocationPermissionState.PRECISE ->
                proceedWithShare(shared, initialActivity)
            LocationPermissionState.APPROXIMATE -> {
                // Keep the shared text so granting precise location can
                // resume without re-sharing. Approximate location is too
                // imprecise to use as a walking-route origin.
                pendingSharedText = shared
                pendingInitialActivity = initialActivity
                showApproximateLocationDialog()
            }
            LocationPermissionState.DENIED -> {
                // Keep the shared text and resume in
                // onRequestPermissionsResult, so the first share does not
                // fail and need re-sharing.
                pendingSharedText = shared
                pendingInitialActivity = initialActivity
                requestLocationPermissions()
            }
        }
    }

    /**
     * Share entry after the permission gate. A coordinate share
     * goes straight to the activity picker, exactly as before. A
     * name-only share (issue #58: station, shop or address with
     * no coordinate, including a short link that resolves to
     * one) is resolved through a Places candidate search and the
     * user must pick and confirm the candidate -- name, address,
     * distance and coordinates -- before the picker; a same-named
     * place is never routed to unconfirmed. Anything else fails
     * here with re-share guidance instead of after the picker.
     */
    private fun proceedWithShare(
        shared: String,
        initialActivity: ActivityType? = null,
    ) {
        if (DestinationExtractor.extractRoute(shared) != null) {
            showActivityPicker(shared, initialActivity)
            return
        }
        if (DestinationExtractor.findShortLink(shared) != null ||
            DestinationExtractor.extractNameQuery(shared) != null
        ) {
            resolveNameShare(shared)
            return
        }
        status.text =
            "No usable destination found in the shared text. " +
                "Nothing was sent to the watch. Share a place pin, " +
                "or a single station, shop or address name; " +
                "multi-stop shares need each stop as a coordinate pin."
    }

    /**
     * Resolves a name-only share to confirmed candidates
     * (issue #58), reusing the place-search candidate dialog
     * and map confirmation screen (#105, #150). Confirming
     * re-enters
     * [handleSharedText] with the candidate coordinate, so the
     * activity picker and every send flow (watch route, Garmin
     * course) are unchanged. Cancelling, finding no candidate,
     * or a search failure sends nothing.
     */
    private fun resolveNameShare(shared: String) {
        val generation = shareGate.next()
        val mock = mockInjection
        status.text = "Resolving shared place name..."
        thread {
            try {
                var query = DestinationExtractor.extractNameQuery(shared)
                if (query == null) {
                    // Short link: follow it to the final URL, then
                    // take a coordinate destination as-is or the
                    // destination name from that URL. The text
                    // around the link is not guessed from; it may
                    // name the origin instead.
                    val shortLink = DestinationExtractor.findShortLink(shared)
                    val finalUrl = shortLink?.let { link ->
                        ShortLinkResolver.resolveFinalUrl(link) { url ->
                            fetchRedirectLocation(url)
                        }
                    }
                    if (finalUrl != null &&
                        DestinationExtractor.extractRoute(finalUrl) != null
                    ) {
                        runOnUiThread {
                            if (shareGate.isCurrent(generation)) {
                                showActivityPicker(finalUrl)
                            }
                        }
                        return@thread
                    }
                    query = finalUrl?.let {
                        DestinationExtractor.extractNameQuery(it)
                    }
                }
                if (query == null) {
                    runOnUiThread {
                        if (shareGate.isCurrent(generation)) {
                            status.text =
                                "Could not tell which place was shared. " +
                                    "Nothing was sent to the watch. " +
                                    "Share the place again as a pin, or " +
                                    "with its station, shop or address name."
                        }
                    }
                    return@thread
                }
                val bias = mock?.origin ?: lastKnownLocation()
                val candidates = if (mock?.placesResponseJson != null) {
                    GooglePlaceSearch.parseResponse(mock.placesResponseJson)
                } else {
                    GooglePlaceSearch(BuildConfig.GOOGLE_ROUTES_API_KEY)
                        .search(query, bias)
                }
                runOnUiThread {
                    if (!shareGate.isCurrent(generation)) return@runOnUiThread
                    if (candidates.isEmpty()) {
                        status.text =
                            "No places found for \"$query\". " +
                                "Nothing was sent to the watch. " +
                                "Share the place again as a pin or " +
                                "with its address."
                    } else {
                        showPlaceCandidates(candidates, bias)
                    }
                }
            } catch (e: Exception) {
                runOnUiThread {
                    if (shareGate.isCurrent(generation)) {
                        status.text =
                            "Error: ${e.message} " +
                                "Nothing was sent to the watch."
                    }
                }
            }
        }
    }

    private fun locationPermissionState(): LocationPermissionState =
        LocationPermissionPolicy.evaluate(
            fineGranted = checkSelfPermission(Manifest.permission.ACCESS_FINE_LOCATION) ==
                PackageManager.PERMISSION_GRANTED,
            coarseGranted = checkSelfPermission(Manifest.permission.ACCESS_COARSE_LOCATION) ==
                PackageManager.PERMISSION_GRANTED,
        )

    private fun requestLocationPermissions() {
        locationPermissionRequestInFlight = true
        status.text = "Location permission is needed to route from your current location."
        // Fine and coarse must be requested together; requesting fine
        // alone can be ignored on some Android 12 releases (issue #57).
        requestPermissions(
            arrayOf(
                Manifest.permission.ACCESS_FINE_LOCATION,
                Manifest.permission.ACCESS_COARSE_LOCATION,
            ),
            REQUEST_LOCATION_PERMISSION,
        )
    }

    override fun onRequestPermissionsResult(
        requestCode: Int,
        permissions: Array<out String>,
        grantResults: IntArray,
    ) {
        super.onRequestPermissionsResult(requestCode, permissions, grantResults)
        if (requestCode != REQUEST_LOCATION_PERMISSION) return
        locationPermissionRequestInFlight = false
        if (pendingGpxGoToStart != null) {
            when (
                LocationPermissionPolicy.fromGrantResults(
                    permissions = permissions,
                    grantResults = grantResults,
                    finePermission = Manifest.permission.ACCESS_FINE_LOCATION,
                    coarsePermission = Manifest.permission.ACCESS_COARSE_LOCATION,
                    grantedValue = PackageManager.PERMISSION_GRANTED,
                )
            ) {
                LocationPermissionState.PRECISE -> {
                    val route = pendingGpxGoToStart
                    pendingGpxGoToStart = null
                    if (route != null) {
                        showGpxActivityPicker(route, goToStart = true)
                    }
                }
                LocationPermissionState.APPROXIMATE ->
                    showApproximateLocationDialog()
                LocationPermissionState.DENIED ->
                    showLocationDeniedDialog()
            }
            return
        }
        if (pendingSurroundingMap) {
            when (
                LocationPermissionPolicy.fromGrantResults(
                    permissions = permissions,
                    grantResults = grantResults,
                    finePermission = Manifest.permission.ACCESS_FINE_LOCATION,
                    coarsePermission = Manifest.permission.ACCESS_COARSE_LOCATION,
                    grantedValue = PackageManager.PERMISSION_GRANTED,
                )
            ) {
                LocationPermissionState.PRECISE -> {
                    pendingSurroundingMap = false
                    startSurroundingMap()
                }
                LocationPermissionState.APPROXIMATE ->
                    showApproximateLocationDialog()
                LocationPermissionState.DENIED ->
                    showLocationDeniedDialog()
            }
            return
        }
        val shared = pendingSharedText ?: return
        when (
            LocationPermissionPolicy.fromGrantResults(
                permissions = permissions,
                grantResults = grantResults,
                finePermission = Manifest.permission.ACCESS_FINE_LOCATION,
                coarsePermission = Manifest.permission.ACCESS_COARSE_LOCATION,
                grantedValue = PackageManager.PERMISSION_GRANTED,
            )
        ) {
            LocationPermissionState.PRECISE -> {
                pendingSharedText = null
                val initial = pendingInitialActivity
                pendingInitialActivity = null
                proceedWithShare(shared, initial)
            }
            LocationPermissionState.APPROXIMATE -> showApproximateLocationDialog()
            LocationPermissionState.DENIED -> showLocationDeniedDialog()
        }
    }

    override fun onResume() {
        super.onResume()
        val pendingGpx = pendingGpxGoToStart
        if (pendingGpx != null && permissionDialog == null &&
            !locationPermissionRequestInFlight &&
            locationPermissionState() == LocationPermissionState.PRECISE
        ) {
            pendingGpxGoToStart = null
            showGpxActivityPicker(pendingGpx, goToStart = true)
            return
        }
        if (pendingSurroundingMap && permissionDialog == null &&
            !locationPermissionRequestInFlight &&
            locationPermissionState() == LocationPermissionState.PRECISE
        ) {
            pendingSurroundingMap = false
            startSurroundingMap()
            return
        }
        // Returning from App settings after granting precise location
        // resumes the kept share instead of requiring a re-share.
        val shared = pendingSharedText
        if (shared != null &&
            activityPicker == null &&
            permissionDialog == null &&
            !locationPermissionRequestInFlight
        ) {
            when (locationPermissionState()) {
                LocationPermissionState.PRECISE -> {
                    pendingSharedText = null
                    val initial = pendingInitialActivity
                    pendingInitialActivity = null
                    proceedWithShare(shared, initial)
                }
                LocationPermissionState.APPROXIMATE -> showApproximateLocationDialog()
                LocationPermissionState.DENIED -> showLocationDeniedDialog()
            }
        }
    }

    private fun showApproximateLocationDialog() {
        status.text =
            "Approximate location only; precise location is needed for the route origin."
        permissionDialog = MaterialAlertDialogBuilder(this)
            .setTitle("Precise location needed")
            .setMessage(
                "Only approximate location is allowed. That can place the " +
                    "route origin far from where you are, so no route was " +
                    "computed. The shared destination is kept; allow " +
                    "precise location to continue.",
            )
            .setPositiveButton("Request precise") { _, _ -> requestLocationPermissions() }
            .setNeutralButton("App settings") { _, _ -> openAppSettings() }
            .setNegativeButton("Cancel") { _, _ -> cancelPendingShare() }
            .setOnCancelListener { cancelPendingShare() }
            .show()
        permissionDialog?.setOnDismissListener { permissionDialog = null }
    }

    private fun showLocationDeniedDialog() {
        status.text =
            "Location permission denied; cannot compute a route from your current location."
        permissionDialog = MaterialAlertDialogBuilder(this)
            .setTitle("Location permission denied")
            .setMessage(
                "No route was computed. The shared destination is kept; " +
                    "retry the permission request or allow precise " +
                    "location in App settings.",
            )
            .setPositiveButton("Retry") { _, _ -> requestLocationPermissions() }
            .setNeutralButton("App settings") { _, _ -> openAppSettings() }
            .setNegativeButton("Cancel") { _, _ -> cancelPendingShare() }
            .setOnCancelListener { cancelPendingShare() }
            .show()
        permissionDialog?.setOnDismissListener { permissionDialog = null }
    }

    private fun cancelPendingShare() {
        stopPreviousShare()
        pendingSharedText = null
        pendingInitialActivity = null
        pendingSurroundingMap = false
        pendingGpxGoToStart = null
        status.text = "Cancelled; nothing was sent to the watch."
    }

    private fun stopPreviousShare() {
        shareGate.invalidate()
        if (::sender.isInitialized) sender.cancel()
        courseServer?.stop()
        courseNotifier?.cancel()
    }

    private fun openAppSettings() {
        startActivity(
            Intent(
                Settings.ACTION_APPLICATION_DETAILS_SETTINGS,
                Uri.fromParts("package", packageName, null),
            ),
        )
    }

    override fun onDestroy() {
        shareGate.invalidate()
        placePreviewGeneration++
        placeConfirmBack = null
        placeConfirmScreen = null
        activityPicker?.dismiss()
        activityPicker = null
        permissionDialog?.dismiss()
        permissionDialog = null
        searchDialog?.dismiss()
        searchDialog = null
        gpxModeDialog?.dismiss()
        gpxModeDialog = null
        if (::sender.isInitialized) sender.cancel()
        courseServer?.stop()
        courseNotifier?.cancel()
        super.onDestroy()
    }

    /**
     * In-app place search (issue #105). Candidates are always shown
     * for confirmation first; a same-named place is never sent
     * without the user picking and confirming it.
     */
    private fun startPlaceSearch() {
        val query = searchInput.text?.toString()?.trim().orEmpty()
        if (query.isEmpty()) {
            status.text = "Type a station, shop or address to search."
            return
        }
        stopPreviousShare()
        activityPicker?.dismiss()
        activityPicker = null
        searchDialog?.dismiss()
        searchDialog = null
        val generation = shareGate.next()
        val mock = mockInjection
        status.text = "Searching places..."
        thread {
            try {
                val bias = mock?.origin ?: lastKnownLocation()
                val candidates = if (mock?.placesResponseJson != null) {
                    GooglePlaceSearch.parseResponse(mock.placesResponseJson)
                } else {
                    GooglePlaceSearch(BuildConfig.GOOGLE_ROUTES_API_KEY)
                        .search(query, bias)
                }
                runOnUiThread {
                    if (!shareGate.isCurrent(generation)) return@runOnUiThread
                    if (candidates.isEmpty()) {
                        status.text =
                            "No places found for \"$query\". " +
                                "Nothing was sent to the watch."
                    } else {
                        showPlaceCandidates(candidates, bias)
                    }
                }
            } catch (e: Exception) {
                runOnUiThread {
                    if (shareGate.isCurrent(generation)) {
                        status.text = "Error: ${e.message}"
                    }
                }
            }
        }
    }

    private fun showPlaceCandidates(
        candidates: List<PlaceCandidate>,
        from: GeoPoint?,
    ) {
        status.text = "Choose the destination place."
        searchDialog = MaterialAlertDialogBuilder(this)
            .setTitle("Search results")
            .setItems(
                candidates.map {
                    it.confirmationText(from) as CharSequence
                }.toTypedArray(),
            ) { _, which ->
                searchDialog = null
                showPlaceConfirmation(candidates[which], from, candidates)
            }
            .setNegativeButton("Cancel") { _, _ ->
                searchDialog = null
                status.text = "Cancelled; nothing was sent to the watch."
            }
            .setOnCancelListener {
                searchDialog = null
                status.text = "Cancelled; nothing was sent to the watch."
            }
            .show()
    }

    /** Returns from the place confirmation to the entry screen. */
    private fun showEntryScreen() {
        if (placeConfirmScreen == null) return
        placeConfirmScreen = null
        placeConfirmBack = null
        // Any preview still computing belongs to the screen just
        // left; its result must not repaint anything.
        placePreviewGeneration++
        setContentView(
            entryScreen ?: buildEntryScreen().also { entryScreen = it },
        )
    }

    /**
     * Place confirmation (issues #105, #150): a full-screen OSM
     * map preview with the route line and start/goal markers, a
     * top search bar (back to the candidates, destination name,
     * clear), and a bottom sheet with the destination, distance
     * and duration, a walk / bicycle / motorbike segment that
     * re-computes the route, and one large send button. Sending
     * reuses the existing pipeline (permission gate, activity
     * picker pre-selected from the segment, then routing), so
     * cancelling here or in the picker still sends nothing.
     *
     * The preview itself is display only: Google route geometry
     * is not persisted, and the send re-routes from the freshest
     * origin instead of trusting a possibly stale preview.
     * Previews are cached per segment for this confirmation, so
     * switching back and forth does not re-query Routes/Overpass.
     */
    private fun showPlaceConfirmation(
        candidate: PlaceCandidate,
        from: GeoPoint?,
        candidates: List<PlaceCandidate>,
    ) {
        status.text = "Confirm the destination place."
        var mode = PlaceTravelMode.fromActivity(lastActivityType())
        val previewCache = mutableMapOf<PlaceTravelMode, PlacePreview>()

        val mapPreview = TripMapPreviewView(this).apply {
            tag = "place-confirm-map"
            fullBleed = true
            visibleTopFraction = 0.08f
            visibleBottomFraction = 0.20f
            previewData = MapPreviewData(
                startPoint = from,
                destinationPoint = candidate.point,
                description = "${candidate.name}への地図プレビュー",
            )
        }
        val summary = TextView(this).apply {
            tag = "place-confirm-summary"
            textSize = 18f
            setTypeface(typeface, Typeface.BOLD)
            setPadding(0, dp(8), 0, dp(12))
        }
        val activityHint = TextView(this).apply {
            tag = "place-confirm-activity-hint"
            textSize = 13f
            setPadding(0, dp(10), 0, dp(12))
        }
        fun refreshActivityHint() {
            activityHint.text =
                "記録アクティビティは送信時に選べます" +
                    "（初期選択: ${mode.defaultActivity.label}）"
        }
        val sendButton = pillButton("時計へ送る") {
            val shared = String.format(
                Locale.US, "%.6f,%.6f",
                candidate.point.lat, candidate.point.lon,
            )
            showEntryScreen()
            // Reuse the share pipeline with the confirmed
            // coordinate: permission gate, activity picker
            // (pre-selected from the segment), then routing.
            handleSharedText(shared, mode.defaultActivity)
        }.apply {
            tag = "place-confirm-send"
            textSize = 18f
            minHeight = dp(64)
            cornerRadius = dp(32)
        }

        lateinit var screen: FrameLayout
        fun applyPreview(preview: PlacePreview) {
            mapPreview.previewData = MapPreviewData(
                routePoints = preview.route?.points ?: emptyList(),
                roads = preview.roads,
                startPoint = preview.origin,
                destinationPoint = candidate.point,
                description = "${candidate.name}への地図プレビュー。" +
                    preview.summaryText(candidate.point),
            )
            summary.text = preview.summaryText(candidate.point)
            sendButton.isEnabled = true
        }
        fun loadPreview(selected: PlaceTravelMode) {
            previewCache[selected]?.let {
                applyPreview(it)
                return
            }
            val generation = ++placePreviewGeneration
            summary.text = "ルートを計算中…"
            // Sending mid-computation would race the preview
            // repaint against the picker; the wait is one fetch.
            sendButton.isEnabled = false
            thread {
                val preview = computePlacePreview(candidate, from, selected)
                runOnUiThread {
                    if (placeConfirmScreen !== screen) {
                        return@runOnUiThread
                    }
                    previewCache[selected] = preview
                    if (generation == placePreviewGeneration) {
                        applyPreview(preview)
                    }
                }
            }
        }

        val segment = MaterialButtonToggleGroup(this).apply {
            tag = "place-confirm-segment"
            isSingleSelection = true
            isSelectionRequired = true
        }
        for (entry in PlaceTravelMode.entries) {
            val button = MaterialButton(
                this,
                null,
                com.google.android.material.R.attr
                    .materialButtonOutlinedStyle,
            ).apply {
                id = View.generateViewId()
                tag = "place-mode-${entry.name}"
                text = entry.label
                textSize = 16f
                minHeight = dp(52)
                insetTop = 0
                insetBottom = 0
            }
            segment.addView(
                button,
                LinearLayout.LayoutParams(
                    0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f,
                ),
            )
            if (entry == mode) segment.check(button.id)
        }
        segment.addOnButtonCheckedListener { group, checkedId, isChecked ->
            if (!isChecked) return@addOnButtonCheckedListener
            val checked = group.findViewById<View>(checkedId) ?: return@addOnButtonCheckedListener
            val selected = PlaceTravelMode.entries.firstOrNull {
                checked.tag == "place-mode-${it.name}"
            } ?: return@addOnButtonCheckedListener
            if (selected == mode && previewCache.containsKey(selected)) {
                return@addOnButtonCheckedListener
            }
            mode = selected
            refreshActivityHint()
            loadPreview(selected)
        }
        refreshActivityHint()

        val backAction: () -> Unit = {
            showEntryScreen()
            showPlaceCandidates(candidates, from)
        }
        placeConfirmBack = backAction
        val topBar = MaterialCardView(this).apply {
            tag = "place-confirm-topbar"
            radius = dp(28).toFloat()
            cardElevation = dp(4).toFloat()
            addView(LinearLayout(this@MainActivity).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.CENTER_VERTICAL
                setPadding(dp(8), dp(4), dp(8), dp(4))
                addView(MaterialButton(
                    this@MainActivity,
                    null,
                    com.google.android.material.R.attr
                        .materialButtonOutlinedStyle,
                ).apply {
                    tag = "place-confirm-back"
                    text = "←"
                    contentDescription = "候補に戻る"
                    minWidth = 0
                    minimumWidth = dp(52)
                    minHeight = dp(52)
                    insetTop = 0
                    insetBottom = 0
                    setOnClickListener { backAction() }
                })
                addView(TextView(this@MainActivity).apply {
                    text = candidate.name
                    textSize = 17f
                    setTypeface(typeface, Typeface.BOLD)
                    setSingleLine(true)
                    ellipsize = android.text.TextUtils.TruncateAt.END
                    setPadding(dp(12), 0, dp(12), 0)
                }, LinearLayout.LayoutParams(
                    0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f,
                ))
                addView(MaterialButton(
                    this@MainActivity,
                    null,
                    com.google.android.material.R.attr
                        .materialButtonOutlinedStyle,
                ).apply {
                    tag = "place-confirm-clear"
                    text = "×"
                    contentDescription = "検索をクリア"
                    minWidth = 0
                    minimumWidth = dp(52)
                    minHeight = dp(52)
                    insetTop = 0
                    insetBottom = 0
                    setOnClickListener {
                        showEntryScreen()
                        searchInput.setText("")
                        status.text =
                            "Cancelled; nothing was sent to the watch."
                    }
                })
            })
        }

        val sheet = MaterialCardView(this).apply {
            tag = "place-confirm-sheet"
            radius = dp(28).toFloat()
            cardElevation = dp(8).toFloat()
            addView(LinearLayout(this@MainActivity).apply {
                orientation = LinearLayout.VERTICAL
                setPadding(dp(20), dp(12), dp(20), dp(20))
                // Bottom-sheet handle.
                addView(View(this@MainActivity).apply {
                    background = GradientDrawable().apply {
                        cornerRadius = dp(2).toFloat()
                        setColor(0xFFBDBDBD.toInt())
                    }
                }, LinearLayout.LayoutParams(dp(40), dp(4)).apply {
                    gravity = Gravity.CENTER_HORIZONTAL
                    bottomMargin = dp(12)
                })
                addView(TextView(this@MainActivity).apply {
                    text = candidate.name
                    textSize = 22f
                    setTypeface(typeface, Typeface.BOLD)
                })
                if (candidate.address.isNotBlank()) {
                    addView(TextView(this@MainActivity).apply {
                        text = candidate.address
                        textSize = 14f
                        setPadding(0, dp(4), 0, 0)
                    })
                }
                addView(summary)
                addView(segment)
                addView(activityHint)
                addView(sendButton)
                addView(TextView(this@MainActivity).apply {
                    text = "地図データ © OpenStreetMap contributors" +
                        " ・ ルート Google"
                    textSize = 11f
                    setPadding(0, dp(10), 0, 0)
                })
            })
        }

        screen = FrameLayout(this).apply {
            tag = "place-confirm-screen"
            addView(
                mapPreview,
                FrameLayout.LayoutParams(
                    FrameLayout.LayoutParams.MATCH_PARENT,
                    FrameLayout.LayoutParams.MATCH_PARENT,
                ),
            )
            addView(
                topBar,
                FrameLayout.LayoutParams(
                    FrameLayout.LayoutParams.MATCH_PARENT,
                    FrameLayout.LayoutParams.WRAP_CONTENT,
                    Gravity.TOP,
                ).apply {
                    leftMargin = dp(16)
                    rightMargin = dp(16)
                    topMargin = dp(16)
                },
            )
            addView(
                sheet,
                FrameLayout.LayoutParams(
                    FrameLayout.LayoutParams.MATCH_PARENT,
                    FrameLayout.LayoutParams.WRAP_CONTENT,
                    Gravity.BOTTOM,
                ).apply {
                    leftMargin = dp(12)
                    rightMargin = dp(12)
                    bottomMargin = dp(12)
                },
            )
        }
        placeConfirmScreen = screen
        setContentView(screen)
        loadPreview(mode)
    }

    /**
     * Computes one confirmation preview (issue #150) on a
     * background thread: the Google route for [mode] plus the OSM
     * road lines around it. A missing origin (no precise
     * permission yet) or a failed route still returns a preview
     * with the destination and surrounding roads, so the sheet
     * can explain itself and the send button keeps working
     * through the existing permission/routing pipeline. Debug
     * mock shares only ever use recorded responses.
     */
    private fun computePlacePreview(
        candidate: PlaceCandidate,
        from: GeoPoint?,
        mode: PlaceTravelMode,
    ): PlacePreview {
        val mock = mockInjection
        fun surroundingRoads(): List<RoadWay> {
            if (mock != null && mock.overpassResponseJson == null) {
                return emptyList()
            }
            return runCatching {
                fetchMapLines(
                    listOf(candidate.point),
                    surroundingCenter = candidate.point,
                    preview = true,
                ).roads
            }.getOrElse { emptyList() }
        }
        val origin = mock?.origin ?: from ?: if (
            locationPermissionState() == LocationPermissionState.PRECISE
        ) {
            runCatching { currentLocation() }.getOrNull()
        } else {
            null
        }
        if (origin == null) {
            return PlacePreview(mode, null, null, surroundingRoads())
        }
        return try {
            val route = if (mock != null) {
                val recorded = mock.routesJsonFor(mode.routesTravelMode)
                    ?: error("No recorded route for ${mode.routesTravelMode}")
                GoogleRoutesRouter.parseResponse(recorded)
            } else {
                GoogleRoutesRouter(BuildConfig.GOOGLE_ROUTES_API_KEY)
                    .fetchRoute(origin, candidate.point, mode.routesTravelMode)
            }
            val roads = if (route.points.size >= 2) {
                if (mock != null && mock.overpassResponseJson == null) {
                    emptyList()
                } else {
                    fetchMapLines(
                        PolylineSimplifier.simplify(route.points),
                        preview = true,
                    ).roads
                }
            } else {
                surroundingRoads()
            }
            PlacePreview(mode, origin, route, roads)
        } catch (e: Exception) {
            PlacePreview(
                mode, origin, null, surroundingRoads(),
                failureReason = e.message,
            )
        }
    }

    /**
     * Freshest last-known location for search bias / candidate
     * distance only. Unlike the route origin this never blocks on a
     * fresh fix and tolerates a somewhat stale point; null when
     * precise permission is missing or nothing recent is known.
     */
    private fun lastKnownLocation(): GeoPoint? {
        if (checkSelfPermission(Manifest.permission.ACCESS_FINE_LOCATION) !=
            PackageManager.PERMISSION_GRANTED
        ) {
            return null
        }
        val manager = getSystemService(LocationManager::class.java)
            ?: return null
        val providers = buildList {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
                add(LocationManager.FUSED_PROVIDER)
            }
            add(LocationManager.GPS_PROVIDER)
            add(LocationManager.NETWORK_PROVIDER)
        }
        val best = providers
            .mapNotNull { provider ->
                runCatching { manager.getLastKnownLocation(provider) }
                    .getOrNull()
            }
            .maxByOrNull { it.elapsedRealtimeNanos }
            ?: return null
        val ageNanos = SystemClock.elapsedRealtimeNanos() -
            best.elapsedRealtimeNanos
        if (best.elapsedRealtimeNanos > 0L &&
            ageNanos !in 0..SEARCH_BIAS_MAX_AGE_NANOS
        ) {
            return null
        }
        return GeoPoint(best.latitude, best.longitude)
    }

    /**
     * Asks which activity the watch records while navigating
     * (issue #23), pre-selecting the last choice (Walk the first
     * time) so the common case is one tap on "Send route". The
     * route is only computed and sent after the choice, so
     * cancelling sends nothing and starts no recording.
     */
    private fun showActivityPicker(
        shared: String,
        initialActivity: ActivityType? = null,
    ) {
        pickerSharedText = shared
        pickerGpxRoute = null
        pickerGpxGoToStart = false
        showActivityPickerDialog(
            initialActivity = initialActivity,
            onChosen = { activityType ->
                startProcessing(shared, activityType)
            },
            onGarminCourse = { activityType ->
                startDirectCourseProcessing(shared, activityType)
            },
        )
    }

    /**
     * GPX variant (#106/#114): same picker, GPX send
     * afterwards, optionally with go-to-start guidance.
     */
    private fun showGpxActivityPicker(
        route: GpxRoute,
        goToStart: Boolean,
    ) {
        pickerGpxRoute = route
        pickerGpxGoToStart = goToStart
        pickerSharedText = null
        status.text = GpxParser.summary(route) +
            (if (goToStart) {
                "\nGo to start, then follow the GPX route."
            } else {
                ""
            }) +
            "\nChoose the activity to record on the watch."
        showActivityPickerDialog { activityType ->
            startGpxProcessing(route, activityType, goToStart)
        }
    }

    /**
     * Send-mode choice after a GPX file parses (#114):
     * guidance to the start first, or the GPX line only.
     * Nothing is routed or sent before this choice.
     */
    private fun showGpxModeDialog(route: GpxRoute) {
        status.text = GpxParser.summary(route) +
            "\nChoose how to send it to the watch."
        gpxModeDialog = MaterialAlertDialogBuilder(this)
            .setTitle("Send GPX route")
            .setItems(
                arrayOf(
                    "Go to start, then follow GPX" as CharSequence,
                    "Send GPX route only" as CharSequence,
                ),
            ) { _, which ->
                gpxModeDialog = null
                if (which == 0) {
                    requestGpxGoToStart(route)
                } else {
                    showGpxActivityPicker(route, goToStart = false)
                }
            }
            .setNegativeButton("Cancel") { _, _ ->
                gpxModeDialog = null
                stopPreviousShare()
                status.text = "Cancelled; nothing was sent to the watch."
            }
            .setOnCancelListener {
                gpxModeDialog = null
                stopPreviousShare()
                status.text = "Cancelled; nothing was sent to the watch."
            }
            .show()
    }

    /**
     * Go-to-start needs the current position, so it goes
     * through the same precise-location gate as a Google
     * share; the parsed GPX route is kept across the
     * permission dialog instead of asking for the file again.
     */
    private fun requestGpxGoToStart(route: GpxRoute) {
        if (mockInjection?.origin != null) {
            showGpxActivityPicker(route, goToStart = true)
            return
        }
        when (locationPermissionState()) {
            LocationPermissionState.PRECISE ->
                showGpxActivityPicker(route, goToStart = true)
            LocationPermissionState.APPROXIMATE -> {
                pendingGpxGoToStart = route
                showApproximateLocationDialog()
            }
            LocationPermissionState.DENIED -> {
                pendingGpxGoToStart = route
                requestLocationPermissions()
            }
        }
    }

    private fun showActivityPickerDialog(
        onGarminCourse: ((ActivityType) -> Unit)? = null,
        // Segment pre-selection from the place confirmation
        // (issue #150); null keeps the remembered choice.
        initialActivity: ActivityType? = null,
        onChosen: (ActivityType) -> Unit,
    ) {
        val order = ActivityType.PICKER_ORDER
        var selected = initialActivity ?: lastActivityType()
        if (pickerGpxRoute == null) {
            status.text = "Choose the activity to record on the watch."
        }
        activityPicker = MaterialAlertDialogBuilder(this)
            .setTitle("Record activity")
            .setSingleChoiceItems(
                order.map { it.label as CharSequence }.toTypedArray(),
                order.indexOf(selected),
            ) { _, which -> selected = order[which] }
            .setPositiveButton("Send route") { _, _ ->
                activityPicker = null
                pickerSharedText = null
                pickerGpxRoute = null
                pickerGpxGoToStart = false
                rememberActivityType(selected)
                onChosen(selected)
            }
            .apply {
                // Garmin course (plan B #53, plan A #50 fallback)
                // is only for Google shares; a GPX import already
                // is a course file.
                if (onGarminCourse != null) {
                    setNeutralButton("Garmin course") { _, _ ->
                        activityPicker = null
                        pickerSharedText = null
                        pickerGpxRoute = null
                        pickerGpxGoToStart = false
                        rememberActivityType(selected)
                        onGarminCourse(selected)
                    }
                }
            }
            .setNegativeButton("Cancel") { _, _ ->
                activityPicker = null
                pickerSharedText = null
                pickerGpxRoute = null
                pickerGpxGoToStart = false
                stopPreviousShare()
                status.text = "Cancelled; nothing was sent to the watch."
            }
            .setOnCancelListener {
                activityPicker = null
                pickerSharedText = null
                pickerGpxRoute = null
                pickerGpxGoToStart = false
                stopPreviousShare()
                status.text = "Cancelled; nothing was sent to the watch."
            }
            .show()
    }

    private fun lastActivityType(): ActivityType {
        val code = getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
            .getInt(PREF_ACTIVITY_CODE, ActivityType.DEFAULT.code)
        // A stored code from a newer app version must not silently
        // become "no recording" here: fall back to the default.
        return ActivityType.entries.firstOrNull { it.code == code }
            ?: ActivityType.DEFAULT
    }

    private fun rememberActivityType(activityType: ActivityType) {
        getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
            .edit()
            .putInt(PREF_ACTIVITY_CODE, activityType.code)
            .apply()
    }

    /** Picks the mock sender for a debug injection, else production. */
    private fun prepareSender() {
        val mock = mockInjection
        if (mock != null) {
            sender.cancel()
            sender = DebugMockSeam.createSender(this, mock)
            senderIsMock = true
        } else if (senderIsMock) {
            // A normal share after a mock share goes back to the
            // production WIRELESS sender.
            sender.cancel()
            sender = ConnectIqGarminRouteSender(this)
            senderIsMock = false
        }
    }

    /**
     * Route-first send (issue #65): the route goes to the watch
     * immediately, without waiting for the road-underlay fetch,
     * which runs in parallel. Only after the route transfer
     * succeeds is the fetched underlay sent as a follow-up the
     * watch merges into that exact route; a fetch failure, an
     * empty fetch, or a failed follow-up leaves the route on the
     * watch and says so in the final status. A failed route
     * transfer sends no underlay. A newer share (generation
     * change) at any stage drops the follow-up, so stale roads
     * are never sent after a newer route. The trip card preview
     * gains the roads once the fetch lands.
     */
    private fun sendRouteFirst(
        generation: Int,
        route: Route,
        simplified: List<GeoPoint>,
        activityType: ActivityType,
        priorTimings: List<PhaseTiming>,
        shareStartedAtMs: Long,
        fetchUnderlay: () -> RoadFetchResult,
        decorateFinal: (String) -> String = { it },
    ) {
        val fetchLatch = CountDownLatch(1)
        val fetchRef = AtomicReference<RoadFetchResult?>(null)
        thread {
            val result = try {
                fetchUnderlay()
            } catch (e: Exception) {
                RoadFetchResult(
                    emptyList(),
                    "road fetch failed (${e.message})",
                )
            }
            fetchRef.set(result)
            fetchLatch.countDown()
            runOnUiThread {
                if (shareGate.isCurrent(generation)) {
                    lastTrip?.let { trip ->
                        if (trip.roads != result.roads) {
                            saveTrip(trip.copy(roads = result.roads))
                        }
                    }
                }
            }
        }
        sender.send(
            route, simplified, emptyList(),
            underlayFailure = null,
            activityType = activityType,
            priorTimings = priorTimings,
            shareStartedAtMs = shareStartedAtMs,
            underlayPending = true,
            onComplete = { completion ->
                if (!shareGate.isCurrent(generation)) {
                    return@send
                }
                if (!completion.success) {
                    processingInFlight = false
                    status.text = decorateFinal(completion.message)
                    updateTripState(completion.message)
                    return@send
                }
                // The route is on its way to / shown on the watch
                // before any road data is involved (#65).
                status.text = decorateFinal(
                    completion.message.replace(
                        "road underlay pending",
                        "road underlay fetching",
                    ),
                )
                updateTripState(completion.message)
                thread {
                    fetchLatch.await()
                    val result = fetchRef.get() ?: RoadFetchResult(
                        emptyList(), "road fetch failed",
                    )
                    runOnUiThread {
                        if (!shareGate.isCurrent(generation)) {
                            return@runOnUiThread
                        }
                        if (result.roads.isEmpty()) {
                            processingInFlight = false
                            val finalMessage = combineRouteFirstMessages(
                                completion.message, null, result,
                            )
                            status.text = decorateFinal(finalMessage)
                            updateTripState(finalMessage)
                            return@runOnUiThread
                        }
                        status.text = decorateFinal(
                            "Route sent to watch. " +
                                "Sending road underlay...",
                        )
                        val roadsLabel = if (result.attempts.size > 1) {
                            "roads [" + result.attempts.joinToString(", ") {
                                "${it.endpointHost} " +
                                    "${formatSeconds(it.elapsedMs)} " +
                                    it.outcome
                            } + "]"
                        } else {
                            "roads"
                        }
                        sender.sendUnderlayUpdate(
                            route, simplified, result.roads,
                            listOf(
                                PhaseTiming(roadsLabel, result.elapsedMs),
                            ),
                            shareStartedAtMs,
                            onComplete = { underlay ->
                                if (!shareGate.isCurrent(generation)) {
                                    return@sendUnderlayUpdate
                                }
                                processingInFlight = false
                                val finalMessage =
                                    combineRouteFirstMessages(
                                        completion.message, underlay, result,
                                    )
                                status.text = decorateFinal(finalMessage)
                                updateTripState(finalMessage)
                            },
                        ) { progress ->
                            if (shareGate.isCurrent(generation)) {
                                status.text = decorateFinal(progress)
                            }
                        }
                    }
                }
            },
        ) { progress ->
            if (shareGate.isCurrent(generation)) {
                status.text = progress
            }
        }
    }

    private fun startProcessing(shared: String, activityType: ActivityType) {
        val mock = mockInjection
        prepareSender()
        processingInFlight = true
        val generation = shareGate.next()
        val shareStartedAtMs = SystemClock.elapsedRealtime()
        status.text = "Resolving destination..."
        thread {
            try {
                // Destination resolution (possibly a short-link
                // redirect chain) and the current-location fix are
                // independent; run them in parallel instead of
                // paying both waits in sequence (issue #35).
                val resolveStartedAtMs = SystemClock.elapsedRealtime()
                val originRef = AtomicReference<GeoPoint?>(null)
                val originError = AtomicReference<Exception?>(null)
                val originThread = thread {
                    try {
                        originRef.set(mock?.origin ?: currentLocation())
                    } catch (e: Exception) {
                        originError.set(e)
                    }
                }
                val sharedRoute = resolveSharedRoute(shared)
                originThread.join()
                originError.get()?.let { throw it }
                val resolvedRoute = sharedRoute
                    ?: error(
                        "No usable coordinates found in shared text. " +
                            "Name-only stops in a multi-stop share " +
                            "are not guessed; share each stop as a " +
                            "coordinate pin.",
                    )
                val resolvedDestination = resolvedRoute.destination
                val origin = originRef.get()
                    ?: error("Current location unavailable")
                // Already at the destination only counts with no
                // stops left: a multi-stop route (#110) still has
                // to pass its intermediates first.
                if (resolvedRoute.intermediates.isEmpty() &&
                    origin.distanceMetersTo(resolvedDestination) <=
                    ALREADY_ARRIVED_MAX_METERS
                ) {
                    runOnUiThread {
                        if (shareGate.isCurrent(generation)) {
                            status.text =
                                "You are already at the destination; " +
                                    "nothing was sent to the watch."
                        }
                    }
                    processingInFlight = false
                    return@thread
                }
                val resolveMs =
                    SystemClock.elapsedRealtime() - resolveStartedAtMs

                val routeStartedAtMs = SystemClock.elapsedRealtime()
                val route = if (mock?.routesJsonFor(
                        activityType.routesTravelMode,
                    ) != null
                ) {
                    GoogleRoutesRouter.parseResponse(
                        mock.routesJsonFor(activityType.routesTravelMode)!!,
                    )
                } else {
                    GoogleRoutesRouter(BuildConfig.GOOGLE_ROUTES_API_KEY)
                        .fetchRoute(
                            origin,
                            resolvedDestination,
                            activityType.routesTravelMode,
                            resolvedRoute.intermediates,
                        )
                }
                if (route.points.size < 2 ||
                    route.distanceMeters <= ALREADY_ARRIVED_MAX_METERS
                ) {
                    runOnUiThread {
                        if (shareGate.isCurrent(generation)) {
                            status.text =
                                "You are already at the destination; " +
                                    "nothing was sent to the watch."
                        }
                    }
                    processingInFlight = false
                    return@thread
                }
                val routeMs =
                    SystemClock.elapsedRealtime() - routeStartedAtMs
                val simplified = PolylineSimplifier.simplify(route.points)
                if (!shareGate.isCurrent(generation)) return@thread
                // Route first (issue #65): the underlay fetch runs
                // in parallel with the route transfer and follows
                // as a separate update, so a slow or failing
                // Overpass request cannot delay or lose the route.
                // Its failure reason still reaches the final
                // status (issue #21).
                runOnUiThread {
                    if (shareGate.isCurrent(generation)) {
                        status.text = "Sending route to watch..."
                        recordTrip(
                            TripKind.ROUTE, simplified, emptyList(),
                            distanceMeters = route.distanceMeters,
                        )
                        sendRouteFirst(
                            generation = generation,
                            route = route,
                            simplified = simplified,
                            activityType = activityType,
                            priorTimings = listOf(
                                PhaseTiming("resolve", resolveMs),
                                PhaseTiming("route", routeMs),
                            ),
                            shareStartedAtMs = shareStartedAtMs,
                            fetchUnderlay = { fetchMapLines(simplified) },
                        )
                    }
                }
            } catch (e: Exception) {
                processingInFlight = false
                runOnUiThread {
                    if (shareGate.isCurrent(generation)) {
                        status.text = "Error: ${e.message}"
                    }
                }
            }
        }
    }

    /**
     * Plan A (issue #50): write the route as a GPX course and
     * hand it to Garmin Connect, so a native activity records
     * it. No road underlay and no watch-app recording; the
     * existing "Send route" flow is unchanged. Multi-stop
     * shares (#110) and the picked activity travel mode carry
     * over, like the watch flow.
     */
    private fun startCourseProcessing(
        shared: String,
        activityType: ActivityType,
    ) {
        val mock = mockInjection
        processingInFlight = true
        val generation = shareGate.next()
        status.text = "Resolving destination..."
        thread {
            try {
                val originRef = AtomicReference<GeoPoint?>(null)
                val originError = AtomicReference<Exception?>(null)
                val originThread = thread {
                    try {
                        originRef.set(mock?.origin ?: currentLocation())
                    } catch (e: Exception) {
                        originError.set(e)
                    }
                }
                val sharedRoute = resolveSharedRoute(shared)
                originThread.join()
                originError.get()?.let { throw it }
                val resolvedRoute = sharedRoute
                    ?: error(
                        "No usable coordinates found in shared text. " +
                            "Name-only stops in a multi-stop share " +
                            "are not guessed; share each stop as a " +
                            "coordinate pin.",
                    )
                val origin = originRef.get()
                    ?: error("Current location unavailable")
                val route = if (mock?.routesJsonFor(
                        activityType.routesTravelMode,
                    ) != null
                ) {
                    GoogleRoutesRouter.parseResponse(
                        mock.routesJsonFor(activityType.routesTravelMode)!!,
                    )
                } else {
                    GoogleRoutesRouter(BuildConfig.GOOGLE_ROUTES_API_KEY)
                        .fetchRoute(
                            origin,
                            resolvedRoute.destination,
                            activityType.routesTravelMode,
                            resolvedRoute.intermediates,
                        )
                }
                val simplified = PolylineSimplifier.simplify(route.points)
                if (!shareGate.isCurrent(generation)) return@thread
                val now = Date()
                val prefix = SimpleDateFormat("MMdd-HHmm", Locale.US).format(now)
                val distanceKm = String.format(
                    Locale.US, "%.1fkm", route.distanceMeters / 1000.0,
                )
                // Devices distinguish courses by the first 15
                // characters of the name, so the timestamp leads.
                val courseName = "$prefix Route $distanceKm"
                val gpx = GpxCourse.buildGpx(
                    courseName,
                    simplified,
                    SimpleDateFormat("yyyy-MM-dd'T'HH:mm:ss'Z'", Locale.US)
                        .apply { timeZone = TimeZone.getTimeZone("UTC") }
                        .format(now),
                )
                val dir = File(cacheDir, "courses").apply { mkdirs() }
                val file = File(
                    dir, GpxCourse.fileName(prefix, "Route $distanceKm"),
                )
                file.writeText(gpx)
                processingInFlight = false
                runOnUiThread {
                    if (shareGate.isCurrent(generation)) {
                        openCourseInGarminConnect(
                            file, courseName, simplified.size,
                        )
                    }
                }
            } catch (e: Exception) {
                processingInFlight = false
                runOnUiThread {
                    if (shareGate.isCurrent(generation)) {
                        status.text = "Error: ${e.message}"
                    }
                }
            }
        }
    }


    /**
     * Resolves a Google share and fetches its route for the
     * course flows (plan A/B). Blocking; background thread only.
     * Multi-stop shares (#110) and the picked travel mode carry
     * over, like the watch flow.
     */
    private fun fetchCourseRoute(
        shared: String,
        activityType: ActivityType,
    ): Route {
        val mock = mockInjection
        val originRef = AtomicReference<GeoPoint?>(null)
        val originError = AtomicReference<Exception?>(null)
        val originThread = thread {
            try {
                originRef.set(mock?.origin ?: currentLocation())
            } catch (e: Exception) {
                originError.set(e)
            }
        }
        val sharedRoute = resolveSharedRoute(shared)
        originThread.join()
        originError.get()?.let { throw it }
        val resolvedRoute = sharedRoute
            ?: error(
                "No usable coordinates found in shared text. " +
                    "Name-only stops in a multi-stop share " +
                    "are not guessed; share each stop as a " +
                    "coordinate pin.",
            )
        val origin = originRef.get()
            ?: error("Current location unavailable")
        val recorded = mock?.routesJsonFor(activityType.routesTravelMode)
        return if (recorded != null) {
            GoogleRoutesRouter.parseResponse(recorded)
        } else {
            GoogleRoutesRouter(BuildConfig.GOOGLE_ROUTES_API_KEY)
                .fetchRoute(
                    origin,
                    resolvedRoute.destination,
                    activityType.routesTravelMode,
                    resolvedRoute.intermediates,
                )
        }
    }

    /**
     * Plan B (issue #53): serve the route as a course FIT file
     * from a one-shot loopback HTTP server and tell the watch
     * app to download it and offer Press Start, so a native
     * activity starts without the Garmin Connect save/send/
     * select steps of plan A. Plan A stays as the fallback
     * offered when the direct path fails.
     */
    private fun startDirectCourseProcessing(shared: String, activityType: ActivityType) {
        processingInFlight = true
        val generation = shareGate.next()
        courseServer?.stop()
        courseNotifier?.cancel()
        status.text = "Resolving destination..."
        thread {
            try {
                val route = fetchCourseRoute(shared, activityType)
                val simplified = PolylineSimplifier.simplify(route.points)
                if (!shareGate.isCurrent(generation)) return@thread
                val now = Date()
                val prefix = SimpleDateFormat("MMdd-HHmmss", Locale.US).format(now)
                val unique = "%03x".format(SecureRandom().nextInt(0x1000))
                val distanceKm = String.format(
                    Locale.US, "%.1fkm", route.distanceMeters / 1000.0,
                )
                // Devices may distinguish courses by only the first
                // 15 characters, so the timestamp and random suffix
                // must both fit inside that prefix.
                val courseName = "$prefix-$unique Route $distanceKm"
                val fit = FitCourse.buildFitCourse(
                    courseName,
                    simplified,
                    now.time / 1000L,
                    serialNumber = SecureRandom().nextInt().toLong() and 0xFFFFFFFFL,
                )
                val gpx = GpxCourse.buildGpx(
                    courseName,
                    simplified,
                    SimpleDateFormat("yyyy-MM-dd'T'HH:mm:ss'Z'", Locale.US)
                        .apply { timeZone = TimeZone.getTimeZone("UTC") }
                        .format(now),
                ).toByteArray(Charsets.UTF_8)
                runOnUiThread {
                    if (!shareGate.isCurrent(generation)) return@runOnUiThread
                    val server = CourseServer(
                        fit,
                        gpx,
                        onServed = { kind ->
                            runOnUiThread {
                                if (shareGate.isCurrent(generation)) {
                                    status.text =
                                        "Course \"$courseName\" downloaded " +
                                            "to the watch ($kind, " +
                                            "${simplified.size} points). " +
                                            "Press Start on the watch to " +
                                            "begin the native activity."
                                }
                            }
                        },
                        onStopped = {
                            runOnUiThread {
                                if (shareGate.isCurrent(generation) &&
                                    courseServer?.servedCount == 0
                                ) {
                                    status.text =
                                        "The watch did not download the " +
                                            "course in time. Share again, " +
                                            "or use the Garmin Connect " +
                                            "course flow instead."
                                }
                            }
                        },
                    )
                    courseServer = server
                    processingInFlight = false
                    val port = server.start()
                    status.text =
                        "Course \"$courseName\" ready. Opening Maps " +
                            "Route on the watch..."
                    val notifier = CourseWatchNotifier(this)
                    courseNotifier = notifier
                    notifier.notifyCourse(port, server.token, courseName) { error ->
                        if (!shareGate.isCurrent(generation)) {
                            return@notifyCourse
                        }
                        if (error == null) {
                            status.text =
                                "Course \"$courseName\" sent to the " +
                                    "watch. Accept the app prompt if " +
                                    "shown; the watch downloads the " +
                                    "course and offers Press Start."
                        } else {
                            server.stop()
                            offerPlanAFallback(shared, activityType, error)
                        }
                    }
                }
            } catch (e: Exception) {
                processingInFlight = false
                runOnUiThread {
                    if (shareGate.isCurrent(generation)) {
                        status.text = "Error: ${e.message}"
                    }
                }
            }
        }
    }

    /** Offers the plan A Garmin Connect flow after a B failure. */
    private fun offerPlanAFallback(shared: String, activityType: ActivityType, error: String) {
        status.text = "Direct course transfer failed: $error"
        activityPicker = MaterialAlertDialogBuilder(this)
            .setTitle("Garmin course")
            .setMessage(
                "Direct transfer to the watch failed:\n$error\n\n" +
                    "Open the course in Garmin Connect instead " +
                    "(save, send to watch, then pick the course)?",
            )
            .setPositiveButton("Garmin Connect") { _, _ ->
                activityPicker = null
                startCourseProcessing(shared, activityType)
            }
            .setNegativeButton("Cancel") { _, _ -> activityPicker = null }
            .show()
    }

    /**
     * Opens the GPX in Garmin Connect. Garmin Connect does not
     * appear in ACTION_SEND choosers for application/gpx+xml,
     * but does handle opening a .gpx file (ACTION_VIEW), so VIEW
     * targeted at its package is tried first, then a VIEW
     * chooser, then a SEND chooser as a last resort. Whether
     * Garmin Connect accepts the file as a course is a
     * real-device check (issue #50).
     */
    private fun openCourseInGarminConnect(
        file: File,
        courseName: String,
        pointCount: Int,
    ) {
        val uri = FileProvider.getUriForFile(
            this, "$packageName.fileprovider", file,
        )
        val guidance = "Course \"$courseName\" ($pointCount points). " +
            "In Garmin Connect: save it as a course (choose the course " +
            "type), send it to the watch, then start a native activity " +
            "and pick the course under Navigation."
        val viewIntent = Intent(Intent.ACTION_VIEW).apply {
            setDataAndType(uri, GPX_MIME_TYPE)
            addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
            clipData = ClipData.newRawUri(courseName, uri)
        }
        val targeted = Intent(viewIntent).setPackage(GARMIN_CONNECT_PACKAGE)
        try {
            if (packageManager.resolveActivity(targeted, 0) != null) {
                startActivity(targeted)
                status.text = "Opened the GPX in Garmin Connect. $guidance"
                return
            }
        } catch (e: ActivityNotFoundException) {
            // Fall through to the chooser.
        }
        try {
            startActivity(Intent.createChooser(viewIntent, "Open GPX course"))
            status.text = "Choose Garmin Connect to import the course. $guidance"
        } catch (e: ActivityNotFoundException) {
            val sendIntent = Intent(Intent.ACTION_SEND).apply {
                type = GPX_MIME_TYPE
                putExtra(Intent.EXTRA_STREAM, uri)
                addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
                clipData = ClipData.newRawUri(courseName, uri)
            }
            try {
                startActivity(
                    Intent.createChooser(sendIntent, "Share GPX course"),
                )
                status.text = "Share the GPX to Garmin Connect. $guidance"
            } catch (e2: ActivityNotFoundException) {
                status.text = "No app can open the GPX course. $guidance"
            }
        }
    }

    /**
     * GPX import (issue #106): system file picker. No location
     * permission is needed to send a GPX route -- its start is
     * in the file -- so this path skips the permission gate the
     * Google-routed share needs.
     */
    private fun openGpxFile() {
        val intent = Intent(Intent.ACTION_OPEN_DOCUMENT).apply {
            addCategory(Intent.CATEGORY_OPENABLE)
            // Many exporters/file managers label GPX with a
            // generic type, so accept any file and let the
            // parser fail closed with a reason instead.
            type = "*/*"
            putExtra(
                Intent.EXTRA_MIME_TYPES,
                arrayOf(
                    "application/gpx+xml",
                    "application/xml",
                    "text/xml",
                    "application/octet-stream",
                    "*/*",
                ),
            )
        }
        @Suppress("DEPRECATION")
        startActivityForResult(intent, REQUEST_OPEN_GPX)
    }

    @Deprecated("Activity result API kept minimal for #106")
    override fun onActivityResult(
        requestCode: Int,
        resultCode: Int,
        data: Intent?,
    ) {
        super.onActivityResult(requestCode, resultCode, data)
        if (requestCode != REQUEST_OPEN_GPX) return
        val uri = data?.data
        if (resultCode != RESULT_OK || uri == null) {
            status.text = "Cancelled; nothing was sent to the watch."
            return
        }
        stopPreviousShare()
        activityPicker?.dismiss()
        activityPicker = null
        pendingSharedText = null
        handleGpxUri(uri)
    }

    /** GPX Uri from a VIEW data or SEND stream extra, if any. */
    private fun gpxUriFromIntent(intent: Intent?): Uri? {
        if (intent == null) return null
        return when (intent.action) {
            Intent.ACTION_VIEW -> intent.data
            Intent.ACTION_SEND -> {
                @Suppress("DEPRECATION")
                intent.getParcelableExtra<Uri>(Intent.EXTRA_STREAM)
            }
            else -> null
        }
    }

    /**
     * Reads and parses a GPX file off the UI thread. Only a
     * successfully parsed route reaches the activity picker;
     * every failure shows its reason and sends nothing, so an
     * old route is never (re)started by a broken file (#106).
     */
    private fun handleGpxUri(uri: Uri) {
        val generation = shareGate.next()
        processingInFlight = true
        status.text = "Reading GPX file..."
        thread {
            try {
                val route = GpxParser.parse(readGpxText(uri))
                runOnUiThread {
                    processingInFlight = false
                    if (shareGate.isCurrent(generation)) {
                        showGpxModeDialog(route)
                    }
                }
            } catch (e: Exception) {
                runOnUiThread {
                    processingInFlight = false
                    if (shareGate.isCurrent(generation)) {
                        status.text = "Error: ${e.message} " +
                            "Nothing was sent to the watch."
                    }
                }
            }
        }
    }

    /** Bounded GPX read: oversized files fail with a reason. */
    private fun readGpxText(uri: Uri): String {
        val input = contentResolver.openInputStream(uri)
            ?: error("Could not open the GPX file.")
        return input.use { stream ->
            val buffer = ByteArray(64 * 1024)
            val bytes = java.io.ByteArrayOutputStream()
            while (true) {
                val read = stream.read(buffer)
                if (read < 0) break
                bytes.write(buffer, 0, read)
                require(bytes.size() <= GpxParser.MAX_FILE_BYTES) {
                    "GPX file is too large " +
                        "(over ${GpxParser.MAX_FILE_BYTES / (1024 * 1024)} MB); " +
                        "split or simplify it first."
                }
            }
            bytes.toString(Charsets.UTF_8.name())
        }
    }

    /**
     * Sends a parsed GPX route through the existing transfer
     * (#106, go-to-start #114): simplified to the watch point
     * budget and sent route-first (issue #65), with the
     * road/trail underlay (paths and tracks included, unlike
     * road routes) fetched in parallel and following as an
     * update. Recording starts with the route, as for a
     * Google-routed share.
     */
    private fun startGpxProcessing(
        route: GpxRoute,
        activityType: ActivityType,
        goToStart: Boolean,
    ) {
        val mock = mockInjection
        prepareSender()
        processingInFlight = true
        val generation = shareGate.next()
        val startedAtMs = SystemClock.elapsedRealtime()
        status.text = if (goToStart) {
            "Routing to the GPX start..."
        } else {
            "Sending route to watch..."
        }
        thread {
            try {
                // Go to start (#114): one combined line, one
                // transfer, one recording start. Near the
                // start the approach leg (and the Routes
                // call) is omitted. A failed approach route
                // sends nothing instead of silently dropping
                // the guidance.
                var note = ""
                val plan = if (!goToStart) {
                    null
                } else {
                    val origin = mock?.origin ?: currentLocation()
                        ?: error("Current location unavailable")
                    if (GoToStartPlanner.isNearStart(origin, route)) {
                        note = "Already near the GPX start; " +
                            "guidance to the start was omitted.\n"
                        GoToStartPlanner.plan(origin, null, route)
                    } else {
                        val approach = if (
                            mock?.routesResponseJson != null
                        ) {
                            GoogleRoutesRouter.parseResponse(
                                mock.routesResponseJson,
                            )
                        } else {
                            GoogleRoutesRouter(
                                BuildConfig.GOOGLE_ROUTES_API_KEY,
                            ).fetchRoute(
                                origin,
                                route.start,
                                activityType.routesTravelMode,
                            )
                        }
                        GoToStartPlanner.plan(origin, approach, route)
                    }
                }
                val sendRoute = plan?.route ?: route.toRoute()
                val simplified = plan?.simplified
                    ?: route.simplifiedForWatch()
                if (plan != null && !plan.approachOmitted) {
                    note = String.format(
                        Locale.US,
                        "Go to start: %.1f km to the GPX start, " +
                            "then follow the GPX route.\n",
                        plan.approachDistanceMeters / 1_000.0,
                    )
                }
                if (!shareGate.isCurrent(generation)) return@thread
                runOnUiThread {
                    if (shareGate.isCurrent(generation)) {
                        status.text = "Sending route to watch..."
                        recordTrip(
                            TripKind.GPX, simplified, emptyList(),
                            distanceMeters = sendRoute.distanceMeters,
                        )
                        sendRouteFirst(
                            generation = generation,
                            route = sendRoute,
                            simplified = simplified,
                            activityType = activityType,
                            priorTimings = emptyList(),
                            shareStartedAtMs = startedAtMs,
                            fetchUnderlay = {
                                fetchMapLines(
                                    simplified,
                                    highwayClasses = OverpassRoads
                                        .SURROUNDING_HIGHWAY_CLASSES,
                                )
                            },
                            decorateFinal = { message ->
                                GpxParser.summary(route) +
                                    "\n" + note + message
                            },
                        )
                    }
                }
            } catch (e: Exception) {
                processingInFlight = false
                runOnUiThread {
                    if (shareGate.isCurrent(generation)) {
                        status.text = "Error: ${e.message}"
                    }
                }
            }
        }
    }

    /**
     * Surrounding-map entry (issue #107). Permission first, like
     * a share; the actual fetch/send is [startSurroundingMap].
     */
    private fun requestSurroundingMap() {
        stopPreviousShare()
        activityPicker?.dismiss()
        activityPicker = null
        pendingSharedText = null
        if (mockInjection?.origin != null) {
            startSurroundingMap()
            return
        }
        when (locationPermissionState()) {
            LocationPermissionState.PRECISE -> startSurroundingMap()
            LocationPermissionState.APPROXIMATE -> {
                pendingSurroundingMap = true
                showApproximateLocationDialog()
            }
            LocationPermissionState.DENIED -> {
                pendingSurroundingMap = true
                requestLocationPermissions()
            }
        }
    }

    /**
     * Fetches roads around the current location and sends them
     * as a route-less map. Manual sends only (no continuous
     * re-fetch): each tap is one Overpass query and at most a
     * 600-point / 3-chunk transfer. A failed fetch still sends
     * an empty map centered here, so a stale map from somewhere
     * else is never left on the watch as if it were current;
     * the status text carries the failure reason.
     */
    private fun startSurroundingMap() {
        val mock = mockInjection
        prepareSender()
        processingInFlight = true
        val generation = shareGate.next()
        val startedAtMs = SystemClock.elapsedRealtime()
        status.text = "Fetching surrounding roads..."
        thread {
            try {
                val center = mock?.origin ?: currentLocation()
                    ?: error("Current location unavailable")
                val roadResult = fetchMapLines(
                    listOf(center), surroundingCenter = center,
                )
                if (!shareGate.isCurrent(generation)) return@thread
                runOnUiThread {
                    if (shareGate.isCurrent(generation)) {
                        recordTrip(
                            TripKind.SURROUNDING_MAP, emptyList(),
                            roadResult.roads,
                            radiusMeters =
                                OverpassRoads.SURROUNDING_RADIUS_METERS.toInt(),
                        )
                        sender.sendSurroundingMap(
                            center,
                            roadResult.roads,
                            OverpassRoads.SURROUNDING_RADIUS_METERS.toInt(),
                            roadResult.failureReason,
                            listOf(PhaseTiming("roads", roadResult.elapsedMs)),
                            startedAtMs,
                        ) { message ->
                            processingInFlight = false
                            if (shareGate.isCurrent(generation)) {
                                status.text = if (
                                    roadResult.failureReason != null
                                ) {
                                    message + "\nRoad fetch failed: " +
                                        roadResult.failureReason +
                                        "; an empty map was sent so the " +
                                        "old map is not shown as current."
                                } else {
                                    message
                                }
                                updateTripState(message)
                            }
                        }
                    }
                }
            } catch (e: Exception) {
                processingInFlight = false
                runOnUiThread {
                    if (shareGate.isCurrent(generation)) {
                        status.text = "Error: ${e.message}"
                    }
                }
            }
        }
    }


    /** Selected detailed-map layers, persisted across launches. */
    private fun selectedLayers(): Set<MapLayer> =
        MapLayer.decode(
            getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
                .getString(PREF_LAYERS, null),
        )

    private fun layersButtonText(selection: Set<MapLayer>): String =
        if (selection.isEmpty()) {
            "Map layers: none"
        } else {
            "Map layers: " + MapLayer.entries
                .filter { it in selection }
                .joinToString(", ") { it.label }
        }

    private fun showLayerPicker() {
        val current = selectedLayers()
        val checked = MapLayer.entries
            .map { it in current }
            .toBooleanArray()
        AlertDialog.Builder(this)
            .setTitle("Map layers")
            .setMessage(
                "Layers are generated on this phone and sent to " +
                    "the watch. Changing the selection takes " +
                    "effect on the next send (re-send to watch).",
            )
            .setMultiChoiceItems(
                MapLayer.entries.map { it.label }.toTypedArray(),
                checked,
            ) { _, which, isChecked -> checked[which] = isChecked }
            .setPositiveButton("Save") { _, _ ->
                val selection = MapLayer.entries
                    .filterIndexed { index, _ -> checked[index] }
                    .toSet()
                getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
                    .edit()
                    .putString(PREF_LAYERS, MapLayer.encode(selection))
                    .apply()
                layersButton.text = layersButtonText(selection)
                status.text = layersButtonText(selection) +
                    ". Send the route or map again to update " +
                    "the watch."
            }
            .setNegativeButton("Cancel", null)
            .show()
    }

    /**
     * Fetches the selected map layers for a route corridor or a
     * surrounding map (issue #112): OSM layers from Overpass,
     * contours generated from elevation tiles, all sharing the
     * 600-point budget. When contours are on, the other layers
     * are capped to half the budget first so contours are not
     * crowded out entirely in dense areas (#111 budget split).
     * Contour failure degrades to no contours, never no route.
     * Debug mock shares use recorded responses only, so contour
     * tiles are not fetched for them.
     */
    private fun fetchMapLines(
        routePoints: List<GeoPoint>,
        highwayClasses: List<String>? = null,
        surroundingCenter: GeoPoint? = null,
        preview: Boolean = false,
    ): RoadFetchResult {
        val layers = selectedLayers()
        val mock = mockInjection
        val overpass = if (mock?.overpassResponseJson != null) {
            OverpassRoads(
                endpoints = listOf(
                    "https://overpass.example.invalid/api/interpreter",
                ),
                queryPoster = { _, _, _ -> mock.overpassResponseJson },
            )
        } else {
            OverpassRoads()
        }
        // Phone preview (issue #152): dense roads under the
        // preview budget, not the watch's 600 points. Contours
        // are skipped in the preview: generating them costs a
        // tile fetch per mode switch, and the watch send still
        // includes them when selected.
        val base = if (surroundingCenter != null) {
            overpass.fetchSurroundingRoadsResult(
                surroundingCenter,
                layers,
                maxTotalPoints = if (preview) {
                    OverpassRoads.PREVIEW_POINT_BUDGET
                } else {
                    OverpassRoads.MAX_TOTAL_POINTS
                },
                detailRadiusMeters = if (preview) {
                    OverpassRoads.SURROUNDING_RADIUS_METERS
                } else {
                    OverpassRoads.SURROUNDING_DETAIL_RADIUS_METERS
                },
            )
        } else if (preview) {
            overpass.fetchRoadsResult(
                routePoints,
                paddingMeters = OverpassRoads.PREVIEW_PADDING_METERS,
                highwayClasses = OverpassRoads.PREVIEW_HIGHWAY_CLASSES,
                layers = layers,
                detailRadiusMeters = OverpassRoads.PREVIEW_PADDING_METERS,
                maxTotalPoints = OverpassRoads.PREVIEW_POINT_BUDGET,
            )
        } else {
            overpass.fetchRoadsResult(
                routePoints,
                highwayClasses = highwayClasses,
                layers = layers,
            )
        }
        if (preview || MapLayer.CONTOURS !in layers || mock != null) {
            return base
        }
        val center = surroundingCenter ?: GeoPoint(
            routePoints.map { it.lat }.average(),
            routePoints.map { it.lon }.average(),
        )
        val extent = if (surroundingCenter != null) {
            OverpassRoads.SURROUNDING_RADIUS_METERS * 2
        } else {
            val box = OverpassRoads.boundingBox(routePoints, 0.0)
            maxOf(box.widthMeters, box.heightMeters)
                .coerceIn(800.0, ContourGenerator.MAX_EXTENT_METERS)
        }
        val contours = ContourGenerator().fetchContours(center, extent)
        if (contours.lines.isEmpty()) {
            val reason = contours.failureReason
            return if (reason == null) {
                base
            } else {
                base.copy(
                    failureReason = listOfNotNull(
                        base.failureReason, "contours: $reason",
                    ).joinToString("; "),
                )
            }
        }
        val others = LayerBudget.apply(
            base.roads, LayerBudget.MAX_TOTAL_POINTS / 2,
        )
        val remaining = LayerBudget.MAX_TOTAL_POINTS -
            others.sumOf { it.points.size }
        // Keep the split explicit: LayerBudget priority alone
        // would refill the budget with roads and crowd the
        // contours out again.
        val contourKept = LayerBudget.apply(contours.lines, remaining)
        val merged = (others + contourKept).sortedWith(
            compareBy({ it.kind.drawOrder }, { it.kind.code }),
        )
        return base.copy(roads = merged)
    }

    private fun resolveSharedRoute(shared: String): SharedRoute? {
        DestinationExtractor.extractRoute(shared)?.let { return it }
        val shortLink = DestinationExtractor.findShortLink(shared) ?: return null
        // Short links may redirect several times before the final URL that
        // carries coordinates; follow the chain (bounded) manually.
        return ShortLinkResolver.resolveRoute(shortLink) { url ->
            fetchRedirectLocation(url)
        }
    }

    /** Returns the Location header of a redirect response, or null otherwise. */
    private fun fetchRedirectLocation(url: String): String? {
        val conn = URL(url).openConnection() as HttpURLConnection
        conn.instanceFollowRedirects = false
        conn.connectTimeout = 10_000
        conn.readTimeout = 10_000
        try {
            if (conn.responseCode !in 300..399) return null
            return conn.getHeaderField("Location")
        } finally {
            conn.disconnect()
        }
    }

    /**
     * Current location for the route origin. Uses the freshest last-known
     * location when it is recent; otherwise requests a fresh fix instead of
     * failing on a stale or missing last-known location (e.g. right after a
     * reboot). A stale last-known location is only a fallback if the fresh
     * fix fails. Called on a background thread; may block while waiting.
     */
    private fun currentLocation(): GeoPoint? {
        // Approximate-only permission is deliberately not enough here:
        // it can place the walking-route origin far from the user.
        if (checkSelfPermission(Manifest.permission.ACCESS_FINE_LOCATION) !=
            PackageManager.PERMISSION_GRANTED
        ) {
            return null
        }
        val manager = getSystemService(LocationManager::class.java) ?: return null
        val providers = buildList {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
                add(LocationManager.FUSED_PROVIDER)
            }
            add(LocationManager.GPS_PROVIDER)
            add(LocationManager.NETWORK_PROVIDER)
        }
        val lastKnown = providers
            .mapNotNull { provider ->
                runCatching { manager.getLastKnownLocation(provider) }.getOrNull()
            }
            .maxByOrNull { it.elapsedRealtimeNanos }
        if (lastKnown != null && isFresh(lastKnown) && isAccurate(lastKnown)) {
            return GeoPoint(lastKnown.latitude, lastKnown.longitude)
        }
        val fresh = requestFreshLocation(manager, providers)
        val best = fresh ?: lastKnown?.takeIf { isAccurate(it) }
        if (best == null) {
            val inaccurate = fresh ?: lastKnown
            if (inaccurate != null) {
                error(
                    LocationQualityPolicy.inaccurateMessage(
                        inaccurate.takeIf { it.hasAccuracy() }?.accuracy,
                    ),
                )
            }
            return null
        }
        return GeoPoint(best.latitude, best.longitude)
    }

    private fun isFresh(location: Location): Boolean {
        if (location.elapsedRealtimeNanos <= 0L) return false
        val ageNanos = SystemClock.elapsedRealtimeNanos() - location.elapsedRealtimeNanos
        return ageNanos in 0..FRESH_LOCATION_MAX_AGE_NANOS
    }

    /**
     * Tries each enabled provider until one returns an accurate fix.
     * An inaccurate fix is returned only when no provider does better,
     * so the caller can explain the accuracy instead of routing from it.
     */
    private fun requestFreshLocation(
        manager: LocationManager,
        providers: List<String>,
    ): Location? {
        var bestInaccurate: Location? = null
        for (provider in providers) {
            val enabled = runCatching { manager.isProviderEnabled(provider) }
                .getOrDefault(false)
            if (!enabled) continue
            val location = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
                requestCurrentLocation(manager, provider)
            } else {
                requestSingleUpdate(manager, provider)
            } ?: continue
            if (isAccurate(location)) return location
            if (bestInaccurate == null ||
                location.accuracy < bestInaccurate.accuracy
            ) {
                bestInaccurate = location
            }
        }
        return bestInaccurate
    }

    private fun isAccurate(location: Location): Boolean =
        LocationQualityPolicy.isUsable(location.hasAccuracy(), location.accuracy)

    /** API 30+ one-shot fix, blocking the calling (background) thread. */
    // Caller guards on SDK >= R; lint cannot see across the function boundary.
    @SuppressLint("NewApi")
    private fun requestCurrentLocation(manager: LocationManager, provider: String): Location? {
        val result = AtomicReference<Location?>(null)
        val latch = CountDownLatch(1)
        val cancellation = CancellationSignal()
        val directExecutor = Executor { runnable -> runnable.run() }
        return try {
            // The consumer may receive null when no fix is available.
            manager.getCurrentLocation(provider, cancellation, directExecutor) { location ->
                result.set(location)
                latch.countDown()
            }
            if (!latch.await(FRESH_LOCATION_TIMEOUT_SECONDS, TimeUnit.SECONDS)) {
                cancellation.cancel()
                null
            } else {
                result.get()
            }
        } catch (e: SecurityException) {
            null
        } catch (e: IllegalArgumentException) {
            null
        }
    }

    /** Pre-API 30 fallback: one update via a listener, then unregister. */
    private fun requestSingleUpdate(manager: LocationManager, provider: String): Location? {
        val result = AtomicReference<Location?>(null)
        val latch = CountDownLatch(1)
        val listener = object : LocationListener {
            override fun onLocationChanged(location: Location) {
                result.set(location)
                latch.countDown()
            }

            override fun onProviderEnabled(provider: String) {}
            override fun onProviderDisabled(provider: String) {}

            @Deprecated("Deprecated in API 29")
            override fun onStatusChanged(provider: String, status: Int, extras: Bundle) {}
        }
        return try {
            manager.requestLocationUpdates(
                provider,
                0L,
                0f,
                listener,
                Looper.getMainLooper(),
            )
            latch.await(FRESH_LOCATION_TIMEOUT_SECONDS, TimeUnit.SECONDS)
            result.get()
        } catch (e: SecurityException) {
            null
        } catch (e: IllegalArgumentException) {
            null
        } finally {
            runCatching { manager.removeUpdates(listener) }
        }
    }

    companion object {
        private const val REQUEST_LOCATION_PERMISSION = 1
        private const val REQUEST_OPEN_GPX = 2
        private const val STATE_PENDING_SHARED = "pending_shared"
        private const val STATE_PICKER_SHARED = "picker_shared"
        private const val STATE_PICKER_GPX = "picker_gpx"
        private const val STATE_PICKER_GPX_GO_TO_START =
            "picker_gpx_go_to_start"
        private const val STATE_PROCESSING = "processing"
        private const val PREFS_NAME = "maps_instinct"
        private const val PREF_ACTIVITY_CODE = "activity_type_code"
        const val PREF_LAYERS = "map_layers"
        const val PREF_TRIP = "last_trip"
        private const val GARMIN_CONNECT_PACKAGE =
            "com.garmin.android.apps.connectmobile"
        private const val GPX_MIME_TYPE = "application/gpx+xml"

        /**
         * Top/bottom padding for the status text. On Android 15+ (API 35,
         * where edge-to-edge is enforced for targetSdk 35) the content sits
         * behind the system bars and the action bar, so both heights are
         * added. Below that the system already reserves the space.
         */
        internal fun edgeToEdgePaddingPx(
            basePx: Int,
            systemBarInsetPx: Int,
            actionBarHeightPx: Int,
            sdkInt: Int,
        ): Int {
            return if (sdkInt >= 35) {
                basePx + systemBarInsetPx + actionBarHeightPx
            } else {
                basePx
            }
        }
        /** Origin this close to the destination counts as arrived. */
        const val ALREADY_ARRIVED_MAX_METERS = 25.0
        const val FRESH_LOCATION_MAX_AGE_NANOS = 2 * 60 * 1_000_000_000L
        const val FRESH_LOCATION_TIMEOUT_SECONDS = 15L

        /** Last-known location older than this does not bias search. */
        const val SEARCH_BIAS_MAX_AGE_NANOS = 30 * 60 * 1_000_000_000L
    }
}
