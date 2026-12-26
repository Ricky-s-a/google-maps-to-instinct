package com.ricky.mapsinstinct

import android.Manifest
import android.content.Intent
import android.graphics.Bitmap
import androidx.test.core.app.ActivityScenario
import androidx.test.core.app.ApplicationProvider
import androidx.test.espresso.Espresso.onView
import androidx.test.espresso.action.ViewActions.click
import androidx.test.espresso.assertion.ViewAssertions.matches
import androidx.test.espresso.matcher.RootMatchers.isDialog
import androidx.test.espresso.matcher.ViewMatchers.isDisplayed
import androidx.test.espresso.matcher.ViewMatchers.withText
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import androidx.test.rule.GrantPermissionRule
import org.hamcrest.Matchers.containsString
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import java.io.File
import java.io.FileOutputStream

/**
 * On-emulator coverage of the share-intent UI path (issue #43).
 *
 * Runs in CI on a hardware-accelerated API 35 google_apis x86_64
 * emulator (`.github/workflows/android-emulator.yml`) and on the PC
 * emulator via `tools/android-emulator.sh test` once KVM access is
 * granted. No Google account, API key, Garmin Connect Mobile or
 * watch is involved: tests stop at the activity picker, exactly
 * like the Robolectric suite. Route/Overpass/payload generation is
 * covered by the recorded-response tests; the fake-gateway sender
 * tests cover the Connect IQ state machine.
 */
@RunWith(AndroidJUnit4::class)
class MainActivityInstrumentedTest {

    @get:Rule
    val grantPreciseLocation: GrantPermissionRule = GrantPermissionRule.grant(
        Manifest.permission.ACCESS_FINE_LOCATION,
        Manifest.permission.ACCESS_COARSE_LOCATION,
    )

    private fun shareIntent(text: String = SHARED_TEXT): Intent =
        Intent(ApplicationProvider.getApplicationContext(), MainActivity::class.java).apply {
            action = Intent.ACTION_SEND
            type = "text/plain"
            putExtra(Intent.EXTRA_TEXT, text)
        }

    @Test
    fun launchWithoutShareShowsSharePrompt() {
        ActivityScenario.launch<MainActivity>(
            Intent(ApplicationProvider.getApplicationContext(), MainActivity::class.java),
        ).use {
            // The status text also carries the app name/version, but
            // that string matches the ActionBar title too, so assert
            // on the share prompt line only.
            onView(withText(containsString("Share a destination from Google Maps")))
                .check(matches(isDisplayed()))
        }
    }

    @Test
    fun shareIntentShowsPickerAndCancelSendsNothing() {
        ActivityScenario.launch<MainActivity>(shareIntent()).use {
            onView(withText("Record activity")).check(matches(isDisplayed()))
            onView(withText("Walk")).check(matches(isDisplayed()))
            onView(withText("No recording")).check(matches(isDisplayed()))
            onView(withText("Cancel")).perform(click())
            onView(withText(containsString("Cancelled; nothing was sent to the watch.")))
                .check(matches(isDisplayed()))
        }
    }

    @Test
    fun recreateWhilePickerOpenRestoresPicker() {
        ActivityScenario.launch<MainActivity>(shareIntent()).use { scenario ->
            onView(withText("Record activity")).check(matches(isDisplayed()))
            scenario.recreate()
            onView(withText("Record activity")).check(matches(isDisplayed()))
            onView(withText("Cancel")).perform(click())
            onView(withText(containsString("Cancelled; nothing was sent to the watch.")))
                .check(matches(isDisplayed()))
        }
    }

    @Test
    fun consecutiveShareOnNewIntentReplacesPicker() {
        ActivityScenario.launch<MainActivity>(shareIntent()).use { scenario ->
            onView(withText("Record activity"))
                .inRoot(isDialog())
                .check(matches(isDisplayed()))
            // Android delivers a second share to the singleTop
            // activity via onNewIntent; invoke that callback on the
            // UI thread (starting the activity again from inside
            // the test leaves Espresso without a focused root).
            // onNewIntent is protected, hence reflection.
            scenario.onActivity { activity ->
                val onNewIntent = MainActivity::class.java
                    .getDeclaredMethod("onNewIntent", Intent::class.java)
                    .apply { isAccessible = true }
                activity.runOnUiThread {
                    onNewIntent.invoke(activity, shareIntent(SECOND_SHARED_TEXT))
                }
            }
            InstrumentationRegistry.getInstrumentation().waitForIdleSync()
            // Exactly one picker, still usable; cancelling returns
            // to the idle cancelled status.
            onView(withText("Record activity"))
                .inRoot(isDialog())
                .check(matches(isDisplayed()))
            onView(withText("Cancel")).inRoot(isDialog()).perform(click())
            onView(withText(containsString("Cancelled; nothing was sent to the watch.")))
                .check(matches(isDisplayed()))
        }
    }

    @Test
    fun pickerScreenshotIsSavedToExternalFiles() {
        ActivityScenario.launch<MainActivity>(shareIntent()).use {
            onView(withText("Record activity")).check(matches(isDisplayed()))
            val instrumentation = InstrumentationRegistry.getInstrumentation()
            instrumentation.waitForIdleSync()
            val bitmap: Bitmap? = instrumentation.uiAutomation.takeScreenshot()
            assertNotNull("UiAutomation screenshot returned null", bitmap)
            val context = ApplicationProvider.getApplicationContext<android.content.Context>()
            val outDir = File(context.getExternalFilesDir(null), "screenshots")
                .apply { mkdirs() }
            val outFile = File(outDir, "main-activity-picker.png")
            FileOutputStream(outFile).use { stream ->
                assertTrue(bitmap!!.compress(Bitmap.CompressFormat.PNG, 100, stream))
            }
            assertTrue(outFile.absolutePath, outFile.length() > 1_000)
        }
    }

    private companion object {
        const val SHARED_TEXT =
            "Tokyo Station https://www.google.com/maps/place/Tokyo/" +
                "@35.68,139.76,17z/data=!3d35.681236!4d139.767125"
        const val SECOND_SHARED_TEXT =
            "Tokyo Skytree https://www.google.com/maps/place/Skytree/" +
                "@35.71,139.81,17z/data=!3d35.710063!4d139.810700"
    }
}
