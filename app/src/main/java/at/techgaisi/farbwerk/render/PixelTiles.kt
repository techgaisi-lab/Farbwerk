package at.techgaisi.farbwerk.render

import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Paint
import android.graphics.PorterDuff
import android.graphics.PorterDuffXfermode
import android.graphics.Rect
import at.techgaisi.farbwerk.brush.BrushParallel
import java.io.ByteArrayOutputStream
import java.nio.ByteBuffer
import java.util.LinkedHashMap
import java.util.zip.Deflater
import java.util.zip.Inflater
import java.lang.ref.WeakReference
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong

/**
 * Unveränderliche, verlustfreie (vormultiplizierte) Pixel einer Kachel. Leere Kacheln haben kein Objekt.
 *
 * Die Pixel liegen als Bitmap im nativen Speicher und können ohne Umweg gezeichnet werden. Gepackt wird erst, wenn der Speicher
 * dafür gebraucht wird ([PixelTileCache], [ColdTiles]): Jede Kachel nach jedem Strich zu packen und zum Anzeigen wieder zu
 * entpacken kostete ein Vielfaches des Zeichnens und hielt den Prozessor dauernd warm.
 */
internal class PixelTile private constructor(val width: Int, val height: Int, pixels: Bitmap, val revision: Long) {
    @Volatile private var raw: Bitmap? = pixels
    @Volatile private var packed: ByteArray? = null
    private val rawBytes = width * height * 4
    /** Dauerhaft belegte Bytes (sinkt, sobald die Kachel gepackt ist). */
    val size: Int get() = packed?.size ?: rawBytes
    /** Davon im Java-Heap. */
    val heapSize: Int get() = packed?.size ?: 0

    /** Ungepackte Pixel (nur lesen!) oder null. */
    fun rawOrNull(): Bitmap? = raw

    /** Pixel als neue, veränderbare Bitmap. */
    fun decode(): Bitmap {
        raw?.let { return it.copy(Bitmap.Config.ARGB_8888, true) }
        val d = packed ?: return raw!!.copy(Bitmap.Config.ARGB_8888, true)
        val b = Bitmap.createBitmap(width, height, Bitmap.Config.ARGB_8888)
        val out = ByteArray(b.rowBytes * height)
        val z = Inflater()
        try {
            z.setInput(d)
            var offset = 0
            while (!z.finished() && offset < out.size) {
                val n = z.inflate(out, offset, out.size - offset)
                check(n > 0) { "Incomplete pixel tile" }
                offset += n
            }
            check(offset == out.size && z.finished()) { "Invalid pixel tile" }
        } finally { z.end() }
        b.copyPixelsFromBuffer(ByteBuffer.wrap(out))
        return b
    }

    /** Packt die Pixel, wenn das etwas spart (beliebiger Thread). Die Bitmap wird nur losgelassen, nie recycelt. */
    @Synchronized fun pack() {
        val b = raw ?: return
        if (packed != null) { raw = null; return }
        val bytes = ByteArray(b.rowBytes * b.height)
        b.copyPixelsToBuffer(ByteBuffer.wrap(bytes))
        val z = Deflater(Deflater.BEST_SPEED)
        try {
            z.setInput(bytes); z.finish()
            val out = ByteArrayOutputStream(bytes.size / 4)
            val block = ByteArray(8192)
            while (!z.finished()) {
                val n = z.deflate(block); check(n > 0)
                if (out.size() + n >= bytes.size) return
                out.write(block, 0, n)
            }
            packed = out.toByteArray()
            raw = null
        } finally { z.end() }
    }

    companion object {
        private val nextRevision = AtomicLong()
        private val scratch = ThreadLocal<ByteArray>()
        fun newRevision() = nextRevision.incrementAndGet()

        /** Übernimmt [b]; die Bitmap darf danach nicht mehr verändert werden. null, wenn alles durchsichtig ist. */
        fun capture(b: Bitmap, revision: Long = newRevision()): PixelTile? = if (isEmpty(b)) null else PixelTile(b.width, b.height, b, revision)

        private fun isEmpty(b: Bitmap): Boolean {
            // Meist genügt ein Blick auf wenige Pixel
            for (i in 1..3) for (j in 1..3) if (b.getPixel(b.width * i / 4, b.height * j / 4) != 0) return false
            val n = b.rowBytes * b.height
            val bytes = scratch.get()?.takeIf { it.size >= n } ?: ByteArray(maxOf(n, PixelTiles.TILE * PixelTiles.TILE * 4)).also { scratch.set(it) }
            b.copyPixelsToBuffer(ByteBuffer.wrap(bytes, 0, n))
            val longs = ByteBuffer.wrap(bytes, 0, n).asLongBuffer()
            while (longs.hasRemaining()) if (longs.get() != 0L) return false
            for (i in n / 8 * 8 until n) if (bytes[i] != 0.toByte()) return false
            return true
        }
    }
}

/** Packt Kacheln nacheinander auf einem Hintergrundthread. Inzwischen verworfene Kacheln werden übersprungen. */
internal object TilePacker {
    private val executor = Executors.newSingleThreadExecutor { r ->
        Thread(r, "farbwerk-tiles").apply { isDaemon = true; priority = Thread.MIN_PRIORITY }
    }

    fun enqueue(tile: PixelTile) {
        val ref = WeakReference(tile)
        executor.execute { ref.get()?.pack() }
    }
}

/**
 * Ersetzte Kacheln, die nur noch der Verlauf hält. Erst wenn sie zusammen mehr als [maxBytes] belegen, werden die ältesten gepackt –
 * bis dahin sind die meisten bereits wieder verworfen und kosten gar keine Rechenzeit.
 */
internal object ColdTiles {
    private val queue = ArrayDeque<WeakReference<PixelTile>>()
    private var bytes = 0L
    var maxBytes = 64L * 1024 * 1024
    @Synchronized fun add(tile: PixelTile) {
        if (tile.rawOrNull() == null) return
        queue.addLast(WeakReference(tile)); bytes += TILE_BYTES
        while (bytes > maxBytes && queue.isNotEmpty()) {
            bytes -= TILE_BYTES
            queue.removeFirst().get()?.let { TilePacker.enqueue(it) }
        }
    }
    @Synchronized fun packAll() { for (r in queue) r.get()?.let { TilePacker.enqueue(it) }; queue.clear(); bytes = 0 }
    private const val TILE_BYTES = PixelTiles.TILE.toLong() * PixelTiles.TILE * 4
}

/**
 * Gemeinsamer Arbeitsspeicher für ungepackte Pixel. Verdrängte Kacheln werden im Hintergrund gepackt; ihre Bitmaps werden nur
 * losgelassen, nie recycelt (sie könnten gerade gezeichnet werden).
 */
internal object PixelTileCache {
    private class Pixels(val bitmap: Bitmap, val duplicate: Boolean)
    private val entries = LinkedHashMap<PixelTile, Pixels>(16, 0.75f, true)
    private var bytes = 0L
    /** Entpackte Zweitfassungen gepackter Kacheln (die übrigen Einträge SIND die Pixel der Ebenen). */
    var duplicateBytes = 0L
        @Synchronized get
        private set
    var maxBytes = 48L * 1024 * 1024
        @Synchronized set(value) { field = value.coerceAtLeast(1024 * 1024); trim() }
    val residentBytes: Long @Synchronized get() = bytes

    /** Pixel der Kachel (nur lesen!). Entpackt wird außerhalb der Sperre, damit mehrere Threads gleichzeitig arbeiten können. */
    fun obtain(tile: PixelTile): Bitmap {
        synchronized(this) { entries[tile]?.let { return it.bitmap } }
        tile.rawOrNull()?.let { return it }
        val b = tile.decode()
        synchronized(this) {
            entries[tile]?.let { return it.bitmap }
            add(tile, Pixels(b, duplicate = true))
        }
        return b
    }

    /** Nimmt eine neue, ungepackte Kachel auf. */
    @Synchronized fun put(tile: PixelTile) { tile.rawOrNull()?.let { add(tile, Pixels(it, duplicate = false)) } }

    private fun add(tile: PixelTile, p: Pixels) {
        entries.put(tile, p)?.let(::release)
        bytes += p.bitmap.allocationByteCount
        if (p.duplicate) duplicateBytes += p.bitmap.allocationByteCount
        trim()
    }

    private fun release(p: Pixels) {
        bytes -= p.bitmap.allocationByteCount
        if (p.duplicate) duplicateBytes -= p.bitmap.allocationByteCount
    }

    /** Die Kachel gehört zu keiner Ebene mehr (höchstens noch zum Verlauf). */
    fun remove(tile: PixelTile) {
        synchronized(this) { entries.remove(tile)?.let(::release) }
        ColdTiles.add(tile)
    }

    /** Speicher knapp: alles loslassen und die Ebenen im Hintergrund packen. */
    @Synchronized fun clear() {
        for ((tile, p) in entries) if (!p.duplicate) TilePacker.enqueue(tile)
        forget()
    }

    /** Anderes Dokument: nur die Verweise aufgeben (die Kacheln der neuen Ebenen meldet [PixelTiles.adopt] wieder an). */
    @Synchronized fun forget() { entries.clear(); bytes = 0; duplicateBytes = 0 }

    private fun trim() {
        val iter = entries.entries.iterator()
        while (bytes > maxBytes && iter.hasNext()) {
            val (tile, p) = iter.next()
            release(p); iter.remove()
            if (!p.duplicate) TilePacker.enqueue(tile)
        }
    }
}

/** Sparse authoritative layer storage, plus a temporary compatibility bitmap for legacy tools. */
class PixelTiles(val width: Int, val height: Int) {
    private val tiles = HashMap<Int, PixelTile>()
    private var dense: Bitmap? = null
    private var denseGeneration = 0
    private var denseDirty = false
    /** Direkte Bearbeitung der dichten Bitmap mit gemeldeten Bereichen ([beginTracked]). */
    private var tracked = false
    /** Kacheln, die seit [beginTracked] verändert wurden, mit ihrem laufenden Stand. */
    private val touched = HashMap<Int, Long>()
    /** Bereits in die dichte Bitmap übertragene Kacheln; null = die Bitmap ist vollständig ([beginTracked] füllt nach Bedarf). */
    private var filled: java.util.BitSet? = null
    private var serial = 1L
    private val columns = (width + TILE - 1) / TILE
    private val copy = Paint().apply { xfermode = PorterDuffXfermode(PorterDuff.Mode.SRC) }
    val version: Long @Synchronized get() { syncDense(); return serial }
    val storedBytes: Long @Synchronized get() = tiles.values.sumOf { it.size.toLong() } + (dense?.allocationByteCount ?: 0)
    val encodedBytes: Long @Synchronized get() = tiles.values.sumOf { it.heapSize.toLong() }
    val allocatedTiles: Int @Synchronized get() = tiles.size
    /** Läuft eine direkte Bearbeitung ([beginTracked])? */
    val isTracked: Boolean @Synchronized get() = tracked
    val hasDenseBitmap: Boolean @Synchronized get() = dense != null

    @Synchronized fun regionVersion(area: Rect): Long {
        syncDense()
        if (dense != null && denseDirty) return serial
        val r = Rect(area)
        if (!r.intersect(0, 0, width, height)) return 0
        var result = 1L
        for (j in r.top / TILE..(r.bottom - 1) / TILE) for (i in r.left / TILE..(r.right - 1) / TILE) {
            result = result * 1000003L xor tileVersion(j * columns + i)
        }
        return result
    }

    private fun tileVersion(k: Int): Long = (if (touched.isEmpty()) null else touched[k]) ?: tiles[k]?.revision ?: 0

    /**
     * Beginnt eine direkte Bearbeitung (Wischen): Der Aufrufer zeichnet in die zurückgegebene Bitmap und meldet jeden
     * Bereich vorher mit [touch]. So bleiben alle übrigen Kacheln gültig – ohne Meldung müsste die Anzeige nach
     * jedem Tupfer das ganze Dokument neu aufbauen. Mit [endTracked] abschließen.
     *
     * Die Bitmap enthält anfangs nichts; [touch] überträgt die betroffenen Kacheln. Außerhalb gemeldeter Bereiche darf
     * daher auch nicht daraus gelesen werden. (Alle Kacheln zu entpacken verzögerte den ersten Wischstrich deutlich.)
     */
    @Synchronized fun beginTracked(): Bitmap {
        if (dense != null) { syncDense(); if (denseDirty) compact() }
        val b = dense ?: Bitmap.createBitmap(width, height, Bitmap.Config.ARGB_8888).also {
            dense = it; denseGeneration = it.generationId; denseDirty = false; filled = java.util.BitSet()
        }
        tracked = true
        return b
    }

    @Synchronized fun touch(area: Rect) {
        if (!tracked) return
        val r = Rect(area)
        if (!r.intersect(0, 0, width, height)) return
        val revision = PixelTile.newRevision()
        for (j in r.top / TILE..(r.bottom - 1) / TILE) for (i in r.left / TILE..(r.right - 1) / TILE) {
            fill(j * columns + i)
            touched[j * columns + i] = revision
        }
        serial++
    }

    private fun fill(k: Int) {
        val f = filled ?: return
        if (f.get(k)) return
        f.set(k)
        val t = tiles[k] ?: return
        val b = dense ?: return
        Canvas(b).drawBitmap(PixelTileCache.obtain(t), (k % columns * TILE).toFloat(), (k / columns * TILE).toFloat(), copy)
        denseGeneration = b.generationId
    }

    /** Für Aufrufer, die die ganze Bitmap erwarten. */
    private fun fillAll() {
        if (filled == null) return
        for (k in tiles.keys) fill(k)
        filled = null
    }

    /** Übernimmt nur die gemeldeten Kacheln; die dichte Bitmap bleibt für den nächsten Strich erhalten. */
    @Synchronized fun endTracked() {
        val b = dense
        if (!tracked || b == null) return
        // Der angezeigte Stand bleibt gültig: Die gespeicherte Kachel übernimmt die Nummer der letzten gemeldeten Änderung
        val keys = touched.keys.toIntArray()
        val captured = arrayOfNulls<PixelTile>(keys.size)
        BrushParallel.each(keys.size) { n -> captured[n] = PixelTile.capture(copyTile(b, keys[n]), touched.getValue(keys[n])) }
        for (n in keys.indices) store(keys[n], captured[n])
        touched.clear(); tracked = false
        denseGeneration = b.generationId; denseDirty = false
        serial++
    }

    private fun copyTile(b: Bitmap, k: Int): Bitmap {
        val x = k % columns * TILE; val y = k / columns * TILE
        val out = Bitmap.createBitmap(minOf(TILE, width - x), minOf(TILE, height - y), Bitmap.Config.ARGB_8888)
        Canvas(out).drawBitmap(b, -x.toFloat(), -y.toFloat(), copy)
        return out
    }

    /** Ersetzt Kachel [k] durch den Inhalt von [b] ([b] gehört danach dem Anzeige-Cache). */
    private fun store(k: Int, t: PixelTile?) {
        val old = if (t == null) tiles.remove(k) else tiles.put(k, t)
        old?.let { PixelTileCache.remove(it) }
        if (t != null) PixelTileCache.put(t)
    }

    @Synchronized fun bitmap(): Bitmap {
        dense?.let { fillAll(); return it }
        val out = Bitmap.createBitmap(width, height, Bitmap.Config.ARGB_8888)
        draw(Canvas(out), Paint())
        dense = out; denseGeneration = out.generationId; denseDirty = false
        return out
    }

    /** Keep immutable tiles when the compatibility bitmap was only read. */
    @Synchronized fun compact() {
        endTracked()
        val b = dense ?: return
        syncDense()
        if (b.config != Bitmap.Config.ARGB_8888) return // Editable ALPHA_8 mask proxies retain their format.
        if (denseDirty) {
            tiles.values.forEach { PixelTileCache.remove(it) }
            tiles.clear()
            for (y in 0 until height step TILE) for (x in 0 until width step TILE) {
                val k = y / TILE * columns + x / TILE
                PixelTile.capture(copyTile(b, k))?.let { tiles[k] = it; PixelTileCache.put(it) }
            }
        }
        dense = null; denseDirty = false; filled = null
    }

    @Synchronized fun replace(bitmap: Bitmap) {
        require(bitmap.width == width && bitmap.height == height)
        tiles.clear(); touched.clear(); tracked = false
        filled = null
        dense = bitmap; denseGeneration = bitmap.generationId; denseDirty = true; serial++
    }

    /**
     * Zeichnet die Ebene in Dokumentkoordinaten. Gesperrt wird nur beim Nachsehen, nicht beim Zeichnen: Mehrere Threads setzen
     * gleichzeitig verschiedene Anzeigekacheln zusammen (die Ebene wird währenddessen nicht verändert).
     */
    fun draw(canvas: Canvas, paint: Paint) {
        val area = Rect()
        if (!canvas.getClipBounds(area) || !area.intersect(0, 0, width, height)) return
        var full: Bitmap? = null
        val places = ArrayList<Rect>(9)
        val parts = ArrayList<PixelTile?>(9)
        synchronized(this) {
            val f = filled
            val d = dense
            full = d
            if (d != null && f == null) return@synchronized
            for (j in area.top / TILE..(area.bottom - 1) / TILE) for (i in area.left / TILE..(area.right - 1) / TILE) {
                val k = j * columns + i
                val fromDense = d != null && f != null && f.get(k)
                val tile = if (fromDense) null else tiles[k] ?: continue
                places += Rect(i * TILE, j * TILE, minOf((i + 1) * TILE, width), minOf((j + 1) * TILE, height)); parts += tile
            }
        }
        val d = full
        if (d != null && parts.isEmpty() && places.isEmpty() && synchronized(this) { filled == null }) { canvas.drawBitmap(d, 0f, 0f, paint); return }
        // Quelle/Ziel als Rechtecke: Nachbarkacheln teilen sich so exakt dieselben Eckpunkte. Mit einer eigenen Verschiebung je
        // Kachel weichen die gerundeten Kanten bei gedrehter Leinwand voneinander ab – es entstehen Lücken.
        val whole = Rect()
        for (n in places.indices) {
            val r = places[n]
            val tile = parts[n]
            if (tile != null) { whole.set(0, 0, r.width(), r.height()); canvas.drawBitmap(PixelTileCache.obtain(tile), whole, r, paint) }
            else canvas.drawBitmap(d!!, r, r, paint)
        }
    }

    @Synchronized fun region(rect: Rect): Bitmap {
        require(rect.left >= 0 && rect.top >= 0 && rect.right <= width && rect.bottom <= height && !rect.isEmpty)
        val out = Bitmap.createBitmap(rect.width(), rect.height(), Bitmap.Config.ARGB_8888)
        val c = Canvas(out); c.translate(-rect.left.toFloat(), -rect.top.toFloat())
        draw(c, Paint())
        return out
    }

    @Synchronized fun snapshotRegion(rect: Rect): PixelTiles {
        require(rect.left >= 0 && rect.top >= 0 && rect.right <= width && rect.bottom <= height && !rect.isEmpty)
        val index = rect.top / TILE * columns + rect.left / TILE
        if ((dense == null || (!denseChanged() && !touched.containsKey(index))) && rect.left % TILE == 0 && rect.top % TILE == 0 &&
            rect.width() == minOf(TILE, width - rect.left) && rect.height() == minOf(TILE, height - rect.top)) {
            return PixelTiles(rect.width(), rect.height()).also { out ->
                tiles[index]?.let { out.tiles[0] = it }
            }
        }
        val b = region(rect)
        return try { from(b) } finally { b.recycle() }
    }

    @Synchronized fun sample(x: Int, y: Int): Int {
        if (x !in 0 until width || y !in 0 until height) return 0
        dense?.let { if (filled?.get(y / TILE * columns + x / TILE) != false) return it.getPixel(x, y) }
        val t = tiles[y / TILE * columns + x / TILE] ?: return 0
        return PixelTileCache.obtain(t).getPixel(x % TILE, y % TILE)
    }

    /** Meldet die Kacheln nach [PixelTileCache.forget] wieder als Arbeitsspeicher an. */
    @Synchronized internal fun adopt() { for (t in tiles.values) PixelTileCache.put(t) }

    /** Voraussichtlicher Bedarf, wenn der Speicher knapp wird (ungepackte Kacheln lassen sich noch packen). */
    val reducibleBytes: Long @Synchronized get() = tiles.values.sumOf { (if (it.heapSize > 0) it.heapSize else it.size / 4).toLong() } +
        (dense?.allocationByteCount ?: 0)

    /** Mutate only intersecting tiles. Canvas coordinates remain document coordinates. */
    @Synchronized fun edit(area: Rect, operation: (Canvas) -> Unit) {
        val r = Rect(area)
        if (!r.intersect(0, 0, width, height)) return
        if (dense != null && !tracked && !denseChanged()) { dense = null; filled = null } // unverändert: Kacheln sind maßgeblich
        dense?.let {
            touch(r)
            val c = Canvas(it); c.clipRect(r); operation(c); syncDense(); return
        }
        for (j in r.top / TILE..(r.bottom - 1) / TILE) for (i in r.left / TILE..(r.right - 1) / TILE) {
            val x = i * TILE; val y = j * TILE; val k = j * columns + i
            val old = tiles[k]
            val b = old?.decode() ?: Bitmap.createBitmap(minOf(TILE, width - x), minOf(TILE, height - y), Bitmap.Config.ARGB_8888)
            val c = Canvas(b); c.translate(-x.toFloat(), -y.toFloat()); c.clipRect(r); operation(c)
            store(k, PixelTile.capture(b))
        }
        serial++
    }

    /**
     * Wie [edit] für mehrere Rechtecke, die je in genau einer Kachel liegen – auf mehreren Kernen. [operation] darf nichts
     * Gemeinsames verändern.
     */
    @Synchronized fun editTiles(rects: List<Rect>, operation: (Canvas) -> Unit) {
        if (dense != null && !tracked && !denseChanged()) { dense = null; filled = null }
        if (dense != null) { for (r in rects) edit(r, operation); return }
        val keys = IntArray(rects.size) { rects[it].top / TILE * columns + rects[it].left / TILE }
        val captured = arrayOfNulls<PixelTile>(rects.size)
        BrushParallel.each(rects.size) { n ->
            val r = rects[n]; val k = keys[n]
            val x = r.left / TILE * TILE; val y = r.top / TILE * TILE
            val b = tiles[k]?.decode() ?: Bitmap.createBitmap(minOf(TILE, width - x), minOf(TILE, height - y), Bitmap.Config.ARGB_8888)
            val c = Canvas(b); c.translate(-x.toFloat(), -y.toFloat()); c.clipRect(r); operation(c)
            captured[n] = PixelTile.capture(b)
        }
        for (n in rects.indices) store(keys[n], captured[n])
        serial++
    }

    fun put(src: Bitmap, rect: Rect) = edit(rect) { it.drawBitmap(src, rect.left.toFloat(), rect.top.toFloat(), copy) }

    private fun syncDense() {
        val b = dense ?: return
        val generation = b.generationId
        if (generation != denseGeneration) { denseGeneration = generation; if (!tracked) denseDirty = true; serial++ }
    }

    private fun denseChanged(): Boolean { syncDense(); return denseDirty }

    /** Cheap immutable snapshot for background saving; edits replace tiles instead of mutating them. */
    @Synchronized fun snapshot(): PixelTiles {
        compact()
        return PixelTiles(width, height).also { it.tiles.putAll(tiles); it.serial = serial }
    }

    companion object {
        const val TILE = 256
        fun from(bitmap: Bitmap) = PixelTiles(bitmap.width, bitmap.height).also { it.replace(bitmap); it.compact() }
    }
}
