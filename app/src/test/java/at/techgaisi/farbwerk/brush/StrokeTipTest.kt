package at.techgaisi.farbwerk.brush

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import kotlin.math.hypot

/** Die Strichspitze muss während des Malens an der Stiftspitze liegen, nicht dahinter. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], manifest = Config.NONE)
@org.robolectric.annotation.ConscryptMode(org.robolectric.annotation.ConscryptMode.Mode.OFF)
class StrokeTipTest {
    /** Größter Abstand Stift → letzter Tupfer der Live-Ansicht bei schnellem Strich (12 px je Punkt). */
    private fun worstGap(streamline: Float): Float {
        val r = StrokeRenderer()
        r.brush = Brush("t", "t", "t", false).also { it[BP.STREAMLINE] = streamline; it[BP.SPACING] = 0.05f }
        r.diameter = 20f
        r.begin(0f, 0f, 0.8f, 0f, 0f, 0L, true)
        var worst = 0f
        for (i in 1..80) {
            val x = i * 12f; val y = i * i * 0.05f
            r.add(x, y, 0.8f, 0f, 0f, i * 4L)
            val before = r.dabs.size
            r.beginPreviewEnd()
            val last = r.dabs.size - 1
            worst = maxOf(worst, hypot(r.dabs.x[last] - x, r.dabs.y[last] - y))
            r.endPreview()
            assertEquals(before, r.dabs.size)
        }
        return worst
    }

    @Test fun liveTipReachesThePen() {
        for (s in listOf(0f, 0.25f, 0.5f, 0.6f)) {
            val gap = worstGap(s)
            println("SPITZE StreamLine $s: $gap px")
            assertTrue("StreamLine $s: $gap", gap < 2f)
        }
    }
}
