package com.ricky.mapsinstinct

import android.content.Context
import android.content.Intent
import android.graphics.Bitmap
import androidx.test.core.app.ActivityScenario
import androidx.test.core.app.ApplicationProvider
import androidx.test.espresso.Espresso.onView
import androidx.test.espresso.action.ViewActions.click
import androidx.test.espresso.assertion.ViewAssertions.matches
import androidx.test.espresso.matcher.ViewMatchers.isDisplayed
import androidx.test.espresso.matcher.ViewMatchers.withText
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import org.hamcrest.Matchers.containsString
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import java.io.File
import java.io.FileOutputStream

/**
 * On-emulator mock-injection E2E substitute (issue #100): share
 * intent with debug extras -> picker -> recorded Routes/Overpass
 * -> payload -> chunk file in external files, through the real
 * MainActivity in the Android runtime. The CI workflow pulls
 * payload/ as an artifact; the watch simulator harness replays
 * the same file on the PC.
 *
 * No Google account, API key, Garmin Connect Mobile or watch.
 * Fixtures are synthetic; no personal location data.
 */
@RunWith(AndroidJUnit4::class)
class MockInjectionInstrumentedTest {

    private fun mockShareIntent(
        shared: String,
        routesJson: String,
    ): Intent = Intent(
        ApplicationProvider.getApplicationContext(),
        MainActivity::class.java,
    ).apply {
        action = Intent.ACTION_SEND
        type = "text/plain"
        putExtra(Intent.EXTRA_TEXT, shared)
        putExtra(EXTRA_ENABLED, true)
        putExtra(EXTRA_ORIGIN_LAT, 38.498)
        putExtra(EXTRA_ORIGIN_LON, -120.202)
        putExtra(EXTRA_ROUTES_JSON, routesJson)
        putExtra(EXTRA_OVERPASS_JSON, OVERPASS_JSON)
        putExtra(EXTRA_TRANSPORT, "file")
    }

    private fun payloadFile(name: String): File {
        val context = ApplicationProvider.getApplicationContext<Context>()
        return File(File(context.getExternalFilesDir(null), "payload"), name)
    }

    private fun awaitSummary(distanceMeters: Int): String {
        val deadline = System.currentTimeMillis() + 60_000
        var summary = ""
        while (System.currentTimeMillis() < deadline) {
            summary = payloadFile("route-payload-summary.txt")
                .takeIf { it.exists() }?.readText().orEmpty()
            // Route first, underlay follow-up second (#65):
            // wait for both sections of the summary.
            if (summary.contains("distanceMeters=$distanceMeters") &&
                summary.contains("underlayVersion=")
            ) {
                return summary
            }
            Thread.sleep(200)
        }
        throw AssertionError("summary never reached $distanceMeters: $summary")
    }

    @Test
    fun mockShareWritesChunkFileAndScreenshot() {
        ActivityScenario.launch<MainActivity>(
            mockShareIntent(SHARED_TEXT, ROUTES_JSON),
        ).use {
            onView(withText("Record activity")).check(matches(isDisplayed()))
            onView(withText("Send route")).perform(click())
            val summary = awaitSummary(2_600)
            assertTrue(summary, summary.contains("activity=WALK (1)"))

            val chunks = payloadFile("route-payload-chunks.jsonl")
            assertTrue(chunks.absolutePath, chunks.length() > 0)
            val lines = chunks.readLines().filter { it.isNotBlank() }
            fun headerOf(line: String): List<Int> = line.trim('[', ']')
                .split(',').map { it.trim().toInt() }
            // First transfer: route only (v3, Walk). Second:
            // version 5 road-underlay follow-up, activity 0.
            val header = headerOf(lines.first())
            assertTrue(summary, summary.contains("chunks=${header[3]}"))
            assertEquals(RoutePayload.ROAD_ONLY_VERSION, header[0])
            assertEquals(ActivityType.WALK.code, header[5])
            val underlayLines = lines.drop(header[3])
            assertTrue(underlayLines.isNotEmpty())
            val underlayHeader = headerOf(underlayLines.first())
            assertEquals(
                RoutePayload.UNDERLAY_UPDATE_VERSION, underlayHeader[0],
            )
            assertEquals(underlayLines.size, underlayHeader[3])
            assertEquals(0, underlayHeader[5])
            assertTrue(
                summary,
                summary.contains(
                    "underlayChunks=${underlayHeader[3]}",
                ),
            )

            onView(withText(containsString("mock file")))
                .check(matches(isDisplayed()))

            val instrumentation = InstrumentationRegistry.getInstrumentation()
            instrumentation.waitForIdleSync()
            val bitmap: Bitmap? = instrumentation.uiAutomation.takeScreenshot()
            assertNotNull("UiAutomation screenshot returned null", bitmap)
            val context = ApplicationProvider.getApplicationContext<Context>()
            val outDir = File(context.getExternalFilesDir(null), "screenshots")
                .apply { mkdirs() }
            val outFile = File(outDir, "mock-injection-sent.png")
            FileOutputStream(outFile).use { stream ->
                assertTrue(bitmap!!.compress(Bitmap.CompressFormat.PNG, 100, stream))
            }
            assertTrue(outFile.absolutePath, outFile.length() > 1_000)
        }
    }

    @Test
    fun consecutiveMockShareReplacesChunkFile() {
        ActivityScenario.launch<MainActivity>(
            mockShareIntent(SHARED_TEXT, ROUTES_JSON),
        ).use { scenario ->
            onView(withText("Send route")).perform(click())
            awaitSummary(2_600)
            val firstChunks = payloadFile("route-payload-chunks.jsonl")
                .readText()

            scenario.onActivity { activity ->
                val onNewIntent = MainActivity::class.java
                    .getDeclaredMethod("onNewIntent", Intent::class.java)
                    .apply { isAccessible = true }
                activity.runOnUiThread {
                    onNewIntent.invoke(
                        activity,
                        mockShareIntent(SECOND_SHARED_TEXT, SECOND_ROUTES_JSON),
                    )
                }
            }
            InstrumentationRegistry.getInstrumentation().waitForIdleSync()
            onView(withText("Record activity")).check(matches(isDisplayed()))
            onView(withText("Send route")).perform(click())
            awaitSummary(3_400)
            val secondChunks = payloadFile("route-payload-chunks.jsonl")
                .readText()
            assertNotEquals(firstChunks, secondChunks)
        }
    }

    private companion object {
        const val EXTRA_ENABLED = "com.ricky.mapsinstinct.mock.ENABLED"
        const val EXTRA_ORIGIN_LAT = "com.ricky.mapsinstinct.mock.ORIGIN_LAT"
        const val EXTRA_ORIGIN_LON = "com.ricky.mapsinstinct.mock.ORIGIN_LON"
        const val EXTRA_ROUTES_JSON = "com.ricky.mapsinstinct.mock.ROUTES_JSON"
        const val EXTRA_OVERPASS_JSON =
            "com.ricky.mapsinstinct.mock.OVERPASS_JSON"
        const val EXTRA_TRANSPORT = "com.ricky.mapsinstinct.mock.TRANSPORT"

        const val SHARED_TEXT =
            "Example Place https://www.google.com/maps/place/Example/" +
                "@38.52,-120.185,17z/data=!3d38.52!4d-120.185"
        const val SECOND_SHARED_TEXT =
            "Second Place https://www.google.com/maps/place/Second/" +
                "@38.502,-120.162,17z/data=!3d38.502!4d-120.162"

        const val ROUTES_JSON = """
            {"routes": [{
              "distanceMeters": 2600,
              "duration": "1800s",
              "polyline": {"encodedPolyline": "_p~iF~ps|Ug^g^wj@g^_q@g^"}
            }]}
        """

        const val SECOND_ROUTES_JSON = """
            {"routes": [{
              "distanceMeters": 3400,
              "duration": "2400s",
              "polyline": {"encodedPolyline": "_p~iF~ps|Und@o}@od@o}@nd@o}@_q@_q@"}
            }]}
        """

        const val OVERPASS_JSON = """
            {"version":0.6,"elements":[
              {"type":"way","id":1,"tags":{"highway":"residential"},
               "geometry":[{"lat":38.5000,"lon":-120.2000},
                           {"lat":38.5010,"lon":-120.1990},
                           {"lat":38.5020,"lon":-120.2000}]},
              {"type":"way","id":2,"tags":{"highway":"primary"},
               "geometry":[{"lat":38.5030,"lon":-120.1980},
                           {"lat":38.5040,"lon":-120.1970}]}
            ]}
        """
    }
}
