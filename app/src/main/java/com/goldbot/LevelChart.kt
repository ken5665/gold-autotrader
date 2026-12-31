package com.goldbot

import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.DashPathEffect
import android.graphics.Paint
import java.io.ByteArrayOutputStream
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
        var hi = max(v.slSell, cs.maxOf { it.h }); var lo = min(v.slBuy, cs.minOf { it.l })
        val pad = (hi - lo) * 0.07; hi += pad; lo -= pad            // the captions sit outside the lines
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

        // between the crowd's line and the suggested stop: where wicks usually sweep
        fill.color = Color.parseColor("#26F2C14E"); cv.drawRect(left, y(v.slSell), right, y(v.pdh), fill)
        fill.color = Color.parseColor("#2658A6FF"); cv.drawRect(left, y(v.pdl), right, y(v.slBuy), fill)

        for (i in cs.indices) {
            val c = cs[i]; fill.color = if (c.c >= c.o) green else red
            cv.drawRect(x(i) - 1f, y(c.h), x(i) + 1f, y(c.l), fill)
            val bt = y(max(c.o, c.c)); val bb = y(min(c.o, c.c))
            cv.drawRect(x(i) - w * 0.36f, bt, x(i) + w * 0.36f, max(bb, bt + 2f), fill)
        }

        line.strokeWidth = 4f; line.pathEffect = DashPathEffect(floatArrayOf(16f, 10f), 0f)
        line.color = gold; cv.drawLine(left, y(v.pdh), right, y(v.pdh), line)
        line.color = blue; cv.drawLine(left, y(v.pdl), right, y(v.pdl), line)
        line.pathEffect = null; line.strokeWidth = 4f; line.color = green
        cv.drawLine(left, y(v.slSell), right, y(v.slSell), line); cv.drawLine(left, y(v.slBuy), right, y(v.slBuy), line)

        /** The caption goes just outside its line, at the place that covers the fewest candles. */
        fun caption(s: String, base: Float, col: Int) {
            val tw = width(s, 30f) + 16f
            val at = (0..12).map { left + (right - left - tw) * it / 12 }.minByOrNull { sx ->
                cs.indices.count { x(it) in sx..(sx + tw) && y(cs[it].h) < base + 8f && y(cs[it].l) > base - 32f } }!!
            fill.color = Color.parseColor("#D00D1117"); cv.drawRect(at, base - 32f, at + tw, base + 10f, fill)
            put(s, at + 8f, base, 30f, col, true)
        }
        // the crowd's caption sits inside the band, or on the candle side of the line when the band is thin
        val upBand = y(v.pdh) - y(v.slSell) >= 48f; val dnBand = y(v.slBuy) - y(v.pdl) >= 48f
        caption("SL ของคนขายมักอยู่เหนือเส้นนี้", if (upBand) y(v.pdh) - 14f else y(v.pdh) + 40f, gold)
        caption("SL ของคนซื้อมักอยู่ใต้เส้นนี้", if (dnBand) y(v.pdl) + 36f else y(v.pdl) - 14f, blue)
        caption("จุดวาง SL ฝั่ง SELL สำหรับคนไม่อยากเป็นเม่า" + if (v.slSellHit) " (โดนแล้ววันนี้)" else "", y(v.slSell) - 14f, green)
        caption("จุดวาง SL ฝั่ง BUY สำหรับคนไม่อยากเป็นเม่า" + if (v.slBuyHit) " (โดนแล้ววันนี้)" else "", y(v.slBuy) + 38f, green)

        // prices on the right, pushed apart and joined to their lines
        val tags = listOf(v.slSell to green, v.pdh to gold, cs.last().c to white, v.pdl to blue, v.slBuy to green).sortedBy { y(it.first) }
        val ty = PlanChart.spread(tags.map { y(it.first) }, 43f, top, bottom)
        for ((i, t) in tags.withIndex()) {
            line.color = t.second; line.strokeWidth = 1.5f; cv.drawLine(right, y(t.first), right + 10f, ty[i], line)
            fill.color = t.second; cv.drawRect(right + 10f, ty[i] - 20f, W - 6f, ty[i] + 20f, fill)
            put(px(t.first), right + 17f, ty[i] + 10f, 29f, bg, true)
        }

        fun status(name: String, st: LineState, ty: Float, col: Int) {
            put(name, left, ty, 32f, col, true)
            put(st.th, left + 560f, ty, 32f, if (st == LineState.UNTOUCHED) grey else white, true)
        }
        status("จุดสูงเมื่อวาน (PDH) ${px(v.pdh)}", v.high, H - 104f, gold)
        status("จุดต่ำเมื่อวาน (PDL) ${px(v.pdl)}", v.low, H - 60f, blue)
        put("สถานะจากแท่ง M30 ที่ปิดแล้ว · ไม่ใช่สัญญาณเข้า", left, H - 18f, 26f, grey)
    }
}
