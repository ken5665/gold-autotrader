package com.goldbot

import kotlin.math.abs

/** Extra levels drawn on the plan picture. For display only: nothing that decides an entry reads these. */
data class Level(val name: String, val price: Double, val above: Boolean)
data class Gap(val up: Boolean, val lo: Double, val hi: Double, val t: Long)

object PlanMarks {
    private fun short(n: String) = when {
        "PDH" in n -> "PDH"; "PDL" in n -> "PDL"
        n.startsWith("High วันนี้") -> "High วันนี้"; n.startsWith("Low วันนี้") -> "Low วันนี้"
        "เอเชีย" in n || "สัปดาห์" in n -> n
        "Equal" in n -> n.substringBefore(" (")
        else -> n.substringBefore(" (")
    }

    /** Nearest [n] highs above and [n] lows below the price, one name per price. */
    fun liquidity(lq: LiqMap, price: Double, n: Int = 2): List<Level> {
        fun pick(above: Boolean): List<Level> {
            val l = lq.levels().filter { it.third == above && if (above) it.second > price else it.second < price }
                .sortedBy { abs(it.second - price) }
            val out = ArrayList<Level>()
            for (x in l) {
                if (out.none { abs(it.price - x.second) <= lq.atr * 0.15 }) out.add(Level(short(x.first), x.second, above))
                if (out.size == n) break
            }
            return out
        }
        return pick(true) + pick(false)
    }

    /** H1 fair value gaps that price has not yet crossed completely, nearest to the price first. */
    fun gaps(cs: List<Candle>, max: Int = 2, look: Int = 70): List<Gap> {
        if (cs.size < 20) return emptyList()
        val a = ZoneScan.atr(cs); val price = cs.last().c
        val out = ArrayList<Gap>()
        for (k in maxOf(2, cs.size - look) until cs.size) {
            val up = cs[k].l > cs[k - 2].h; val down = cs[k].h < cs[k - 2].l
            if (!up && !down) continue
            val lo = if (up) cs[k - 2].h else cs[k].h; val hi = if (up) cs[k].l else cs[k - 2].l
            if (hi - lo < 0.15 * a) continue                                  // specks only clutter the picture
            if ((k + 1 until cs.size).any { if (up) cs[it].l <= lo else cs[it].h >= hi }) continue
            out.add(Gap(up, lo, hi, cs[k - 1].t))
        }
        return out.sortedBy { minOf(abs(it.lo - price), abs(it.hi - price)) }.take(max)
    }

    fun text(levels: List<Level>, price: Double, off: Double): String {
        fun one(above: Boolean) = levels.filter { it.above == above }.minByOrNull { abs(it.price - price) }
            ?.let { "${Story.px(it.price + off)} (${it.name})" } ?: "ไม่มีข้อมูล"
        return "💧 Liquidity ใกล้สุด\nบน ${one(true)}\nล่าง ${one(false)}"
    }
}
