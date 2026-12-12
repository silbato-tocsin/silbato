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
 * Yellow = plate found but not read reliably, green = read and not on the list, red = on the list. No plate text is drawn for non-matches, and boxes
 * live in memory for a few seconds only, so a plate that flashes by stays marked long enough to notice.
 */
class PlateOverlay(context: Context) : View(context) {

    enum class State { SEEN, CLEAR, LISTED }
    /** vel = how fast each edge is moving, in frame pixels per millisecond (left, top, right, bottom). */
    data class Box(val rect: RectF, val state: State, val vel: FloatArray = FloatArray(4))
    /** `at` is when the camera frame was captured, so boxes can be projected forward to where the plate is now. */
    private data class Stamped(val box: Box, val at: Long)

    private val live = mutableListOf<Stamped>()
    private var frameW = 0
    private var frameH = 0
    // How long a bracket stays after its frame: found-only briefly, read longer, listed longest.
    private fun ttl(s: State) = when (s) { State.SEEN -> 2500L; State.CLEAR -> 3500L; State.LISTED -> 5000L }
    private val maxProjectMillis = 600L

    // yellow = plate found, not read reliably yet; green = read, not on the list; red = on the list
    private val yellow = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE; strokeWidth = 8f; color = Color.rgb(255, 214, 0); strokeCap = Paint.Cap.ROUND
    }
    private val green = Paint(yellow).apply { color = Color.rgb(60, 220, 90) }
    private val red = Paint(yellow).apply { color = Color.rgb(255, 60, 60); strokeWidth = 11f }
    // dark underlay so the brackets stay visible against bright sky and pale cars
    private val outline = Paint(yellow).apply { color = Color.argb(170, 0, 0, 0); strokeWidth = 15f }
    private val label = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.WHITE; textSize = 38f; isFakeBoldText = true
    }
    private val labelBg = Paint().apply { color = Color.argb(200, 200, 30, 30) }

    /** Called from the camera thread; boxes are in the coordinates of the (already rotated) frame. */
    fun update(w: Int, h: Int, boxes: List<Box>, capturedAtUptime: Long) {
        val now = capturedAtUptime
        synchronized(live) {
            frameW = w; frameH = h
            // Same-frame entries are replaced (first draw, then the recolored draw). Older entries stay,
            // unless a new box now covers the same plate.
            live.removeAll { it.at == now }
            val clock = SystemClock.uptimeMillis()
            live.removeAll { old ->
                val age = minOf(clock - old.at, maxProjectMillis).toFloat()
                val r = old.box.rect; val v = old.box.vel
                val proj = RectF(r.left + v[0] * age, r.top + v[1] * age, r.right + v[2] * age, r.bottom + v[3] * age)
                boxes.any { overlaps(proj, it.rect) }
            }
            boxes.forEach { live.add(Stamped(it, now)) }
        }
        postInvalidateOnAnimation()
    }

    private fun overlaps(a: RectF, b: RectF): Boolean {
        val iw = minOf(a.right, b.right) - maxOf(a.left, b.left)
        val ih = minOf(a.bottom, b.bottom) - maxOf(a.top, b.top)
        if (iw <= 0f || ih <= 0f) return false
        val inter = iw * ih
        return inter / minOf(a.width() * a.height(), b.width() * b.height()) > 0.25f
    }

    override fun onDraw(canvas: Canvas) {
        val now = SystemClock.uptimeMillis()
        val items: List<Stamped>
        val fw: Int; val fh: Int
        synchronized(live) {
            live.removeAll { now - it.at > ttl(it.box.state) }
            items = live.toList(); fw = frameW; fh = frameH
        }
        if (items.isEmpty() || fw == 0 || fh == 0) return
        // PreviewView uses FILL_CENTER: scale to cover the view, crop the overflow evenly.
        val scale = maxOf(width.toFloat() / fw, height.toFloat() / fh)
        val dx = (width - fw * scale) / 2f
        val dy = (height - fh * scale) / 2f
        for (s in items) {
            // Project the box forward by how old the frame is, so it sits where the plate is now.
            val age = minOf(now - s.at, maxProjectMillis).toFloat()
            val r = s.box.rect; val v = s.box.vel
            val x1 = (r.left + v[0] * age) * scale + dx; val y1 = (r.top + v[1] * age) * scale + dy
            val x2 = (r.right + v[2] * age) * scale + dx; val y2 = (r.bottom + v[3] * age) * scale + dy
            val len = minOf(x2 - x1, y2 - y1) * 0.3f
            val p = when (s.box.state) { State.LISTED -> red; State.CLEAR -> green; State.SEEN -> yellow }
            // four corner brackets
            val corners = floatArrayOf(
                x1, y1, x1 + len, y1,  x1, y1, x1, y1 + len,
                x2, y1, x2 - len, y1,  x2, y1, x2, y1 + len,
                x1, y2, x1 + len, y2,  x1, y2, x1, y2 - len,
                x2, y2, x2 - len, y2,  x2, y2, x2, y2 - len
            )
            // fade over the last third of the bracket's life
            val life = ttl(s.box.state).toFloat(); val left = life - (now - s.at)
            val a = if (left > life / 3f) 255 else (255 * left / (life / 3f)).toInt().coerceIn(40, 255)
            p.alpha = a; outline.alpha = a * 170 / 255
            canvas.drawLines(corners, outline)
            canvas.drawLines(corners, p)
            if (s.box.state == State.LISTED) {
                val text = "LISTED"
                val tw = label.measureText(text)
                canvas.drawRect(x1, y1 - 52f, x1 + tw + 24f, y1 - 6f, labelBg)
                canvas.drawText(text, x1 + 12f, y1 - 16f, label)
            }
        }
        postInvalidateOnAnimation() // keep expiring old boxes
    }
}
