package com.ricky.mapsinstinct

import androidx.appcompat.app.AlertDialog
import android.content.Context
import android.graphics.Bitmap
import android.graphics.Canvas
import android.content.Intent
import android.os.Looper
import android.view.View
import android.view.ViewGroup
import android.widget.Button
import android.widget.TextView
import androidx.test.core.app.ActivityScenario
import androidx.test.core.app.ApplicationProvider
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode
import org.robolectric.shadows.ShadowDialog
import java.io.File
import java.io.FileOutputStream

/**
 * Mock-injection seam E2E substitute (issue #100): share intent
 * with debug extras -> picker -> recorded Routes/Overpass ->
 * payload -> chunk file, driven through the real MainActivity.
 *
 * No location permission is granted in these tests: the injected
 * origin must bypass the permission flow. No network, API key,
 * Garmin Connect Mobile or watch is involved; the chunk file is
 * the hand-off the watch simulator harness replays
 * (tools/simulator-ui --chunks-file). Fixtures are synthetic
 * (made-up walking-scale routes); no key or personal
 * location data.
 *
 * The generated chunk files are also copied to
 * build/e2e-fixture/ so tools/simulator-ui/run-e2e-alternative.sh
 * can feed the exact Android output into the watch simulator.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class MockInjectionRobolectricTest {

    private fun mockShareIntent(
        shared: String,
        routesJson: String,
        transport: String = "file",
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
        putExtra(EXTRA_TRANSPORT, transport)
    }

    private fun idle() = shadowOf(Looper.getMainLooper()).idle()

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

    private fun clickDialogButton(label: String) {
        val dialog = ShadowDialog.getLatestDialog() as? AlertDialog
        assertNotNull("picker dialog not shown", dialog)
        fun find(view: View): Button? {
            if (view is Button && view.text?.toString() == label) return view
            if (view is ViewGroup) {
                for (i in 0 until view.childCount) {
                    find(view.getChildAt(i))?.let { return it }
                }
            }
            return null
        }
        val button = find(dialog!!.window!!.decorView)
        assertNotNull("dialog button '$label' not found", button)
        button!!.performClick()
        idle()
    }

    private fun payloadFile(name: String): File {
        val context = ApplicationProvider.getApplicationContext<Context>()
        return File(File(context.getExternalFilesDir(null), "payload"), name)
    }

    /** Waits for the background pipeline + file sender to finish. */
    private fun awaitStatus(
        scenario: ActivityScenario<MainActivity>,
        needle: String,
    ): String {
        val deadline = System.currentTimeMillis() + 30_000
        var status = ""
        while (System.currentTimeMillis() < deadline) {
            idle()
            scenario.onActivity { status = statusText(it) }
            if (status.contains(needle)) return status
            Thread.sleep(50)
        }
        throw AssertionError("status never contained '$needle': $status")
    }

    private fun copyToE2eFixture(source: File, name: String) {
        val outDir = File("build/e2e-fixture").apply { mkdirs() }
        source.copyTo(File(outDir, name), overwrite = true)
    }

    @Test
    fun seamParsesOnlyExplicitlyEnabledIntents() {
        val plain = Intent().putExtra(Intent.EXTRA_TEXT, SHARED_TEXT)
        assertNull(DebugMockSeam.fromIntent(plain))
        assertNull(DebugMockSeam.fromIntent(null))

        val mock = DebugMockSeam.fromIntent(
            mockShareIntent(SHARED_TEXT, ROUTES_JSON, transport = "tethered"),
        )
        assertNotNull(mock)
        assertEquals(GeoPoint(38.498, -120.202), mock!!.origin)
        assertEquals(MockTransport.TETHERED, mock.transport)
        assertEquals(ROUTES_JSON, mock.routesResponseJson)

        // Out-of-range origin is dropped, not routed from.
        val badOrigin = mockShareIntent(SHARED_TEXT, ROUTES_JSON)
            .putExtra(EXTRA_ORIGIN_LAT, 999.0)
        assertNull(DebugMockSeam.fromIntent(badOrigin)!!.origin)
    }

    @Test
    fun mockShareWritesChunkFileThroughRealActivity() {
        ActivityScenario.launch<MainActivity>(
            mockShareIntent(SHARED_TEXT, ROUTES_JSON),
        ).use { scenario ->
            // Picker without any location permission grant.
            scenario.onActivity {
                assertTrue(
                    statusText(it),
                    statusText(it).contains("Choose the activity"),
                )
            }
            clickDialogButton("Send route")
            // Route first, road underlay as a follow-up (#65):
            // the final status names both transfers.
            val status = awaitStatus(scenario, "Road underlay sent")
            assertTrue(status, status.contains("recording: Walk"))
            assertTrue(status, status.contains("road underlay sent separately"))

            val chunks = payloadFile("route-payload-chunks.jsonl")
            assertTrue(chunks.absolutePath, chunks.length() > 0)
            val lines = chunks.readLines().filter { it.isNotBlank() }
            val summary = payloadFile("route-payload-summary.txt").readText()
            assertTrue(summary, summary.contains("distanceMeters=2600"))
            assertTrue(
                summary,
                summary.contains(
                    "underlayVersion=" +
                        RoutePayload.UNDERLAY_UPDATE_VERSION,
                ),
            )
            fun headerOf(line: String): List<Int> = line.trim('[', ']')
                .split(',').map { it.trim().toInt() }
            // First transfer: route only, protocol v3, activity
            // Walk=1, no roads. Its chunk count splits the file.
            val header = headerOf(lines.first())
            assertEquals(RoutePayload.ROAD_ONLY_VERSION, header[0])
            assertTrue(header[1] > 0)
            assertEquals(0, header[2])
            assertEquals(ActivityType.WALK.code, header[5])
            assertTrue(summary, summary.contains("chunks=${header[3]}"))
            val routeStream = lines.first().trim('[', ']')
                .split(',').map { it.trim().toInt() }.drop(6)
            assertEquals(0, routeStream[1])
            // Second transfer: version 5 underlay follow-up for
            // the same route, activity code 0 (no recording
            // request), carrying the recorded roads.
            val underlayLines = lines.drop(header[3])
            assertTrue(underlayLines.isNotEmpty())
            val underlayHeader = headerOf(underlayLines.first())
            assertEquals(
                RoutePayload.UNDERLAY_UPDATE_VERSION, underlayHeader[0],
            )
            assertTrue(underlayHeader[1] != header[1])
            assertEquals(0, underlayHeader[2])
            assertEquals(underlayLines.size, underlayHeader[3])
            assertEquals(0, underlayHeader[5])
            val underlayStream = underlayLines.first().trim('[', ']')
                .split(',').map { it.trim().toInt() }.drop(6)
            assertEquals(routeStream[0], underlayStream[0])
            assertTrue(underlayStream[1] > 0)
            // Screenshot evidence of the final route-first status:
            // render the status TextView itself (the entry screen
            // is a ScrollView Robolectric does not paint whole).
            scenario.onActivity { activity ->
                fun findStatus(root: View): TextView? {
                    if (root is TextView &&
                        root.text?.toString()
                            ?.contains("Road underlay sent") == true
                    ) {
                        return root
                    }
                    if (root is ViewGroup) {
                        for (i in 0 until root.childCount) {
                            findStatus(root.getChildAt(i))?.let { return it }
                        }
                    }
                    return null
                }
                val decor = findStatus(activity.window.decorView)
                assertNotNull("final status view not found", decor)
                val width = 1080
                val height = 900
                decor!!.measure(
                    View.MeasureSpec.makeMeasureSpec(
                        width, View.MeasureSpec.EXACTLY,
                    ),
                    View.MeasureSpec.makeMeasureSpec(
                        height, View.MeasureSpec.AT_MOST,
                    ),
                )
                decor.layout(0, 0, width, decor.measuredHeight)
                assertTrue(
                    "status view has no height: " + decor.measuredHeight,
                    decor.measuredHeight > 0,
                )
                decor.setTextColor(android.graphics.Color.BLACK)
                val bitmap = Bitmap.createBitmap(
                    width, height, Bitmap.Config.ARGB_8888,
                )
                bitmap.eraseColor(android.graphics.Color.WHITE)
                decor.draw(Canvas(bitmap))
                val colours = HashSet<Int>()
                var y = 0
                while (y < height) {
                    var x = 0
                    while (x < width) {
                        colours.add(bitmap.getPixel(x, y))
                        x += 4
                    }
                    y += 16
                }
                assertTrue("screenshot looks blank: $colours", colours.size > 4)
                val outDir = File("build/robolectric-screenshots")
                    .apply { mkdirs() }
                val outFile = File(outDir, "route-first-underlay-status.png")
                FileOutputStream(outFile).use { stream ->
                    assertTrue(
                        bitmap.compress(Bitmap.CompressFormat.PNG, 100, stream),
                    )
                }
                assertTrue(outFile.absolutePath, outFile.length() > 1_000)
            }
            copyToE2eFixture(chunks, "route-payload-chunks.jsonl")
            copyToE2eFixture(
                payloadFile("route-payload-summary.txt"),
                "route-payload-summary.txt",
            )
        }
    }

    @Test
    fun consecutiveMockShareReplacesChunkFileWithLatestRoute() {
        ActivityScenario.launch<MainActivity>(
            mockShareIntent(SHARED_TEXT, ROUTES_JSON),
        ).use { scenario ->
            clickDialogButton("Send route")
            awaitStatus(scenario, "Road underlay sent")
            val firstChunks = payloadFile("route-payload-chunks.jsonl")
                .readText()
            val firstSummary = payloadFile("route-payload-summary.txt")
                .readText()
            copyToE2eFixture(
                payloadFile("route-payload-chunks.jsonl"),
                "route-payload-chunks.jsonl",
            )

            // Second share to the singleTop activity, as Android
            // delivers it (onNewIntent is protected: reflection,
            // same as the picker consecutive-share test).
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
            idle()
            clickDialogButton("Send route")
            val deadline = System.currentTimeMillis() + 30_000
            var summary = ""
            while (System.currentTimeMillis() < deadline) {
                idle()
                summary = payloadFile("route-payload-summary.txt")
                    .takeIf { it.exists() }?.readText().orEmpty()
                if (summary.contains("distanceMeters=3400") &&
                    summary.contains("underlayVersion=")
                ) {
                    break
                }
                Thread.sleep(50)
            }
            assertTrue(summary, summary.contains("distanceMeters=3400"))
            assertNotEquals(firstSummary, summary)
            val secondChunks = payloadFile("route-payload-chunks.jsonl")
                .readText()
            assertNotEquals(firstChunks, secondChunks)
            copyToE2eFixture(
                payloadFile("route-payload-chunks.jsonl"),
                "route-payload-chunks-2.jsonl",
            )
            copyToE2eFixture(
                payloadFile("route-payload-summary.txt"),
                "route-payload-summary-2.txt",
            )
        }
    }

    private companion object {
        // Extra keys are literals on purpose: they exist only in
        // the debug source set, and this test must not pull them
        // into any release-visible code path.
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

        // Synthetic walking-scale route near the fixture origin.
        const val ROUTES_JSON = """
            {"routes": [{
              "distanceMeters": 2600,
              "duration": "1800s",
              "polyline": {"encodedPolyline": "_p~iF~ps|Ug^g^wj@g^_q@g^"}
            }]}
        """

        // Made-up second zigzag route, different shape so a
        // re-share visibly replaces the first on the watch.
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
