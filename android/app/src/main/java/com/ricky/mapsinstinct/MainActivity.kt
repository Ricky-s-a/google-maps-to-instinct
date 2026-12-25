package com.ricky.mapsinstinct

import android.Manifest
import android.annotation.SuppressLint
import android.app.Activity
import android.app.AlertDialog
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
import android.util.TypedValue
import android.view.WindowInsets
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
import java.util.Locale
import java.util.TimeZone
import java.util.concurrent.atomic.AtomicReference
import kotlin.concurrent.thread

class MainActivity : Activity() {

    private lateinit var status: TextView
    // Created in onCreate: the activity is not attached yet during
    // field initialization, so applicationContext is unavailable.
    private lateinit var sender: ConnectIqGarminRouteSender

    /** Incremented per share so stale background work cannot send. */
    @Volatile private var processingGeneration = 0

    /** Shared text waiting for the location-permission result, if any. */
    private var pendingSharedText: String? = null

    /** Activity picker currently shown, if any (issue #23). */
    private var activityPicker: AlertDialog? = null

    /** Permission explanation dialog currently shown, if any (issue #57). */
    private var permissionDialog: AlertDialog? = null

    /** True while the system permission dialog result is still pending. */
    private var locationPermissionRequestInFlight = false

    /** Plan B course server / notifier, while a course is offered. */
    private var courseServer: CourseServer? = null
    private var courseNotifier: CourseWatchNotifier? = null

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        sender = ConnectIqGarminRouteSender(this)
        status = TextView(this).apply {
            textSize = 18f
            text = "Starting..."
            setPadding(BASE_PADDING_PX, BASE_PADDING_PX, BASE_PADDING_PX, BASE_PADDING_PX)
            // targetSdk 35 enforces edge-to-edge on Android 15+: the content
            // view is laid out from the top of the screen, behind the status
            // bar and the framework ActionBar. Without insets padding the
            // status text is drawn underneath the opaque action bar and the
            // screen looks blank (seen on a real Pixel 9a, issue #17).
            setOnApplyWindowInsetsListener { view, insets ->
                val (insetTop, insetBottom) = systemBarInsets(insets)
                view.setPadding(
                    BASE_PADDING_PX,
                    edgeToEdgePaddingPx(
                        BASE_PADDING_PX,
                        insetTop,
                        actionBarHeightPx(),
                        Build.VERSION.SDK_INT,
                    ),
                    BASE_PADDING_PX,
                    edgeToEdgePaddingPx(BASE_PADDING_PX, insetBottom, 0, Build.VERSION.SDK_INT),
                )
                insets
            }
        }
        setContentView(status)
        handleIntent(intent)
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

    private fun actionBarHeightPx(): Int {
        val value = TypedValue()
        return if (theme.resolveAttribute(android.R.attr.actionBarSize, value, true)) {
            TypedValue.complexToDimensionPixelSize(value.data, resources.displayMetrics)
        } else {
            (56 * resources.displayMetrics.density).toInt()
        }
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        setIntent(intent)
        handleIntent(intent)
    }

    private fun handleIntent(intent: Intent?) {
        val shared = intent?.getStringExtra(Intent.EXTRA_TEXT)
        // A new share supersedes any picker or processing still open
        // for the previous one.
        activityPicker?.dismiss()
        activityPicker = null
        permissionDialog?.dismiss()
        permissionDialog = null
        if (shared.isNullOrBlank()) {
            pendingSharedText = null
            status.text = "Share a destination from Google Maps to this app."
            return
        }
        when (locationPermissionState()) {
            LocationPermissionState.PRECISE -> showActivityPicker(shared)
            LocationPermissionState.APPROXIMATE -> {
                // Keep the shared text so granting precise location can
                // resume without re-sharing. Approximate location is too
                // imprecise to use as a walking-route origin.
                pendingSharedText = shared
                showApproximateLocationDialog()
            }
            LocationPermissionState.DENIED -> {
                // Keep the shared text and resume in
                // onRequestPermissionsResult, so the first share does not
                // fail and need re-sharing.
                pendingSharedText = shared
                requestLocationPermissions()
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
                showActivityPicker(shared)
            }
            LocationPermissionState.APPROXIMATE -> showApproximateLocationDialog()
            LocationPermissionState.DENIED -> showLocationDeniedDialog()
        }
    }

    override fun onResume() {
        super.onResume()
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
                    showActivityPicker(shared)
                }
                LocationPermissionState.APPROXIMATE -> showApproximateLocationDialog()
                LocationPermissionState.DENIED -> showLocationDeniedDialog()
            }
        }
    }

    private fun showApproximateLocationDialog() {
        status.text =
            "Approximate location only; precise location is needed for the route origin."
        permissionDialog = AlertDialog.Builder(this)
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
        permissionDialog = AlertDialog.Builder(this)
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
        pendingSharedText = null
        status.text = "Cancelled; nothing was sent to the watch."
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
        processingGeneration += 1
        activityPicker?.dismiss()
        activityPicker = null
        permissionDialog?.dismiss()
        permissionDialog = null
        if (::sender.isInitialized) sender.cancel()
        courseServer?.stop()
        courseNotifier?.cancel()
        super.onDestroy()
    }

    /**
     * Asks which activity the watch records while navigating
     * (issue #23), pre-selecting the last choice (Walk the first
     * time) so the common case is one tap on "Send route". The
     * route is only computed and sent after the choice, so
     * cancelling sends nothing and starts no recording.
     */
    private fun showActivityPicker(shared: String) {
        val order = ActivityType.PICKER_ORDER
        var selected = lastActivityType()
        status.text = "Choose the activity to record on the watch."
        activityPicker = AlertDialog.Builder(this)
            .setTitle("Record activity")
            .setSingleChoiceItems(
                order.map { it.label as CharSequence }.toTypedArray(),
                order.indexOf(selected),
            ) { _, which -> selected = order[which] }
            .setPositiveButton("Send route") { _, _ ->
                activityPicker = null
                rememberActivityType(selected)
                startProcessing(shared, selected)
            }
            .setNeutralButton("Garmin course") { _, _ ->
                activityPicker = null
                rememberActivityType(selected)
                startDirectCourseProcessing(shared, selected)
            }
            .setNegativeButton("Cancel") { _, _ ->
                activityPicker = null
                status.text = "Cancelled; nothing was sent to the watch."
            }
            .setOnCancelListener {
                activityPicker = null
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

    private fun startProcessing(shared: String, activityType: ActivityType) {
        val generation = ++processingGeneration
        val shareStartedAtMs = SystemClock.elapsedRealtime()
        status.text = "Resolving destination..."
        thread {
            try {
                val fetched = fetchRoute(shared, activityType)
                val route = fetched.route
                val resolveMs = fetched.resolveMs
                val routeMs = fetched.routeMs
                val simplified = PolylineSimplifier.simplify(route.points)
                if (generation != processingGeneration) return@thread
                runOnUiThread {
                    if (generation == processingGeneration) {
                        status.text = "Fetching surrounding roads..."
                    }
                }
                // The underlay is best-effort: a slow or failing Overpass
                // request must not lose the route itself. The failure
                // reason travels with the send so the final status can
                // say why there is no underlay (issue #21).
                val roadResult = OverpassRoads().fetchRoadsResult(simplified)
                val roadsLabel = if (roadResult.attempts.size > 1) {
                    "roads [" + roadResult.attempts.joinToString(", ") {
                        "${it.endpointHost} ${formatSeconds(it.elapsedMs)} ${it.outcome}"
                    } + "]"
                } else {
                    "roads"
                }
                val priorTimings = listOf(
                    PhaseTiming("resolve", resolveMs),
                    PhaseTiming("route", routeMs),
                    PhaseTiming(roadsLabel, roadResult.elapsedMs),
                )
                runOnUiThread {
                    if (generation == processingGeneration) {
                        sender.send(
                            route, simplified, roadResult.roads,
                            roadResult.failureReason, activityType,
                            priorTimings, shareStartedAtMs,
                        ) { message ->
                            if (generation == processingGeneration) {
                                status.text = message
                            }
                        }
                    }
                }
            } catch (e: AlreadyArrivedException) {
                runOnUiThread {
                    if (generation == processingGeneration) {
                        status.text =
                            "You are already at the destination; " +
                                "nothing was sent to the watch."
                    }
                }
            } catch (e: Exception) {
                runOnUiThread {
                    if (generation == processingGeneration) {
                        status.text = "Error: ${e.message}"
                    }
                }
            }
        }
    }

    private class AlreadyArrivedException : Exception()

    private data class FetchedRoute(
        val route: Route,
        val resolveMs: Long,
        val routeMs: Long,
    )

    /**
     * Resolves the destination, fixes the current location and
     * fetches the route for the selected activity. Destination resolution (possibly
     * a short-link redirect chain) and the current-location fix
     * are independent; run them in parallel instead of paying
     * both waits in sequence (issue #35). Blocking; background
     * thread only.
     */
    private fun fetchRoute(shared: String, activityType: ActivityType): FetchedRoute {
        val resolveStartedAtMs = SystemClock.elapsedRealtime()
        val originRef = AtomicReference<GeoPoint?>(null)
        val originError = AtomicReference<Exception?>(null)
        val originThread = thread {
            try {
                originRef.set(currentLocation())
            } catch (e: Exception) {
                originError.set(e)
            }
        }
        val destination = resolveDestination(shared)
        originThread.join()
        originError.get()?.let { throw it }
        val resolvedDestination = destination
            ?: error("No coordinates found in shared text")
        val origin = originRef.get()
            ?: error("Current location unavailable")
        if (origin.distanceMetersTo(resolvedDestination) <=
            ALREADY_ARRIVED_MAX_METERS
        ) {
            throw AlreadyArrivedException()
        }
        val resolveMs = SystemClock.elapsedRealtime() - resolveStartedAtMs

        val routeStartedAtMs = SystemClock.elapsedRealtime()
        val route = GoogleRoutesRouter(BuildConfig.GOOGLE_ROUTES_API_KEY)
            .fetchRoute(origin, resolvedDestination, activityType.routesTravelMode)
        if (route.points.size < 2 ||
            route.distanceMeters <= ALREADY_ARRIVED_MAX_METERS
        ) {
            throw AlreadyArrivedException()
        }
        val routeMs = SystemClock.elapsedRealtime() - routeStartedAtMs
        return FetchedRoute(route, resolveMs, routeMs)
    }

    /**
     * Plan A (issue #50): write the route as a GPX course and
     * hand it to Garmin Connect, so a native activity records
     * it. No road underlay and no watch-app recording; the
     * existing "Send route" flow is unchanged.
     */
    private fun startCourseProcessing(shared: String, activityType: ActivityType) {
        val generation = ++processingGeneration
        status.text = "Resolving destination..."
        thread {
            try {
                val route = fetchRoute(shared, activityType).route
                // Same simplification as the watch flow (<=200
                // points); native course following does not need
                // the full polyline density.
                val simplified = PolylineSimplifier.simplify(route.points)
                if (generation != processingGeneration) return@thread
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
                val file = File(dir, GpxCourse.fileName(prefix, "Route $distanceKm"))
                file.writeText(gpx)
                runOnUiThread {
                    if (generation == processingGeneration) {
                        openCourseInGarminConnect(file, courseName, simplified.size)
                    }
                }
            } catch (e: AlreadyArrivedException) {
                runOnUiThread {
                    if (generation == processingGeneration) {
                        status.text =
                            "You are already at the destination; " +
                                "nothing was sent to the watch."
                    }
                }
            } catch (e: Exception) {
                runOnUiThread {
                    if (generation == processingGeneration) {
                        status.text = "Error: ${e.message}"
                    }
                }
            }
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
        val generation = ++processingGeneration
        courseServer?.stop()
        courseNotifier?.cancel()
        status.text = "Resolving destination..."
        thread {
            try {
                val route = fetchRoute(shared, activityType).route
                val simplified = PolylineSimplifier.simplify(route.points)
                if (generation != processingGeneration) return@thread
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
                    if (generation != processingGeneration) return@runOnUiThread
                    val server = CourseServer(
                        fit,
                        gpx,
                        onServed = { kind ->
                            runOnUiThread {
                                if (generation == processingGeneration) {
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
                                if (generation == processingGeneration &&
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
                    val port = server.start()
                    status.text =
                        "Course \"$courseName\" ready. Opening Maps " +
                            "Route on the watch..."
                    val notifier = CourseWatchNotifier(this)
                    courseNotifier = notifier
                    notifier.notifyCourse(port, server.token, courseName) { error ->
                        if (generation != processingGeneration) {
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
                runOnUiThread {
                    if (generation == processingGeneration) {
                        status.text = "Error: ${e.message}"
                    }
                }
            }
        }
    }

    /** Offers the plan A Garmin Connect flow after a B failure. */
    private fun offerPlanAFallback(shared: String, activityType: ActivityType, error: String) {
        status.text = "Direct course transfer failed: $error"
        activityPicker = AlertDialog.Builder(this)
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
    private fun openCourseInGarminConnect(file: File, courseName: String, pointCount: Int) {
        val uri = FileProvider.getUriForFile(this, "$packageName.fileprovider", file)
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
                startActivity(Intent.createChooser(sendIntent, "Share GPX course"))
                status.text = "Share the GPX to Garmin Connect. $guidance"
            } catch (e2: ActivityNotFoundException) {
                status.text = "No app can open the GPX course. $guidance"
            }
        }
    }

    private fun resolveDestination(shared: String): GeoPoint? {
        DestinationExtractor.extract(shared)?.let { return it }
        val shortLink = DestinationExtractor.findShortLink(shared) ?: return null
        // Short links may redirect several times before the final URL that
        // carries coordinates; follow the chain (bounded) manually.
        return ShortLinkResolver.resolve(shortLink) { url -> fetchRedirectLocation(url) }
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
        private const val PREFS_NAME = "maps_instinct"
        private const val PREF_ACTIVITY_CODE = "activity_type_code"
        private const val GARMIN_CONNECT_PACKAGE =
            "com.garmin.android.apps.connectmobile"
        private const val GPX_MIME_TYPE = "application/gpx+xml"
        private const val BASE_PADDING_PX = 48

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
    }
}
