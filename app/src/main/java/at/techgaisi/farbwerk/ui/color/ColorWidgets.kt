package at.techgaisi.farbwerk.ui.color

import androidx.compose.foundation.ExperimentalFoundationApi
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.combinedClickable
import androidx.compose.foundation.gestures.awaitEachGesture
import androidx.compose.foundation.gestures.awaitFirstDown
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.drawscope.DrawScope
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.drawscope.inset
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.input.pointer.positionChanged
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.IntSize
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import at.techgaisi.farbwerk.color.ColorMath
import at.techgaisi.farbwerk.ui.theme.LocalUi

/** Ganzzahlige ARGB-Farbe → Compose-Farbe. */
fun Int.toUiColor() = Color(this)

/**
 * Einheitliche Zeige-Geste für Farbflächen: Drücken, Ziehen, Loslassen, optional Doppeltippen.
 * Callbacks erhalten die lokale Position und die Größe der Fläche.
 *
 * Doppeltippen wird nur erkannt, wenn die vorherige Geste ein echtes Tippen war (kurz, ohne
 * nennenswerte Bewegung) – ein Ziehen mit anschließendem schnellem Tippen löst also kein Einrasten aus.
 */
@Composable
fun Modifier.colorGestures(
    onPress: (Offset, IntSize) -> Unit,
    onMove: (Offset, IntSize) -> Unit = onPress,
    onRelease: () -> Unit,
    onDoubleTap: ((Offset, IntSize) -> Unit)? = null,
): Modifier {
    val press by rememberUpdatedState(onPress)
    val move by rememberUpdatedState(onMove)
    val release by rememberUpdatedState(onRelease)
    val dbl by rememberUpdatedState(onDoubleTap)
    return this.pointerInput(Unit) {
        var lastTapTime = 0L
        var lastTapPos = Offset.Zero
        val dblSlop = 36.dp.toPx()
        val tapSlop = viewConfiguration.touchSlop
        awaitEachGesture {
            val down = awaitFirstDown()
            down.consume()
            val d = dbl
            val isDouble = d != null && down.uptimeMillis - lastTapTime < DOUBLE_TAP_MS &&
                (down.position - lastTapPos).getDistance() < dblSlop
            if (isDouble) d!!(down.position, size) else press(down.position, size)
            var moved = false
            try {
                while (true) {
                    val ev = awaitPointerEvent()
                    val ch = ev.changes.firstOrNull { it.id == down.id } ?: break
                    if (!ch.pressed) {
                        ch.consume()
                        val isTap = !isDouble && !moved && ch.uptimeMillis - down.uptimeMillis < TAP_MAX_MS
                        lastTapTime = if (isTap) ch.uptimeMillis else 0L
                        lastTapPos = ch.position
                        break
                    }
                    if (ch.positionChanged()) {
                        ch.consume()
                        if ((ch.position - down.position).getDistance() > tapSlop) moved = true
                        if (!isDouble) move(ch.position, size)
                    }
                }
            } finally {
                // auch bei Abbruch (z. B. Panel geschlossen) die Geste sauber beenden
                release()
            }
        }
    }
}

private const val DOUBLE_TAP_MS = 320L
private const val TAP_MAX_MS = 300L

/**
 * Regler mit Farbverlaufs-Spur (für Farbton/Sättigung/Helligkeit/RGB): dünne Linie (4 dp) mit einer kleinen,
 * in der Farbe gefüllten Pille (16 × 10 dp) als Griff. [value] 0..1; [onChange] live, [onRelease] beim Loslassen.
 */
@Composable
fun GradientSlider(
    value: Float,
    track: Brush,
    thumbColor: Color,
    onChange: (Float) -> Unit,
    onRelease: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val density = LocalDensity.current
    Canvas(
        modifier
            .fillMaxWidth()
            .height(44.dp)
            .colorGestures(
                onPress = { p, s -> onChange(density.xToValue(p.x, s.width.toFloat())) },
                onRelease = onRelease,
            )
    ) {
        val trackH = 4.dp.toPx()
        val top = (size.height - trackH) / 2f
        inset(left = 0f, top = top, right = 0f, bottom = top) {
            drawRoundRect(track, cornerRadius = CornerRadius(trackH / 2))
        }
        val w = 16.dp.toPx()
        val h = 10.dp.toPx()
        val x = value.coerceIn(0f, 1f) * (size.width - w)
        val topLeft = Offset(x, (size.height - h) / 2f)
        drawRoundRect(thumbColor, topLeft, androidx.compose.ui.geometry.Size(w, h), CornerRadius(h / 2))
        // Hauchdünne helle Kante, damit der Griff auch bei fast schwarzer Farbe sichtbar bleibt
        drawRoundRect(Color(0x26FFFFFF), topLeft, androidx.compose.ui.geometry.Size(w, h), CornerRadius(h / 2), style = Stroke(0.5.dp.toPx()))
    }
}

private fun androidx.compose.ui.unit.Density.xToValue(x: Float, width: Float): Float {
    val r = 8.dp.toPx()
    return ((x - r) / (width - 2 * r)).coerceIn(0f, 1f)
}

/** Runder Griff mit weißem Rand und dunkler Kontur – auf allen Untergründen sichtbar. */
fun DrawScope.drawKnob(center: Offset, radius: Float, fill: Color) {
    drawCircle(Color(0x55000000), radius + 1.5.dp.toPx(), center)
    drawCircle(Color.White, radius, center)
    drawCircle(fill, radius - 3.dp.toPx(), center)
}

/**
 * Farbfeld. [color] null = leeres Feld (gestrichelte Optik).
 */
@OptIn(ExperimentalFoundationApi::class)
@Composable
fun Swatch(
    color: Int?,
    size: Dp,
    modifier: Modifier = Modifier,
    selected: Boolean = false,
    corner: Dp = 4.dp,
    onLongClick: (() -> Unit)? = null,
    onClick: () -> Unit,
) {
    val ui = LocalUi.current
    val shape = RoundedCornerShape(corner)
    Box(
        modifier
            .size(size)
            .clip(shape)
            .background(color?.toUiColor() ?: ui.panelElevated.copy(alpha = 0.5f))
            .border(
                if (selected) 2.dp else 0.5.dp,
                if (selected) ui.accent else ui.divider,
                shape
            )
            .combinedClickable(onLongClick = onLongClick, onClick = onClick)
    )
}

/** Beschriftete Zeile: Name – Regler – Wert. */
@Composable
fun LabeledSlider(
    /** Voller Name (Bedienungshilfe). */
    label: String,
    /** Sichtbarer Kurzname, z. B. „H“. */
    short: String,
    valueText: String,
    value: Float,
    track: Brush,
    thumbColor: Color,
    onChange: (Float) -> Unit,
    onRelease: () -> Unit,
) {
    val ui = LocalUi.current
    Row(
        Modifier.fillMaxWidth().semantics { contentDescription = label },
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Text(short, color = ui.text, fontSize = 14.5.sp, modifier = Modifier.width(19.dp))
        GradientSlider(value, track, thumbColor, onChange, onRelease, Modifier.weight(1f))
        Text(
            valueText, color = ui.text, fontSize = 14.5.sp, textAlign = androidx.compose.ui.text.style.TextAlign.Center,
            maxLines = 1, softWrap = false,
            style = TextStyle(fontFeatureSettings = "tnum"),
            modifier = Modifier.width(56.dp)
        )
    }
}

/** Farbtonverlauf (für Spuren und Ringe). */
val HueColors: List<Color> = (0..12).map { Color(ColorMath.hsvToArgb(it * 30f, 1f, 1f)) }
