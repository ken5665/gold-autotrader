package com.goldbot

import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.DashPathEffect
import android.graphics.Paint
import android.graphics.Path
import java.io.ByteArrayOutputStream
import kotlin.math.abs
import kotlin.math.atan2
import kotlin.math.cos
import kotlin.math.max
import kotlin.math.min
import kotlin.math.sin

/** The picture of one game plan: SL/TP boxes, entry, cancel line, path, liquidity and gaps, in broker prices. */
object PlanChart {
    private const val W = 1080
    private const val H = 1240
    private const val BARS = 56
    private const val FUTURE = 24

    fun png(all: List<Candle>, p: GamePlan, off: Double): ByteArray {
        val bmp = Bitmap.createBitmap(W, H, Bitmap.Config.ARGB_8888)
        draw(Canvas(bmp), all, p, off)
        val out = ByteArrayOutputStream()
        bmp.compress(Bitmap.CompressFormat.PNG, 100, out)
        bmp.recycle()
        return out.toByteArray()
    }

    private class Tag(val y: Float, val s: String, val col: Int, val filled: Boolean)

    /** Pushes labels apart, keeping their order, inside [top, bottom]. */
    private fun spread(ys: List<Float>, gap: Float, top: Float, bottom: Float): FloatArray {
        val out = ys.toFloatArray()
        for (i in out.indices) out[i] = max(out[i], if (i == 0) top else out[i - 1] + gap)
        for (i in out.indices.reversed()) out[i] = min(out[i], if (i == out.lastIndex) bottom else out[i + 1] - gap)
        return out
    }

    fun draw(cv: Canvas, all: List<Candle>, p: GamePlan, off: Double) {
        val cs = all.takeLast(BARS); val first = all.size - cs.size
        val last = cs.last().c
        val ready = p.state == PlanState.READY
        val up = p.side > 0
        val liq = PlanMarks.liquidity(Liquidity.build(all), last)
        val gaps = PlanMarks.gaps(all)

        val left = 16f; val right = W - 224f; val top = 150f; val bottom = H - 130f
        val w = (right - left) / (cs.size + FUTURE)
        // SL, TP and the cancel line are always inside the picture; a far liquidity level is listed below instead
        val must = listOf(p.sl, p.tp, p.entry, p.cancelAt, p.zone.lo, p.zone.hi) + cs.map { it.h } + cs.map { it.l }
        var hi = must.max(); var lo = must.min()
        val reach = (hi - lo) * 0.35
        val shown = liq.filter { it.price <= hi + reach && it.price >= lo - reach }
        hi = max(hi, shown.maxOfOrNull { it.price } ?: hi); lo = min(lo, shown.minOfOrNull { it.price } ?: lo)
        val pad = (hi - lo) * 0.06; hi += pad; lo -= pad
        fun y(v: Double) = (top + (hi - v) / (hi - lo) * (bottom - top)).toFloat()
        fun x(i: Int) = left + i * w + w / 2
        fun px(v: Double) = Story.px(v + off)

        val green = Color.parseColor("#2FBF8F"); val red = Color.parseColor("#F0616D"); val white = Color.parseColor("#E6EDF3")
        val gold = Color.parseColor("#F2C14E"); val orange = Color.parseColor("#FF8A3D"); val blue = Color.parseColor("#58A6FF")
        val violet = Color.parseColor("#B794F6"); val grey = Color.parseColor("#8B949E"); val bg = Color.parseColor("#0D1117")
        val fill = Paint(Paint.ANTI_ALIAS_FLAG)
        val line = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.STROKE }
        val text = Paint(Paint.ANTI_ALIAS_FLAG)
        fun put(s: String, tx: Float, ty: Float, size: Float, col: Int, bold: Boolean = false) {
            text.textSize = size; text.color = col; text.isFakeBoldText = bold; cv.drawText(s, tx, ty, text)
        }
        fun width(s: String, size: Float): Float { text.textSize = size; return text.measureText(s) }
        fun hline(v: Double, from: Float, col: Int, sw: Float, dash: Float) {
            line.color = col; line.strokeWidth = sw
            line.pathEffect = if (dash > 0) DashPathEffect(floatArrayOf(dash, dash), 0f) else null
            cv.drawLine(from, y(v), right, y(v), line); line.pathEffect = null
        }
        fun box(x0: Float, a: Double, b: Double, col: String) {
            fill.color = Color.parseColor(col); cv.drawRect(x0, min(y(a), y(b)), right, max(y(a), y(b)), fill)
        }

        cv.drawColor(bg)
        put("${if (up) "BUY" else "SELL"} ทอง H1 · ${if (ready) "เงื่อนไขครบ" else "รอเงื่อนไข"}", left, 60f, 46f, if (up) green else red, true)
        put("RR 1:%.1f · ราคา ${px(last)}".format(p.rr), left, 112f, 34f, white)

        // the plan's zone, then the gaps, then the reward and risk boxes to the right of the last candle
        val zx = max(left, x(all.indexOfFirst { it.t >= p.zone.t } - first) - w / 2)
        box(zx, p.zone.lo, p.zone.hi, if (up) "#2A2FBF8F" else "#2AF0616D")
        for (g in gaps) {
            val gx = max(left, x(all.indexOfFirst { it.t >= g.t } - first) - w / 2)
            box(gx, g.lo, g.hi, "#30B794F6")
            line.color = violet; line.strokeWidth = 1.5f; cv.drawRect(gx, y(g.hi), right, y(g.lo), line)
        }
        val fx = x(cs.size - 1) + w
        box(fx, p.entry, p.tp, "#552FBF8F"); box(fx, p.entry, p.sl, "#60F0616D")

        for (i in cs.indices) {
            val c = cs[i]; fill.color = if (c.c >= c.o) green else red
            cv.drawRect(x(i) - 1f, y(c.h), x(i) + 1f, y(c.l), fill)
            val bt = y(max(c.o, c.c)); val bb = y(min(c.o, c.c))
            cv.drawRect(x(i) - w * 0.36f, bt, x(i) + w * 0.36f, max(bb, bt + 2f), fill)
        }

        for (l in shown) hline(l.price, left, blue, 2f, 4f)
        hline(p.tp, fx, green, 4f, 0f); hline(p.sl, fx, red, 4f, 0f)
        hline(p.entry, left + (fx - left) * 0.55f, gold, 4f, if (ready) 0f else 14f)
        hline(p.cancelAt, left + (fx - left) * 0.55f, orange, 3f, 8f)

        // path of the plan: down/up into the zone, back out, on to the target
        val pts = if (ready) listOf(x(cs.size - 1) to y(last), right - w * 3 to y(p.tp))
            else listOf(x(cs.size - 1) to y(last), x(cs.size + 7) to y(p.entry), x(cs.size + 10) to y(p.entry - p.side * abs(p.entry - p.sl) * 0.35),
                right - w * 3 to y(p.tp))
        val path = Path().apply { moveTo(pts[0].first, pts[0].second); for (q in pts.drop(1)) lineTo(q.first, q.second) }
        line.color = white; line.strokeWidth = 5f; line.pathEffect = DashPathEffect(floatArrayOf(18f, 10f), 0f)
        cv.drawPath(path, line); line.pathEffect = null
        val (ax, ay) = pts[pts.lastIndex - 1]; val (bx, by) = pts.last()
        val ang = atan2((by - ay).toDouble(), (bx - ax).toDouble())
        val head = Path().apply {
            moveTo(bx + 8f * cos(ang).toFloat(), by + 8f * sin(ang).toFloat())
            lineTo(bx - 26f * cos(ang - 0.45).toFloat(), by - 26f * sin(ang - 0.45).toFloat())
            lineTo(bx - 26f * cos(ang + 0.45).toFloat(), by - 26f * sin(ang + 0.45).toFloat()); close()
        }
        fill.color = white; cv.drawPath(head, fill)

        val rr = "RR 1:%.1f".format(p.rr)
        put(rr, right - width(rr, 30f) - 12f, if (up) y(p.entry) - 14f else y(p.entry) + 38f, 30f, white, true)

        // names on the left side (liquidity, gaps, zone), pushed apart
        val names = (shown.map { Tag(y(it.price) - 6f, "LQ ${it.name}", blue, false) } +
            gaps.map { Tag((y(it.hi) + y(it.lo)) / 2 + 9f, "FVG", violet, false) } +
            Tag(if (up) y(p.zone.lo) - 8f else y(p.zone.hi) + 30f, if (up) "โซนดีมาน" else "โซนซัพพลาย", if (up) green else red, false)).sortedBy { it.y }
        val ny = spread(names.map { it.y }, 32f, top + 24f, bottom - 4f)
        for ((i, t) in names.withIndex()) {
            fill.color = Color.parseColor("#C00D1117"); cv.drawRect(left, ny[i] - 26f, left + width(t.s, 27f) + 12f, ny[i] + 6f, fill)
            put(t.s, left + 6f, ny[i], 27f, t.col, true)
        }

        // every price on the right axis: plan prices as filled tags, the others as plain numbers
        val tags = (listOf(Tag(y(p.tp), "TP ${px(p.tp)}", green, true), Tag(y(p.sl), "SL ${px(p.sl)}", red, true),
            Tag(y(p.entry), "เข้า ${px(p.entry)}", gold, true), Tag(y(p.cancelAt), "ยกเลิก ${px(p.cancelAt)}", orange, true),
            Tag(y(last), px(last), white, true)) + shown.map { Tag(y(it.price), px(it.price), blue, false) }).sortedBy { it.y }
        val ty = spread(tags.map { it.y }, 42f, top + 18f, bottom - 18f)
        for ((i, t) in tags.withIndex()) {
            line.color = t.col; line.strokeWidth = 1.5f; cv.drawLine(right, t.y, right + 12f, ty[i], line)
            if (t.filled) { fill.color = t.col; cv.drawRect(right + 12f, ty[i] - 19f, W - 6f, ty[i] + 19f, fill) }
            put(t.s, right + 18f, ty[i] + 10f, 28f, if (t.filled) bg else t.col, true)
        }

        // what the lines mean, in words
        val word = if (up) "ใต้" else "เหนือ"
        put("${if (ready) "เส้นเหลือง = จุดเข้า" else "เส้นประเหลือง = จุดเข้าโดยประมาณ (ยังไม่มีแท่งยืนยัน)"}", left, H - 90f, 29f, gold, true)
        put("แผนยกเลิกถ้า H1 ปิด$word ${px(p.cancelAt)}", left, H - 52f, 29f, orange, true)
        val far = liq.filter { it !in shown }
        put("ลูกศร = ตามแผน ไม่ใช่คำทำนาย" + if (far.isNotEmpty()) " · นอกภาพ: " + far.joinToString { "${it.name} ${px(it.price)}" } else "",
            left, H - 14f, 26f, grey)
    }
}
