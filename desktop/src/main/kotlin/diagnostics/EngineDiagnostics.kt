@file:Suppress("UNUSED_PARAMETER")

package at.techgaisi.farbwerk.render

import android.view.Window
import at.techgaisi.farbwerk.EditorState

/** Die Messung nutzt Androids FrameMetrics; auf dem Desktop gibt es sie nicht (ersetzt die Android-Datei). */
object EngineDiagnostics {
    val text = ""
    var visible = false
    val available = false
    fun recordCommit(nanos: Long) {}
    fun attach(window: Window, state: EditorState) {}
    fun detach(window: Window) {}
}
