package at.techgaisi.farbwerk.render

import android.app.ActivityManager
import android.content.Context
import android.os.Debug
import at.techgaisi.farbwerk.model.ArtDocument

/** Budgets include compressed pixels, decoded textures, composite tiles, stroke work and history. */
object EngineMemory {
    private const val MIB = 1024L * 1024
    var budgetBytes = 256L * MIB
        private set
    val javaPixelBudget get() = (Runtime.getRuntime().maxMemory() / 2).coerceAtMost(384L * MIB)

    fun configure(context: Context) {
        val manager = context.getSystemService(Context.ACTIVITY_SERVICE) as? ActivityManager
        val total = manager?.let { ActivityManager.MemoryInfo().also(it::getMemoryInfo).totalMem } ?: (2L shl 30)
        budgetBytes = budgetFor(total)
        PixelTileCache.maxBytes = budgetBytes / 2
        TiledCompositor.maxBytes = (budgetBytes / 6).coerceAtMost(320L * MIB)
        ColdTiles.maxBytes = budgetBytes / 12
    }

    /**
     * Ein Fünftel des Gerätespeichers (12-GB-Tablet: 2,4 GB nativer Speicher), kleine Geräte ein Achtel. Mit der früheren festen
     * Grenze von 512 MB war das Budget auf großen Leinwänden schon mit drei Fotoebenen erschöpft – dann wurden vor jedem Strich
     * alle Zwischenspeicher verworfen und neu aufgebaut.
     */
    internal fun budgetFor(deviceBytes: Long) =
        (if (deviceBytes < 3500L * MIB) deviceBytes / 8 else deviceBytes / 5).coerceIn(128L * MIB, 3072L * MIB)
    internal fun undoAllowance(budget: Long, pixels: Long, caches: Long, work: Long) =
        minOf(512L * MIB, budget / 4, (budget - pixels - caches - work).coerceAtLeast(0))

    private fun layerBytes(doc: ArtDocument?) = doc?.layers?.sumOf { it.reduciblePixelBytes + (it.mask?.allocationByteCount ?: 0) } ?: 0

    fun undoLimit(doc: ArtDocument?, work: Long): Long = minOf(undoAllowance(budgetBytes,
        layerBytes(doc), PixelTileCache.duplicateBytes + TiledCompositor.residentBytes, work),
        (javaPixelBudget - (doc?.layers?.sumOf { it.encodedPixelBytes } ?: 0)).coerceAtLeast(0))

    /** Noch verfügbar. Zwischenspeicher zählen nicht mit: Sie haben eigene Grenzen und geben von selbst nach. */
    fun available(doc: ArtDocument?, work: Long, undo: Long): Long = minOf(budgetBytes - work - undo - layerBytes(doc),
        javaPixelBudget - (doc?.layers?.sumOf { it.encodedPixelBytes } ?: 0) - undo)

    /** Anderes Dokument geöffnet: Anzeige verwerfen, ohne die gerade geladenen Pixel zu packen. */
    fun switchDocument(doc: ArtDocument) { PixelTileCache.forget(); TiledCompositor.clear(); doc.layers.forEach { it.adoptPixels() } }

    fun clearCaches() { PixelTileCache.clear(); ColdTiles.packAll(); TiledCompositor.clear() }

    fun statistics(doc: ArtDocument?, work: Long, undo: Long): String {
        val pixels = doc?.layers?.sumOf { it.pixelBytes } ?: 0
        return "pixels=${pixels / MIB}MiB tiles=${PixelTileCache.residentBytes / MIB}MiB " +
            "composite=${TiledCompositor.residentBytes / MIB}MiB work=${work / MIB}MiB undo=${undo / MIB}MiB " +
            "native=${Debug.getNativeHeapAllocatedSize() / MIB}MiB " +
            "java=${(Runtime.getRuntime().totalMemory() - Runtime.getRuntime().freeMemory()) / MIB}MiB budget=${budgetBytes / MIB}MiB"
    }
}
