package com.example.chessoverlay

import android.content.Context
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.DashPathEffect
import android.graphics.Paint
import android.graphics.Path
import android.graphics.PointF
import android.graphics.RectF
import android.graphics.Typeface
import android.view.View
import kotlin.math.hypot
import kotlin.math.max
import kotlin.math.min

/**
 * Full-screen transparent canvas. The window hosting it uses FLAG_NOT_TOUCHABLE,
 * so every touch passes straight through to the app underneath.
 *
 * Z-order (bottom -> top): red, yellow, green (+ badge), blue dashed reply.
 */
class ArrowOverlayView(context: Context) : View(context) {

    data class Arrow(val from: String, val to: String)

    var board: RectF? = null
    var whiteAtBottom: Boolean = true
    var showArrows: Boolean = true
    var showReply: Boolean = true

    private var red: Arrow? = null
    private var yellows: List<Arrow> = emptyList()
    private var green: Arrow? = null
    private var greenLabel: String? = null
    private var reply: Arrow? = null

    private val shaft = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeCap = Paint.Cap.BUTT
    }
    private val head = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.FILL }
    private val headPath = Path()
    private val pillFill = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = Color.argb(235, 20, 83, 45) }
    private val pillStroke = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        color = Color.WHITE
    }
    private val pillText = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.WHITE
        typeface = Typeface.DEFAULT_BOLD
        textAlign = Paint.Align.CENTER
    }

    fun update(red: Arrow?, yellows: List<Arrow>, green: Arrow?, greenLabel: String?, reply: Arrow?) {
        this.red = red
        this.yellows = yellows
        this.green = green
        this.greenLabel = greenLabel
        this.reply = reply
        invalidate()
    }

    override fun onDraw(canvas: Canvas) {
        val b = board ?: return
        if (!showArrows) return
        val cell = min(b.width(), b.height()) / 8f

        red?.let { drawArrow(canvas, b, cell, it, RED, 166, 0.20f, dashed = false, outline = false) }
        for (y in yellows) drawArrow(canvas, b, cell, y, YELLOW, 191, 0.22f, dashed = false, outline = false)
        val g = green
        if (g != null) {
            drawArrow(canvas, b, cell, g, GREEN, 242, 0.30f, dashed = false, outline = true)
            val label = greenLabel
            if (label != null) drawBadge(canvas, b, cell, g, label)
        }
        if (showReply) {
            reply?.let { drawArrow(canvas, b, cell, it, CYAN, 230, 0.09f, dashed = true, outline = false) }
        }
    }

    /** Square name ("e4") -> centre pixel, flipping automatically for Black. */
    private fun center(b: RectF, sq: String): PointF {
        val file = sq[0] - 'a'
        val rank = sq[1] - '1'
        val col = if (whiteAtBottom) file else 7 - file
        val row = if (whiteAtBottom) 7 - rank else rank
        return PointF(
            b.left + (col + 0.5f) * (b.width() / 8f),
            b.top + (row + 0.5f) * (b.height() / 8f)
        )
    }

    private fun drawArrow(
        c: Canvas, b: RectF, cell: Float, a: Arrow,
        color: Int, alpha: Int, widthF: Float, dashed: Boolean, outline: Boolean
    ) {
        val p1 = center(b, a.from)
        val p2 = center(b, a.to)
        val dx = p2.x - p1.x
        val dy = p2.y - p1.y
        val len = hypot(dx, dy)
        if (len < cell * 0.3f) return
        val ux = dx / len
        val uy = dy / len
        val w = cell * widthF
        val headLen = cell * 0.28f + w
        val headHalf = w * 0.9f + cell * 0.08f
        val sx = p1.x + ux * cell * 0.25f
        val sy = p1.y + uy * cell * 0.25f
        val tipX = p2.x - ux * cell * 0.12f
        val tipY = p2.y - uy * cell * 0.12f

        fun render(extra: Float, col: Int, al: Int) {
            val argb = Color.argb(al, Color.red(col), Color.green(col), Color.blue(col))
            val hl = headLen + extra * 2f
            val hh = headHalf + extra * 1.6f
            val tx = tipX + ux * extra
            val ty = tipY + uy * extra
            val bx = tx - ux * hl
            val by = ty - uy * hl
            shaft.color = argb
            shaft.strokeWidth = w + extra * 2f
            shaft.pathEffect = if (dashed) DashPathEffect(floatArrayOf(cell * 0.16f, cell * 0.11f), 0f) else null
            // shaft stops at the head base so translucent colours never double up
            if ((bx - sx) * ux + (by - sy) * uy > 1f) c.drawLine(sx, sy, bx, by, shaft)
            head.color = argb
            headPath.reset()
            headPath.moveTo(tx, ty)
            headPath.lineTo(bx - uy * hh, by + ux * hh)
            headPath.lineTo(bx + uy * hh, by - ux * hh)
            headPath.close()
            c.drawPath(headPath, head)
        }

        if (outline) render(cell * 0.045f, Color.WHITE, alpha)
        render(0f, color, alpha)
    }

    /** Small pill near the arrowhead showing the move, e.g. "Nf3". */
    private fun drawBadge(c: Canvas, b: RectF, cell: Float, a: Arrow, label: String) {
        val tip = center(b, a.to)
        pillText.textSize = cell * 0.30f
        pillStroke.strokeWidth = max(2f, cell * 0.03f)
        val tw = pillText.measureText(label)
        val pad = cell * 0.14f
        val w = tw + pad * 2f
        val h = cell * 0.30f + pad * 1.2f
        val cx = tip.x.coerceIn(w / 2f, max(w / 2f, width - w / 2f))
        var cy = tip.y - cell * 0.70f
        if (cy - h / 2f < 0f) cy = tip.y + cell * 0.70f
        val r = RectF(cx - w / 2f, cy - h / 2f, cx + w / 2f, cy + h / 2f)
        c.drawRoundRect(r, h / 2f, h / 2f, pillFill)
        c.drawRoundRect(r, h / 2f, h / 2f, pillStroke)
        val fm = pillText.fontMetrics
        c.drawText(label, cx, cy - (fm.ascent + fm.descent) / 2f, pillText)
    }

    companion object {
        private val RED = Color.parseColor("#EF4444")
        private val YELLOW = Color.parseColor("#EAB308")
        private val GREEN = Color.parseColor("#22C55E")
        private val CYAN = Color.parseColor("#38BDF8")
    }
}
