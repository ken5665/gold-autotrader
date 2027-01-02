package com.goldbot

import kotlin.math.abs
import kotlin.math.sqrt

/*
 * The bots' meeting (pure logic). Every sentence is a template filled with numbers from code: no AI, nothing invented.
 * Display only: a meeting never changes an entry rule, SL, TP, lot or the risk veto, and it cannot open an order.
 */

enum class Bot(val icon: String, val th: String) {
    TREND("📈", "สายเทรนด์"), ZONE("🧱", "สายโซน"), LINE("💧", "สายเส้นเมื่อวาน");
}

/** One analyst's opinion: [side] 1 buy, -1 sell, 0 no view. */
data class Voice(val bot: Bot, val side: Int, val text: String)

/** A noted opinion and, once [Crew.HOLD] has passed, its result after the spread in ATR units. */
data class Note(val t: Long, val bot: Bot, val side: Int, val price: Double, val atr: Double, val r: Double? = null)

data class Record(val n: Int, val win: Double, val avg: Double, val se: Double) {
    /** Judged only after [Crew.MIN_N] results: a losing bot keeps half a voice. */
    val weight get() = if (n >= Crew.MIN_N && avg < 0) 0.5 else 1.0
    val rank get() = when { n < Crew.MIN_N -> "ยังวัดไม่พอ ($n/${Crew.MIN_N})"; avg < 0 -> "⬇️ ลดเสียง"; avg > se -> "⭐ หัวกะทิ"; else -> "ผ่านเกณฑ์" }
}

object Crew {
    const val HOLD = 4 * 3600_000L
    const val MIN_N = 30
    private fun word(s: Int) = if (s > 0) "BUY" else "SELL"

    fun trend(h1: List<Candle>, m15: List<Candle>): Voice {
        val a = Planner.trend(h1); val b = Planner.trend(m15)
        return Voice(Bot.TREND, if (a == b) a else 0, "H1 ${Planner.word(a)} · M15 ${Planner.word(b)}" + if (a == b && a != 0) " → มอง ${word(a)}" else " → ยังไม่เลือกข้าง")
    }

    fun zone(h1: List<Candle>, off: Double): Voice {
        val a = ZoneScan.atr(h1); val c = h1.last().c; val zs = ZoneScan.zones(h1, "1h")
        fun gap(z: SDZone) = if (c > z.hi) c - z.hi else if (c < z.lo) z.lo - c else 0.0
        val z = zs.minByOrNull { gap(it) } ?: return Voice(Bot.ZONE, 0, "ไม่มีโซน H1 ใกล้ราคา")
        val name = "โซน${if (z.demand) "ดีมาน" else "ซัพพลาย"} ${Story.px(z.lo + off)}–${Story.px(z.hi + off)}"
        if (gap(z) > 0.5 * a) return Voice(Bot.ZONE, 0, "ใกล้สุด$name ห่าง $%.1f → รอให้ถึงก่อน".format(gap(z)))
        val s = if (z.demand) 1 else -1
        return Voice(Bot.ZONE, s, "ราคาอยู่ที่$name → มอง ${word(s)}")
    }

    fun line(v: DayView?): Voice {
        if (v == null) return Voice(Bot.LINE, 0, "ไม่มีข้อมูลเมื่อวาน")
        fun one(st: LineState, high: Boolean) = when (st) {
            LineState.UNTOUCHED -> 0
            LineState.BROKEN -> if (high) 1 else -1
            LineState.SWEPT -> if (high) -1 else 1
        }
        val s = one(v.high, true) + one(v.low, false)
        val side = s.coerceIn(-1, 1)
        return Voice(Bot.LINE, side, "เส้นบน${v.high.th} · เส้นล่าง${v.low.th}" + if (side != 0) " → มอง ${word(side)}" else " → ไม่เลือกข้าง")
    }

    /** Result of an opinion: the move its way until [HOLD] later, minus the spread, in ATR. null = not finished (or no candle there). */
    fun result(n: Note, m15: List<Candle>, cost: Double): Double? {
        val b = m15.firstOrNull { it.ct >= n.t + HOLD } ?: return null
        if (b.ct > n.t + 2 * HOLD || n.atr <= 0) return null          // the market closed in between
        return (n.side * (b.c - n.price) - cost) / n.atr
    }

    fun record(rs: List<Double>): Record {
        if (rs.isEmpty()) return Record(0, 0.0, 0.0, 0.0)
        val m = rs.average()
        return Record(rs.size, rs.count { it > 0 } * 100.0 / rs.size, m, sqrt(rs.sumOf { (it - m) * (it - m) } / rs.size / rs.size))
    }
}

/** A signal that already has its card on screen. */
data class Ask(val side: Int, val entry: Double, val sl: Double, val tp: Double, val src: String)

data class MeetIn(val now: Long, val h1: List<Candle>, val m15: List<Candle>, val day: DayView?, val off: Double,
                  val plan: GamePlan?, val draft: Draft, val ask: Ask?, val news: String, val veto: List<String>,
                  val records: Map<Bot, Record>)

object Meeting {
    /** Crew.result() of each bot on real gold, May 2012 – Dec 2026: 08/12/16/20 h Thai time, held 4 h, cost $0.30. Re-run before changing a bot. */
    val PAST = mapOf(Bot.TREND to "2,606 ครั้ง ถูก 47.5% เฉลี่ย 0.00 ATR แค่เท่าทุน", Bot.ZONE to "2,723 ครั้ง ถูก 48.7% เฉลี่ย −0.11 ATR ขาดทุน",
        Bot.LINE to "8,344 ครั้ง ถูก 48.1% เฉลี่ย −0.05 ATR ขาดทุน")
    const val FOOT = "👉 เรียกประชุมใหม่: /meet"

    fun voices(x: MeetIn) = listOf(Crew.trend(x.h1, x.m15), Crew.zone(x.h1, x.off), Crew.line(x.day))

    /** Votes weighted by each bot's own record: (buy, sell). */
    fun tally(vs: List<Voice>, rec: Map<Bot, Record>): Pair<Double, Double> {
        fun sum(s: Int) = vs.filter { it.side == s }.sumOf { rec[it.bot]?.weight ?: 1.0 }
        return sum(1) to sum(-1)
    }

    /** The side under discussion: the order or plan on the table, otherwise the side with more votes. */
    fun side(x: MeetIn, vs: List<Voice>): Int = x.ask?.side ?: x.plan?.side ?: x.draft.plan?.side
        ?: tally(vs, x.records).let { (b, s) -> if (b > s) 1 else if (s > b) -1 else 0 }

    /** The critic: real reasons against [s], the heaviest first. */
    fun against(x: MeetIn, vs: List<Voice>, s: Int): List<String> {
        if (s == 0) return listOf("ไม่มีฝั่งไหนชนะ ใครเข้าตอนนี้คือเดา")
        val out = ArrayList<String>(); val c = x.h1.last().c; val a = ZoneScan.atr(x.h1); val th = Planner.trend(x.h1)
        if (th == -s) out.add("สวนเทรนด์ H1 (${Planner.word(th)})")
        x.day?.let { d ->
            if (s > 0 && th < 0 && d.low != LineState.UNTOUCHED) out.add("ซื้อที่เส้นฟ้าตอนเทรนด์ลง อดีต 544 ครั้ง เฉลี่ย −0.10R")
            val wall = if (s > 0) d.pdh - c else c - d.pdl
            if (wall > 0 && wall < a) out.add("ห่างเส้น${if (s > 0) "เหลือง" else "ฟ้า"} ${Story.px((if (s > 0) d.pdh else d.pdl) + x.off)} แค่ $%.1f กำไรอาจติดตรงนั้น".format(wall))
        }
        vs.filter { it.side == -s }.forEach { out.add("${it.bot.th}มองอีกฝั่ง") }
        vs.firstOrNull { it.side == s }?.let { out.add("${it.bot.th}เองในอดีต ${PAST[it.bot]}") }
        if (out.isEmpty()) out.add("ไม่มีบอทตัวไหนหนุนฝั่งนี้เลย")
        return out.take(2)
    }

    private fun answer(x: MeetIn, vs: List<Voice>, s: Int): String {
        val lead = vs.firstOrNull { it.side == s && s != 0 }?.bot
        val who = lead?.let { "${it.icon} ${it.th}" } ?: "📒 คนจดบันทึก"
        return "$who ตอบ: " + when {
            x.ask != null -> "กฎเข้าครบแล้ว แต่ข้อค้านมีน้ำหนัก ให้คนกดตัดสิน"
            x.plan != null || x.draft.plan != null -> "รับข้อค้าน ไม่เข้าก่อนแท่ง H1 ยืนยัน"
            else -> "รับข้อค้าน เงื่อนไขยังไม่ครบ ไม่ฝืน"
        }
    }

    /** Every meeting ends here: the plan that passes the fixed rules, or what to wait for when none does. */
    fun ending(x: MeetIn, vs: List<Voice>): String {
        val (b, s) = tally(vs, x.records)
        fun lean(side: Int) = if (side > 0) b - s else s - b
        x.ask?.let { q ->
            val l = lean(q.side); val hard = Planner.trend(x.h1) == -q.side
            return "${if (q.side > 0) "🟢 BUY" else "🔴 SELL"} ${Story.px(q.entry + x.off)} · SL ${Story.px(q.sl + x.off)} · TP ${Story.px(q.tp + x.off)}\n" +
                (if (l < 0 || hard) "ที่ประชุมค้าน: แนะให้กด ❌" else if (l > 0) "ที่ประชุมหนุน: ยึด SL/TP ตามการ์ด" else "เสียงก้ำกึ่ง: ไม่มั่นใจให้กด ❌")
        }
        val p = x.plan ?: x.draft.plan
        if (p != null) return (if (x.plan == null) "📝 ร่างแผน รอแท่ง H1 ปิดก่อนเริ่มใช้\n" else if (p.state == PlanState.INSIDE) "👀 ราคาอยู่ในโซน รอแท่งยืนยัน\n" else "") +
            Planner.text(p, x.off) + "\n" + Planner.TESTED + if (lean(p.side) < 0) "\n⚠️ เสียงส่วนใหญ่ค้านแผนนี้ ระวังเป็นพิเศษ" else ""
        val sb = StringBuilder("⏳ ยังไม่มีแผน รอก่อน\nเพราะ: ${x.draft.why.ifEmpty { "เงื่อนไขไม่ครบ" }}\nระหว่างรอ:\n• ไม่เปิดไม้ใหม่")
        x.day?.let { sb.append("\n• จับตา ${Story.px(it.pdh + x.off)} (เหลือง) และ ${Story.px(it.pdl + x.off)} (ฟ้า)") }
        val a = Planner.trend(x.h1); val m = Planner.trend(x.m15)
        sb.append("\n• วางแผนใหม่เมื่อ " + if (a == 0 || a != m) "H1 กับ M15 ไปทางเดียวกัน" else "มีโซนที่ให้กำไรอย่างน้อย %.1f เท่าของ SL".format(Planner.MIN_RR))
        return sb.toString()
    }

    fun text(x: MeetIn, title: String = "ประชุมบอท"): String {
        val vs = voices(x); val s = side(x, vs); val (b, sl) = tally(vs, x.records)
        fun n(v: Double) = if (v % 1.0 == 0.0) "%.0f".format(v) else "%.1f".format(v)
        return "🏛️ $title ${Story.clock(x.now)} น. · ราคา ${Story.px(x.h1.last().c + x.off)}\n\n" +
            vs.joinToString("\n") { "${it.bot.icon} ${it.bot.th}: ${it.text}" } +
            "\n📰 สายข่าว: ${x.news}" +
            "\n😈 จอมค้าน: " + against(x, vs, s).joinToString(" · ") +
            "\n" + answer(x, vs, s) +
            "\n🛡️ ผู้คุมพอร์ต: " + (if (x.veto.isEmpty()) "กฎความเสี่ยงผ่าน" else "❌ ไม่เข้า — " + x.veto.joinToString(" · ")) +
            "\n🗳️ BUY ${n(b)} · SELL ${n(sl)} · งด ${vs.count { it.side == 0 }}" +
            "\n\n🎯 สรุปแผน\n" + ending(x, vs) + "\n\n" + FOOT
    }

    /** The evening meeting. [notes] = opinions that got their result today, [plans] = today's plans and cards. */
    fun review(x: MeetIn, notes: List<Note>, plans: List<PlanRec>): String {
        val sb = StringBuilder("🌙 ประชุมสรุปวัน ${DayLevels.date(Session.dayKey(x.now))}\n")
        val done = notes.filter { it.r != null }
        fun one(n: Note) = "${Story.clock(n.t)} ${n.bot.icon}${n.bot.th}มอง ${if (n.side > 0) "BUY" else "SELL"} (%+.1f ATR)".format(n.r)
        val good = done.filter { it.r!! > 0 }.sortedByDescending { it.r }; val bad = done.filter { it.r!! <= 0 }.sortedBy { it.r }
        sb.append("\n✅ จุดที่ลงตัว\n").append(if (good.isEmpty()) "• ไม่มี" else good.take(2).joinToString("\n") { "• ${one(it)}" })
        sb.append("\n❌ จุดที่พลาด\n").append(if (bad.isEmpty()) "• ไม่มี" else bad.take(2).joinToString("\n") { "• ${one(it)}" })
        if (done.isEmpty()) sb.append("\n(วันนี้ยังไม่มีความเห็นที่ครบ 4 ชม. ให้วัด)")
        val cards = plans.filter { it.entry > 0 }; val out = cards.filter { it.decision != "opened" }
        sb.append("\n\n📒 คนจดบันทึก: การ์ด ${cards.size} · ได้เข้า ${cards.size - out.size}")
        val saved = out.count { (it.r ?: 0.0) < 0 }; val missed = out.count { (it.r ?: 0.0) > 0 }
        if (saved + missed > 0) sb.append("\nไม้ที่ไม่ได้เข้า: รอดขาดทุน $saved · พลาดกำไร $missed")
        sb.append("\n\n🏅 คะแนนสะสมจากผลจริง\n").append(Bot.values().sortedByDescending { x.records[it]?.takeIf { r -> r.n > 0 }?.avg ?: -99.0 }.joinToString("\n") { b ->
            val r = x.records[b] ?: Record(0, 0.0, 0.0, 0.0)
            "${b.icon} ${b.th}: " + (if (r.n == 0) "" else "เฉลี่ย %+.2f ATR (ถูก %.0f%%) · ".format(r.avg, r.win)) + r.rank })
        return sb.append("\n\n🎯 แผนวันทำการถัดไป\n").append(ending(x, voices(x))).append("\n\n").append(FOOT).toString()
    }
}
