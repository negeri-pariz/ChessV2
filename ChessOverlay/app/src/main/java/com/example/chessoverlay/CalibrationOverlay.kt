package com.example.chessoverlay

import android.content.Context
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.RectF
import android.view.Gravity
import android.view.MotionEvent
import android.view.View
import android.view.ViewGroup
import android.view.WindowManager
import android.widget.Button
import android.widget.FrameLayout
import android.widget.LinearLayout
import android.widget.Toast
import kotlin.math.max
import kotlin.math.min

/**
 * Full-screen touchable overlay with a draggable / resizable rectangle.
 * Drag a corner handle to resize, drag inside to move, then tap Save.
 * The saved rectangle is in real screen pixels (same space as screenshots).
 */
class CalibrationOverlay(
    private val context: Context,
    private val prefs: Prefs,
    private val onClosed: (saved: Boolean) -> Unit = {}
) {
    private val wm = context.getSystemService(Context.WINDOW_SERVICE) as WindowManager
    private var root: FrameLayout? = null

    fun show() {
        if (root != null) return
        val (sw, sh) = OverlayUtil.screenSize(context)
        val initial = prefs.board
            ?: RectF(sw * 0.04f, sh / 2f - sw * 0.46f, sw * 0.96f, sh / 2f + sw * 0.46f)
        val view = CalView(context, RectF(initial))
        val density = context.resources.displayMetrics.density

        val save = Button(context).apply {
            text = "Save"
            setOnClickListener {
                prefs.board = RectF(view.rect)
                Toast.makeText(context, "Board saved", Toast.LENGTH_SHORT).show()
                close(true)
            }
        }
        val cancel = Button(context).apply {
            text = "Cancel"
            setOnClickListener { close(false) }
        }
        val bar = LinearLayout(context).apply {
            orientation = LinearLayout.HORIZONTAL
            addView(save)
            addView(cancel)
        }
        val fl = FrameLayout(context)
        fl.addView(
            view,
            FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT)
        )
        fl.addView(
            bar,
            FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT,
                Gravity.BOTTOM or Gravity.CENTER_HORIZONTAL
            ).apply { bottomMargin = (110 * density).toInt() }
        )
        root = fl
        wm.addView(fl, OverlayUtil.fullScreenParams(context, touchable = true))
    }

    private fun close(saved: Boolean) {
        root?.let { runCatching { wm.removeView(it) } }
        root = null
        onClosed(saved)
    }

    fun dismiss() = close(false)
}

private class CalView(context: Context, val rect: RectF) : View(context) {
    private val d = resources.displayMetrics.density
    private val handleR = 16 * d
    private val hit = 44 * d
    private val minSize = 160 * d

    private val dim = Paint().apply { color = Color.argb(70, 0, 0, 0) }
    private val fill = Paint().apply { color = Color.argb(35, 56, 189, 248) }
    private val border = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeWidth = 3 * d
        color = Color.parseColor("#38BDF8")
    }
    private val grid = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        strokeWidth = 1 * d
        color = Color.argb(140, 255, 255, 255)
    }
    private val handleFill = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = Color.parseColor("#38BDF8") }
    private val handleStroke = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeWidth = 3 * d
        color = Color.WHITE
    }
    private val hintBg = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = Color.argb(200, 17, 24, 39) }
    private val hintText = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.WHITE
        textSize = 14 * d
        textAlign = Paint.Align.CENTER
    }

    private var drag = -1 // 0..3 = corners (TL,TR,BR,BL), 4 = move, -1 = none
    private var lx = 0f
    private var ly = 0f

    private fun corners() = arrayOf(
        floatArrayOf(rect.left, rect.top), floatArrayOf(rect.right, rect.top),
        floatArrayOf(rect.right, rect.bottom), floatArrayOf(rect.left, rect.bottom)
    )

    private fun pick(x: Float, y: Float): Int {
        var best = -1
        var bestD = hit
        corners().forEachIndexed { i, p ->
            val dist = kotlin.math.hypot(p[0] - x, p[1] - y)
            if (dist < bestD) {
                bestD = dist
                best = i
            }
        }
        if (best >= 0) return best
        return if (rect.contains(x, y)) 4 else -1
    }

    override fun onTouchEvent(e: MotionEvent): Boolean {
        when (e.actionMasked) {
            MotionEvent.ACTION_DOWN -> {
                drag = pick(e.x, e.y)
                lx = e.x
                ly = e.y
                return drag >= 0
            }
            MotionEvent.ACTION_MOVE -> {
                if (drag < 0) return false
                val dx = e.x - lx
                val dy = e.y - ly
                lx = e.x
                ly = e.y
                when (drag) {
                    0 -> {
                        rect.left = min(rect.left + dx, rect.right - minSize)
                        rect.top = min(rect.top + dy, rect.bottom - minSize)
                    }
                    1 -> {
                        rect.right = max(rect.right + dx, rect.left + minSize)
                        rect.top = min(rect.top + dy, rect.bottom - minSize)
                    }
                    2 -> {
                        rect.right = max(rect.right + dx, rect.left + minSize)
                        rect.bottom = max(rect.bottom + dy, rect.top + minSize)
                    }
                    3 -> {
                        rect.left = min(rect.left + dx, rect.right - minSize)
                        rect.bottom = max(rect.bottom + dy, rect.top + minSize)
                    }
                    4 -> rect.offset(dx, dy)
                }
                invalidate()
                return true
            }
            MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> {
                drag = -1
                return true
            }
        }
        return true
    }

    override fun onDraw(canvas: Canvas) {
        canvas.drawRect(0f, 0f, width.toFloat(), height.toFloat(), dim)
        canvas.drawRect(rect, fill)
        val cw = rect.width() / 8f
        val ch = rect.height() / 8f
        for (i in 1 until 8) {
            canvas.drawLine(rect.left + cw * i, rect.top, rect.left + cw * i, rect.bottom, grid)
            canvas.drawLine(rect.left, rect.top + ch * i, rect.right, rect.top + ch * i, grid)
        }
        canvas.drawRect(rect, border)
        for (p in corners()) {
            canvas.drawCircle(p[0], p[1], handleR, handleFill)
            canvas.drawCircle(p[0], p[1], handleR, handleStroke)
        }
        val msg = "Fit the grid exactly over the 64 squares, then Save"
        val w = hintText.measureText(msg) + 32 * d
        val cx = width / 2f
        val top = 70 * d
        canvas.drawRoundRect(cx - w / 2, top, cx + w / 2, top + 40 * d, 20 * d, 20 * d, hintBg)
        canvas.drawText(msg, cx, top + 26 * d, hintText)
    }
}
