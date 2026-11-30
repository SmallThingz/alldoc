package app.smallthingz.alldoc.ui

import android.net.Uri
import android.os.SystemClock
import android.view.View
import android.view.ViewGroup
import android.widget.LinearLayout
import androidx.test.core.app.ActivityScenario
import androidx.test.ext.junit.runners.AndroidJUnit4
import app.smallthingz.alldoc.ReaderTestActivity
import app.smallthingz.alldoc.state.AppAppearance
import app.smallthingz.alldoc.state.AppTheme
import java.io.File
import kotlin.math.roundToInt
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import smallthingz.ui.alldoc.AllDocAppearance
import smallthingz.ui.components.NativeSettingsRow
import smallthingz.ui.components.NativeSurface
import smallthingz.ui.graphics.NoiseDrawable
import smallthingz.ui.reverb.ReverbDesign

@RunWith(AndroidJUnit4::class)
class NativeReaderPanelMaterialTest {
    @Test fun openedAndReboundPanelHostsUseWindowGrainAndAboutLinkUsesForeground(): Unit =
        ReaderPersistenceTest().Fixture().use { fixture ->
            val file = File(fixture.context.root, "panel-material.md").apply { writeText("# Panel material\n") }
            fixture.launch()
            fixture.act { it.open(Uri.fromFile(file)) }
            fixture.await { it.compoundSettingsReady && it.info != null && !it.loading && it.canExport }
            val light = AppAppearance(AppTheme.LIGHT, paper = false, tint = false)
            val dark = light.copy(theme = AppTheme.DARK)
            launchReaderTestActivity().use { scenario ->
                lateinit var panels: NativeReaderPanels
                scenario.onActivity { activity ->
                    panels = NativeReaderPanels(activity, fixture.reader, fixture.reader.documentId, {}, {}, {}, {})
                }
                try {
                    for (name in listOf("about", "details", "contents", "export", "appearance")) {
                        lateinit var opened: NativeReaderPanels.ReaderPanelDialog
                        var link: NativeSurface? = null
                        var exportStroke: NoiseDrawable? = null
                        for (appearance in listOf(light, dark)) {
                            val expected = mutableListOf<Paint>()
                            scenario.onActivity { activity ->
                                fixture.reader.updateAppAppearance(appearance)
                                if (appearance == light) {
                                    panels.show(name)
                                    opened = requireNotNull(panels.currentDialog)
                                    if (name == "about") link = repositorySurface(opened.contentRoot)
                                } else {
                                    panels.bind(true)
                                    assertSame("$name retains its dialog on rebind", opened, panels.currentDialog)
                                }
                                assertTrue("$name dialog is showing", opened.isShowing)
                                val theme = NativeReaderTheme.palette(activity, appearance)
                                val scheme = theme.colorScheme
                                val controls = NativeControlStyle(theme).palette
                                val shared = ReverbDesign.appearance
                                val window = shared.backdrops.windowBackground(scheme).paintedTextSurface
                                val foregroundOnWindow = AllDocAppearance.foregroundBackground(controls, scheme.background)
                                assertNotEquals("The same fill distinguishes window and control grain",
                                    foregroundOnWindow.paintedTextSurface, window)
                                expected += Paint("$name ${appearance.theme}", opened.contentRoot, scheme.background, window)
                                if (name == "export") {
                                    val divider = exportDivider(opened.contentRoot)
                                    val stroke = requireNotNull(divider.background as? NoiseDrawable) {
                                        "Export paints its outline with a window-grain drawable"
                                    }
                                    if (exportStroke == null) exportStroke = stroke
                                    else assertSame("Palette rebind keeps the existing divider paint", exportStroke, stroke)
                                    assertEquals(divider.resources.displayMetrics.density.roundToInt(), divider.layoutParams.height)
                                    val flat = NoiseDrawable(controls.outline).apply { setNoiseIntensity(0f) }
                                    val expectedStroke = AllDocAppearance.foregroundBackground(controls, controls.outline)
                                    assertNotEquals("The fixture distinguishes grain from a flat outline",
                                        flat.paintedTextSurface, expectedStroke.paintedTextSurface)
                                    assertEquals("Export divider grain uses the live outline role",
                                        expectedStroke.paintedTextSurface, stroke.paintedTextSurface)
                                }
                                if (name == "about") {
                                    val surface = repositorySurface(opened.contentRoot)
                                    assertSame("About retains the GitHub link host", link, surface)
                                    val fill = shared.modals.floating.link.fill(scheme)
                                    assertNotEquals("The fixture distinguishes link and window fills", scheme.background, fill)
                                    expected += Paint("GitHub link ${appearance.theme}", surface, fill,
                                        AllDocAppearance.foregroundBackground(controls, fill).paintedTextSurface)
                                }
                            }
                            assertPaint(scenario, expected)
                        }
                    }
                } finally {
                    scenario.onActivity { panels.dispose() }
                }
            }
            Unit
        }

    private fun descendants(view: View): Sequence<View> = sequence {
        yield(view)
        if (view is ViewGroup) for (index in 0 until view.childCount) yieldAll(descendants(view.getChildAt(index)))
    }

    private fun exportDivider(root: NativeSurface): View {
        val print = descendants(root).filterIsInstance<NativeSettingsRow>()
            .single { it.titleView.text.toString() == "Print to PDF" }
        val rows = print.parent as LinearLayout
        val index = rows.indexOfChild(print)
        assertTrue("The print control is followed by a divider and another row",
            index + 2 < rows.childCount && rows.getChildAt(index + 2) is NativeSettingsRow)
        return rows.getChildAt(index + 1)
    }

    private fun repositorySurface(root: NativeSurface): NativeSurface {
        val views = ArrayList<View>()
        root.findViewsWithText(views, "GitHub repository", View.FIND_VIEWS_WITH_CONTENT_DESCRIPTION)
        val row = views.filterIsInstance<NativeSettingsRow>().single { it.contentDescription == "GitHub repository" }
        return row.parent as NativeSurface
    }

    private data class Paint(val label: String, val host: NativeSurface, val fill: Int, val range: Long)

    private fun assertPaint(scenario: ActivityScenario<ReaderTestActivity>, expected: List<Paint>) {
        // Allow the retained fill to reach its endpoint before comparing the independent grain oracle.
        val deadline = SystemClock.uptimeMillis() + 5000
        do {
            var ready = false
            scenario.onActivity { ready = expected.all { it.host.isAttachedToWindow && it.host.paintedFillColor == it.fill } }
            if (ready) break
            SystemClock.sleep(16)
        } while (SystemClock.uptimeMillis() < deadline)
        scenario.onActivity {
            for (paint in expected) {
                assertTrue("${paint.label} is mounted", paint.host.isAttachedToWindow)
                assertEquals("${paint.label} fill", paint.fill, paint.host.paintedFillColor)
                assertEquals("${paint.label} grain over that fill", paint.range, paint.host.paintedTextSurface)
            }
        }
    }
}
