package de.frozican.n64tas

import android.content.Context
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.view.MotionEvent
import android.view.View
import kotlin.math.max

/**
 * Vertical piano roll (portrait-friendly):
 * columns = 14 buttons + stick X/Y, rows = frames scrolling downwards.
 * Tap/drag cells = paint inputs. Tap frame-number gutter = seek.
 * Drag header/gutter (or two fingers) = scroll. Playhead follows current frame.
 */
class PianoRollView(ctx: Context) : View(ctx) {
    var movie: Movie? = null
    private var cf = 0
    var currentFrame: Int
        get() = cf
        set(v) { if (cf != v) { cf = v; if (follow) ensureVisible(v); invalidate() } }
    /** Playback path: update playhead without forcing a full redraw every
     * frame (caller throttles redraws to ~10 fps while playing). */
    fun setCurrentFrameQuiet(v: Int) { cf = v; if (follow) ensureVisible(v) }
    var follow: Boolean = true
    var onEdit: ((frame: Int) -> Unit)? = null
    var onSeek: ((frame: Int) -> Unit)? = null
    var onStickEdit: ((frame: Int, axis: Int) -> Unit)? = null // axis 0=X 1=Y

    var cell: Float = 34f          // row height px, zoomable
    private val gutterW = 92f      // frame numbers
    private val headerH = 46f      // button labels
    private var scrollY = 0f
    private val paint = Paint(Paint.ANTI_ALIAS_FLAG)
    private var paintValue: Boolean? = null
    private var lastCell: Pair<Int, Int>? = null
    private var downX = 0f; private var downY = 0f; private var moved = false
    private var scrollDrag = false

    private fun colW(): Float = max(24f, (width - gutterW) / 16f)
    fun zoom(f: Float) { cell = (cell * f).coerceIn(12f, 90f); invalidate() }
    fun ensureVisible(frame: Int) {
        val y = frame * cell
        val viewH = height - headerH
        if (viewH <= 0) return
        if (y < scrollY) scrollY = y
        if (y > scrollY + viewH - cell * 2) scrollY = y - viewH + cell * 3
        if (scrollY < 0) scrollY = 0f
    }

    override fun onDraw(c: Canvas) {
        super.onDraw(c)
        c.drawColor(Color.rgb(24, 24, 32))
        val m = movie ?: return
        val cw = colW()
        // button header
        paint.textSize = minOf(30f, cw * 0.55f)
        for (col in 0..15) {
            val x = gutterW + col * cw
            paint.color = if (col % 2 == 0) Color.rgb(36, 36, 48) else Color.rgb(30, 30, 40)
            c.drawRect(x, 0f, x + cw, height.toFloat(), paint)
            paint.color = Color.rgb(230, 230, 240)
            c.drawText(if (col < 14) BUTTON_SHORT[col] else if (col == 14) "SX" else "SY", x + 2f, headerH - 12f, paint)
        }
        val firstFrame = (scrollY / cell).toInt().coerceAtLeast(0)
        val rows = ((height - headerH) / cell).toInt() + 2
        paint.textSize = 26f
        for (i in 0 until rows) {
            val f = firstFrame + i
            val y = headerH + f * cell - scrollY
            if (y > height) break
            if (f == currentFrame) {
                paint.color = Color.argb(70, 255, 210, 60)
                c.drawRect(0f, y, width.toFloat(), y + cell, paint)
            }
            paint.color = if (f % 60 == 0) Color.rgb(90, 90, 120) else Color.rgb(52, 52, 66)
            c.drawLine(0f, y, width.toFloat(), y, paint)
            if (f % 10 == 0 || f == currentFrame) {
                paint.color = if (f == currentFrame) Color.rgb(255, 210, 60) else Color.rgb(170, 170, 190)
                c.drawText(f.toString(), 6f, y + cell * 0.72f, paint)
            }
            val v = m.buttons(f)
            if (v != 0) for (col in 0..13) if (v shr col and 1 == 1) {
                val x = gutterW + col * cw
                paint.color = Color.rgb(255, 140, 40)
                c.drawRoundRect(x + 2f, y + 2f, x + cw - 2f, y + cell - 2f, 6f, 6f, paint)
            }
            // stick columns: bar from center, value text when nonzero
            for (axis in 0..1) {
                val sv = if (axis == 0) m.stickX(f) else m.stickY(f)
                val x = gutterW + (14 + axis) * cw
                if (sv != 0) {
                    paint.color = Color.rgb(80, 200, 255)
                    val cx = x + cw / 2f
                    val len = (sv / 128f) * (cw / 2f - 2f)
                    c.drawRect(minOf(cx, cx + len), y + cell * 0.3f,
                        maxOf(cx, cx + len), y + cell * 0.7f, paint)
                }
            }
        }
        // playhead line
        val py = headerH + currentFrame * cell - scrollY
        paint.color = Color.rgb(255, 210, 60); paint.strokeWidth = 3f
        c.drawLine(0f, py, width.toFloat(), py, paint); paint.strokeWidth = 1f
        paint.color = Color.rgb(120, 120, 140)
        c.drawLine(0f, headerH, width.toFloat(), headerH, paint)
        c.drawLine(gutterW, 0f, gutterW, height.toFloat(), paint)
    }

    private fun frameAt(y: Float): Int = ((y - headerH + scrollY) / cell).toInt()
    private fun colAt(x: Float): Int = ((x - gutterW) / colW()).toInt()

    override fun onTouchEvent(e: MotionEvent): Boolean {
        val m = movie ?: return true
        when (e.actionMasked) {
            MotionEvent.ACTION_DOWN -> {
                downX = e.x; downY = e.y; moved = false
                scrollDrag = e.y < headerH || e.x < gutterW
                if (!scrollDrag) {
                    val f = frameAt(e.y); val col = colAt(e.x)
                    if (f >= 0 && col in 14..15) {
                        onStickEdit?.invoke(f, col - 14)
                    } else if (f >= 0 && col in 0..13) {
                        val nowOn = m.buttons(f) shr col and 1 == 0
                        paintValue = nowOn; lastCell = f to col
                        m.setButtons(f, if (nowOn) m.buttons(f) or (1 shl col)
                            else m.buttons(f) and (1 shl col).inv())
                        onEdit?.invoke(f); invalidate()
                    }
                }
            }
            MotionEvent.ACTION_MOVE -> {
                if (kotlin.math.abs(e.x - downX) + kotlin.math.abs(e.y - downY) > 18f) moved = true
                if (scrollDrag || e.pointerCount > 1) {
                    scrollY = max(0f, scrollY - (e.y - downY)); downY = e.y; invalidate()
                } else if (paintValue != null) {
                    val f = frameAt(e.y); val col = colAt(e.x)
                    if (f >= 0 && col in 0..13 && (f to col) != lastCell) {
                        lastCell = f to col
                        m.setButtons(f, if (paintValue!!) m.buttons(f) or (1 shl col)
                                 else m.buttons(f) and (1 shl col).inv())
                        onEdit?.invoke(f); invalidate()
                    }
                }
            }
            MotionEvent.ACTION_UP -> {
                if (scrollDrag && !moved && e.x < gutterW && e.y >= headerH) {
                    val f = frameAt(e.y); if (f >= 0) onSeek?.invoke(f)
                }
                paintValue = null; lastCell = null; scrollDrag = false
            }
            MotionEvent.ACTION_CANCEL -> { paintValue = null; scrollDrag = false }
        }
        return true
    }
}
