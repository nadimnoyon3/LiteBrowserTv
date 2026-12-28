package com.lite.browser

import android.content.Context
import android.graphics.Canvas
import android.graphics.Paint
import android.graphics.RectF
import android.view.View

/**
 * Download progress bar. For multi-connection downloads it shows every part separately, like IDM:
 * each part fills from its start, with a thin gap where one connection's part meets the next.
 * Without part info it's a normal bar; with unknown size it shows a moving stripe.
 */
class SegBar(ctx: Context) : View(ctx) {
    private var segs: List<LongArray>? = null
    private var done = 0L
    private var total = 0L
    private var moving = false
    private val track = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = ctx.getColor(R.color.pill) }
    private val fill = Paint(Paint.ANTI_ALIAS_FLAG)
    private val gap = Paint().apply { color = ctx.getColor(R.color.surface) }
    private val r = RectF()
    private var phase = 0f

    fun set(segs: List<LongArray>?, done: Long, total: Long, running: Boolean, color: Int) {
        this.segs = segs; this.done = done; this.total = total
        moving = running && total <= 0
        fill.color = color
        invalidate()
    }

    override fun onDraw(c: Canvas) {
        val w = width.toFloat(); val h = height.toFloat(); val rad = h / 2
        r.set(0f, 0f, w, h)
        c.drawRoundRect(r, rad, rad, track)
        c.save()
        c.clipPath(android.graphics.Path().apply { addRoundRect(r, rad, rad, android.graphics.Path.Direction.CW) })
        val s = segs
        if (total > 0 && !s.isNullOrEmpty() && s.size > 1) {
            for (seg in s) {
                val x0 = seg[0] * w / total
                val x1 = (seg[1]) * w / total
                if (x1 > x0) c.drawRect(x0, 0f, x1, h, fill)
                if (seg[0] > 0) c.drawRect(x0 - 0.75f, 0f, x0 + 0.75f, h, gap) // where this part begins
            }
        } else if (total > 0) {
            c.drawRect(0f, 0f, done * w / total, h, fill)
        } else if (moving) {
            val bw = w * 0.3f
            val x = (phase % 1f) * (w + bw) - bw
            c.drawRect(x, 0f, x + bw, h, fill)
            phase += 0.02f
            postInvalidateOnAnimation()
        }
        c.restore()
    }
}
