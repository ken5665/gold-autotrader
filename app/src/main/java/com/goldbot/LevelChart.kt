package com.goldbot

import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.DashPathEffect
import android.graphics.Paint
import java.io.ByteArrayOutputStream
import kotlin.math.abs
import kotlin.math.max
import kotlin.math.min

/** Gold M30, yesterday and today, with yesterday's high and low always in view, in broker prices. */
object LevelChart {
    private const val W = 1080
    private const val H = 1240

    fun png(v: DayView, off: Double): ByteArray {
        val bmp = Bitmap.createBitmap(W, H, Bitmap.Config.ARGB_8888)
        draw(Canvas(bmp), v, off)
        val out = ByteArrayOutputStream()
        bmp.compress(Bitmap.CompressFormat.PNG, 100, out)
        bmp.recycle()
        return out.toByteArray()
    }

    fun draw(cv: Canvas, v: DayView, off: Double) {
        val cs = v.yesterday + v.today; val split = v.yesterday.size
        val left = 16f; val right = W - 170f; val top = 150f; val bottom = H - 190f
        val slots = split + max(v.today.size + 2, 30)              // room for the rest of today
        val w = (right - left) / slots
        var hi = max(v.pdh, cs.maxOf { it.h }); var lo = min(v.pdl, cs.minOf { it.l })
        val pad = (hi - lo) * 0.10; hi += pad; lo -= pad            // the captions sit outside the lines
        fun y(p: Double) = (top + (hi - p) / (hi - lo) * (bottom - top)).toFloat()
        fun x(i: Int) = left + i * w + w / 2
        fun px(p: Double) = Story.px(p + off)

        val green = Color.parseColor("#2FBF8F"); val red = Color.parseColor("#F0616D"); val white = Color.parseColor("#E6EDF3")
        val gold = Color.parseColor("#F2C14E"); val blue = Color.parseColor("#58A6FF"); val grey = Color.parseColor("#8B949E"); val bg = Color.parseColor("#0D1117")
        val fill = Paint(Paint.ANTI_ALIAS_FLAG); val text = Paint(Paint.ANTI_ALIAS_FLAG)
        val line = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.STROKE }
        fun put(s: String, tx: Float, ty: Float, size: Float, col: Int, bold: Boolean = false) {
            text.textSize = size; text.color = col; text.isFakeBoldText = bold; cv.drawText(s, tx, ty, text)
        }
        fun width(s: String, size: Float): Float { text.textSize = size; text.isFakeBoldText = true; return text.measureText(s) }

        cv.drawColor(bg)
        put("ทอง M30 · 2 เส้นเมื่อวาน", left, 60f, 46f, white, true)
        put("ราคา ${px(cs.last().c)} · แท่งปิด ${Story.clock(cs.last().ct)} น.", left, 112f, 32f, grey)

        val mid = left + split * w
        fill.color = Color.parseColor("#141B24"); cv.drawRect(mid, top, right, bottom, fill)
        put("เมื่อวาน ${DayLevels.date(v.prevDay)}", left + 6f, bottom + 34f, 28f, grey, true)
        put("วันนี้ ${DayLevels.date(v.day)}", mid + 6f, bottom + 34f, 28f, white, true)

        for (i in cs.indices) {
            val c = cs[i]; fill.color = if (c.c >= c.o) green else red
            cv.drawRect(x(i) - 1f, y(c.h), x(i) + 1f, y(c.l), fill)
            val bt = y(max(c.o, c.c)); val bb = y(min(c.o, c.c))
            cv.drawRect(x(i) - w * 0.36f, bt, x(i) + w * 0.36f, max(bb, bt + 2f), fill)
        }

        line.strokeWidth = 4f; line.pathEffect = DashPathEffect(floatArrayOf(16f, 10f), 0f)
        line.color = gold; cv.drawLine(left, y(v.pdh), right, y(v.pdh), line)
        line.color = blue; cv.drawLine(left, y(v.pdl), right, y(v.pdl), line)
        line.pathEffect = null

        /** The caption goes just outside its line, at the place that covers the fewest candles. */
        fun caption(s: String, base: Float, col: Int) {
            val tw = width(s, 30f) + 16f
            val at = (0..12).map { left + (right - left - tw) * it / 12 }.minByOrNull { sx ->
                cs.indices.count { x(it) in sx..(sx + tw) && y(cs[it].h) < base + 8f && y(cs[it].l) > base - 32f } }!!
            fill.color = Color.parseColor("#D00D1117"); cv.drawRect(at, base - 32f, at + tw, base + 10f, fill)
            put(s, at + 8f, base, 30f, col, true)
        }
        caption("SL ของคนขายมักอยู่เหนือเส้นนี้", y(v.pdh) - 18f, gold)
        caption("SL ของคนซื้อมักอยู่ใต้เส้นนี้", y(v.pdl) + 42f, blue)

        // prices on the right: the two lines keep their place, the current price moves aside
        fun tag(p: Double, ty: Float, col: Int) {
            fill.color = col; cv.drawRect(right + 8f, ty - 20f, W - 6f, ty + 20f, fill)
            put(px(p), right + 16f, ty + 10f, 29f, bg, true)
        }
        val last = cs.last().c; var ly = y(last)
        for (e in listOf(y(v.pdh), y(v.pdl))) if (abs(ly - e) < 44f) ly = if (ly < e) e - 44f else e + 44f
        tag(v.pdh, y(v.pdh), gold); tag(v.pdl, y(v.pdl), blue); tag(last, ly, white)

        fun status(name: String, st: LineState, ty: Float, col: Int) {
            put(name, left, ty, 32f, col, true)
            put(st.th, left + 560f, ty, 32f, if (st == LineState.UNTOUCHED) grey else white, true)
        }
        status("จุดสูงเมื่อวาน (PDH) ${px(v.pdh)}", v.high, H - 104f, gold)
        status("จุดต่ำเมื่อวาน (PDL) ${px(v.pdl)}", v.low, H - 60f, blue)
        put("สถานะจากแท่ง M30 ที่ปิดแล้ว · ไม่ใช่สัญญาณเข้า", left, H - 18f, 26f, grey)
    }
}
