package com.groundzero.app.ui

import android.content.Context
import android.graphics.Canvas
import android.graphics.Paint
import android.graphics.Path
import android.graphics.Typeface
import android.util.AttributeSet
import android.view.View
import kotlin.math.roundToInt

/**
 * Canvas-drawn diegetic HUD chrome: corner brackets, a compass tape, a zoom gauge and a
 * centre reticle while placing. Purely decorative / informational — touches pass through.
 */
class HudView @JvmOverloads constructor(context: Context, attrs: AttributeSet? = null) : View(context, attrs) {
    var primary = 0xFFFF8C1A.toInt(); set(v) { field = v; invalidate() }
    var accent = 0xFF36E2FF.toInt(); set(v) { field = v; invalidate() }
    var headingDeg = 0.0; set(v) { field = v; invalidate() }
    var zoom01 = 0.5; set(v) { field = v; invalidate() }
    var scaleLabel = ""; set(v) { field = v; invalidate() }
    var showCrosshair = true; set(v) { field = v; invalidate() }
    /** Bearing to the waypoint in degrees, or NaN. */
    var targetBearing = Double.NaN; set(v) { field = v; invalidate() }
    /** System bar insets (px) so the chrome clears the status and navigation bars. */
    var insetTop = 0; set(v) { field = v; invalidate() }
    var insetBottom = 0; set(v) { field = v; invalidate() }

    private val dp = resources.displayMetrics.density
    private val line = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.STROKE; strokeWidth = 1.6f * dp }
    private val thin = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.STROKE; strokeWidth = 1f * dp }
    private val fill = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.FILL }
    private val text = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        typeface = Typeface.create(Typeface.MONOSPACE, Typeface.BOLD)
        textSize = 10f * dp
        textAlign = Paint.Align.CENTER
    }
    private val path = Path()

    override fun onDraw(c: Canvas) {
        val w = width.toFloat(); val h = height.toFloat()
        val glow = primary and 0x00FFFFFF or 0x99000000.toInt()
        line.color = primary; line.setShadowLayer(6 * dp, 0f, 0f, glow)
        thin.color = primary and 0x00FFFFFF or 0xAA000000.toInt()
        text.color = primary; text.setShadowLayer(5 * dp, 0f, 0f, glow)

        // Corner brackets.
        val m = 14 * dp; val l = 26 * dp
        val top = m + insetTop; val bottom = h - m - insetBottom
        bracket(c, m, top, l, 1, 1)
        bracket(c, w - m, top, l, -1, 1)
        bracket(c, m, bottom, l, 1, -1)
        bracket(c, w - m, bottom, l, -1, -1)

        compassTape(c, w, 34 * dp + insetTop)
        zoomGauge(c, 22 * dp, h * 0.34f, h * 0.30f)

        if (showCrosshair) {
            val cx = w / 2; val cy = h / 2; val r = 18 * dp
            c.drawCircle(cx, cy, r, thin)
            c.drawLine(cx - r - 8 * dp, cy, cx - r + 5 * dp, cy, line)
            c.drawLine(cx + r - 5 * dp, cy, cx + r + 8 * dp, cy, line)
            c.drawLine(cx, cy - r - 8 * dp, cx, cy - r + 5 * dp, line)
            c.drawLine(cx, cy + r - 5 * dp, cx, cy + r + 8 * dp, line)
        }
    }

    private fun bracket(c: Canvas, x: Float, y: Float, len: Float, sx: Int, sy: Int) {
        path.reset()
        path.moveTo(x, y + sy * len)
        path.lineTo(x, y)
        path.lineTo(x + sx * len, y)
        c.drawPath(path, line)
    }

    private fun compassTape(c: Canvas, w: Float, y: Float) {
        val tapeW = w * 0.72f
        val left = (w - tapeW) / 2
        val pxPerDeg = tapeW / 120f // show ±60°
        c.drawLine(left, y + 12 * dp, left + tapeW, y + 12 * dp, thin)
        val start = (headingDeg - 60).toInt() - 1
        for (d in start..start + 122) {
            val x = left + tapeW / 2 + ((d - headingDeg) * pxPerDeg).toFloat()
            if (x < left || x > left + tapeW) continue
            val dd = ((d % 360) + 360) % 360
            when {
                dd % 45 == 0 -> {
                    c.drawLine(x, y + 4 * dp, x, y + 12 * dp, line)
                    val label = when (dd) { 0 -> "N"; 45 -> "NE"; 90 -> "E"; 135 -> "SE"; 180 -> "S"; 225 -> "SW"; 270 -> "W"; else -> "NW" }
                    c.drawText(label, x, y, text)
                }
                dd % 15 == 0 -> {
                    c.drawLine(x, y + 7 * dp, x, y + 12 * dp, thin)
                    text.textSize = 8 * dp
                    c.drawText("$dd", x, y + 1 * dp, text)
                    text.textSize = 10 * dp
                }
                dd % 5 == 0 -> c.drawLine(x, y + 9 * dp, x, y + 12 * dp, thin)
            }
        }
        // Target marker on the tape.
        if (!targetBearing.isNaN()) {
            var rel = ((targetBearing - headingDeg + 540) % 360) - 180
            rel = rel.coerceIn(-60.0, 60.0)
            val x = left + tapeW / 2 + (rel * pxPerDeg).toFloat()
            fill.color = accent
            path.reset()
            path.moveTo(x, y + 14 * dp); path.lineTo(x - 5 * dp, y + 22 * dp); path.lineTo(x + 5 * dp, y + 22 * dp); path.close()
            c.drawPath(path, fill)
        }
        // Heading readout.
        val cx = w / 2
        fill.color = primary
        path.reset()
        path.moveTo(cx, y + 13 * dp); path.lineTo(cx - 6 * dp, y + 21 * dp); path.lineTo(cx + 6 * dp, y + 21 * dp); path.close()
        c.drawPath(path, fill)
        text.textSize = 12 * dp
        c.drawText("%03d°".format(headingDeg.roundToInt() % 360), cx, y + 36 * dp, text)
        text.textSize = 10 * dp
    }

    private fun zoomGauge(c: Canvas, x: Float, top: Float, len: Float) {
        c.drawLine(x, top, x, top + len, thin)
        for (i in 0..10) {
            val yy = top + len * i / 10f
            c.drawLine(x, yy, x + (if (i % 5 == 0) 9 else 5) * dp, yy, thin)
        }
        val yy = top + len * zoom01.toFloat()
        fill.color = primary
        path.reset()
        path.moveTo(x + 2 * dp, yy); path.lineTo(x + 12 * dp, yy - 5 * dp); path.lineTo(x + 12 * dp, yy + 5 * dp); path.close()
        c.drawPath(path, fill)
        text.textAlign = Paint.Align.LEFT
        c.save()
        c.rotate(-90f, x - 4 * dp, top + len / 2)
        c.drawText("RANGE $scaleLabel", x - 4 * dp - 40 * dp, top + len / 2, text)
        c.restore()
        text.textAlign = Paint.Align.CENTER
    }
}
