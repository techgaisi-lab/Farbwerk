package at.techgaisi.farbwerk.brush

import java.util.concurrent.Executors
import java.util.concurrent.FutureTask

/**
 * Kleiner gemeinsamer Thread-Pool für rechenintensive Pinselarbeit, die sich in unabhängige Streifen teilen lässt
 * (große Tupfer in [DabPainter], Kanteneffekte in [StrokeEffects]). Ein Teil läuft immer im aufrufenden Thread,
 * die übrigen parallel; [run] kehrt erst zurück, wenn alle fertig sind.
 *
 * Teile, die der Pool noch nicht begonnen hat, übernimmt der Aufrufer selbst. Er wartet also nie auf fremde Arbeit – auch
 * nicht, wenn gleichzeitig ein Hintergrund-Thread (Speichern, Export) den Pool benutzt.
 */
internal object BrushParallel {
    /** Anzahl gleichzeitig arbeitender Threads (inkl. Aufrufer). */
    val THREADS: Int = Runtime.getRuntime().availableProcessors().let { if (it <= 4) it else (it - 2).coerceAtMost(6) }.coerceAtLeast(1)

    private val pool by lazy {
        Executors.newFixedThreadPool(maxOf(1, THREADS - 1)) { r ->
            Thread(r, "Farbwerk-Pinsel").apply { isDaemon = true; priority = Thread.NORM_PRIORITY + 1 }
        }
    }

    /** Führt [fn] für die Teile 0 until [parts] aus (Teil 0 im aufrufenden Thread). */
    inline fun run(parts: Int, crossinline fn: (Int) -> Unit) {
        if (parts <= 1) { fn(0); return }
        val futures = arrayOfNulls<FutureTask<Unit>>(parts - 1)
        for (p in 1 until parts) futures[p - 1] = submit { fn(p) }
        var error: Throwable? = null
        try { fn(0) } catch (t: Throwable) { error = t }
        // immer auf alle warten – die Teile arbeiten auf gemeinsamen Puffern
        for (f in futures) {
            // run() tut nichts, wenn der Teil schon läuft oder fertig ist
            try { f!!.run(); f.get() } catch (t: Throwable) { if (error == null) error = t.cause ?: t }
        }
        if (error != null) throw error
    }

    /** Ruft [fn] für 0 until [n] auf; freie Threads holen sich jeweils das nächste Stück (für ungleich große Stücke). */
    inline fun each(n: Int, crossinline fn: (Int) -> Unit) {
        val next = java.util.concurrent.atomic.AtomicInteger()
        run(minOf(THREADS, n)) { while (true) { val i = next.getAndIncrement(); if (i >= n) break; fn(i) } }
    }

    /** Teilt 0 until [n] in [parts] zusammenhängende Stücke und ruft [fn] (von, bis) für jedes auf. */
    inline fun ranges(parts: Int, n: Int, crossinline fn: (Int, Int) -> Unit) {
        val k = if (n < parts * 8) 1 else parts
        run(k) { p -> fn(n * p / k, n * (p + 1) / k) }
    }

    @PublishedApi internal fun submit(r: Runnable): FutureTask<Unit> = FutureTask(r, Unit).also { pool.execute(it) }
}
