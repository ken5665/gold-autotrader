package com.goldbot

import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.DashPathEffect
import android.graphics.Paint
import android.graphics.Path
import java.io.ByteArrayOutputStream
import kotlin.math.max
import kotlin.math.min

/** The picture of a chart story: candles, the old high/low, a circle where price failed and an arrow for what it means. */
object StoryChart {
    private const val W = 1080
    private const val H = 760

    fun png(cs: List<Candle>, h: StoryHit, light: StoryLight, off: Double): ByteArray {
        val bmp = Bitmap.createBitmap(W, H, Bitmap.Config.ARGB_8888)
        draw(Canvas(bmp), cs, h, light, off)
        val out = ByteArrayOutputStream()
        bmp.compress(Bitmap.CompressFormat.PNG, 100, out)
        bmp.recycle()
        return out.toByteArray()
    }

    fun draw(cv: Canvas, all: List<Candle>, h: StoryHit, light: StoryLight, off: Double) {
        val green = Color.parseColor("#2FBF8F"); val red = Color.parseColor("#F0616D"); val gold = Color.parseColor("#F2C14E")
        val white = Color.parseColor("#E6EDF3"); val grey = Color.parseColor("#8B949E")
        val from = max(0, min(h.levelAt - 6, h.i - 40)); val cs = all.subList(from, h.i + 1)
        val left = 24f; val right = W - 150f; val top = 110f; val bottom = H - 40f
        val slots = cs.size + max(8, cs.size / 5)            // room on the right for the arrow
        val w = (right - left) / slots
        val wrong = Story.wrongAt(h)
        val goal = all[h.i].c + h.dir * h.atr
        var hi = max(cs.maxOf { it.h }, max(wrong, goal)); var lo = min(cs.minOf { it.l }, min(wrong, goal))
        val pad = (hi - lo) * 0.12; hi += pad; lo -= pad
        fun y(p: Double) = (top + (hi - p) / (hi - lo) * (bottom - top)).toFloat()
        fun x(i: Int) = left + (i - from) * w + w / 2
        val fill = Paint(Paint.ANTI_ALIAS_FLAG)
        val line = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.STROKE; strokeWidth = 3f }
        val text = Paint(Paint.ANTI_ALIAS_FLAG)
        fun put(s: String, px: Float, py: Float, size: Float, col: Int, bold: Boolean = false) {
            text.textSize = size; text.color = col; text.isFakeBoldText = bold; cv.drawText(s, px, py, text)
        }

        cv.drawColor(Color.parseColor("#0D1117"))
        fill.color = when (light) { StoryLight.GREEN -> green; StoryLight.YELLOW -> gold; StoryLight.RED -> red }
        cv.drawCircle(52f, 54f, 24f, fill)
        put("ทอง H1 — ${light.th}", 92f, 68f, 42f, white, true)

        // old high/low
        line.color = gold; line.pathEffect = DashPathEffect(floatArrayOf(16f, 10f), 0f)
        cv.drawLine(x(h.levelAt), y(h.level), right, y(h.level), line)
        line.pathEffect = null
        put(Story.px(h.level + off), right + 8f, y(h.level) + 10f, 28f, gold, true)

        for (i in from..h.i) {
            val c = all[i]; val col = if (c.c >= c.o) green else red
            fill.color = col
            cv.drawRect(x(i) - max(1f, w * 0.06f), y(c.h), x(i) + max(1f, w * 0.06f), y(c.l), fill)
            val t = y(max(c.o, c.c)); val b = y(min(c.o, c.c))
            cv.drawRect(x(i) - w * 0.36f, t, x(i) + w * 0.36f, max(b, t + 2f), fill)
        }

        // where the old high/low was made, and where price failed now
        val up = h.dir < 0                                    // the event is above the candles
        val lx = x(h.levelAt); val ly = y(h.level)
        put(if (up) "ยอดเก่า" else "ก้นเก่า", max(left, lx - 40f), if (up) ly - 18f else ly + 42f, 30f, gold, true)
        val ti = (h.i - 2..h.i).maxByOrNull { if (up) all[it].h else -all[it].l }!!
        line.color = white; line.strokeWidth = 5f
        cv.drawCircle(x(ti), y(h.extreme), 30f, line)
        val tag = if (up) "ไม่ผ่าน" else "ไม่หลุด"
        put(tag, x(ti) - 48f, if (up) y(h.extreme) - 44f else y(h.extreme) + 68f, 34f, white, true)

        // arrow: what the shape usually means (not a promise)
        val col = if (h.dir < 0) red else green
        val sx = x(h.i) + w * 1.5f; val sy = y(all[h.i].c); val ex = min(right - 16f, sx + 110f); val ey = y(goal)
        line.color = col; line.strokeWidth = 8f
        cv.drawLine(sx, sy, ex, ey, line)
        val ang = Math.atan2((ey - sy).toDouble(), (ex - sx).toDouble())
        fun tip(a: Double, r: Float) = (ex + r * Math.cos(ang + a)).toFloat() to (ey + r * Math.sin(ang + a)).toFloat()
        val (ax, ay) = tip(0.0, 20f); val (bx, by) = tip(2.4, 26f); val (cx, cy) = tip(-2.4, 26f)
        fill.color = col
        cv.drawPath(Path().apply { moveTo(ax, ay); lineTo(bx, by); lineTo(cx, cy); close() }, fill)

        put(Story.px(all[h.i].c + off), right + 8f, y(all[h.i].c) + 10f, 28f, white)
        put("ลูกศร = ความหมายของรูปแบบ ไม่ใช่คำทำนาย", left, H - 14f, 22f, grey)
    }
}
