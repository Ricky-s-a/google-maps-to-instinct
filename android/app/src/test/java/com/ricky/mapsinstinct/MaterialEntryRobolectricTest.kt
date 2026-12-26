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
import org.junit.Assert.assertFalse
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
 * disabled GPX placeholder (#106 not merged yet), the settings entry,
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
                        "entry-status",
                        "entry-place-search",
                        "entry-surrounding-map",
                        "entry-gpx",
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
                // GPX follow (#106) is a placeholder until it lands:
                // visible, but disabled so it cannot pretend to work.
                val gpx = pills.first { it.text?.toString() == "準備中" }
                assertFalse(gpx.isEnabled)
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
