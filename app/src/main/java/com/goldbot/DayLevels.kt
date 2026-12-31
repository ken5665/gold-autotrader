package com.goldbot

import java.util.Calendar

/*
 * Yesterday's high and low (PDH / PDL) and what closed M30 candles have done to them today.
 * For display and alerts only: nothing that decides an entry, SL, TP, lot or risk reads this file.
 */

enum class LineState(val th: String) { UNTOUCHED("ยังไม่แตะ"), SWEPT("ทะลุแล้วปิดกลับ"), BROKEN("ปิดทะลุ") }

data class DayView(val day: Int, val prevDay: Int, val pdh: Double, val pdl: Double,
                   val yesterday: List<Candle>, val today: List<Candle>, val atr: Double) {
    /** Suggested stop beyond the crowd's stops: SELL above yesterday's high, BUY below yesterday's low. Fixed for the day; drawn only, never sent to an order. */
    val slSell get() = pdh + DayLevels.SL_ATR * atr
    val slBuy get() = pdl - DayLevels.SL_ATR * atr
    /** today's wick has already been past that stop */
    val slSellHit get() = today.any { it.h >= slSell }
    val slBuyHit get() = today.any { it.l <= slBuy }
    val high get() = DayLevels.state(today, pdh, true)
    val low get() = DayLevels.state(today, pdl, false)
}

object DayLevels {
    /** Real gold M30 2012-2022: on days that ran past the line and still ended back inside, 75% of the overshoots were within 2.08 ATR. */
    const val SL_ATR = 2.0

    /** Gold hours only. Friday's session ends on Saturday morning in Thailand; that tail counts as Friday, not as a day of its own. */
    fun bars(cs: List<Candle>): List<Candle> = cs.filter { Story.goldOpen(it.t) }
        .map { if (Session.cal(it.t).get(Calendar.DAY_OF_WEEK) == Calendar.SATURDAY) it.copy(t = it.t - 5 * 3600_000L) else it }

    /** [all] = closed M30 candles from [bars]. The two prices come from Liquidity.build. */
    fun view(all: List<Candle>): DayView? {
        if (all.size < 40) return null
        val lq = Liquidity.build(all)
        if (lq.pdh.isNaN() || lq.pdl.isNaN()) return null
        val day = Session.dayKey(all.last().t)
        val prev = all.last { Session.dayKey(it.t) != day }.let { Session.dayKey(it.t) }
        // ATR as it was when today began, so the suggested stops do not move during the day
        val first = all.indexOfFirst { Session.dayKey(it.t) == day }
        val atr = Liquidity.build(all.subList(0, first + 1)).atr
        return DayView(day, prev, lq.pdh, lq.pdl, all.filter { Session.dayKey(it.t) == prev }, all.filter { Session.dayKey(it.t) == day }, atr)
    }

    /** UNTOUCHED until a wick goes past the line; after that the newest close decides. */
    fun state(today: List<Candle>, level: Double, high: Boolean): LineState = when {
        today.none { if (high) it.h > level else it.l < level } -> LineState.UNTOUCHED
        if (high) today.last().c > level else today.last().c < level -> LineState.BROKEN
        else -> LineState.SWEPT
    }

    fun key(day: Int, high: Boolean, st: LineState) = "$day|${if (high) "H" else "L"}|$st"

    /** Statuses to announce now: touched lines whose current status has not been sent today. */
    fun news(v: DayView, sent: Collection<String>): List<Pair<Boolean, LineState>> =
        listOf(true to v.high, false to v.low).filter { (h, st) -> st != LineState.UNTOUCHED && key(v.day, h, st) !in sent }

    fun date(day: Int) = "%d/%d".format(day % 100, day / 100 % 100)

    fun slText(v: DayView, off: Double): String =
        "🛡️ จุดวาง SL สำหรับคนไม่อยากเป็นเม่า\n" +
            "ถ้า SELL: ${Story.px(v.slSell + off)}${if (v.slSellHit) " (วันนี้โดนไปแล้ว)" else ""}\n" +
            "ถ้า BUY: ${Story.px(v.slBuy + off)}${if (v.slBuyHit) " (วันนี้โดนไปแล้ว)" else ""}"

    const val SL_TESTED = "ระยะเผื่อ 2 ATR: วันที่ทะลุแล้วจบวันกลับเข้าใน SL นี้รอด 73.7% (ถ้าเผื่อแค่ 0.25 ATR รอด 10.1%)\n" +
        "แต่นับทุกวันที่ทะลุเส้น SL นี้ยังโดน 55.5% — SL ไกลขึ้นต้องลด lot"

    /** What entering at once on a touch did on real gold 2012-2022 (stop 2 ATR, out at day end, cost $0.30), by the H1 trend before the touch. */
    fun trendNote(trend: Int): String = when {
        trend < 0 -> "⚠️ เทรนด์ H1 ลง: อย่าเพิ่งซื้อที่เส้นฟ้า\n(อดีต 367 ครั้ง ชนะ 34.6% เฉลี่ย −0.15R)"
        trend > 0 -> "⚠️ เทรนด์ H1 ขึ้น: อย่าเพิ่งขายสวนที่เส้นเหลือง\n(อดีต 401 ครั้ง ชนะ 37.7% เฉลี่ย −0.01R)"
        else -> "⚠️ เทรนด์ H1 ไม่ชัด: แตะเส้นแล้วเข้าทันทีไม่ได้เปรียบ รอก่อน\n(อดีต ซื้อเส้นฟ้า −0.08R · ขายเส้นเหลือง +0.02R)"
    }

    fun text(v: DayView, off: Double): String =
        "🔺 สูงเมื่อวาน ${Story.px(v.pdh + off)} — ${v.high.th}\n🔻 ต่ำเมื่อวาน ${Story.px(v.pdl + off)} — ${v.low.th}\n" +
            "ราคา ${Story.px(v.today.last().c + off)} (แท่ง M30 ปิด ${Story.clock(v.today.last().ct)} น.)"

    // ---------------------------------------------------------------- statistics
    /** Printed by stats() on real gold M30, May 2012 – Mar 2022, cost $0.30. Re-run it before changing any rule above. */
    const val TESTED = "📊 สถิติทองจริง 2,507 วัน (พ.ค. 2012 – มี.ค. 2022)\n" +
        "ไปครบสองฝั่ง 11.2% · ฝั่งเดียว 71.3% · ไม่ไปเลย 17.5%\n" +
        "หลังทะลุแล้วปิดกลับ 1,980 ครั้ง ดูต่อ 4 ชม. หักสเปรด $0.30:\n" +
        "กลับเข้าใน 49.0% · ไปต่อนอกเส้น 43.8% · แทบไม่ขยับ 7.2%\n" +
        "ถ้าเทรดสวนทุกครั้ง เฉลี่ยเสีย $0.44 ต่อออนซ์ — ใช้เป็นสัญญาณเข้าไม่ได้"

    /** Result of one "went through and closed back": [net] = move back away from the line after [AFTER] candles, minus the spread. */
    data class Back(val t: Long, val high: Boolean, val net: Double, val atr: Double)
    data class Stats(val days: Int, val both: Int, val one: Int, val none: Int, val backs: List<Back>)
    const val AFTER = 8                         // 4 hours of M30
    private const val MIN_BARS = 20             // shorter days are holidays or missing data

    fun stats(all: List<Candle>, cost: Double): Stats {
        val starts = all.indices.filter { it == 0 || Session.dayKey(all[it].t) != Session.dayKey(all[it - 1].t) } + all.size
        var both = 0; var one = 0; var none = 0; val backs = ArrayList<Back>()
        for (d in 1 until starts.size - 1) {
            val a = starts[d]; val b = starts[d + 1]
            if (b - a < MIN_BARS || a - starts[d - 1] < MIN_BARS || a < 100) continue
            val lq = Liquidity.build(all.subList(maxOf(0, a - 400), a + 1))
            val today = all.subList(a, b)
            val up = state(today, lq.pdh, true) != LineState.UNTOUCHED; val dn = state(today, lq.pdl, false) != LineState.UNTOUCHED
            if (up && dn) both++ else if (up || dn) one++ else none++
            for (high in listOf(true, false)) {
                val level = if (high) lq.pdh else lq.pdl
                val i = (a until b).firstOrNull { state(all.subList(a, it + 1), level, high) == LineState.SWEPT } ?: continue
                val j = i + AFTER
                if (j >= all.size || all[j].ct - all[i].ct > 8 * 3600_000L) continue        // the weekend came in between
                backs.add(Back(all[i].ct, high, (if (high) all[i].c - all[j].c else all[j].c - all[i].c) - cost, lq.atr))
            }
        }
        return Stats(both + one + none, both, one, none, backs)
    }
}
