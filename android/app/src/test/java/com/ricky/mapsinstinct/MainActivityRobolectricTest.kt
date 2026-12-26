package com.ricky.mapsinstinct

import android.Manifest
import android.app.AlertDialog
import android.content.Intent
import android.content.res.Configuration
import android.graphics.Bitmap
import android.graphics.Canvas
import android.os.Looper
import android.view.View
import android.view.ViewGroup
import android.widget.Button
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
                    status.contains("Share a destination from Google Maps"),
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
                assertTrue(texts.toString(), texts.any { it == "No recording" })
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
                    .contains("Share a destination from Google Maps"),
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
