package com.goldbot

import android.content.Context
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.DashPathEffect
import android.graphics.Paint
import java.io.ByteArrayOutputStream
import java.util.concurrent.Executors
import kotlin.math.abs
import kotlin.math.max
import kotlin.math.min

/** The picture with the demand/supply boxes and what to wait for, in broker prices. */
object ZoneCard {
    private const val W = 1080
    private const val H = 900
    private val pool = Executors.newSingleThreadExecutor()
    @Volatile private var lastAt = 0L

    /** After any message that quotes prices. At most one automatic card per 30 minutes; returns at once. */
    fun push(ctx: Context) {
        val now = System.currentTimeMillis()
        if (now - lastAt < 30 * 60_000L) return
        lastAt = now
        pool.execute { try { if (!send(ctx)) lastAt = 0L } catch (_: Exception) { lastAt = 0L } }
    }

    /** Builds and sends the card now. Background thread only. */
    fun send(ctx: Context): Boolean {
        val p = ctx.getSharedPreferences("goldbot", Context.MODE_PRIVATE)
        val off = p.getFloat("broker_off", 0f).toDouble()
        val cs = Market.candles("1h", 700).filter { Story.goldOpen(it.t) }.takeLast(400)
        if (cs.size < 100) return false
        val h4 = ZoneWatch.latest["4h"] ?: try { ZoneScan.zones(Market.candles("4h", 400), "4h") } catch (_: Exception) { emptyList() }
        val ps = ZonePlans.plans(cs, h4); val price = Market.price() ?: cs.last().c
        val text = ZonePlans.text(ps, price, off, cs.last().ct, p.contains("broker_off"))
        val png = try { png(cs, ps, off) } catch (_: Throwable) { null }
        lastAt = System.currentTimeMillis()
        return (png != null && TgBot.sendPhoto(ctx, png, text)) || TgBot.sendOk(ctx, text)
    }

    fun png(cs: List<Candle>, ps: List<ZonePlan>, off: Double): ByteArray {
        val bmp = Bitmap.createBitmap(W, H, Bitmap.Config.ARGB_8888)
        draw(Canvas(bmp), cs, ps, off)
        val out = ByteArrayOutputStream()
        bmp.compress(Bitmap.CompressFormat.PNG, 100, out)
        bmp.recycle()
        return out.toByteArray()
    }

    fun draw(cv: Canvas, all: List<Candle>, ps: List<ZonePlan>, off: Double) {
        val cs = all.takeLast(70); val first = all.size - cs.size
        val left = 24f; val right = W - 150f; val top = 110f; val bottom = H - 40f
        val w = (right - left) / (cs.size + 8)
        var hi = max(cs.maxOf { it.h }, ps.maxOfOrNull { it.zone.hi } ?: 0.0); var lo = min(cs.minOf { it.l }, ps.minOfOrNull { it.zone.lo } ?: Double.MAX_VALUE)
        val pad = (hi - lo) * 0.10; hi += pad; lo -= pad
        fun y(v: Double) = (top + (hi - v) / (hi - lo) * (bottom - top)).toFloat()
        fun x(i: Int) = left + i * w + w / 2
        val green = Color.parseColor("#2FBF8F"); val red = Color.parseColor("#F0616D"); val white = Color.parseColor("#E6EDF3")
        val fill = Paint(Paint.ANTI_ALIAS_FLAG)
        val line = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.STROKE; strokeWidth = 3f }
        val text = Paint(Paint.ANTI_ALIAS_FLAG)
        fun put(s: String, px: Float, py: Float, size: Float, col: Int, bold: Boolean = false) {
            text.textSize = size; text.color = col; text.isFakeBoldText = bold; cv.drawText(s, px, py, text)
        }
        cv.drawColor(Color.parseColor("#0D1117"))
        put("ทอง H1 — ดีมาน / ซัพพลาย", left, 64f, 42f, white, true)
        // boxes first, candles on top
        for (p in ps) {
            val z = p.zone; val col = if (z.demand) green else red
            val sx = max(left, x(all.indexOfFirst { it.t >= z.t } - first) - w / 2)
            fill.color = Color.parseColor(if (z.demand) "#402FBF8F" else "#40F0616D")
            cv.drawRect(sx, y(z.hi), right, y(z.lo), fill)
            line.color = col; line.pathEffect = null
            cv.drawRect(sx, y(z.hi), right, y(z.lo), line)
        }
        for (i in cs.indices) {
            val c = cs[i]; fill.color = if (c.c >= c.o) green else red
            val t = max(1f, w * 0.06f)
            cv.drawRect(x(i) - t, y(c.h), x(i) + t, y(c.l), fill)
            val bt = y(max(c.o, c.c)); val bb = y(min(c.o, c.c))
            cv.drawRect(x(i) - w * 0.36f, bt, x(i) + w * 0.36f, max(bb, bt + 2f), fill)
        }
        // current price, then the labels: name outside the box, both edges on the right, pushed apart when a box is thin
        val last = cs.last().c
        line.color = white; line.strokeWidth = 2f; line.pathEffect = DashPathEffect(floatArrayOf(10f, 10f), 0f)
        cv.drawLine(x(cs.size - 1), y(last), right, y(last), line)
        val used = ArrayList<Float>()
        fun price(v: Double, col: Int, dirY: Int) {
            var yy = y(v) + 10f
            while (used.any { abs(it - yy) < 32f }) yy += 4f * dirY
            used.add(yy); put(Story.px(v + off), right + 8f, yy, 28f, col, true)
        }
        price(last, white, 1)
        for (p in ps) {
            val z = p.zone; val col = if (z.demand) green else red
            price(p.near, col, if (z.demand) 1 else -1); price(p.far, col, if (z.demand) 1 else -1)
            put((if (z.demand) "ดีมาน · " else "ซัพพลาย · ") + when (p.state) { ZoneState.WAIT -> "รอราคามาถึง"; ZoneState.INSIDE -> "รอแท่งยืนยัน"; ZoneState.READY -> "แท่งยืนยันแล้ว" },
                min(max(left, x(all.indexOfFirst { it.t >= z.t } - first) - w / 2) + 8f, right - 400f), if (z.demand) y(z.lo) + 38f else y(z.hi) - 16f, 32f, col, true)
        }
    }
}
