package at.techgaisi.farbwerk.render

import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Rect
import at.techgaisi.farbwerk.EditorState
import at.techgaisi.farbwerk.model.ArtDocument
import at.techgaisi.farbwerk.model.InputPoint
import at.techgaisi.farbwerk.model.Layer
import at.techgaisi.farbwerk.model.LayerBlend
import at.techgaisi.farbwerk.model.Tool
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode
import java.nio.ByteBuffer
import kotlin.math.abs

/** Die kachelweise Live-Anzeige muss dasselbe Bild zeigen wie das vollständige Zusammensetzen aller Ebenen. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], manifest = Config.NONE)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@org.robolectric.annotation.ConscryptMode(org.robolectric.annotation.ConscryptMode.Mode.OFF)
class LiveStrokeTest {
    @Before fun resetCaches() { EngineMemory.clearCaches() }

    private fun raw(b: Bitmap) = ByteArray(b.rowBytes * b.height).also { b.copyPixelsToBuffer(ByteBuffer.wrap(it)) }
    private fun bitmap(doc: ArtDocument) = Bitmap.createBitmap(doc.width, doc.height, Bitmap.Config.ARGB_8888)
    private fun tiled(doc: ArtDocument) = bitmap(doc).also { Compositor.drawCached(Canvas(it), doc) }
    private fun direct(doc: ArtDocument) = bitmap(doc).also { Compositor.draw(Canvas(it), doc) }
    private fun point(i: Int) = InputPoint(120f + i * 6f, 140f + i * 4f, 0.8f, 0.2f, 0f, 1000L + i * 4L, true)

    private fun state(above: Layer.() -> Unit = {}): EditorState {
        val doc = ArtDocument.create("live", 1000, 700)
        repeat(2) { doc.layers += Layer.empty("Ebene ${it + 2}", 1000, 700) }
        doc.layers.forEachIndexed { n, l ->
            l.editPixels(Rect(80 + n * 60, 90 + n * 40, 640 + n * 60, 420 + n * 40)) { it.drawColor(Color.argb(130, 200 - n * 60, 40 + n * 80, n * 90)) }
        }
        doc.layers[2].above()
        val state = EditorState(RuntimeEnvironment.getApplication())
        state.openDocument(doc)
        doc.activeIndex = 1
        return state
    }

    private fun assertSimilar(expected: Bitmap, actual: Bitmap) {
        val a = raw(expected); val b = raw(actual)
        val worst = a.indices.maxOf { abs((a[it].toInt() and 255) - (b[it].toInt() and 255)) }
        assertTrue("Abweichung $worst", worst <= 2)
    }

    private fun checkLive(tool: Tool, above: Layer.() -> Unit) {
        val state = state(above); val doc = state.document!!
        state.selectTool(tool)
        val e = state.brushEngine
        val before = raw(tiled(doc)); val untouched = raw(direct(doc))
        e.onStrokeStart(point(0))
        for (i in 1..60) {
            e.onStrokeMove(listOf(point(i)))
            if (i % 20 == 0) assertSimilar(direct(doc), tiled(doc)) else tiled(doc)
        }
        assertFalse(before.contentEquals(raw(tiled(doc))))
        e.onStrokeEnd(point(61))
        val after = tiled(doc)
        assertSimilar(direct(doc), after)
        // Gespeicherte Pixel: bitgenau. Anzeige: aus fertigen Teilen zusammengesetzt, höchstens Rundungsstufen Abweichung
        val stored = raw(direct(doc))
        state.undo.undo()
        assertArrayEquals(untouched, raw(direct(doc)))
        assertSimilar(direct(doc), tiled(doc))
        state.undo.redo()
        assertArrayEquals(stored, raw(direct(doc)))
        assertSimilar(after, tiled(doc))
    }

    @Test fun paintBelowNormalLayer() = checkLive(Tool.PAINT) {}
    @Test fun paintBelowMultiplyLayer() = checkLive(Tool.PAINT) { blend = LayerBlend.MULTIPLY; opacity = 0.7f }
    @Test fun paintBelowClippingLayer() = checkLive(Tool.PAINT) { clipping = true }
    @Test fun eraseBelowNormalLayer() = checkLive(Tool.ERASE) {}
    @Test fun smudgeBelowNormalLayer() = checkLive(Tool.SMUDGE) {}

    @Test fun progressiveRefinementEndsWithTheExactPicture() {
        val state = state { blend = LayerBlend.NORMAL; opacity = 0.6f }; val doc = state.document!!
        state.selectTool(Tool.PAINT)
        tiled(doc)
        state.brushEngine.onStrokeStart(point(0))
        for (i in 1..60) { state.brushEngine.onStrokeMove(listOf(point(i))); tiled(doc) }
        state.brushEngine.onStrokeEnd(point(61))
        TiledCompositor.progressive = true
        try {
            assertSimilar(direct(doc), tiled(doc))
            var frames = 0
            while (TiledCompositor.refinementPending && frames++ < 100) tiled(doc)
            assertFalse(TiledCompositor.refinementPending)
            val shown = tiled(doc)
            TiledCompositor.progressive = null
            TiledCompositor.clear()
            assertSimilar(tiled(doc), shown)
        } finally { TiledCompositor.progressive = null }
    }

    @Test fun canceledStrokesLeaveNoTrace() {
        for (tool in listOf(Tool.PAINT, Tool.ERASE, Tool.SMUDGE)) {
            val state = state(); val doc = state.document!!
            state.selectTool(tool)
            val before = raw(direct(doc))
            state.brushEngine.onStrokeStart(point(0))
            for (i in 1..40) { state.brushEngine.onStrokeMove(listOf(point(i))); tiled(doc) }
            state.brushEngine.onStrokeCancel()
            assertArrayEquals("$tool", before, raw(direct(doc)))
            assertSimilar(direct(doc), tiled(doc))
        }
    }

    @Test fun trackedEditsKeepOtherTilesValid() {
        val pixels = PixelTiles(1024, 512)
        pixels.edit(Rect(600, 10, 700, 100)) { it.drawColor(Color.GREEN) }
        val far = Rect(512, 0, 768, 256)
        val version = pixels.regionVersion(far)
        val dense = pixels.beginTracked()
        pixels.touch(Rect(10, 10, 20, 20))
        Canvas(dense).apply { clipRect(10, 10, 20, 20); drawColor(Color.RED) }
        assertEquals(version, pixels.regionVersion(far))
        pixels.endTracked()
        pixels.compact()
        assertFalse(pixels.hasDenseBitmap)
        assertEquals(version, pixels.regionVersion(far))
        assertEquals(Color.RED, pixels.sample(15, 15))
        assertEquals(Color.GREEN, pixels.sample(650, 50))
    }
}
