package de.frozican.n64tas

import android.content.Context
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.view.MotionEvent
import android.view.View
import kotlin.math.min
import kotlin.math.sqrt

/** Live analog stick pad for REC mode: drag = stick -128..127, release = center. */
class StickPadView(ctx: Context) : View(ctx) {
    var onStick: ((x: Int, y: Int) -> Unit)? = null
    private var nx = 0f // -1..1
    private var ny = 0f // -1..1, up positive
    private val paint = Paint(Paint.ANTI_ALIAS_FLAG)

    override fun onDraw(c: Canvas) {
        c.drawColor(Color.rgb(24, 24, 32))
        val cx = width / 2f; val cy = height / 2f
        val r = min(width, height) / 2f - 16f
        paint.style = Paint.Style.STROKE; paint.strokeWidth = 3f
        paint.color = Color.rgb(90, 90, 120)
        c.drawCircle(cx, cy, r, paint)
        c.drawLine(cx - r, cy, cx + r, cy, paint)
        c.drawLine(cx, cy - r, cx, cy + r, paint)
        paint.style = Paint.Style.FILL
        paint.color = Color.rgb(80, 200, 255)
        c.drawCircle(cx + nx * r, cy - ny * r, 34f, paint)
        paint.color = Color.WHITE; paint.textSize = 30f
        c.drawText("Stick (${(nx * 127).toInt()},${(ny * 127).toInt()})", 24f, 40f, paint)
    }

    override fun onTouchEvent(e: MotionEvent): Boolean {
        val cx = width / 2f; val cy = height / 2f
        val r = min(width, height) / 2f - 16f
        when (e.actionMasked) {
            MotionEvent.ACTION_DOWN, MotionEvent.ACTION_MOVE -> {
                var dx = (e.x - cx) / r; var dy = -(e.y - cy) / r
                val len = sqrt(dx * dx + dy * dy)
                if (len > 1f) { dx /= len; dy /= len }
                nx = dx; ny = dy
                onStick?.invoke((nx * 127).toInt().coerceIn(-128, 127),
                    (ny * 127).toInt().coerceIn(-128, 127))
                invalidate()
            }
            MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> {
                nx = 0f; ny = 0f; onStick?.invoke(0, 0); invalidate()
            }
        }
        return true
    }
}
