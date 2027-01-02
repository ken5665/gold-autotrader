package com.goldbot

import kotlin.math.abs
import kotlin.math.floor
import kotlin.math.max

/*
 * The one game plan and the fixed risk rules (pure logic, closed candles only, no AI, no Android).
 * The same code runs in the app and in the test on old gold prices.
 */

enum class PlanState { WAIT, INSIDE, READY, CANCELLED }

/** Prices are in the candle source's scale. [entry] is the expected entry until READY, then the confirming close. */
data class GamePlan(val side: Int, val zone: SDZone, val entry: Double, val sl: Double, val tp: Double,
                    val born: Long, val state: PlanState, val why: String = "") {
    val cancelAt get() = zone.let { if (side > 0) it.lo else it.hi } - side * 0.1 * atr
    var atr: Double = 0.0
    val rr get() = abs(tp - entry) / abs(entry - sl)
}

data class Draft(val plan: GamePlan?, val why: String)

object Planner {
    /** These rules on real gold, May 2012 – Dec 2026, cost $0.30 (about 8 a year). Re-run before changing them. */
    const val TESTED = "📉 ผลย้อนหลังของแผนแบบนี้: 118 ไม้ (2012–2026) ชนะ 30.5% เฉลี่ย −0.11R · ใช้ฝึกในเดโม"

    const val MIN_RR = 1.5
    const val MIN_SL = 6.0
    const val LIFE = 48 * 3600_000L
    private const val REACH = 12.0

    fun trend(cs: List<Candle>) = if (cs.size < 60) 0 else Structure.trend(cs, Structure.swings(cs))
    fun word(t: Int) = when { t > 0 -> "ขึ้น"; t < 0 -> "ลง"; else -> "ไม่ชัด" }

    /** SL behind the zone, never closer than MIN_SL (the bot's minimum stop). */
    private fun stopFor(side: Int, z: SDZone, entry: Double, a: Double): Double {
        val behind = (if (side > 0) z.lo else z.hi) - side * 0.2 * a
        return entry - side * max(side * (entry - behind), MIN_SL)
    }

    fun draft(h1: List<Candle>, m15: List<Candle>, used: Set<Long> = emptySet()): Draft {
        if (h1.size < 100 || m15.size < 100) return Draft(null, "ข้อมูลราคายังไม่พอ")
        val th = trend(h1); val tm = trend(m15)
        if (th == 0 || th != tm) return Draft(null, "เทรนด์ H1 ${word(th)} · M15 ${word(tm)} ยังไม่ไปทางเดียวกัน")
        val a = ZoneScan.atr(h1); val c = h1.last().c
        val zs = ZoneScan.zones(h1, "1h")
        val mine = zs.filter { it.demand == (th > 0) && it.t !in used }
            .filter { if (th > 0) it.lo <= c && c - it.hi <= REACH * a else it.hi >= c && it.lo - c <= REACH * a }
            .let { l -> if (th > 0) l.maxByOrNull { it.hi } else l.minByOrNull { it.lo } }
            ?: return Draft(null, "ยังไม่มีโซน${if (th > 0) "ดีมาน" else "ซัพพลาย"}ให้รอ")
        val near = if (th > 0) mine.hi else mine.lo
        val opp = zs.filter { it.demand != (th > 0) && (if (th > 0) it.lo > max(near, c) else it.hi < minOf(near, c)) }
            .let { l -> if (th > 0) l.minByOrNull { it.lo } else l.maxByOrNull { it.hi } }
            ?: return Draft(null, "ยังไม่มีโซนฝั่งตรงข้ามให้ตั้ง TP")
        val p = GamePlan(th, mine, near, stopFor(th, mine, near, a), if (th > 0) opp.lo else opp.hi, h1.last().ct, PlanState.WAIT).also { it.atr = a }
        if (p.rr < MIN_RR) return Draft(null, "กำไรที่เหลือถึงโซนตรงข้ามไม่คุ้ม (RR 1:%.1f)".format(p.rr))
        return Draft(p, "")
    }

    /**
     * Call once per newly closed H1 candle. H1 and M15 trends are required when the plan is made, not at the trigger:
     * the pullback into the zone itself bends both, and demanding them again left 6 completed plans in 10 years of gold.
     */
    fun step(p: GamePlan, h1: List<Candle>): GamePlan {
        val b = h1.last(); val prev = h1[h1.size - 2]
        fun to(s: PlanState, why: String = "", entry: Double = p.entry, sl: Double = p.sl) =
            p.copy(state = s, why = why, entry = entry, sl = sl).also { it.atr = p.atr }
        if (p.side * (b.c - p.cancelAt) < 0) return to(PlanState.CANCELLED, "H1 ปิดทะลุโซน")
        if (b.ct - p.born > LIFE) return to(PlanState.CANCELLED, "รอเกิน 48 ชม.")
        if (ZonePlans.confirmed(prev, b, p.zone)) {
            val ready = to(PlanState.READY, entry = b.c, sl = stopFor(p.side, p.zone, b.c, p.atr))
            return if (p.side * (p.tp - b.c) > 0 && ready.rr >= MIN_RR) ready else to(PlanState.CANCELLED, "แท่งยืนยันปิดไกลเกิน กำไรไม่คุ้มความเสี่ยง")
        }
        if (b.l <= p.zone.hi && b.h >= p.zone.lo) return to(PlanState.INSIDE)
        if (p.side * ((if (p.side > 0) b.h else b.l) - p.tp) >= 0) return to(PlanState.CANCELLED, "ราคาไปถึงเป้าโดยไม่ย้อนมาที่โซน")
        return to(PlanState.WAIT)
    }

    fun text(p: GamePlan, off: Double): String {
        fun px(v: Double) = Story.px(v + off)
        val up = p.side > 0
        return "${if (up) "🟢 BUY" else "🔴 SELL"} · เทรนด์ตอนตั้งแผน H1+M15 ${word(p.side)}\n" +
            "รอโซน ${px(p.zone.lo)}–${px(p.zone.hi)}\n" +
            "เข้าเมื่อ: H1 ปิด${if (up) "เขียวเหนือ" else "แดงใต้"} ${px(if (up) p.zone.hi else p.zone.lo)} และเลย${if (up) "ไฮ" else "โลว์"}แท่งก่อน\n" +
            "SL ${px(p.sl)} · TP ${px(p.tp)} (RR 1:%.1f)\n".format(p.rr) +
            "ยกเลิกถ้า H1 ปิด${if (up) "ใต้" else "เหนือ"} ${px(p.cancelAt)}"
    }
}

/** The veto. Constants here; nothing (AI, lab, chat command) changes them. */
object RiskRules {
    const val MAX_TRADES_DAY = 3

    /** Lot from risk % and stop distance, floored to 0.01. No minimum-lot exception: if 0.01 risks more than the %, do not enter. */
    fun lot(balance: Double, riskPct: Double, slDist: Double, contract: Double): Pair<Double, String?> {
        if (slDist <= 0 || contract <= 0) return 0.0 to "SL ผิดปกติ"
        val lot = floor(balance * riskPct / 100 / (slDist * contract) / 0.01 + 1e-9) * 0.01
        if (lot >= 0.01) return lot to null
        val loss = 0.01 * slDist * contract
        return 0.0 to "lot 0.01 เสีย ~$%.2f เกิน %.1f%% ของพอร์ต $%.0f (ต้องมีอย่างน้อย $%.0f)".format(loss, riskPct, balance, loss * 100 / riskPct)
    }

    fun inNewsWindow(now: Long, releases: List<Long>, beforeMin: Int, afterMin: Int) =
        releases.any { now >= it - beforeMin * 60_000L && now <= it + afterMin * 60_000L }

    data class In(val demo: Boolean, val session: Boolean, val news: String?, val breaker: String?,
                  val tradesToday: Int, val opposite: Boolean, val lotErr: String?)

    /** Every reason not to enter; empty = allowed. */
    fun veto(x: In): List<String> = listOfNotNull(
        if (!x.demo) "ไม่ใช่บัญชีเดโม (โหมดแผนใช้เงินจริงไม่ได้)" else null,
        if (!x.session) "นอกเวลาเทรด 08:00–00:00" else null,
        x.news, x.breaker,
        if (x.tradesToday >= MAX_TRADES_DAY) "ครบ $MAX_TRADES_DAY ไม้ของวันนี้แล้ว" else null,
        if (x.opposite) "มีไม้ฝั่งตรงข้ามใน 6 ชม." else null,
        x.lotErr)
}

/** One plan or order signal, kept whether or not it was entered. [r] is the paper result. */
data class PlanRec(val id: Int, val t: Long, val side: Int, val entry: Double, val sl: Double, val tp: Double,
                   val src: String, val decision: String, val reason: String, val r: Double? = null)

object Paper {
    const val MAX_BARS = 288                 // 3 days of M15

    /** Stop first when a candle touches both. null = not finished yet. [cost] in price units. */
    fun outcome(side: Int, entry: Double, sl: Double, tp: Double, after: List<Candle>, cost: Double): Double? {
        val risk = abs(entry - sl); if (risk <= 0) return null
        for ((i, b) in after.withIndex()) {
            if (side * ((if (side > 0) b.l else b.h) - sl) <= 0) return (-risk - cost) / risk
            if (side * ((if (side > 0) b.h else b.l) - tp) >= 0) return (abs(tp - entry) - cost) / risk
            if (i + 1 >= MAX_BARS) return (side * (b.c - entry) - cost) / risk
        }
        return null
    }

    fun maxDD(rs: List<Double>): Double { var cum = 0.0; var peak = 0.0; var dd = 0.0; for (v in rs) { cum += v; peak = max(peak, cum); dd = max(dd, peak - cum) }; return dd }

    fun summary(recs: List<PlanRec>, title: String): String {
        if (recs.isEmpty()) return "$title\nยังไม่มีแผน"
        fun line(name: String, l: List<PlanRec>): String {
            val rs = l.sortedBy { it.t }.mapNotNull { it.r }
            return "$name ${l.size}" + if (rs.isEmpty()) "" else " · เฉลี่ย %+.2fR · DD %.1fR (จบแล้ว %d)".format(rs.average(), maxDD(rs), rs.size)
        }
        val entered = recs.filter { it.decision == "opened" }
        val trade = recs.filter { it.entry > 0 }
        return "$title\nแผน/สัญญาณทั้งหมด ${recs.size}\n" + line("ได้เข้า", entered) + "\n" + line("ไม่ได้เข้า", trade - entered.toSet()) +
            "\n(R = ผลบนกระดาษ หักสเปรดแล้ว)"
    }
}
