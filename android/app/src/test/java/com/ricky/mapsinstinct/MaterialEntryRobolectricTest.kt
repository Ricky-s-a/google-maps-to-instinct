package com.ricky.mapsinstinct

import android.content.Intent
import android.graphics.Bitmap
import android.graphics.Canvas
import android.provider.Settings
import android.view.View
import android.view.ViewGroup
import android.widget.Button
import android.widget.TextView
import androidx.test.core.app.ActivityScenario
import androidx.test.core.app.ApplicationProvider
import com.google.android.material.button.MaterialButton
import com.google.android.material.card.MaterialCardView
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode
import java.io.File
import java.io.FileOutputStream

/**
 * Material 3 card entry screen (issue #123): card structure, the
 * GPX entry (#106), the settings entry,
 * and light/dark screenshot evidence rendered with native graphics.
 * The share flow itself stays covered by
 * [MainActivityRobolectricTest].
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class MaterialEntryRobolectricTest {

    private fun launch(): ActivityScenario<MainActivity> =
        ActivityScenario.launch(
            Intent(
                ApplicationProvider.getApplicationContext(),
                MainActivity::class.java,
            ),
        )

    private fun viewsIn(root: View): List<View> {
        val views = mutableListOf<View>()
        fun walk(view: View) {
            views.add(view)
            if (view is ViewGroup) {
                for (i in 0 until view.childCount) walk(view.getChildAt(i))
            }
        }
        walk(root)
        return views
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
    fun entryScreenShowsCardsWithJapaneseDescriptions() {
        launch().use { scenario ->
            scenario.onActivity { activity ->
                val views = viewsIn(activity.window.decorView)
                val cardTags = views.filterIsInstance<MaterialCardView>()
                    .map { it.tag }
                assertEquals(
                    listOf(
                        "entry-trip-status",
                        "entry-status",
                        "entry-place-search",
                        "entry-surrounding-map",
                        "entry-gpx",
                        "entry-map-layers",
                        "entry-settings",
                    ),
                    cardTags,
                )
                val texts = views.filterIsInstance<TextView>()
                    .map { it.text?.toString().orEmpty() }
                for (expected in listOf(
                    "場所を探す",
                    "周辺地図を送る",
                    "GPXを追う",
                    "地図レイヤー",
                    "設定",
                    "駅・店・住所を検索して",
                    "GPXファイルのルートを",
                )) {
                    assertTrue(
                        "$expected missing from $texts",
                        texts.any { it.contains(expected) },
                    )
                }
                // Large pill buttons: MaterialButton with a corner
                // radius of half the 56dp minimum height.
                val pills = views.filterIsInstance<MaterialButton>()
                assertTrue(pills.toString(), pills.size >= 4)
                val density = activity.resources.displayMetrics.density
                for (pill in pills) {
                    assertTrue(
                        "${pill.text} cornerRadius=${pill.cornerRadius}",
                        pill.cornerRadius >= (28 * density).toInt() - 1,
                    )
                    assertTrue(
                        "${pill.text} minHeight=${pill.minHeight}",
                        pill.minHeight >= (56 * density).toInt() - 1,
                    )
                }
                // GPX follow (#106) opens the system file picker.
                val gpx = pills.first {
                    it.text?.toString() == "GPXファイルを開く"
                }
                assertTrue(gpx.isEnabled)
            }
        }
    }

    @Test
    fun settingsCardOpensAppSettings() {
        launch().use { scenario ->
            scenario.onActivity { activity ->
                val button = viewsIn(activity.window.decorView)
                    .filterIsInstance<Button>()
                    .first { it.text?.toString() == "アプリ設定を開く" }
                button.performClick()
                val started = shadowOf(activity).nextStartedActivity
                assertNotNull("settings intent not started", started)
                assertEquals(
                    Settings.ACTION_APPLICATION_DETAILS_SETTINGS,
                    started.action,
                )
            }
        }
    }

    @Test
    fun tripStatusCardShowsSentTripAndScreenshot() {
        // Seed a completed surrounding-map trip (issue #140):
        // synthetic grid roads, no real location data.
        val context = ApplicationProvider.getApplicationContext<android.content.Context>()
        val centerLat = 35.775
        val centerLon = 139.915
        val roads = mutableListOf<RoadWay>()
        for (i in -3..3) {
            roads.add(
                RoadWay(
                    "residential",
                    listOf(
                        GeoPoint(centerLat + i * 0.002, centerLon - 0.008),
                        GeoPoint(centerLat + i * 0.002, centerLon + 0.008),
                    ),
                ),
            )
            roads.add(
                RoadWay(
                    "residential",
                    listOf(
                        GeoPoint(centerLat - 0.006, centerLon + i * 0.0025),
                        GeoPoint(centerLat + 0.006, centerLon + i * 0.0025),
                    ),
                ),
            )
        }
        val trip = TripSnapshot(
            kind = TripKind.SURROUNDING_MAP,
            sentAtMs = System.currentTimeMillis(),
            state = TripTransferState.COMPLETE,
            routePoints = emptyList(),
            roads = roads,
            distanceMeters = 0.0,
            radiusMeters = 800,
        )
        context.getSharedPreferences("maps_instinct", android.content.Context.MODE_PRIVATE)
            .edit()
            .putString(MainActivity.PREF_TRIP, trip.encode())
            .commit()
        launch().use { scenario ->
            scenario.onActivity { activity ->
                val views = viewsIn(activity.window.decorView)
                val texts = views.filterIsInstance<TextView>()
                    .map { it.text?.toString().orEmpty() }
                for (expected in listOf(
                    "直近の送信",
                    "いまいる場所のまわり",
                    "ルートなし",
                    "時計に入りました",
                    "地図レイヤー",
                    "現在地で更新",
                    "広い地図を送る",
                )) {
                    assertTrue(
                        "$expected missing from $texts",
                        texts.any { it.contains(expected) },
                    )
                }
                assertTrue(
                    views.any { it is TripMapPreviewView },
                )
                renderToPng(activity, "entry-trip-status.png")
            }
        }
    }

    @Test
    fun entryScreenshotLightTheme() {
        launch().use { scenario ->
            scenario.onActivity { activity ->
                renderToPng(activity, "entry-light.png")
            }
        }
    }

    @Test
    @Config(qualifiers = "night")
    fun entryScreenshotDarkTheme() {
        launch().use { scenario ->
            scenario.onActivity { activity ->
                renderToPng(activity, "entry-dark.png")
            }
        }
    }
}
