package at.techgaisi.farbwerk.render

import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Matrix
import android.graphics.Paint
import android.graphics.PorterDuff
import android.graphics.PorterDuffXfermode
import android.graphics.Rect
import android.graphics.RectF
import at.techgaisi.farbwerk.brush.BrushParallel
import at.techgaisi.farbwerk.model.ArtDocument
import at.techgaisi.farbwerk.model.Layer
import java.util.LinkedHashMap
import java.util.concurrent.atomic.AtomicInteger
import kotlin.math.ceil

/** Kacheln (Raster [PixelTiles.TILE]), deren Anzeige gerade von einem laufenden Strich abhängt. */
internal interface LiveTiles {
    /** Bringt den Strich auf den neuesten Stand; danach gilt [revision] für dieses Bild. */
    fun prepare()
    /** Ändert sich mit jeder Änderung des Strichs in dieser Kachel (samt Filterrand); 0 = nicht berührt. */
    fun revision(column: Int, row: Int): Long
}

/**
 * Anzeige des Dokuments aus fertigen Kacheln: Je sichtbarer Kachel gibt es genau EIN Bild in Bildschirmauflösung, in dem alle
 * Ebenen (auch der laufende Strich) schon zusammengesetzt sind. Der Bildschirm zeichnet pro Bild nur diese Kacheln.
 *
 *  - Der Aufwand pro Bild hängt nur davon ab, wie viele Kacheln sich ändern – nicht von Ebenenzahl oder Dokumentgröße.
 *  - Für die aktive Ebene werden „alles darunter“ und „alles darüber“ je Kachel als fertige Bilder gemerkt ([Pieces]); neu
 *    gerechnet werden höchstens drei Flächen je geänderter Kachel, auf mehreren Kernen ([BrushParallel]).
 *  - Die Kacheln sind höchstens gut 1,2-mal so fein wie der Bildschirm ([resolutionFor]). Volle Dokumentauflösung wäre beim
 *    Einpassen das Vierfache: mehr, als der Texturspeicher der Oberfläche fasst – dann lüde die GPU jedes Bild alles neu.
 *  - Benachbarte Kacheln teilen sich exakt dieselben Eckpunkte in Dokumentkoordinaten und werden ohne eigenen Zuschnitt und ohne
 *    eigene Verschiebung gezeichnet. Nur so entstehen bei gedrehter Leinwand keine Lücken (dunkle Linien) dazwischen.
 */
internal object TiledCompositor {
    /** [res] = Kantenlänge des Kachelbilds in Pixeln (ohne Rand). */
    private data class Slot(val document: String, val stage: Int, val res: Int, val x: Int, val y: Int)

    /**
     * [signature] = Prüfsumme dieser Kachel samt Filterrand, [core] ohne Rand (gleich → höchstens der Filterrand zur Nachbarkachel
     * ist veraltet), [stack]/[live] = Stand des ganzen Stapels und des Strichs, für die [signature] zuletzt bestätigt wurde.
     */
    private class Entry(var signature: Long, var core: Long, var stack: Long, var live: Long, val bitmap: Bitmap) { var frame = 0L }

    private val entries = LinkedHashMap<Slot, Entry>(16, 0.75f, true)
    private var bytes = 0L
    /** Im laufenden Bild benutzte Kacheln werden nie verdrängt – sonst würden sie in jedem Bild neu gerechnet. */
    private var frame = 0L
    var maxBytes = 32L * 1024 * 1024
    val residentBytes get() = bytes
    var rasterizedTiles = 0L
        private set
    /** Dabei zusammengesetzte Ebenen – das eigentliche Maß für den Aufwand. */
    var rasterizedLayers = 0L
        private set
    /** Es wurden Kacheln übergangsweise in einer anderen Zoomstufe gezeigt → bitte noch ein Bild zeichnen. */
    var refinementPending = false
        private set

    /** Ohne Kantenglättung: An den Stoßkanten würden sonst beide Seiten halb durchsichtig. */
    private val paint = Paint(Paint.FILTER_BITMAP_FLAG).apply { isAntiAlias = false }
    private val backdrop = Paint().apply { isAntiAlias = false }
    private val copy = Paint().apply { isAntiAlias = false; xfermode = PorterDuffXfermode(PorterDuff.Mode.SRC) }
    private val over = Paint().apply { isAntiAlias = false }
    private val src = Rect()
    private val dst = RectF()

    private const val TILE = PixelTiles.TILE
    /** Zeit pro Bild für neue Kacheln, solange eine andere Zoomstufe als Ersatz vorhanden ist. */
    private const val REFINE_BUDGET_NS = 5_000_000L
    /** Schrittweises Verfeinern erzwingen (Tests); null = nur am Bildschirm (Hardware-Canvas). */
    internal var progressive: Boolean? = null

    private const val STAGE_ALL = 0
    private const val STAGE_BELOW = 1
    private const val STAGE_ABOVE = 2
    private const val STAGE_LAYER = 3

    /** Mögliche Kachelauflösungen. Zwischen 50 % und 100 % Zoom feiner gestuft, darunter genügt Halbieren. */
    private val RESOLUTIONS = intArrayOf(4, 8, 16, 32, 64, 128, 152, 181, 216, 256)

    internal fun resolutionFor(scale: Float): Int =
        RESOLUTIONS.firstOrNull { it >= scale * TILE * 0.999f } ?: TILE

    @Synchronized fun clear() { entries.clear(); bytes = 0; rasterizedTiles = 0 }

    /** Gespeicherter Inhalt einer einzelnen Ebene (für Wege, die direkt auf den Bildschirm zeichnen). */
    @Synchronized fun drawLayerPixels(canvas: Canvas, doc: ArtDocument, layer: Layer) {
        val index = doc.indexOf(layer)
        if (index < 0 || android.os.Looper.myLooper() != android.os.Looper.getMainLooper()) {
            layer.drawPixels(canvas, Paint(Paint.FILTER_BITMAP_FLAG).apply { isAntiAlias = false }); return
        }
        drawStack(canvas, Stack(doc, index, index + 1, false, STAGE_LAYER, layer), null)
    }

    @Synchronized fun draw(canvas: Canvas, doc: ArtDocument): Boolean {
        refinementPending = false
        frame++
        var live = -1
        for (i in doc.layers.indices) if (doc.layers[i].drawOverride != null) {
            if (live >= 0) return false
            live = i
        }
        val tiles = if (live >= 0) doc.layers[live].liveTiles else null
        if (live < 0 || tiles != null) {
            tiles?.prepare()
            drawStack(canvas, Stack(doc, 0, doc.layers.size, doc.backgroundVisible, STAGE_ALL), tiles)
            return true
        }
        // Frei gezeichneter Inhalt (Transformieren, Verflüssigen): darunter · Inhalt · darüber
        if (live != doc.activeIndex || !Compositor.canSplit(doc, live)) return false
        drawStack(canvas, Stack(doc, 0, live, doc.backgroundVisible, STAGE_BELOW), null)
        Compositor.drawLayers(canvas, doc, live, live + 1)
        drawStack(canvas, Stack(doc, live + 1, doc.layers.size, false, STAGE_ABOVE), null)
        return true
    }

    /** Ein Bereich von Ebenen. */
    private class Stack(
        val doc: ArtDocument, val from: Int, val to: Int, val background: Boolean, val stage: Int, val pixelsOnly: Layer? = null,
    ) {
        val empty = from >= to && !background
        /** Nur Hintergrundfarbe: braucht kein gespeichertes Bild. */
        val plain = from >= to
        /** Alles außer den Pixelständen (gilt für jede Kachel gleich). */
        private val base: Long
        /** Prüfsumme über alles, was irgendeine Kachel dieses Stapels verändert. Gleich → alle Kacheln gültig. */
        val signature: Long

        init {
            var s = from.toLong() * 31 + to
            s = s * 31 + if (background) doc.backgroundColor.toLong() else 0x100000000L
            for (i in from until to) {
                val l = doc.layers[i]
                s = s * 31 + System.identityHashCode(l)
                s = s * 31 + if (l.visible && LayerGroups.isVisible(doc, l.groupId)) 1 else 0
                s = s * 31 + java.lang.Float.floatToIntBits(l.opacity * LayerGroups.opacity(doc, l.groupId))
                s = s * 31 + l.blend.ordinal
                s = s * 31 + if (l.clipping) 1 else 0
                s = s * 31 + (l.displayOverride?.generationId ?: 0)
                s = s * 31 + (l.mask?.generationId ?: 0)
            }
            base = s
            for (i in from until to) s = s * 31 + doc.layers[i].pixelVersion
            signature = (s * 31 + doc.width) * 31 + doc.height
        }

        fun tileSignature(area: Rect): Long {
            var s = base
            for (i in from until to) s = s * 31 + doc.layers[i].regionVersion(area)
            return s
        }
    }

    /** Die feststehenden Teile unter und über der aktiven Ebene. */
    private class Pieces(val active: Int, val below: Stack, val above: Stack)

    private fun piecesOf(doc: ArtDocument): Pieces? {
        val i = doc.activeIndex
        if (doc.layers.size < 2 || !Compositor.canSplit(doc, i)) return null
        return Pieces(i, Stack(doc, 0, i, doc.backgroundVisible, STAGE_BELOW), Stack(doc, i + 1, doc.layers.size, false, STAGE_ABOVE))
    }

    /** Eine neu zu rechnende Kachel. Wird auf beliebigen Threads gerechnet und danach vom Aufrufer in den Cache übernommen. */
    private class Job(val slot: Slot, val signature: Long, val core: Long, val live: Long, val w: Int, val h: Int, val reuse: Bitmap?) {
        var pieces: Pieces? = null
        /** Fertige Teile (aus dem Cache) oder null; [newBelow]/[newAbove] = dabei neu gerechnet. */
        var below: Bitmap? = null
        var above: Bitmap? = null
        var newBelow = false
        var newAbove = false
        var belowSignature = 0L
        var aboveSignature = 0L
        var result: Bitmap? = null
        var error: Throwable? = null
    }

    private fun marginOf(res: Int) = ceil(TILE / res.toFloat()).toInt()

    private fun area(doc: ArtDocument, x: Int, y: Int, w: Int, h: Int, margin: Int) =
        Rect(maxOf(0, x - margin), maxOf(0, y - margin), minOf(doc.width, x + w + margin), minOf(doc.height, y + h + margin))

    private fun scaleOf(canvas: Canvas): Float {
        if (canvas.isHardwareAccelerated) return Compositor.displayScale
        val matrix = Matrix(); val values = FloatArray(9)
        @Suppress("DEPRECATION") canvas.getMatrix(matrix)
        matrix.getValues(values)
        return kotlin.math.hypot(values[Matrix.MSCALE_X], values[Matrix.MSKEW_Y])
    }

    private fun drawStack(canvas: Canvas, s: Stack, tiles: LiveTiles?) {
        if (s.empty) return
        val doc = s.doc
        val clip = Rect()
        if (!canvas.getClipBounds(clip) || !clip.intersect(0, 0, doc.width, doc.height)) return
        val res = resolutionFor(scaleOf(canvas))
        val hardware = canvas.isHardwareAccelerated
        val stepwise = progressive ?: hardware
        val margin = marginOf(res)
        val shown = ArrayList<Pair<Slot, Entry?>>()
        val now = ArrayList<Job>()
        /** Kann warten: Es gibt schon ein (fast) gleiches Bild; Index in [shown]. */
        val later = ArrayList<Job>()
        var pieces: Pieces? = null
        var piecesKnown = false

        for (row in clip.top / TILE..(clip.bottom - 1) / TILE) for (column in clip.left / TILE..(clip.right - 1) / TILE) {
            val x = column * TILE; val y = row * TILE
            val w = minOf(TILE, doc.width - x); val h = minOf(TILE, doc.height - y)
            val slot = Slot(doc.id, s.stage, res, x, y)
            val entry = entries[slot]
            val live = tiles?.revision(column, row) ?: 0L
            if (entry != null && entry.stack == s.signature && entry.live == live) { entry.frame = frame; shown += slot to entry; continue }
            val signature = s.tileSignature(area(doc, x, y, w, h, margin)) * 31 + live
            if (entry != null && entry.signature == signature) {
                entry.stack = s.signature; entry.live = live; entry.frame = frame
                shown += slot to entry; continue
            }
            val substitute = if (live == 0L) substitute(slot, signature, larger = !stepwise) else null
            // Miniaturen und Zeitraffer nehmen eine schon vorhandene feinere Kachel, statt alle Ebenen noch einmal zu verkleinern
            if (substitute != null && !stepwise) { substitute.second.frame = frame; shown += substitute; continue }
            val core = s.tileSignature(Rect(x, y, x + w, y + h)) * 31 + live
            val job = Job(slot, signature, core, live, w, h, entry?.bitmap)
            if (s.stage == STAGE_ALL) {
                if (!piecesKnown) { piecesKnown = true; pieces = piecesOf(doc) }
                pieces?.let { attachPieces(job, it, margin, live != 0L || doc.layers[it.active].isTrackedEdit) }
            }
            val similar = if (stepwise && entry != null && entry.core == core) slot to entry else if (stepwise) substitute else null
            if (similar != null) { similar.second.frame = frame; shown += similar; later += job } else { shown += slot to null; now += job }
        }

        run(s, now)
        if (later.isNotEmpty()) {
            val deadline = System.nanoTime() + REFINE_BUDGET_NS
            var next = 0
            while (next < later.size && (next == 0 || System.nanoTime() < deadline)) {
                val end = minOf(later.size, next + BrushParallel.THREADS * 2)
                run(s, later.subList(next, end))
                next = end
            }
            if (next < later.size) refinementPending = true
        }

        canvas.save()
        canvas.clipRect(0, 0, doc.width, doc.height)
        // Reserve gegen Rundungsfehler einzelner GPUs: Darunter liegt nie die dunkle Arbeitsfläche
        if (hardware && s.background && Color.alpha(doc.backgroundColor) == 255) {
            backdrop.color = doc.backgroundColor
            canvas.drawRect(0f, 0f, doc.width.toFloat(), doc.height.toFloat(), backdrop)
        }
        for ((slot, known) in shown) {
            // Fertig gewordene Kachel in der gewünschten Auflösung, sonst der Ersatz
            val wanted = entries[if (slot.res == res) slot else slot.copy(res = res)]
            val exact = wanted != null && wanted.frame == frame
            val e = (if (exact) wanted else known) ?: continue
            drawEntry(canvas, e.bitmap, if (exact) res else slot.res, slot.x, slot.y)
        }
        canvas.restore()
        trim()
    }

    /** Dieselben Pixel in einer anderen Auflösung (nächstfeinere zuerst). [larger] = nur feinere. */
    private fun substitute(slot: Slot, signature: Long, larger: Boolean): Pair<Slot, Entry>? {
        val i = RESOLUTIONS.indexOf(slot.res)
        for (k in i + 1 until RESOLUTIONS.size) valid(slot, RESOLUTIONS[k], signature)?.let { return it }
        if (!larger) for (k in i - 1 downTo 0) valid(slot, RESOLUTIONS[k], signature)?.let { return it }
        return null
    }

    private fun valid(slot: Slot, res: Int, signature: Long): Pair<Slot, Entry>? {
        val other = slot.copy(res = res)
        val e = entries[other] ?: return null
        return if (e.signature == signature) other to e else null
    }

    /**
     * Zerlegt die Kachel in darunter · aktive Ebene · darüber. Fehlende Teile werden nur angelegt, wenn die Ebene gerade bearbeitet
     * wird ([editing]) – sonst wäre das mehr Arbeit als einmal alles zusammenzusetzen.
     */
    private fun attachPieces(job: Job, p: Pieces, margin: Int, editing: Boolean) {
        val area = area(p.below.doc, job.slot.x, job.slot.y, job.w, job.h, margin)
        val below = if (p.below.plain) null else piece(job.slot, p.below, area)
        val above = if (p.above.plain) null else piece(job.slot, p.above, area)
        job.newBelow = !p.below.plain && below == null
        job.newAbove = !p.above.plain && above == null
        if ((job.newBelow || job.newAbove) && !editing) { job.newBelow = false; job.newAbove = false; return }
        job.pieces = p
        job.below = below; job.above = above
        if (job.newBelow) job.belowSignature = p.below.tileSignature(area)
        if (job.newAbove) job.aboveSignature = p.above.tileSignature(area)
    }

    private fun piece(slot: Slot, s: Stack, area: Rect): Bitmap? {
        val e = entries[slot.copy(stage = s.stage)] ?: return null
        if (e.stack != s.signature) { if (e.signature != s.tileSignature(area) * 31) return null; e.stack = s.signature }
        e.frame = frame
        return e.bitmap
    }

    /** Rechnet [jobs] parallel und übernimmt die Ergebnisse in den Cache. */
    private fun run(s: Stack, jobs: List<Job>) {
        if (jobs.isEmpty()) return
        val next = AtomicInteger()
        BrushParallel.run(minOf(BrushParallel.THREADS, jobs.size)) {
            while (true) {
                val job = jobs.getOrNull(next.getAndIncrement()) ?: break
                try { compute(s, job) } catch (t: Throwable) { job.error = t }
            }
        }
        for (job in jobs) {
            job.error?.let { throw it }
            val p = job.pieces
            if (p == null) rasterizedLayers += s.to - s.from else {
                rasterizedLayers++
                if (job.newBelow) { put(job.slot.copy(stage = STAGE_BELOW), Entry(job.belowSignature * 31, 0, p.below.signature, 0, job.below!!)); rasterizedLayers += p.below.to - p.below.from }
                if (job.newAbove) { put(job.slot.copy(stage = STAGE_ABOVE), Entry(job.aboveSignature * 31, 0, p.above.signature, 0, job.above!!)); rasterizedLayers += p.above.to - p.above.from }
            }
            rasterizedTiles++
            put(job.slot, Entry(job.signature, job.core, s.signature, job.live, job.result!!))
        }
    }

    private fun put(slot: Slot, entry: Entry) {
        entry.frame = frame
        val old = entries.put(slot, entry)
        if (old != null) bytes -= old.bitmap.allocationByteCount
        bytes += entry.bitmap.allocationByteCount
    }

    private fun trim() {
        val iter = entries.entries.iterator()
        while (bytes > maxBytes && iter.hasNext()) {
            val e = iter.next().value
            if (e.frame == frame) break
            bytes -= e.bitmap.allocationByteCount; iter.remove()
        }
    }

    private fun compute(s: Stack, job: Job) {
        val p = job.pieces
        if (p == null) { job.result = rasterize(s, job, job.reuse); return }
        if (job.newBelow) job.below = rasterize(p.below, job, null)
        if (job.newAbove) job.above = rasterize(p.above, job, null)
        val b = target(job, job.reuse)
        val c = Canvas(b)
        val below = job.below
        if (below != null) c.drawBitmap(below, 0f, 0f, copy)
        else c.drawColor(if (p.below.background) s.doc.backgroundColor else 0, PorterDuff.Mode.SRC)
        c.save()
        toDocument(c, job)
        Compositor.drawLayers(c, s.doc, p.active, p.active + 1)
        c.restore()
        job.above?.let { c.drawBitmap(it, 0f, 0f, over) }
        replicateEdges(b, s.doc, job)
        job.result = b
    }

    private fun sizeOf(pixels: Int, res: Int) = (pixels * res + TILE - 1) / TILE

    private fun target(job: Job, reuse: Bitmap?): Bitmap {
        val bw = sizeOf(job.w, job.slot.res) + 2; val bh = sizeOf(job.h, job.slot.res) + 2
        return if (reuse != null && reuse.width == bw && reuse.height == bh) reuse else Bitmap.createBitmap(bw, bh, Bitmap.Config.ARGB_8888)
    }

    private fun toDocument(c: Canvas, job: Job) {
        val scale = job.slot.res / TILE.toFloat()
        c.translate(1f, 1f); c.scale(scale, scale); c.translate(-job.slot.x.toFloat(), -job.slot.y.toFloat())
    }

    private fun rasterize(s: Stack, job: Job, reuse: Bitmap?): Bitmap {
        val b = target(job, reuse)
        val c = Canvas(b)
        c.drawColor(if (s.background) s.doc.backgroundColor else 0, PorterDuff.Mode.SRC)
        toDocument(c, job)
        if (s.pixelsOnly != null) s.pixelsOnly.drawPixels(c, paint) else Compositor.drawLayers(c, s.doc, s.from, s.to)
        replicateEdges(b, s.doc, job)
        return b
    }

    /** Randpixel des Dokuments in den Filterrand kopieren, damit dort nichts Durchsichtiges eingemischt wird. */
    private fun replicateEdges(b: Bitmap, doc: ArtDocument, job: Job) {
        val x = job.slot.x; val y = job.slot.y
        val right = x + job.w == doc.width; val bottom = y + job.h == doc.height
        if (x != 0 && y != 0 && !right && !bottom) return
        val w = b.width; val h = b.height
        val c = Canvas(b)
        // Am rechten/unteren Rand endet das Dokument meist mitten im letzten Pixel: dort die letzte volle Spalte/Zeile verwenden
        val lastX = maxOf(1, job.w * job.slot.res / TILE); val lastY = maxOf(1, job.h * job.slot.res / TILE)
        if (x == 0) c.drawBitmap(b, Rect(1, 0, 2, h), Rect(0, 0, 1, h), copy)
        if (y == 0) c.drawBitmap(b, Rect(0, 1, w, 2), Rect(0, 0, w, 1), copy)
        if (right) for (i in lastX + 1 until w) c.drawBitmap(b, Rect(lastX, 0, lastX + 1, h), Rect(i, 0, i + 1, h), copy)
        if (bottom) for (i in lastY + 1 until h) c.drawBitmap(b, Rect(0, lastY, w, lastY + 1), Rect(0, i, w, i + 1), copy)
    }

    /**
     * Zeichnet eine Kachel in Dokumentkoordinaten. Rechte/untere Kante = linke/obere Kante der Nachbarkachel, bitgenau; am
     * Dokumentrand ragt die Kachel höchstens einen Pixel über und wird vom Zuschnitt auf das Dokument begrenzt.
     */
    private fun drawEntry(canvas: Canvas, b: Bitmap, res: Int, x: Int, y: Int) {
        val rw = b.width - 2; val rh = b.height - 2
        src.set(1, 1, 1 + rw, 1 + rh)
        dst.set(x.toFloat(), y.toFloat(),
            if (rw == res) (x + TILE).toFloat() else x + rw * TILE / res.toFloat(),
            if (rh == res) (y + TILE).toFloat() else y + rh * TILE / res.toFloat())
        canvas.drawBitmap(b, src, dst, paint)
    }
}
