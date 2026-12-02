package app.scopelink.ui

import androidx.compose.foundation.Canvas
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.PathEffect
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.drawscope.DrawScope
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.drawscope.clipRect
import app.scopelink.scpi.ChannelTrace
import app.scopelink.scpi.ScopeSettings
import app.scopelink.scpi.WaveFrame

val Ch1Color = Color(0xFFFFD84D)
val Ch2Color = Color(0xFF4DD8FF)
fun channelColor(ch: Int) = if (ch == 1) Ch1Color else Ch2Color

private const val DIVS_X = 10
private const val DIVS_Y = 8
private val GridColor = Color(0xFF26303B)
private val AxisColor = Color(0xFF3C4A5A)
private val TriggerColor = Color(0xFFFF8A3D)

/**
 * The scope display: a 10 x 8 division graticule, both traces as min/max envelopes, the
 * trigger point at the top, the trigger level on the right and each channel's ground on the left.
 */
@Composable
fun WaveformView(frame: WaveFrame?, settings: ScopeSettings?, modifier: Modifier = Modifier) {
  val dash = remember { PathEffect.dashPathEffect(floatArrayOf(6f, 6f)) }
  Box(modifier) {
    Canvas(Modifier.fillMaxSize()) {
      drawGrid()
      if (settings == null) return@Canvas
      val span = settings.timeScale * DIVS_X
      if (!(span > 0)) return@Canvas
      val triggerFraction = (settings.triggerPosition / 100.0).takeIf { it.isFinite() } ?: 0.5

      clipRect {
        frame?.channels?.forEach { trace ->
          val ch = settings.channels.getOrNull(trace.channel - 1) ?: return@forEach
          if (!ch.enabled) return@forEach
          // An untriggered record (xOrigin 0) starts at the left edge; otherwise t = 0 is the trigger.
          val left = if (trace.xOrigin == 0.0) 0.0 else -triggerFraction * span
          drawTrace(trace, left, span, ch.scale, ch.offset, channelColor(trace.channel))
        }
      }

      // Ground markers.
      settings.channels.forEachIndexed { i, ch ->
        if (!ch.enabled) return@forEachIndexed
        val y = yFor(0.0, ch.scale, ch.offset) ?: return@forEachIndexed
        val c = channelColor(i + 1)
        val p = Path().apply { moveTo(0f, y - 7f); lineTo(12f, y); lineTo(0f, y + 7f); close() }
        drawPath(p, c)
      }

      // Trigger level, on the source channel's scale.
      val src = settings.channels.getOrNull(settings.triggerSource - 1)
      if (src != null && src.enabled) {
        yFor(settings.triggerLevel, src.scale, src.offset)?.let { y ->
          drawLine(TriggerColor.copy(alpha = 0.5f), Offset(0f, y), Offset(size.width, y), 1.5f, pathEffect = dash)
          val p = Path().apply { moveTo(size.width, y - 7f); lineTo(size.width - 12f, y); lineTo(size.width, y + 7f); close() }
          drawPath(p, TriggerColor)
        }
      }

      // Trigger point.
      val tx = (triggerFraction * size.width).toFloat()
      val p = Path().apply { moveTo(tx - 8f, 0f); lineTo(tx + 8f, 0f); lineTo(tx, 12f); close() }
      drawPath(p, TriggerColor)
    }
  }
}

private fun DrawScope.yFor(volts: Double, scale: Double, offset: Double): Float? {
  if (!(scale > 0) || !offset.isFinite() || !volts.isFinite()) return null
  val divs = (volts + offset) / scale
  return (size.height / 2 - divs * size.height / DIVS_Y).toFloat()
}

private fun DrawScope.drawGrid() {
  val w = size.width
  val h = size.height
  for (i in 0..DIVS_X) {
    val x = w * i / DIVS_X
    drawLine(if (i == DIVS_X / 2) AxisColor else GridColor, Offset(x, 0f), Offset(x, h), 1f)
  }
  for (i in 0..DIVS_Y) {
    val y = h * i / DIVS_Y
    drawLine(if (i == DIVS_Y / 2) AxisColor else GridColor, Offset(0f, y), Offset(w, y), 1f)
  }
  // Minor ticks on the centre axes, five per division.
  val cx = w / 2
  val cy = h / 2
  for (i in 0..DIVS_X * 5) {
    val x = w * i / (DIVS_X * 5)
    drawLine(AxisColor, Offset(x, cy - 4f), Offset(x, cy + 4f), 1f)
  }
  for (i in 0..DIVS_Y * 5) {
    val y = h * i / (DIVS_Y * 5)
    drawLine(AxisColor, Offset(cx - 4f, y), Offset(cx + 4f, y), 1f)
  }
}

/** Draws min/max buckets as a zig-zag path: dense buckets read as a filled band, sparse ones as a line. */
private fun DrawScope.drawTrace(t: ChannelTrace, left: Double, span: Double, scale: Double, offset: Double, color: Color) {
  if (!(scale > 0) || t.points == 0) return
  val w = size.width.toDouble()
  val h = size.height.toDouble()
  val pxPerVolt = h / DIVS_Y / scale
  val mid = h / 2
  val path = Path()
  var started = false
  for (i in 0 until t.points) {
    val x = ((t.time(i) - left) / span * w)
    if (x < -2 || x > w + 2) continue
    val yMin = (mid - (t.min(i) + offset) * pxPerVolt).toFloat()
    val yMax = (mid - (t.max(i) + offset) * pxPerVolt).toFloat()
    val xf = x.toFloat()
    if (!started) { path.moveTo(xf, yMin); started = true } else path.lineTo(xf, yMin)
    if (yMax != yMin) path.lineTo(xf, yMax)
  }
  if (started) drawPath(path, color, style = Stroke(width = 1.6f, cap = StrokeCap.Round))
}
