package org.silbato.app

import android.content.Context
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.RectF
import android.os.SystemClock
import android.view.View

/**
 * Draws corner brackets over every plate the detector finds, so the driver can see scanning works.
 * White = plate seen, red = plate is on the list. No plate text is drawn for non-matches, and boxes
 * live in memory for about half a second only.
 */
class PlateOverlay(context: Context) : View(context) {

    data class Box(val rect: RectF, val matched: Boolean)
    private data class Stamped(val box: Box, val at: Long)

    private val live = mutableListOf<Stamped>()
    private var frameW = 0
    private var frameH = 0
    private val ttlMillis = 500L

    private val white = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE; strokeWidth = 6f; color = Color.WHITE; strokeCap = Paint.Cap.ROUND
    }
    private val red = Paint(white).apply { color = Color.rgb(255, 60, 60); strokeWidth = 9f }
    private val label = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.WHITE; textSize = 38f; isFakeBoldText = true
    }
    private val labelBg = Paint().apply { color = Color.argb(200, 200, 30, 30) }

    /** Called from the camera thread; boxes are in the coordinates of the (already rotated) frame. */
    fun update(w: Int, h: Int, boxes: List<Box>) {
        val now = SystemClock.uptimeMillis()
        synchronized(live) {
            frameW = w; frameH = h
            live.clear()
            boxes.forEach { live.add(Stamped(it, now)) }
        }
        postInvalidateOnAnimation()
    }

    override fun onDraw(canvas: Canvas) {
        val now = SystemClock.uptimeMillis()
        val items: List<Stamped>
        val fw: Int; val fh: Int
        synchronized(live) {
            live.removeAll { now - it.at > ttlMillis }
            items = live.toList(); fw = frameW; fh = frameH
        }
        if (items.isEmpty() || fw == 0 || fh == 0) return
        // PreviewView uses FILL_CENTER: scale to cover the view, crop the overflow evenly.
        val scale = maxOf(width.toFloat() / fw, height.toFloat() / fh)
        val dx = (width - fw * scale) / 2f
        val dy = (height - fh * scale) / 2f
        for (s in items) {
            val r = s.box.rect
            val x1 = r.left * scale + dx; val y1 = r.top * scale + dy
            val x2 = r.right * scale + dx; val y2 = r.bottom * scale + dy
            val len = minOf(x2 - x1, y2 - y1) * 0.3f
            val p = if (s.box.matched) red else white
            // four corner brackets
            canvas.drawLines(floatArrayOf(
                x1, y1, x1 + len, y1,  x1, y1, x1, y1 + len,
                x2, y1, x2 - len, y1,  x2, y1, x2, y1 + len,
                x1, y2, x1 + len, y2,  x1, y2, x1, y2 - len,
                x2, y2, x2 - len, y2,  x2, y2, x2, y2 - len
            ), p)
            if (s.box.matched) {
                val text = "LISTED"
                val tw = label.measureText(text)
                canvas.drawRect(x1, y1 - 52f, x1 + tw + 24f, y1 - 6f, labelBg)
                canvas.drawText(text, x1 + 12f, y1 - 16f, label)
            }
        }
        postInvalidateOnAnimation() // keep expiring old boxes
    }
}
