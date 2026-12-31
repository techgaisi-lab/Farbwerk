package at.techgaisi.farbwerk.render

import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.Rect
import at.techgaisi.farbwerk.EditorState
import at.techgaisi.farbwerk.model.ArtDocument
import at.techgaisi.farbwerk.model.InputPoint
import at.techgaisi.farbwerk.model.Layer
import at.techgaisi.farbwerk.model.Tool
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode
import kotlin.math.sin

/**
 * Misst ganze Striche (Eingabe → Anzeige → Absetzen) auf einem großen Dokument mit mehreren bemalten Ebenen.
 * Zeiten werden nur ausgegeben (hängen vom Rechner ab); geprüft wird die Zahl neu zusammengesetzter Ebenenkacheln – sie darf
 * nur vom Strich abhängen, nicht von Dokumentgröße oder Ebenenzahl.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], manifest = Config.NONE)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@org.robolectric.annotation.ConscryptMode(org.robolectric.annotation.ConscryptMode.Mode.OFF)
class StrokePerformanceTest {
    @Before fun resetCaches() { EngineMemory.clearCaches(); TiledCompositor.progressive = true }
    @org.junit.After fun resetMode() { TiledCompositor.progressive = null }

    private class Result(val firstMs: Double, val medianMs: Double, val maxMs: Double, val commitMs: Double, val mergeMs: Double, val tiles: Long)

    private fun document(layers: Int): ArtDocument {
        val doc = ArtDocument.create("perf", W, H)
        repeat(layers - 1) { doc.layers += Layer.empty("Ebene ${it + 2}", W, H) }
        val p = Paint(Paint.ANTI_ALIAS_FLAG)
        doc.layers.forEachIndexed { n, l ->
            l.editPixels(Rect(0, 0, W, H)) { c ->
                for (i in 0 until 60) {
                    p.color = Color.argb(120, (i * 37 + n * 50) and 255, (i * 91) and 255, (i * 53) and 255)
                    c.drawCircle((i * 397 % W).toFloat(), (i * 733 % H).toFloat(), 260f, p)
                }
            }
        }
        doc.activeIndex = layers / 2
        return doc
    }

    private fun stroke(layers: Int, tool: Tool): Result {
        val app = RuntimeEnvironment.getApplication()
        val memory = org.robolectric.Shadows.shadowOf(app.getSystemService(android.content.Context.ACTIVITY_SERVICE) as android.app.ActivityManager)
        memory.setMemoryInfo(android.app.ActivityManager.MemoryInfo().apply { totalMem = 12L shl 30; availMem = 6L shl 30 })
        val state = EditorState(app)
        val doc = document(layers)
        state.openDocument(doc)
        doc.activeIndex = layers / 2
        state.selectTool(tool)
        val screen = Bitmap.createBitmap(W / 2, H / 2, Bitmap.Config.ARGB_8888)
        fun frame() {
            val c = Canvas(screen)
            c.scale(0.5f, 0.5f)
            Compositor.displayScale = 0.5f
            Compositor.drawCached(c, doc)
        }
        do frame() while (TiledCompositor.refinementPending)
        val before = TiledCompositor.rasterizedLayers
        val engine = state.brushEngine
        val times = ArrayList<Double>()
        fun point(i: Int) = InputPoint(300f + i * 7f, 900f + 350f * sin(i / 40f), 0.7f, 0.2f, 0f, 1000L + i * 4L, true)
        var t = System.nanoTime()
        engine.onStrokeStart(point(0))
        frame()
        val first = (System.nanoTime() - t) / 1e6
        for (f in 0 until FRAMES) {
            t = System.nanoTime()
            engine.onStrokeMove(listOf(point(f * 2 + 1), point(f * 2 + 2)))
            frame()
            times += (System.nanoTime() - t) / 1e6
        }
        t = System.nanoTime()
        engine.onStrokeEnd(point(FRAMES * 2 + 1))
        val merge = (System.nanoTime() - t) / 1e6
        frame()
        val commit = (System.nanoTime() - t) / 1e6
        times.sort()
        return Result(first, times[times.size / 2], times.last(), commit, merge, TiledCompositor.rasterizedLayers - before)
    }

    private fun report(name: String, r: Result) = println(
        "PERF %-18s Beginn %7.1f ms | Bild Median %6.1f ms, Max %7.1f ms | Absetzen %7.1f ms (davon Einmischen %.1f) | Ebenenkacheln %d"
            .format(name, r.firstMs, r.medianMs, r.maxMs, r.commitMs, r.mergeMs, r.tiles)
    )

    @Test fun paintingCostDependsOnTheStrokeNotOnTheDocument() {
        stroke(2, Tool.PAINT) // JIT aufwärmen
        val one = stroke(1, Tool.PAINT); report("Malen, 1 Ebene", one)
        val six = stroke(6, Tool.PAINT); report("Malen, 6 Ebenen", six)
        assertTrue("Ebenenkacheln: ${six.tiles}", six.tiles < 2L * TILES)
    }

    @Test fun smudgingDoesNotRebuildTheWholeScreenEachFrame() {
        val r = stroke(6, Tool.SMUDGE); report("Wischen, 6 Ebenen", r)
        // Vorher wurden pro Bild alle Kacheln mit allen Ebenen neu zusammengesetzt (6 × 160 × 60)
        assertTrue("Ebenenkacheln: ${r.tiles}", r.tiles < FRAMES * 24L)
    }

    private companion object {
        const val W = 4096
        const val H = 2560
        const val FRAMES = 60
        const val TILES = (W / 256) * (H / 256)
    }
}
