package com.goldbot

import android.content.Context
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.DashPathEffect
import android.graphics.Paint
import android.view.View
import kotlin.math.max
import kotlin.math.min

/** Candles + EMA20/50 + supply/demand boxes + swing labels (HH/HL/LH/LL) + open position lines. */
class ChartView(ctx: Context) : View(ctx) {
    var data: BrainResult? = null
        set(v) { field = v; invalidate() }

    private val dp = resources.displayMetrics.density
    private val up = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = Color.parseColor("#2FBF8F") }
    private val dn = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = Color.parseColor("#F0616D") }
    private val wick = Paint(Paint.ANTI_ALIAS_FLAG).apply { strokeWidth = 1 * dp }
    private val e20 = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = Color.parseColor("#D6A541"); strokeWidth = 1.5f * dp; style = Paint.Style.STROKE }
    private val e50 = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = Color.parseColor("#58A6FF"); strokeWidth = 1.5f * dp; style = Paint.Style.STROKE }
    private val demand = Paint().apply { color = Color.argb(55, 47, 191, 143) }
    private val supply = Paint().apply { color = Color.argb(55, 240, 97, 109) }
    private val text = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = Color.parseColor("#8B949E"); textSize = 10 * dp }
    private val label = Paint(Paint.ANTI_ALIAS_FLAG).apply { textSize = 9 * dp; isFakeBoldText = true }
    private val line = Paint(Paint.ANTI_ALIAS_FLAG).apply { strokeWidth = 1.2f * dp; pathEffect = DashPathEffect(floatArrayOf(8f, 6f), 0f) }

    override fun onMeasure(w: Int, h: Int) {
        setMeasuredDimension(MeasureSpec.getSize(w), (300 * dp).toInt())
    }

    override fun onDraw(cv: Canvas) {
        cv.drawColor(Color.parseColor("#0D1117"))
        val r = data
        if (r == null || r.chart.isEmpty()) {
            cv.drawText("กด 'เช็คตลาดตอนนี้' เพื่อโหลดกราฟ", 12 * dp, height / 2f, text); return
        }
        val cs = r.chart
        val n = cs.size
        val right = 52 * dp
        val top = 22 * dp
        val bottom = height - 14 * dp
        val w = (width - right) / (n + 4)
        var hi = cs.maxOf { it.h }
        var lo = cs.minOf { it.l }
        val zones = r.map?.zones.orEmpty()
        zones.forEach { z ->
            if (z.top < hi + (hi - lo) * 0.3 && z.bot > lo - (hi - lo) * 0.3) { hi = max(hi, z.top); lo = min(lo, z.bot) }
        }
        val pad = (hi - lo) * 0.05
        hi += pad; lo -= pad
        fun y(p: Double) = (top + (hi - p) / (hi - lo) * (bottom - top)).toFloat()
        fun x(i: Int) = (i * w + w / 2)

        // price grid
        for (k in 0..4) {
            val p = lo + (hi - lo) * k / 4
            cv.drawText("%.1f".format(p), width - right + 4 * dp, y(p) + 4 * dp, text)
        }
        // zones
        zones.forEach { z ->
            val sx = max(0, z.start - r.chartOffset)
            val p = if (z.demand) demand else supply
            cv.drawRect(x(sx) - w / 2, y(z.top), (width - right), y(z.bot), p)
            label.color = if (z.demand) up.color else dn.color
            cv.drawText((if (z.demand) "DEMAND" else "SUPPLY") + if (z.touches > 0) " ×${z.touches}" else "",
                x(sx), y(if (z.demand) z.bot else z.top) + (if (z.demand) 11 else -3) * dp, label)
        }
        // candles
        for (i in 0 until n) {
            val c = cs[i]
            val p = if (c.c >= c.o) up else dn
            wick.color = p.color
            cv.drawLine(x(i), y(c.h), x(i), y(c.l), wick)
            val bt = y(max(c.o, c.c)); val bb = y(min(c.o, c.c))
            cv.drawRect(x(i) - w * 0.35f, bt, x(i) + w * 0.35f, max(bb, bt + 1), p)
        }
        // EMAs
        fun ema(a: DoubleArray, p: Paint) {
            for (i in 1 until min(n, a.size)) {
                if (a[i - 1].isNaN() || a[i].isNaN()) continue
                cv.drawLine(x(i - 1), y(a[i - 1]), x(i), y(a[i]), p)
            }
        }
        ema(r.ema50, e50); ema(r.ema20, e20)
        // swings
        r.map?.swings?.forEach { s ->
            val i = s.idx - r.chartOffset
            if (i < 0 || i >= n) return@forEach
            label.color = if (s.label == "HH" || s.label == "HL") up.color else if (s.label == "LH" || s.label == "LL") dn.color else text.color
            cv.drawText(s.label, x(i) - 6 * dp, if (s.high) y(s.price) - 4 * dp else y(s.price) + 11 * dp, label)
        }
        // open position
        r.pos?.let { p ->
            line.color = Color.WHITE; cv.drawLine(0f, y(p.entry), width - right, y(p.entry), line)
            line.color = dn.color; cv.drawLine(0f, y(p.sl), width - right, y(p.sl), line)
            line.color = up.color; cv.drawLine(0f, y(p.tp2), width - right, y(p.tp2), line)
        }
        // header: structure + quant
        val st = when (r.map?.structure) { 1 -> "โครงสร้าง ขาขึ้น (HH/HL)"; -1 -> "โครงสร้าง ขาลง (LH/LL)"; else -> "โครงสร้าง ไม่ชัด" }
        val q = r.quant
        val qs = if (q != null) "  ·  Quant %+.2f".format(q.score) else ""
        label.color = Color.parseColor("#E6EDF3")
        cv.drawText(st + qs + "  ·  EMA20 ━ EMA50 ━", 8 * dp, 14 * dp, label)
    }
}
