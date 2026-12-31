package at.techgaisi.farbwerk

import android.content.ComponentName
import android.content.pm.ActivityInfo
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.Rect
import androidx.activity.ComponentActivity
import androidx.compose.ui.test.onAllNodesWithContentDescription
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onFirst
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import at.techgaisi.farbwerk.model.ArtDocument
import at.techgaisi.farbwerk.model.Layer
import at.techgaisi.farbwerk.model.Panel
import at.techgaisi.farbwerk.model.Tool
import at.techgaisi.farbwerk.ui.color.ColorPanelFloat
import at.techgaisi.farbwerk.ui.EditorScreen
import at.techgaisi.farbwerk.ui.theme.FarbwerkTheme
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.ExternalResource
import org.junit.rules.RuleChain
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode
import java.io.File

/**
 * Baut die Hauptansichten im Format des Galaxy Tab S10 Ultra (Querformat) auf und legt sie als PNG unter
 * `app/build/screens` ab – für den Vergleich mit docs/UI_SPEC.md. Schlägt fehl, wenn eine Ansicht abstürzt oder leer bleibt.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = android.app.Application::class, qualifiers = "w1366dp-h854dp-land-xhdpi")
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@org.robolectric.annotation.ConscryptMode(org.robolectric.annotation.ConscryptMode.Mode.OFF)
class ScreensTest {
    private fun document(): ArtDocument {
        val doc = ArtDocument.create("Bergsee", 2048, 1536)
        doc.layers += Layer.empty("Skizze", 2048, 1536)
        doc.layers += Layer.empty("Licht", 2048, 1536)
        val p = Paint(Paint.ANTI_ALIAS_FLAG)
        doc.layers.forEachIndexed { n, l ->
            l.editPixels(Rect(0, 0, 2048, 1536)) { c ->
                p.color = intArrayOf(0xFF7FB7D6.toInt(), 0xFF2F5D50.toInt(), 0xFFF2B95C.toInt())[n]
                c.drawCircle(600f + n * 420f, 900f - n * 210f, 380f - n * 90f, p)
            }
        }
        doc.activeIndex = 1
        return doc
    }

    /** Meldet die leere Test-Activity an, bevor die Compose-Regel sie startet. */
    private val register = object : ExternalResource() {
        override fun before() {
            val app = RuntimeEnvironment.getApplication()
            val component = ComponentName(app, ComponentActivity::class.java)
            shadowOf(app.packageManager).addOrUpdateActivity(ActivityInfo().apply {
                packageName = component.packageName; name = component.className
                theme = android.R.style.Theme_Material_NoActionBar
            })
        }
    }
    private val compose = createAndroidComposeRule<ComponentActivity>()
    @get:Rule val rules: RuleChain = RuleChain.outerRule(register).around(compose)

    private fun shoot(name: String, gallery: Boolean = false, clicks: List<String> = emptyList(), check: (EditorState) -> Unit = {}, prepare: (EditorState) -> Unit = {}) {
        val state = EditorState(RuntimeEnvironment.getApplication())
        compose.mainClock.autoAdvance = false
        if (!gallery) state.openDocument(document())
        compose.setContent { FarbwerkTheme(light = false) { EditorScreen(state) } }
        compose.mainClock.advanceTimeBy(600)
        compose.runOnUiThread { prepare(state) }
        // Anker/Größen brauchen mehrere Durchläufe, danach sind alle Einblendungen abgeschlossen
        repeat(6) { compose.mainClock.advanceTimeBy(250) }
        compose.mainClock.autoAdvance = true
        compose.waitForIdle()
        for (label in clicks) {
            // Ungemischter Baum: das Panel fasst seine Zeilen sonst zu einem Knoten zusammen und der Tipp träfe dessen Mitte
            val byText = compose.onAllNodesWithText(label, useUnmergedTree = true)
            val node = if (byText.fetchSemanticsNodes().isNotEmpty()) byText
            else compose.onAllNodesWithContentDescription(label, useUnmergedTree = true)
            node.onFirst().performClick()
            compose.waitForIdle()
        }
        // Strichvorschauen entstehen im Hintergrund
        if (state.openPanel == Panel.BRUSHES) repeat(12) { Thread.sleep(100); compose.waitForIdle() }
        check(state)
        val root = compose.activity.window.decorView
        val bitmap = Bitmap.createBitmap(root.width, root.height, Bitmap.Config.ARGB_8888)
        compose.runOnUiThread {
            // Popover und Dialoge liegen in eigenen Fenstern über dem Hauptfenster
            for (view in android.view.inspector.WindowInspector.getGlobalWindowViews()) {
                val at = IntArray(2).also(view::getLocationOnScreen)
                val canvas = Canvas(bitmap)
                canvas.translate(at[0].toFloat(), at[1].toFloat())
                view.draw(canvas)
            }
        }
        val dir = File("build/screens").apply { mkdirs() }
        File(dir, "$name.png").outputStream().use { bitmap.compress(Bitmap.CompressFormat.PNG, 100, it) }
        val colors = HashSet<Int>()
        for (y in 0 until bitmap.height step 16) for (x in 0 until bitmap.width step 16) colors += bitmap.getPixel(x, y)
        assertTrue("$name ist leer", colors.size > 3 && colors.any { it != Color.BLACK })
    }

    @Test fun gallery() = shoot("galerie", gallery = true)
    @Test fun canvas() = shoot("leinwand")
    @Test fun brushes() = shoot("pinsel") { it.openPanel = Panel.BRUSHES }
    @Test fun layers() = shoot("ebenen") { it.openPanel = Panel.LAYERS }
    @Test fun colors() = shoot("farben", clicks = listOf("Scheibe")) { it.openPanel = Panel.COLORS }
    @Test fun actions() = shoot("aktionen") { it.openPanel = Panel.ACTIONS }
    @Test fun adjustments() = shoot("anpassungen") { it.openPanel = Panel.ADJUSTMENTS }
    @Test fun selection() = shoot("auswahl") { it.selectTool(Tool.SELECT) }
    @Test fun transform() = shoot("transformieren") { it.selectTool(Tool.TRANSFORM) }
    @Test fun quickMenu() = shoot("quickmenu") { it.quickMenuAt = android.graphics.PointF(1366f, 854f) }
    @Test fun copyPaste() = shoot("kopieren") { it.copyPasteMenuVisible = true }
    private fun actionsTab(name: String, tab: String) = shoot(name, clicks = listOf(tab)) { it.openPanel = Panel.ACTIONS }
    @Test fun actionsCanvas() = actionsTab("aktionen-leinwand", "Leinwand")
    @Test fun actionsShare() = actionsTab("aktionen-teilen", "Teilen")
    @Test fun actionsVideo() = actionsTab("aktionen-video", "Video")
    @Test fun actionsSettings() = actionsTab("aktionen-optionen", "Optionen")
    @Test fun actionsHelp() = actionsTab("aktionen-hilfe", "Hilfe")
    private fun colorTab(name: String, tab: String) = shoot(name, clicks = listOf(tab)) { it.openPanel = Panel.COLORS }
    @Test fun colorClassic() = colorTab("farben-klassisch", "Klassisch")
    @Test fun colorHarmony() = colorTab("farben-harmonie", "Harmonie")
    @Test fun colorValues() = colorTab("farben-werte", "Werte")
    @Test fun colorPalettes() = colorTab("farben-paletten", "Paletten")
    @Test fun layerMenu() = shoot("ebenen-menue", clicks = listOf("Skizze")) { it.openPanel = Panel.LAYERS }
    @Test fun tapSelectsThatBrush() = shoot("pinsel-gewaehlt", clicks = listOf("Tintenroller"),
        check = { s -> assertEquals("Tintenroller", s.brushLibrary.get(s.currentToolSettings.brushId)?.name) }) { it.openPanel = Panel.BRUSHES }
    @Test fun brushStudio() = shoot("pinselstudio", clicks = listOf("Gelstift", "Gelstift")) { it.openPanel = Panel.BRUSHES }
    @Test fun hueSaturation() = shoot("farbton", clicks = listOf("Farbton, Sättigung, Helligkeit")) { it.openPanel = Panel.ADJUSTMENTS }
    @Test fun curves() = shoot("kurven", clicks = listOf("Kurven")) { it.openPanel = Panel.ADJUSTMENTS }
    @Test fun blur() = shoot("weichzeichner", clicks = listOf("Gaußscher Weichzeichner")) { it.openPanel = Panel.ADJUSTMENTS }
    @Test fun newCanvas() = shoot("neue-leinwand", gallery = true, clicks = listOf("Neue Leinwand"))

    // Gleiche Fläche wie die iPad-Vorlagen (1376 × 1032 pt), damit sich Maße 1:1 vergleichen lassen
    @Test @Config(qualifiers = IPAD) fun ipadBrushes() = shoot("ipad-pinsel") { it.openPanel = Panel.BRUSHES }
    @Test @Config(qualifiers = IPAD) fun ipadFloatingValues() {
        try {
            shoot("ipad-werte", clicks = listOf("Werte")) { ColorPanelFloat.detached = true }
        } finally {
            ColorPanelFloat.detached = false
        }
    }
    @Test @Config(qualifiers = IPAD) fun ipadStudio() =
        shoot("ipad-studio", clicks = listOf("Gelstift", "Gelstift", "Form")) { it.openPanel = Panel.BRUSHES }

    private companion object { const val IPAD = "w1376dp-h1032dp-land-xhdpi" }
}
