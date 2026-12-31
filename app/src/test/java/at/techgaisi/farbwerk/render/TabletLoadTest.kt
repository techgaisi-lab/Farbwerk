package at.techgaisi.farbwerk.render

import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Rect
import android.graphics.RenderNode
import at.techgaisi.farbwerk.EditorState
import at.techgaisi.farbwerk.model.ArtDocument
import at.techgaisi.farbwerk.model.InputPoint
import at.techgaisi.farbwerk.model.Layer
import at.techgaisi.farbwerk.model.Tool
import org.junit.Assert.assertEquals
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode
import java.util.Random
import kotlin.math.sin

/**
 * Last wie auf einem 14,6-Zoll-Tablet (2960×1848): Leinwand mit „Hoher Qualität“, mehrere Ebenen voller Fotos, größter Pinsel.
 * Gezeichnet wird wie auf dem Gerät in eine Anzeigeliste – gemessen wird also genau die Arbeit des UI-Threads.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], manifest = Config.NONE)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@org.robolectric.annotation.ConscryptMode(org.robolectric.annotation.ConscryptMode.Mode.OFF)
class TabletLoadTest {
    @Before fun resetCaches() { EngineMemory.clearCaches() }

    private fun photo(seed: Int): Bitmap {
        val r = Random(seed.toLong()); val w = 1024; val h = 1024
        val px = IntArray(w * h) { i ->
            val base = (128 + 90 * sin((i % w) / 70.0 + seed) * sin((i / w) / 50.0)).toInt() + r.nextInt(24)
            (0xFF shl 24) or (base.coerceIn(0, 255) shl 16) or ((base * 3 / 4).coerceIn(0, 255) shl 8) or (255 - base).coerceIn(0, 255)
        }
        return Bitmap.createBitmap(px, w, h, Bitmap.Config.ARGB_8888)
    }

    private fun document(layers: Int): ArtDocument {
        val doc = ArtDocument.create("tablet", W, H)
        doc.detailScale = 2f
        repeat(layers - 1) { doc.layers += Layer.empty("Foto ${it + 2}", W, H) }
        doc.layers.forEachIndexed { n, l ->
            val b = photo(n)
            l.editPixels(Rect(0, 0, W, H)) { c -> for (y in 0 until H step 1024) for (x in 0 until W step 1024) c.drawBitmap(b, x.toFloat(), y.toFloat(), null) }
            l.opacity = if (n == 0) 1f else 0.6f
        }
        doc.activeIndex = layers / 2
        return doc
    }

    private fun editor(): EditorState {
        EngineMemory.clearCaches()
        val app = RuntimeEnvironment.getApplication()
        val state = EditorState(app)
        // 12 GB Arbeitsspeicher wie das Galaxy Tab S10 Ultra
        val am = app.getSystemService(android.content.Context.ACTIVITY_SERVICE) as android.app.ActivityManager
        org.robolectric.Shadows.shadowOf(am).setMemoryInfo(android.app.ActivityManager.MemoryInfo().apply { totalMem = 12L shl 30; availMem = 6L shl 30 })
        EngineMemory.configure(app)
        return state
    }

    private fun ms(block: () -> Unit): Double { val t = System.nanoTime(); block(); return (System.nanoTime() - t) / 1e6 }

    /** Bild einfügen: Rahmen nur anzeigen und Inhalt verschieben darf keine Kachel neu berechnen. */
    @Test fun eingefuegtesBildBewegen() {
        val state = editor(); val doc = document(4)
        state.openDocument(doc); doc.activeIndex = 2
        val node = RenderNode("bild").apply { setPosition(0, 0, 2960, 1848) }
        val m = android.graphics.Matrix().apply { setScale(0.47f, 0.47f); postTranslate(20f, 20f) }
        fun frame() {
            val c: Canvas = node.beginRecording(2960, 1848)
            try {
                c.save(); c.concat(m); c.clipRect(0, 0, W, H)
                Compositor.displayScale = 0.47f
                Compositor.draw(c, doc); c.restore()
                state.activeHandler()?.drawOverlay(c, m)
            } finally { node.endRecording() }
        }
        var n = 0
        do frame() while (TiledCompositor.refinementPending && ++n < 200)
        val begin = ms { state.selectTool(Tool.TRANSFORM); frame() }
        n = 0
        while (TiledCompositor.refinementPending && ++n < 200) frame()
        var tiles = TiledCompositor.rasterizedTiles
        val idle = (0 until 60).map { ms(::frame) }.sorted()
        assertEquals("Kacheln neu berechnet, obwohl nichts passiert", 0, (TiledCompositor.rasterizedTiles - tiles).toInt())
        val tool = state.transformTool
        fun point(i: Int) = InputPoint(2900f + i * 8f, 1800f + i * 4f, 0.9f, 0f, 0f, 1000L + i * 8L, true)
        tiles = TiledCompositor.rasterizedTiles
        tool.onStrokeStart(point(0))
        val drag = (1..60).map { ms { tool.onStrokeMove(listOf(point(it))); frame() } }.sorted()
        tool.onStrokeEnd(point(61))
        assertEquals("Kacheln beim Verschieben neu berechnet", 0, (TiledCompositor.rasterizedTiles - tiles).toInt())
        val commit = ms { tool.commit(); state.selectTool(Tool.PAINT); frame() }
        n = 0
        val rest = ms { while (TiledCompositor.refinementPending && ++n < 200) frame() }
        val out = Bitmap.createBitmap(1920, 1199, Bitmap.Config.ARGB_8888)
        val film = ms { Canvas(out).let { it.scale(1920f / W, 1920f / W); Compositor.drawCached(it, doc) } }
        val thumbs = at.techgaisi.farbwerk.ui.layers.LayerThumbnailCache()
        val all = ms { thumbs.refresh(doc) }
        val same = ms { thumbs.refresh(doc) }
        println("TABLET Bild einfügen | Beginn %.1f | Ruhe Median %.2f Max %.1f | Ziehen Median %.2f 95%% %.1f Max %.1f | Übernehmen %.1f, danach %.1f | Zeitraffer %.1f | Miniaturen %.1f, unverändert %.2f"
            .format(begin, idle[30], idle.last(), drag[30], drag[57], drag.last(), commit, rest, film, all, same))
    }

    private fun run(name: String, layers: Int, scale: Float, tool: Tool, brush: String?) {
        val state = editor()
        val doc = document(layers)
        state.openDocument(doc)
        doc.activeIndex = layers / 2
        state.selectTool(tool)
        val s = state.toolSettings[tool]!!
        if (brush != null) s.brushId = brush
        s.size = 1f; s.opacity = 0.8f
        val node = RenderNode("bild").apply { setPosition(0, 0, 2960, 1848) }
        fun frame() {
            val c: Canvas = node.beginRecording(2960, 1848)
            try {
                c.translate(20f, 20f); c.scale(scale, scale); c.clipRect(0, 0, W, H)
                Compositor.displayScale = scale
                Compositor.draw(c, doc)
            } finally { node.endRecording() }
        }
        var warm = 0
        do frame() while (TiledCompositor.refinementPending && ++warm < 200)
        val engine = state.brushEngine
        val times = ArrayList<Double>()
        fun point(i: Int) = InputPoint(700f + i * 22f, 1500f + 700f * sin(i / 30f), 0.9f, 0.2f, 0f, 1000L + i * 4L, true)
        for (round in 0 until 3) {
            times.clear(); var slow = 0L; var split = ""; val tilesBefore = TiledCompositor.rasterizedTiles
            var t = System.nanoTime()
            engine.onStrokeStart(point(0))
            val started = (System.nanoTime() - t) / 1e6
            frame()
            val first = (System.nanoTime() - t) / 1e6
            for (f in 0 until 60) {
                t = System.nanoTime()
                engine.onStrokeMove(listOf(point(f * 2 + 1), point(f * 2 + 2)))
                val moved = System.nanoTime()
                frame()
                val end = System.nanoTime()
                times += (end - t) / 1e6
                if ((end - t) > slow) { slow = end - t; split = "Pinsel %.1f + Anzeige %.1f".format((moved - t) / 1e6, (end - moved) / 1e6) }
            }
            t = System.nanoTime()
            engine.onStrokeEnd(point(121)); frame();
            val up = (System.nanoTime() - t) / 1e6
            var settle = 0
            t = System.nanoTime()
            while (TiledCompositor.refinementPending && settle < 100) { frame(); settle++ }
            val rest = (System.nanoTime() - t) / 1e6
            times.sort()
            if (round != 1) println("TABLET %-26s Strich %d | Beginn %6.1f (Pinsel %.1f) | Median %6.1f | 95%% %6.1f | Max %6.1f | Absetzen %6.1f | danach %d Bilder %.0f ms | langsamstes: %s | %d Kacheln | %s"
                .format(name, round + 1, first, started, times[30], times[57], times.last(), up, settle, rest, split, TiledCompositor.rasterizedTiles - tilesBefore,
                    EngineMemory.statistics(doc, engine.workingBytes, state.undo.memoryBytes)))
        }
        engine.release()
    }

    @Test fun wischenGroessterPinsel() {
        run("Wischen 3 Fotos 47%", 3, 0.47f, Tool.SMUDGE, null)
        run("Wischen 3 Fotos 55%", 3, 0.55f, Tool.SMUDGE, null)
        run("Wischen 6 Fotos 55%", 6, 0.55f, Tool.SMUDGE, null)
    }

    @Test fun schwammPinselGroessteGroesse() {
        run("Schwamm 3 Fotos 47%", 3, 0.47f, Tool.PAINT, "schwamm")
        run("Schwamm 3 Fotos 55%", 3, 0.55f, Tool.PAINT, "schwamm")
        run("Schwamm-Wischen 3 F. 55%", 3, 0.55f, Tool.SMUDGE, "schwamm")
    }

    private companion object { const val W = 5920; const val H = 3696 }
}
