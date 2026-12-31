package at.techgaisi.farbwerk.render

import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Rect
import at.techgaisi.farbwerk.model.ArtDocument
import at.techgaisi.farbwerk.model.Layer
import org.junit.Assert.assertEquals
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode
import kotlin.math.abs

/** Zwischen den Anzeigekacheln darf bei keinem Zoom und keiner Drehung der Untergrund durchscheinen. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], manifest = Config.NONE)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@org.robolectric.annotation.ConscryptMode(org.robolectric.annotation.ConscryptMode.Mode.OFF)
class TileSeamTest {
    @Before fun resetCaches() { EngineMemory.clearCaches() }

    /** Größte Farbabweichung innerhalb einer völlig einfarbigen Leinwand, je Ansicht. */
    private fun worst(alpha: Int, live: Boolean, striped: Boolean = false, draw: (Canvas, ArtDocument) -> Unit = Compositor::drawCached): Map<String, Int> {
        val doc = ArtDocument.create("naht", 1024, 1024)
        val all = Rect(0, 0, 1024, 1024)
        doc.backgroundVisible = alpha == 255
        doc.layers[0].editPixels(all) { it.drawColor(Color.argb(alpha, 40, 90, 80)) }
        doc.layers += Layer.empty("oben", 1024, 1024)
        doc.activeIndex = 1
        if (live) {
            doc.layers[1].drawOverride = { _ -> }
            // Hälfte der Kacheln zeigt einen laufenden Strich, die andere kommt aus dem Cache
            if (striped) doc.layers[1].liveTiles = object : LiveTiles {
                override fun prepare() {}
                override fun revision(column: Int, row: Int) = ((column + row) % 2).toLong()
            }
        }
        val out = LinkedHashMap<String, Int>()
        for (scale in listOf(0.3f, 0.49f, 0.731f, 0.98f, 1f, 1.37f, 2.6f)) for (angle in listOf(0f, 90f, 0.03f, 0.35f, -0.8f, 17f)) for (dx in listOf(0f, 0.27f, 0.5f, 0.81f)) {
            val b = Bitmap.createBitmap(500, 500, Bitmap.Config.ARGB_8888)
            val c = Canvas(b)
            c.drawColor(Color.MAGENTA)
            c.translate(250f + dx, 250f + dx); c.rotate(angle); c.scale(scale, scale); c.translate(-512f, -512f)
            draw(c, doc)
            // Nur das Innere, das bei jedem Zoom und Winkel sicher auf der Leinwand liegt
            val want = b.getPixel(250 - 7, 250 - 5)
            var worst = 0
            for (y in 170 until 330) for (x in 170 until 330) {
                val p = b.getPixel(x, y)
                worst = maxOf(worst, abs(Color.red(p) - Color.red(want)), abs(Color.green(p) - Color.green(want)), abs(Color.blue(p) - Color.blue(want)))
            }
            if (worst > 1) out["Zoom $scale, $angle Grad, Versatz $dx"] = worst
        }
        return out
    }

    @Test fun opaqueCanvasHasNoSeams() = assertEquals(emptyMap<String, Int>(), worst(255, live = false))
    @Test fun transparentCanvasHasNoSeams() = assertEquals(emptyMap<String, Int>(), worst(128, live = false))
    @Test fun opaqueCanvasHasNoSeamsWhileDrawing() = assertEquals(emptyMap<String, Int>(), worst(255, live = true))
    @Test fun transparentCanvasHasNoSeamsWhileDrawing() = assertEquals(emptyMap<String, Int>(), worst(128, live = true))
    @Test fun strokeTilesJoinCachedTilesWithoutSeams() = assertEquals(emptyMap<String, Int>(), worst(255, live = true, striped = true))
    @Test fun strokeTilesJoinCachedTilesWithoutSeamsOnTransparentCanvas() = assertEquals(emptyMap<String, Int>(), worst(128, live = true, striped = true))
    /**
     * Direkter Weg ohne Kachel-Cache, in Software (Export, Miniaturen – dort ist die Leinwand nie schräg gedreht). Skia rechnet ganze
     * Bitmaps in Software mit einer eigenen Verschiebung je Kachel; auf dem Bildschirm zählen dagegen die gemeinsamen Eckpunkte.
     */
    @Test fun directDrawingHasNoSeams() = assertEquals(emptyMap<String, Int>(), straight(worst(255, live = false, draw = Compositor::draw)))
    @Test fun directTransparentDrawingHasNoSeams() = assertEquals(emptyMap<String, Int>(), straight(worst(128, live = false, draw = Compositor::draw)))
    private fun straight(all: Map<String, Int>) = all.filterKeys { " 0.0 Grad" in it || " 90.0 Grad" in it }
}
