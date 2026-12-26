package com.ricky.mapsinstinct

import android.Manifest
import androidx.appcompat.app.AlertDialog
import android.content.Intent
import android.content.res.Configuration
import android.graphics.Bitmap
import android.graphics.Canvas
import android.net.Uri
import android.os.Looper
import android.view.View
import android.view.ViewGroup
import android.widget.Button
import android.widget.EditText
import android.widget.ListView
import android.widget.TextView
import androidx.test.core.app.ActivityScenario
import androidx.test.core.app.ApplicationProvider
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode
import org.robolectric.shadows.ShadowDialog
import java.io.File
import java.io.FileOutputStream

/**
 * JVM (Robolectric) coverage of the share-intent UI path (issue #43).
 *
 * These tests deliberately stop at the activity picker: route
 * computation, Overpass and the Connect IQ send are covered by the
 * recorded-response pipeline test and the fake-gateway sender tests,
 * because [MainActivity] currently constructs its router, road
 * fetcher and sender directly. Injecting fakes into the activity
 * needs a small production seam, which is intentionally not part of
 * this test-infrastructure change (see docs/android-simulator-tests.md).
 *
 * The same scenarios run on a real emulator from
 * `src/androidTest` (MainActivityInstrumentedTest).
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class MainActivityRobolectricTest {

    private fun shareIntent(text: String = SHARED_TEXT): Intent =
        Intent(ApplicationProvider.getApplicationContext(), MainActivity::class.java).apply {
            action = Intent.ACTION_SEND
            type = "text/plain"
            putExtra(Intent.EXTRA_TEXT, text)
        }

    private fun grantPreciseLocation() {
        shadowOf(RuntimeEnvironment.getApplication()).grantPermissions(
            Manifest.permission.ACCESS_FINE_LOCATION,
            Manifest.permission.ACCESS_COARSE_LOCATION,
        )
    }

    private fun idle() {
        shadowOf(Looper.getMainLooper()).idle()
    }

    private fun textsIn(root: View): List<String> {
        val texts = mutableListOf<String>()
        fun walk(view: View) {
            if (view is TextView) texts.add(view.text?.toString().orEmpty())
            if (view is ViewGroup) {
                for (i in 0 until view.childCount) walk(view.getChildAt(i))
            }
        }
        walk(root)
        return texts
    }

    private fun statusText(activity: MainActivity): String =
        textsIn(activity.window.decorView).joinToString("\n")

    private fun latestDialog(): AlertDialog? =
        ShadowDialog.getLatestDialog() as? AlertDialog

    private fun dialogTexts(dialog: AlertDialog): List<String> =
        textsIn(dialog.window!!.decorView)

    private fun clickDialogButton(dialog: AlertDialog, label: String) {
        fun find(view: View): Button? {
            if (view is Button && view.text?.toString() == label) return view
            if (view is ViewGroup) {
                for (i in 0 until view.childCount) {
                    find(view.getChildAt(i))?.let { return it }
                }
            }
            return null
        }
        val button = find(dialog.window!!.decorView)
        assertNotNull("dialog button '$label' not found in ${dialogTexts(dialog)}", button)
        button!!.performClick()
        idle()
    }

    @Test
    fun launchWithoutShareShowsVersionAndSharePrompt() {
        ActivityScenario.launch<MainActivity>(
            Intent(ApplicationProvider.getApplicationContext(), MainActivity::class.java),
        ).use { scenario ->
            scenario.onActivity { activity ->
                val status = statusText(activity)
                assertTrue(status, status.contains("Maps to Instinct"))
                assertTrue(
                    status,
                    status.contains("Googleマップから目的地を共有"),
                )
            }
        }
    }

    @Test
    fun shareWithoutLocationPermissionRequestsFineAndCoarse() {
        ActivityScenario.launch<MainActivity>(shareIntent()).use { scenario ->
            scenario.onActivity { activity ->
                assertTrue(
                    statusText(activity),
                    statusText(activity).contains("Location permission is needed"),
                )
                val requested =
                    shadowOf(activity).lastRequestedPermission?.requestedPermissions
                assertNotNull("no permission request was recorded", requested)
                assertTrue(
                    requested!!.toList().toString(),
                    Manifest.permission.ACCESS_FINE_LOCATION in requested,
                )
                assertTrue(
                    requested.toList().toString(),
                    Manifest.permission.ACCESS_COARSE_LOCATION in requested,
                )
                // No picker (and therefore no route/send) before permission.
                assertTrue(latestDialog()?.isShowing != true)
            }
        }
    }

    @Test
    fun shareWithApproximateLocationOnlyExplainsPreciseIsNeeded() {
        shadowOf(RuntimeEnvironment.getApplication()).grantPermissions(
            Manifest.permission.ACCESS_COARSE_LOCATION,
        )
        ActivityScenario.launch<MainActivity>(shareIntent()).use { scenario ->
            scenario.onActivity { activity ->
                assertTrue(
                    statusText(activity),
                    statusText(activity).contains("Approximate location only"),
                )
                val dialog = latestDialog()
                assertNotNull(dialog)
                assertTrue(dialog!!.isShowing)
                assertTrue(
                    dialogTexts(dialog).toString(),
                    dialogTexts(dialog).any { it.contains("Precise location needed") },
                )
            }
        }
    }

    @Test
    fun permissionGrantResumesKeptShareIntoPicker() {
        ActivityScenario.launch<MainActivity>(shareIntent()).use { scenario ->
            scenario.onActivity { activity ->
                grantPreciseLocation()
                activity.onRequestPermissionsResult(
                    1,
                    arrayOf(
                        Manifest.permission.ACCESS_FINE_LOCATION,
                        Manifest.permission.ACCESS_COARSE_LOCATION,
                    ),
                    intArrayOf(
                        android.content.pm.PackageManager.PERMISSION_GRANTED,
                        android.content.pm.PackageManager.PERMISSION_GRANTED,
                    ),
                )
                idle()
                assertTrue(
                    statusText(activity),
                    statusText(activity).contains("Choose the activity"),
                )
                val dialog = latestDialog()
                assertNotNull(dialog)
                assertTrue(dialog!!.isShowing)
                assertTrue(
                    dialogTexts(dialog).toString(),
                    dialogTexts(dialog).any { it.contains("Record activity") },
                )
            }
        }
    }

    @Test
    fun shareWithPreciseLocationShowsPickerAndCancelSendsNothing() {
        grantPreciseLocation()
        ActivityScenario.launch<MainActivity>(shareIntent()).use { scenario ->
            scenario.onActivity { activity ->
                assertTrue(
                    statusText(activity),
                    statusText(activity).contains("Choose the activity"),
                )
                val dialog = latestDialog()
                assertNotNull(dialog)
                assertTrue(dialog!!.isShowing)
                val texts = dialogTexts(dialog)
                assertTrue(texts.toString(), texts.any { it == "Walk" })
                // The picker list scrolls with 8 entries (Motorbike
                // added in #105), so the last rows may not be
                // rendered; assert on the adapter contents instead.
                val list = dialog.listView
                val labels = (0 until list.adapter.count).map {
                    list.adapter.getItem(it).toString()
                }
                assertTrue(labels.toString(), labels.contains("Motorbike"))
                assertTrue(labels.toString(), labels.contains("No recording"))
                clickDialogButton(dialog, "Cancel")
                assertFalse(dialog.isShowing)
                assertTrue(
                    statusText(activity),
                    statusText(activity)
                        .contains("Cancelled; nothing was sent to the watch."),
                )
            }
        }
    }

    @Test
    fun recreateWhilePickerOpenRestoresPickerOnce() {
        grantPreciseLocation()
        ActivityScenario.launch<MainActivity>(shareIntent()).use { scenario ->
            scenario.onActivity {
                assertTrue(latestDialog()?.isShowing == true)
            }
            scenario.recreate()
            idle()
            scenario.onActivity { activity ->
                assertTrue(
                    statusText(activity),
                    statusText(activity).contains("Choose the activity"),
                )
                val dialog = latestDialog()
                assertNotNull(dialog)
                assertTrue(dialog!!.isShowing)
                assertTrue(
                    dialogTexts(dialog).toString(),
                    dialogTexts(dialog).any { it.contains("Record activity") },
                )
            }
        }
    }

    @Test
    fun configurationChangeKeepsPickerAndActivity() {
        grantPreciseLocation()
        val controller = Robolectric.buildActivity(MainActivity::class.java, shareIntent())
            .setup()
        try {
            val activity = controller.get()
            assertTrue(latestDialog()?.isShowing == true)
            val landscape = Configuration(activity.resources.configuration).apply {
                orientation = Configuration.ORIENTATION_LANDSCAPE
                screenWidthDp = 800
                screenHeightDp = 360
            }
            // The manifest declares configChanges for orientation, so
            // rotation must not recreate the activity or drop the picker.
            controller.configurationChange(landscape)
            idle()
            assertTrue(controller.get() === activity)
            assertTrue(latestDialog()?.isShowing == true)
            assertTrue(
                statusText(activity),
                statusText(activity).contains("Choose the activity"),
            )
        } finally {
            controller.close()
        }
    }

    @Test
    fun consecutiveSharesSupersedePickerViaOnNewIntent() {
        grantPreciseLocation()
        val controller = Robolectric.buildActivity(MainActivity::class.java, shareIntent())
            .setup()
        try {
            val firstDialog = latestDialog()
            assertNotNull(firstDialog)
            assertTrue(firstDialog!!.isShowing)

            // A second share delivered to the singleTop activity
            // (onNewIntent) replaces the picker instead of stacking.
            controller.newIntent(shareIntent(SECOND_SHARED_TEXT))
            idle()
            assertFalse(firstDialog.isShowing)
            val secondDialog = latestDialog()
            assertNotNull(secondDialog)
            assertTrue(secondDialog!!.isShowing)
            assertTrue(
                statusText(controller.get()),
                statusText(controller.get()).contains("Choose the activity"),
            )

            // A blank share supersedes the picker and returns to the
            // idle prompt; nothing is processed or sent.
            controller.newIntent(shareIntent(""))
            idle()
            assertFalse(secondDialog.isShowing)
            assertTrue(
                statusText(controller.get()),
                statusText(controller.get())
                    .contains("Googleマップから目的地を共有"),
            )
        } finally {
            controller.close()
        }
    }

    @Test
    fun pickerScreenshotIsRenderedToPng() {
        grantPreciseLocation()
        ActivityScenario.launch<MainActivity>(shareIntent()).use { scenario ->
            scenario.onActivity { activity ->
                val dialog = latestDialog()
                assertNotNull(dialog)
                assertTrue(dialog!!.isShowing)
                val decor = dialog.window!!.decorView
                val width = 1080
                val height = 1600
                decor.measure(
                    View.MeasureSpec.makeMeasureSpec(width, View.MeasureSpec.EXACTLY),
                    View.MeasureSpec.makeMeasureSpec(height, View.MeasureSpec.EXACTLY),
                )
                decor.layout(0, 0, width, height)
                val bitmap = Bitmap.createBitmap(width, height, Bitmap.Config.ARGB_8888)
                decor.draw(Canvas(bitmap))

                // Native graphics must actually paint text/background,
                // not a single blank colour.
                val colours = HashSet<Int>()
                var y = 0
                while (y < height) {
                    var x = 0
                    while (x < width) {
                        colours.add(bitmap.getPixel(x, y))
                        x += 16
                    }
                    y += 16
                }
                assertTrue("screenshot looks blank: $colours", colours.size > 4)

                val outDir = File("build/robolectric-screenshots").apply { mkdirs() }
                val outFile = File(outDir, "main-activity-picker.png")
                FileOutputStream(outFile).use { stream ->
                    assertTrue(bitmap.compress(Bitmap.CompressFormat.PNG, 100, stream))
                }
                assertTrue(outFile.absolutePath, outFile.length() > 1_000)
                assertEquals(width, bitmap.width)
                assertEquals(height, bitmap.height)
            }
        }
    }

    /**
     * Recorded-fixture intent for place search (issues #105,
     * #150): synthetic places, one recorded route per travel
     * mode (different distance/duration, so a segment switch is
     * observable), and synthetic OSM grid roads. Extra keys are
     * literals: they exist only in the debug source set.
     */
    private fun placeSearchIntent(): Intent =
        Intent(
            ApplicationProvider.getApplicationContext(),
            MainActivity::class.java,
        ).apply {
            putExtra("com.ricky.mapsinstinct.mock.ENABLED", true)
            putExtra("com.ricky.mapsinstinct.mock.ORIGIN_LAT", 35.681236)
            putExtra("com.ricky.mapsinstinct.mock.ORIGIN_LON", 139.767125)
            putExtra(
                "com.ricky.mapsinstinct.mock.PLACES_JSON",
                """
                {"places": [
                  {"displayName": {"text": "Example Station"},
                   "formattedAddress": "1 Example Town, Tokyo",
                   "location": {"latitude": 35.714167,
                                "longitude": 139.777222}},
                  {"displayName": {"text": "Example Station"},
                   "formattedAddress": "9 Other Town, Osaka",
                   "location": {"latitude": 34.702485,
                                "longitude": 135.495951}}
                ]}
                """.trimIndent(),
            )
            // Walk: 4.2 km / 55 min.
            putExtra(
                "com.ricky.mapsinstinct.mock.ROUTES_JSON",
                "{\"routes\": [{\"distanceMeters\": 4200," +
                    "\"duration\": \"3300s\"," +
                    "\"polyline\": {\"encodedPolyline\": " +
                    "\"w~wxEqgatYgi@qGod@kHod@fEod@wQar@s_@\"}}]}",
            )
            // Bicycle: 3.9 km / 15 min.
            putExtra(
                "com.ricky.mapsinstinct.mock.ROUTES_JSON_BICYCLE",
                "{\"routes\": [{\"distanceMeters\": 3900," +
                    "\"duration\": \"900s\"," +
                    "\"polyline\": {\"encodedPolyline\": " +
                    "\"w~wxEqgatYwu@m]_q@oK_q@kHar@wI\"}}]}",
            )
            // Drive (motorbike): 5.1 km / 12 min.
            putExtra(
                "com.ricky.mapsinstinct.mock.ROUTES_JSON_DRIVE",
                "{\"routes\": [{\"distanceMeters\": 5100," +
                    "\"duration\": \"720s\"," +
                    "\"polyline\": {\"encodedPolyline\": " +
                    "\"w~wxEqgatYw\\\\pk@o}@oK_jA_q@qe@cl@\"}}]}",
            )
            putExtra(
                "com.ricky.mapsinstinct.mock.OVERPASS_JSON",
                denseUrbanOverpassJson(),
            )
        }


    /**
     * Dense synthetic street grid (issue #152): residential
     * blocks every ~150 m plus footways, a primary and a
     * secondary diagonal, so confirmation screenshots show a
     * map-like preview instead of six lines. Synthetic
     * coordinates only; no real map data.
     */
    private fun denseUrbanOverpassJson(): String {
        val elements = StringBuilder()
        var id = 0
        fun way(highway: String, points: List<Pair<Double, Double>>) {
            id += 1
            if (elements.isNotEmpty()) elements.append(',')
            elements.append(
                "{\"type\":\"way\",\"id\":$id," +
                    "\"tags\":{\"highway\":\"$highway\"}," +
                    "\"geometry\":[",
            )
            points.forEachIndexed { index, (lat, lon) ->
                if (index > 0) elements.append(',')
                elements.append(
                    "{\"lat\":$lat,\"lon\":$lon}",
                )
            }
            elements.append("]}")
        }
        // East-west and north-south residential streets.
        var lat = 35.6780
        while (lat <= 35.7180) {
            way(
                "residential",
                (0..8).map { lat to 139.7540 + it * 0.0045 },
            )
            // Offset footway beside every street.
            way(
                "footway",
                (0..8).map { lat + 0.0004 to 139.7540 + it * 0.0045 },
            )
            lat += 0.00135
        }
        var lon = 139.7540
        while (lon <= 139.7900) {
            way(
                "residential",
                (0..8).map { 35.6780 + it * 0.005 to lon },
            )
            lon += 0.00165
        }
        way(
            "primary",
            listOf(
                35.6780 to 139.7580,
                35.6950 to 139.7700,
                35.7180 to 139.7800,
            ),
        )
        way(
            "secondary",
            listOf(
                35.6800 to 139.7880,
                35.6980 to 139.7720,
                35.7160 to 139.7600,
            ),
        )
        way(
            "tertiary",
            listOf(
                35.6880 to 139.7540,
                35.6960 to 139.7720,
                35.7040 to 139.7900,
            ),
        )
        return "{\"version\":0.6,\"elements\":[$elements]}"
    }

    private fun <T : View> findView(
        root: View,
        type: Class<T>,
        match: (T) -> Boolean,
    ): T? {
        if (type.isInstance(root) && match(type.cast(root))) {
            return type.cast(root)
        }
        if (root is ViewGroup) {
            for (i in 0 until root.childCount) {
                findView(root.getChildAt(i), type, match)?.let { return it }
            }
        }
        return null
    }

    private fun findByTag(activity: MainActivity, tag: String): View? =
        findView(activity.window.decorView, View::class.java) {
            it.tag == tag
        }

    /** Searches, picks the first candidate, waits for the preview. */
    private fun openPlaceConfirmation(activity: MainActivity) {
        val decor = activity.window.decorView
        val input = findView(decor, EditText::class.java) { true }
        assertNotNull("search input not found", input)
        input!!.setText("Example Station")
        val search = findView(decor, Button::class.java) {
            it.text?.toString() == "探す"
        }
        assertNotNull("search button not found", search)
        search!!.performClick()
        // Search runs on a background thread; wait for the
        // candidate dialog to appear on the main looper.
        var dialog = latestDialog()
        var waitedMs = 0
        while ((dialog == null || !dialog.isShowing) && waitedMs < 5_000) {
            Thread.sleep(50)
            idle()
            waitedMs += 50
            dialog = latestDialog()
        }
        assertNotNull("candidate dialog not shown", dialog)
        val candidateTexts = dialogTexts(dialog!!).joinToString("\n")
        assertTrue(candidateTexts, candidateTexts.contains("Example Town"))
        assertTrue(candidateTexts, candidateTexts.contains("Other Town"))
        // Picking a candidate only opens the confirmation screen;
        // nothing is routed to the watch or sent yet.
        val list = findView(
            dialog.window!!.decorView, ListView::class.java,
        ) { true }
        assertNotNull("candidate list not found", list)
        list!!.performItemClick(
            list.getChildAt(0) ?: list, 0, list.getItemIdAtPosition(0),
        )
        idle()
        assertNotNull(
            "confirmation screen not shown",
            findByTag(activity, "place-confirm-screen"),
        )
        // The walk preview (recorded route + OSM roads) loads on a
        // background thread.
        val summary = waitForStatus(activity, "4.2 km")
        assertTrue(summary, summary.contains("約55分"))
    }

    private fun renderToPng(activity: MainActivity, name: String) {
        val decor = activity.window.decorView
        val width = 1080
        val height = 2400
        decor.measure(
            View.MeasureSpec.makeMeasureSpec(width, View.MeasureSpec.EXACTLY),
            View.MeasureSpec.makeMeasureSpec(height, View.MeasureSpec.EXACTLY),
        )
        decor.layout(0, 0, width, height)
        val bitmap = Bitmap.createBitmap(width, height, Bitmap.Config.ARGB_8888)
        decor.draw(Canvas(bitmap))
        val colours = HashSet<Int>()
        var y = 0
        while (y < height) {
            var x = 0
            while (x < width) {
                colours.add(bitmap.getPixel(x, y))
                x += 16
            }
            y += 16
        }
        assertTrue("$name screenshot looks blank: $colours", colours.size > 4)
        val outDir = File("build/robolectric-screenshots").apply { mkdirs() }
        val outFile = File(outDir, name)
        FileOutputStream(outFile).use { stream ->
            assertTrue(bitmap.compress(Bitmap.CompressFormat.PNG, 100, stream))
        }
        assertTrue(outFile.absolutePath, outFile.length() > 1_000)
    }

    @Test
    fun placeSearchConfirmationShowsMapSheetAndModeSwitch() {
        ActivityScenario.launch<MainActivity>(placeSearchIntent()).use { scenario ->
            scenario.onActivity { activity ->
                openPlaceConfirmation(activity)
                val texts = statusText(activity)
                // Bottom sheet: destination, address, segment,
                // one large send button, attribution.
                for (expected in listOf(
                    "Example Station",
                    "1 Example Town, Tokyo",
                    "徒歩", "自転車", "バイク",
                    "時計へ送る",
                    "OpenStreetMap",
                )) {
                    assertTrue(
                        "$expected missing from $texts",
                        texts.contains(expected),
                    )
                }
                assertNotNull(findByTag(activity, "place-confirm-map"))
                assertNotNull(findByTag(activity, "place-confirm-sheet"))
                assertNotNull(findByTag(activity, "place-confirm-topbar"))
                val send = findByTag(activity, "place-confirm-send")
                assertNotNull(send)
                assertTrue(send!!.isEnabled)
                renderToPng(activity, "place-confirm-walk.png")

                // Segment switch re-computes route, distance and
                // duration from the per-mode recorded response.
                findByTag(activity, "place-mode-BIKE")!!.performClick()
                idle()
                var summary = waitForStatus(activity, "3.9 km")
                assertTrue(summary, summary.contains("約15分"))
                renderToPng(activity, "place-confirm-bike.png")

                findByTag(activity, "place-mode-MOTO")!!.performClick()
                idle()
                summary = waitForStatus(activity, "5.1 km")
                assertTrue(summary, summary.contains("約12分"))

                // Back to bicycle (cached preview), then the big
                // send button opens the existing activity picker
                // pre-selected to Cycling.
                findByTag(activity, "place-mode-BIKE")!!.performClick()
                idle()
                summary = waitForStatus(activity, "3.9 km")
                assertTrue(summary, summary.contains("約15分"))
                findByTag(activity, "place-confirm-send")!!.performClick()
                idle()
                val picker = latestDialog()
                assertNotNull("activity picker not shown", picker)
                val pickerList = picker!!.listView
                val pickerLabels = (0 until pickerList.adapter.count).map {
                    pickerList.adapter.getItem(it).toString()
                }
                assertTrue(pickerLabels.toString(), pickerLabels.contains("Motorbike"))
                assertTrue(pickerLabels.toString(), pickerLabels.contains("Cycling"))
                assertEquals(
                    pickerLabels.toString(),
                    pickerLabels.indexOf("Cycling"),
                    pickerList.checkedItemPosition,
                )
                clickDialogButton(picker, "Cancel")
                assertTrue(
                    statusText(activity),
                    statusText(activity).contains("nothing was sent"),
                )
            }
        }
    }

    @Test
    fun placeConfirmationBackAndClearSendNothing() {
        ActivityScenario.launch<MainActivity>(placeSearchIntent()).use { scenario ->
            scenario.onActivity { activity ->
                openPlaceConfirmation(activity)
                // Back returns to the candidate list.
                findByTag(activity, "place-confirm-back")!!.performClick()
                idle()
                val dialog = latestDialog()
                assertNotNull("candidate dialog not reshown", dialog)
                assertTrue(dialog!!.isShowing)
                val list = findView(
                    dialog.window!!.decorView, ListView::class.java,
                ) { true }
                list!!.performItemClick(
                    list.getChildAt(0) ?: list, 0,
                    list.getItemIdAtPosition(0),
                )
                idle()
                waitForStatus(activity, "4.2 km")
                // Clear returns to the entry screen with the query
                // emptied; nothing was sent either way.
                findByTag(activity, "place-confirm-clear")!!.performClick()
                idle()
                assertTrue(
                    statusText(activity),
                    statusText(activity).contains("nothing was sent"),
                )
                val input = findView(
                    activity.window.decorView, EditText::class.java,
                ) { true }
                assertEquals("", input!!.text.toString())
            }
        }
    }

    @Test
    @Config(qualifiers = "night")
    fun placeConfirmationDarkScreenshot() {
        ActivityScenario.launch<MainActivity>(placeSearchIntent()).use { scenario ->
            scenario.onActivity { activity ->
                openPlaceConfirmation(activity)
                renderToPng(activity, "place-confirm-dark.png")
            }
        }
    }

    private fun nameShareIntent(placesJson: String): Intent =
        Intent(
            ApplicationProvider.getApplicationContext(),
            MainActivity::class.java,
        ).apply {
            action = Intent.ACTION_SEND
            type = "text/plain"
            // Name-only place share (#58): no coordinate anywhere,
            // only a viewport that must not be used as destination.
            putExtra(
                Intent.EXTRA_TEXT,
                "https://www.google.com/maps/place/Example+Station/" +
                    "@35.695,139.780,14z",
            )
            putExtra("com.ricky.mapsinstinct.mock.ENABLED", true)
            putExtra("com.ricky.mapsinstinct.mock.ORIGIN_LAT", 35.681236)
            putExtra("com.ricky.mapsinstinct.mock.ORIGIN_LON", 139.767125)
            putExtra("com.ricky.mapsinstinct.mock.PLACES_JSON", placesJson)
        }

    private fun awaitDialog(): AlertDialog? {
        var dialog = latestDialog()
        var waitedMs = 0
        while ((dialog == null || !dialog.isShowing) && waitedMs < 5_000) {
            Thread.sleep(50)
            idle()
            waitedMs += 50
            dialog = latestDialog()
        }
        return dialog
    }

    @Test
    fun nameOnlyShareConfirmsCandidateBeforePicker() {
        // Synthetic Places fixture (#58): two same-named stations,
        // so the user must tell them apart by address/distance.
        val placesJson = """
            {"places": [
              {"displayName": {"text": "Example Station"},
               "formattedAddress": "1 Example Town, Tokyo",
               "location": {"latitude": 35.714167,
                            "longitude": 139.777222}},
              {"displayName": {"text": "Example Station"},
               "formattedAddress": "9 Other Town, Osaka",
               "location": {"latitude": 34.702485,
                            "longitude": 135.495951}}
            ]}
        """.trimIndent()
        ActivityScenario.launch<MainActivity>(
            nameShareIntent(placesJson),
        ).use { scenario ->
            scenario.onActivity { activity ->
                // No activity picker yet: candidates come first and
                // nothing is routed or sent before confirmation.
                val dialog = awaitDialog()
                assertNotNull("candidate dialog not shown", dialog)
                val candidateTexts =
                    dialogTexts(dialog!!).joinToString("\n")
                assertTrue(candidateTexts, candidateTexts.contains("Example Town"))
                assertTrue(candidateTexts, candidateTexts.contains("Other Town"))
                assertTrue(candidateTexts, candidateTexts.contains("km away"))
                val list = dialog.listView
                assertNotNull("candidate list not found", list)
                list.performItemClick(
                    list.getChildAt(0) ?: list, 0,
                    list.getItemIdAtPosition(0),
                )
                idle()
                // Confirmation is the map preview + bottom sheet
                // screen (#150), shared with place search. This
                // fixture injects no recorded route, so the sheet
                // falls back to the straight-line distance and
                // the send button still works.
                assertNotNull(
                    "confirmation screen not shown",
                    findByTag(activity, "place-confirm-screen"),
                )
                val confirmTexts = waitForStatus(activity, "直線で")
                assertTrue(confirmTexts, confirmTexts.contains("Example Station"))
                assertTrue(confirmTexts, confirmTexts.contains("Example Town"))
                assertTrue(confirmTexts, confirmTexts.contains("時計へ送る"))
                renderToPng(activity, "name-share-confirmation.png")
                // Only after confirmation does the activity picker
                // appear; cancelling it still sends nothing.
                findByTag(activity, "place-confirm-send")!!.performClick()
                idle()
                val picker = latestDialog()
                assertNotNull("activity picker not shown", picker)
                val pickerList = picker!!.listView
                val pickerLabels = (0 until pickerList.adapter.count).map {
                    pickerList.adapter.getItem(it).toString()
                }
                assertTrue(pickerLabels.toString(), pickerLabels.contains("Walk"))
                clickDialogButton(picker, "Cancel")
                assertTrue(
                    statusText(activity),
                    statusText(activity).contains("nothing was sent"),
                )
            }
        }
    }

    @Test
    fun nameOnlyShareWithNoCandidatesSendsNothing() {
        ActivityScenario.launch<MainActivity>(
            nameShareIntent("""{"places": []}"""),
        ).use { scenario ->
            scenario.onActivity { activity ->
                var waitedMs = 0
                while (!statusText(activity).contains("No places found") &&
                    waitedMs < 5_000
                ) {
                    Thread.sleep(50)
                    idle()
                    waitedMs += 50
                }
                val status = statusText(activity)
                assertTrue(status, status.contains("No places found"))
                assertTrue(status, status.contains("Nothing was sent"))
                assertTrue(status, status.contains("Share the place again"))
                val dialog = latestDialog()
                assertTrue(
                    "no picker/candidate dialog expected",
                    dialog == null || !dialog.isShowing,
                )
            }
        }
    }

    @Test
    fun multiStopNameShareGuidesReshareWithoutPicker() {
        grantPreciseLocation()
        val text = "https://www.google.com/maps/dir/35.681236,139.767125/" +
            "Example+Station/35.710063,139.810700"
        ActivityScenario.launch<MainActivity>(shareIntent(text)).use { scenario ->
            scenario.onActivity { activity ->
                val status = statusText(activity)
                assertTrue(status, status.contains("Nothing was sent"))
                assertTrue(status, status.contains("coordinate pin"))
                val dialog = latestDialog()
                assertTrue(
                    "no picker expected for an ambiguous share",
                    dialog == null || !dialog.isShowing,
                )
            }
        }
    }

    private fun gpxIntent(gpx: String): Intent {
        val uri = Uri.parse("content://synthetic/route.gpx")
        org.robolectric.Shadows.shadowOf(
            RuntimeEnvironment.getApplication().contentResolver,
        ).registerInputStream(
            uri,
            java.io.ByteArrayInputStream(gpx.toByteArray(Charsets.UTF_8)),
        )
        return Intent(
            ApplicationProvider.getApplicationContext(),
            MainActivity::class.java,
        ).apply {
            action = Intent.ACTION_VIEW
            setDataAndType(uri, "application/gpx+xml")
        }
    }

    private fun waitForStatus(
        activity: MainActivity,
        needle: String,
    ): String {
        var waitedMs = 0
        var status = statusText(activity)
        while (!status.contains(needle) && waitedMs < 5_000) {
            Thread.sleep(50)
            idle()
            waitedMs += 50
            status = statusText(activity)
        }
        return status
    }

    @Test
    fun launchShowsOpenGpxButton() {
        ActivityScenario.launch<MainActivity>(
            Intent(ApplicationProvider.getApplicationContext(), MainActivity::class.java),
        ).use { scenario ->
            scenario.onActivity { activity ->
                assertTrue(
                    statusText(activity),
                    statusText(activity).contains("GPXファイルを開く"),
                )
                assertTrue(
                    statusText(activity),
                    statusText(activity).contains("GPXを追う"),
                )
            }
        }
    }

    @Test
    fun validGpxViewIntentShowsSummaryAndPickerWithoutPermission() {
        // No location permission granted: GPX import must not
        // need it, the route start is in the file (#106).
        val gpx = """
            <gpx version="1.1"><trk><name>Synthetic Trail</name><trkseg>
              <trkpt lat="35.0000" lon="139.0000"/>
              <trkpt lat="35.0050" lon="139.0040"/>
              <trkpt lat="35.0100" lon="139.0100"/>
            </trkseg></trk></gpx>
        """.trimIndent()
        ActivityScenario.launch<MainActivity>(gpxIntent(gpx)).use { scenario ->
            scenario.onActivity { activity ->
                val status = waitForStatus(activity, "Synthetic Trail")
                assertTrue(status, status.contains("3 points"))
                // Send-mode choice first (#114): go to start or
                // GPX only; nothing sent before choosing.
                assertTrue(status, status.contains("Choose how to send"))
                val modeDialog = latestDialog()
                assertNotNull(modeDialog)
                assertTrue(modeDialog!!.isShowing)
                val modeTexts = dialogTexts(modeDialog).joinToString("\n")
                assertTrue(modeTexts, modeTexts.contains("Go to start"))
                assertTrue(modeTexts, modeTexts.contains("Send GPX route only"))
                val modeList = modeDialog.listView
                modeList.performItemClick(
                    modeList.getChildAt(1) ?: modeList,
                    1,
                    modeList.getItemIdAtPosition(1),
                )
                idle()
                assertTrue(
                    statusText(activity),
                    statusText(activity).contains("Choose the activity"),
                )
                val dialog = latestDialog()
                assertNotNull(dialog)
                assertTrue(dialog!!.isShowing)
                clickDialogButton(dialog, "Cancel")
                assertTrue(
                    statusText(activity),
                    statusText(activity).contains("nothing was sent"),
                )
            }
        }
    }

    @Test
    fun invalidGpxShowsReasonAndSendsNothing() {
        ActivityScenario.launch<MainActivity>(
            gpxIntent("<html>not a route</html>"),
        ).use { scenario ->
            scenario.onActivity { activity ->
                val status = waitForStatus(activity, "not GPX")
                assertTrue(status, status.contains("Nothing was sent"))
                assertTrue(latestDialog()?.isShowing != true)
            }
        }
    }


    @Test
    fun gpxGoToStartWithMockOriginSendsCombinedRoute() {
        // Synthetic GPX far from the injected origin; recorded
        // Routes/Overpass responses drive the approach leg
        // through the real activity (#114). Extra keys are
        // literals: they exist only in the debug source set.
        val gpx = """
            <gpx version="1.1"><trk><name>Synthetic Trail</name><trkseg>
              <trkpt lat="38.5200" lon="-120.1850"/>
              <trkpt lat="38.5250" lon="-120.1800"/>
              <trkpt lat="38.5300" lon="-120.1750"/>
            </trkseg></trk></gpx>
        """.trimIndent()
        val intent = gpxIntent(gpx).apply {
            putExtra("com.ricky.mapsinstinct.mock.ENABLED", true)
            putExtra("com.ricky.mapsinstinct.mock.ORIGIN_LAT", 38.498)
            putExtra("com.ricky.mapsinstinct.mock.ORIGIN_LON", -120.202)
            putExtra(
                "com.ricky.mapsinstinct.mock.ROUTES_JSON",
                "{\"routes\": [{\"distanceMeters\": 2600," +
                    "\"duration\": \"1800s\"," +
                    "\"polyline\": {\"encodedPolyline\": " +
                    "\"_p~iF~ps|Ug^g^wj@g^_q@g^\"}}]}",
            )
            putExtra(
                "com.ricky.mapsinstinct.mock.OVERPASS_JSON",
                "{\"version\":0.6,\"elements\":[]}",
            )
        }
        ActivityScenario.launch<MainActivity>(intent).use { scenario ->
            scenario.onActivity { activity ->
                waitForStatus(activity, "Choose how to send")
                val modeDialog = latestDialog()
                assertNotNull(modeDialog)
                val modeList = modeDialog!!.listView
                modeList.performItemClick(
                    modeList.getChildAt(0) ?: modeList,
                    0,
                    modeList.getItemIdAtPosition(0),
                )
                idle()
                val status = statusText(activity)
                assertTrue(status, status.contains("Go to start, then"))
                assertTrue(status, status.contains("Choose the activity"))
                val picker = latestDialog()
                assertNotNull(picker)
                clickDialogButton(picker!!, "Send route")
                val sent = waitForStatus(activity, "mock file")
                assertTrue(sent, sent.contains("Go to start: 2.6 km"))
                assertTrue(sent, sent.contains("Synthetic Trail"))
            }
        }
    }

    private companion object {
        // Google Maps place share format (data segment carries the
        // place coordinates; the @ segment is only the viewport).
        const val SHARED_TEXT =
            "Tokyo Station https://www.google.com/maps/place/Tokyo/" +
                "@35.68,139.76,17z/data=!3d35.681236!4d139.767125"
        const val SECOND_SHARED_TEXT =
            "Tokyo Skytree https://www.google.com/maps/place/Skytree/" +
                "@35.71,139.81,17z/data=!3d35.710063!4d139.810700"
    }
}
