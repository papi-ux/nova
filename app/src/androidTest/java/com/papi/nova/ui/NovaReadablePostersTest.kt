package com.papi.nova.ui

import android.content.Intent
import android.graphics.Bitmap
import android.graphics.Color
import android.graphics.BitmapFactory
import android.graphics.drawable.BitmapDrawable
import android.view.View
import android.view.ViewGroup
import android.widget.ImageView
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.createEmptyComposeRule
import androidx.test.core.app.ActivityScenario
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import com.papi.nova.R
import com.papi.nova.api.PolarisGameJson
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import java.io.File

@RunWith(AndroidJUnit4::class)
class NovaReadablePostersTest {
    @get:Rule val ui = createEmptyComposeRule()
    private val instrumentation = InstrumentationRegistry.getInstrumentation()
    private val context = instrumentation.targetContext
    private val assets = instrumentation.context.assets
    private val evidence = InstrumentationRegistry.getArguments().getString("novaPosterScreenshots") == "true"
    private val folder by lazy { File(context.getExternalFilesDir(null), "readable-posters").apply { mkdirs() } }
    private val observations = mutableListOf<String>()

    private fun pictures(view: View): Sequence<ImageView> = sequence {
        if (view is ImageView) yield(view)
        if (view is ViewGroup) for (i in 0 until view.childCount) yieldAll(pictures(view.getChildAt(i)))
    }

    private fun capture(name: String, shows: (Bitmap) -> Boolean = { true }) {
        if (!evidence) return
        ui.waitForIdle()
        ui.waitUntil(5000) {
            val bitmap = instrumentation.uiAutomation.takeScreenshot()
            try {
                if (!shows(bitmap)) false else {
                    File(folder, "$name.png").outputStream().use { check(bitmap.compress(Bitmap.CompressFormat.PNG, 100, it)) }
                    true
                }
            } finally { bitmap.recycle() }
        }
    }

    @Test fun plainArtworkOnAPairedLibrary() {
        ReadablePosterHost(context, assets).use { host ->
            val intent = Intent(context, NovaLibraryActivity::class.java).apply {
                putExtra(NovaLibraryActivity.EXTRA_HOST, "127.0.0.1")
                putExtra(NovaLibraryActivity.EXTRA_HTTPS_PORT, host.port)
                putExtra(NovaLibraryActivity.EXTRA_SERVER_CERT, host.cert.encoded)
                putExtra(NovaLibraryActivity.EXTRA_SERVER_NAME, "Fixture PC")
                putExtra(NovaLibraryActivity.EXTRA_PC_UUID, "4f038532-b37d-4511-8309-e243df448bfd")
            }
            val testBytes = listOf("stock.png", "textless.png", "manual.png").associateWith { name ->
                assets.open("readable-posters/$name").use { BitmapFactory.decodeStream(it)!! }
            }
            check(testBytes.getValue("stock.png").sameAs(testBytes.getValue("textless.png")))
            try {
                ActivityScenario.launch<NovaLibraryActivity>(intent).use { scenario ->
                    fun loaded(index: Int, expected: String? = null): String {
                        val id = host.ids[index]
                        val tag = "nova-poster-$id"
                        ui.waitUntil(20000) { ui.onAllNodes(hasScrollToIndexAction()).fetchSemanticsNodes().isNotEmpty() }
                        ui.onAllNodes(hasScrollToIndexAction()).onFirst().performScrollToNode(hasTestTag(tag))
                        ui.onNodeWithTag(tag).assertIsDisplayed()
                        ui.onNodeWithTag("nova-poster-caption-$id", true).assertDoesNotExist()
                        var state = ""
                        ui.waitUntil(45000) {
                            scenario.onActivity { activity ->
                                val view = pictures(activity.window.decorView).firstOrNull {
                                    it.getTag(R.id.nova_artwork_request_key)?.toString()?.contains(id) == true
                                }
                                val art = view?.drawable
                                state = if (view == null || view.getTag(R.id.nova_artwork_job) != null) "" else when (art) {
                                    is NovaTitleCardDrawable -> "title " + art.title
                                    is BitmapDrawable -> when {
                                        art.bitmap.sameAs(testBytes.getValue("manual.png")) -> "image manual"
                                        art.bitmap.sameAs(testBytes.getValue("textless.png")) -> "image monochrome"
                                        else -> "image ${art.bitmap.width}x${art.bitmap.height}"
                                    }
                                    else -> ""
                                }
                            }
                            state.isNotEmpty() && (expected == null || state == expected)
                        }
                        observations += "$id ${host.names[index]} -> $state"
                        return state
                    }
                    val before = host.ids.indices.map { loaded(it) }
                    loaded(0)
                    ui.onNodeWithTag("nova-library-toolbar-options").performSemanticsAction(SemanticsActions.RequestFocus)
                    ui.onNodeWithTag("nova-library-toolbar-options").assertIsFocused()
                    fun recordVisible(name: String, index: Int) {
                        loaded(index)
                        ui.onNodeWithTag("nova-library-toolbar-options").assertIsFocused()
                        val game = ui.onNodeWithTag("nova-poster-${host.ids[index]}")
                        game.assertIsNotFocused()
                        val bounds = ui.onNodeWithTag("nova-poster-art-${host.ids[index]}", true)
                            .fetchSemanticsNode().boundsInWindow
                        observations += "$name ${host.ids[index]} unfocused $bounds"
                        capture(name)
                    }
                    recordVisible("01-library-before-focus", 0)
                    recordVisible("02-library-long-title", 3)
                    recordVisible("02b-library-rtl", 2)
                    recordVisible("02c-textless-namesake", 4)
                    assertEquals(host.names.take(4).map { "title $it" } + listOf("image monochrome", "image manual"), before)
                    assertFalse(host.trace().any { it.startsWith("GET /polaris/v1/games/${host.ids[0]}/cover ") })
                    assertTrue(host.trace().any { it.contains("/${host.ids[1]}/cover 200 680 ") })
                    assertTrue(host.trace().any { it.contains("/${host.ids[3]}/cover 404 ") })
                    for (index in host.ids.indices) {
                        loaded(index)
                        val monitor = instrumentation.addMonitor(NovaGameDetailActivity::class.java.name, null, false)
                        try {
                            ui.onNodeWithTag("nova-poster-${host.ids[index]}").performClick()
                            val detail = instrumentation.waitForMonitorWithTimeout(monitor, 10000)
                            assertNotNull("real detail activity", detail)
                            val game = PolarisGameJson.decode(detail!!.intent.getStringExtra(NovaGameDetailActivity.EXTRA_GAME)!!)
                            assertEquals(host.ids[index], game?.id)
                            assertEquals(9101 + index, game?.appId)
                            observations += "open ${game?.id} appId=${game?.appId}"
                            instrumentation.runOnMainSync { detail.finish() }
                            instrumentation.waitForIdleSync()
                        } finally { instrumentation.removeMonitor(monitor) }
                    }
                    // The host saves a role. The open Library's regular refresh observes its
                    // revision; a new Activity reads it and the same-name game's cover independently.
                    host.savedRevision = 1
                    loaded(0, "image manual")
                    val poster = ui.onNodeWithTag("nova-poster-art-${host.ids[0]}", true).fetchSemanticsNode().boundsInWindow
                    // Wait for the actual window compositor. A decoded ImageView can be one frame
                    // ahead of a screenshot; the selected fixture's amber sun identifies its pixels.
                    val x = (poster.left + 0.62f * poster.width).toInt()
                    val y = (poster.top + 0.30f * poster.height).toInt()
                    capture("03-new-poster") { screen ->
                        val pixel = screen.getPixel(x, y)
                        Color.red(pixel) > 150 && Color.red(pixel) - Color.blue(pixel) > 45
                    }
                    host.savedRevision = 2
                    loaded(0, "image monochrome")
                    scenario.recreate()
                    loaded(0, "image monochrome")
                    loaded(4, "image monochrome")
                    loaded(5, "image manual")
                    loaded(0)
                    capture("04-reopened-replacement")
                }
            } finally {
                if (evidence) {
                    File(folder, "readback.txt").writeText(observations.joinToString("\n") + "\n")
                    File(folder, "paired-http.txt").writeText(host.trace().joinToString("\n") + "\n")
                }
                testBytes.values.forEach(Bitmap::recycle)
            }
        }
    }
}
