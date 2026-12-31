package at.techgaisi.farbwerk.brush

import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.RectF
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode
import java.util.BitSet
import kotlin.math.abs

/** Der schnelle Weg für große Pinsel muss aussehen wie die genaue Berechnung über den ganzen Bereich. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], manifest = Config.NONE)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@org.robolectric.annotation.ConscryptMode(org.robolectric.annotation.ConscryptMode.Mode.OFF)
class StrokeEffectsTest {
    @Test fun coarseWetEdgesLookLikeTheExactOnes() {
        val w = 1500; val h = 1100; val fine = 64
        val brush = BrushLibrary(RuntimeEnvironment.getApplication()).get("schwamm")!!
        for (diameter in listOf(140f, 300f, 500f)) {
            fun stroke() = Bitmap.createBitmap(w, h, Bitmap.Config.ARGB_8888).also { b ->
                val p = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = Color.argb(200, 200, 80, 40); strokeWidth = diameter; strokeCap = Paint.Cap.ROUND }
                Canvas(b).drawLine(200f, 0f, 1150f, 800f, p)
            }
            val touched = BitSet(); val columns = (w + fine - 1) / fine
            val raw = IntArray(w * h).also { stroke().getPixels(it, 0, w, 0, 0, w, h) }
            for (i in raw.indices) if (raw[i] != 0) touched.set(i / w / fine * columns + i % w / fine)
            val exact = stroke(); val fast = stroke(); val area = RectF(0f, 0f, w.toFloat(), h.toFloat())
            StrokeEffects.apply(exact, area, brush, diameter)
            StrokeEffects.apply(fast, area, brush, diameter, touched, fine)
            val a = IntArray(w * h).also { exact.getPixels(it, 0, w, 0, 0, w, h) }
            val b = IntArray(w * h).also { fast.getPixels(it, 0, w, 0, 0, w, h) }
            var worst = 0; var sum = 0L; var changed = 0
            for (i in a.indices) {
                val d = abs((a[i] ushr 24) - (b[i] ushr 24)); worst = maxOf(worst, d); sum += d
                if (a[i] != raw[i]) changed++
            }
            println("EFFEKT Durchmesser $diameter: größte Abweichung $worst, Mittel ${sum.toDouble() / changed.coerceAtLeast(1)}, geändert $changed")
            assertTrue("Effekt wirkt nicht", changed > 10_000)
            assertTrue("Durchmesser $diameter: Abweichung $worst", worst <= 8)
            assertTrue(sum.toDouble() / changed < 1.0)
        }
    }
}
