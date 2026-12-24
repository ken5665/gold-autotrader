package com.goldbot

import java.util.Calendar
import java.util.TimeZone
import kotlin.math.abs
import kotlin.math.max
import kotlin.math.min
import kotlin.math.sqrt

/**
 * Chart story (pure logic, no Android): finds "tested the old high, could not pass, got slapped down" (and its mirror at
 * an old low) on H1, counts what gold did in the next 4 hours every time the SAME rule fired before, and explains it in
 * plain Thai. Live detection and history use the same scan(), and the reveal after 4 hours uses the same outcome().
 * Information only: nothing here opens or changes a trade.
 */
data class StoryHit(
    val i: Int,             // index of the rejection candle
    val dir: Int,           // −1 failed at an old high, +1 failed at an old low
    val level: Double,      // the old high/low
    val levelAt: Int,       // index of the old high/low
    val extreme: Double,    // furthest price of the failed test
    val atr: Double,        // average true range of the 14 candles before
    val withTrend: Boolean  // dir agrees with EMA50 vs EMA200
)

/** move: +1 went the way of the pattern by 1 ATR first, −1 went against it by 1 ATR first, 0 neither within the horizon. */
data class StoryOut(val move: Int, val r: Double, val usd: Double)

data class StoryStat(val n: Int, val good: Int, val bad: Int, val flat: Int, val avgR: Double, val se: Double,
                     val oldR: Double, val newR: Double, val basePct: Double, val sameTrend: Boolean) {
    val goodPct get() = if (n > 0) good * 100.0 / n else 0.0
}

enum class StoryLight(val icon: String, val th: String) { GREEN("🟢", "น่าสนใจ"), YELLOW("🟡", "รอก่อน"), RED("🔴", "อย่ายุ่ง") }

object Story {
    const val HORIZON = 4        // H1 candles, the same 4 hours as the reveal
    const val MIN_N = 30         // fewer past cases than this: say so and claim nothing
    const val GREEN_N = 60
    private const val WARM = 200
    private const val LOOK = 120 // the old high/low is at most 120 candles back
    private const val GAP = 8    // … and at least 8 candles back

    /** Gold trades Sunday ~23:00 to Friday ~21:00 UTC; PAXG also prints weekend candles, which are not gold. */
    fun goldOpen(t: Long): Boolean {
        val c = Calendar.getInstance(TimeZone.getTimeZone("UTC")).apply { timeInMillis = t }
        val h = c.get(Calendar.HOUR_OF_DAY)
        return when (c.get(Calendar.DAY_OF_WEEK)) { Calendar.SATURDAY -> false; Calendar.FRIDAY -> h < 21; Calendar.SUNDAY -> h >= 23; else -> true }
    }

    /** ATR of the 14 candles before each index. */
    private fun atrs(cs: List<Candle>): DoubleArray {
        val tr = Ind.tr(cs); val out = DoubleArray(cs.size) { Double.NaN }
        var s = 0.0
        for (i in cs.indices) { if (i >= 14) out[i] = (s / 14).coerceAtLeast(1e-9); s += tr[i]; if (i >= 14) s -= tr[i - 14] }
        return out
    }

    private fun trendUp(cs: List<Candle>): BooleanArray {
        val c = DoubleArray(cs.size) { cs[it].c }
        val f = Ind.ema(c, 50); val s = Ind.ema(c, 200)
        return BooleanArray(cs.size) { f[it] > s[it] }
    }

    /** Every time the rule fired. Only candles up to i are used for a hit at i. */
    fun scan(cs: List<Candle>): List<StoryHit> {
        if (cs.size <= WARM + GAP) return emptyList()
        val atr = atrs(cs); val up = trendUp(cs); val out = ArrayList<StoryHit>()
        for (dir in intArrayOf(-1, 1)) {
            // mirrored prices for dir = +1, so both sides run through one rule
            val sg = -dir.toDouble()
            val hi = DoubleArray(cs.size) { if (dir < 0) cs[it].h else -cs[it].l }
            val lo = DoubleArray(cs.size) { if (dir < 0) cs[it].l else -cs[it].h }
            val op = DoubleArray(cs.size) { sg * cs[it].o }; val cl = DoubleArray(cs.size) { sg * cs[it].c }
            val swing = BooleanArray(cs.size) { s -> s >= 3 && s + 3 < cs.size && (1..3).all { hi[s - it] < hi[s] && hi[s + it] <= hi[s] } }
            var last = -1000
            for (i in WARM until cs.size) {
                val a = atr[i]
                if (i - last <= HORIZON) continue                                        // one story per move
                if (cl[i] >= op[i] || cl[i] >= lo[i - 1]) continue                       // slapped down: closes under the previous low
                val top = max(hi[i], max(hi[i - 1], hi[i - 2]))                          // the test happened in the last 3 candles
                var best = -1; var maxHi = hi[i - 3]; var minLo = lo[i - 3]
                for (s in i - 4 downTo max(3, i - LOOK)) {
                    if (i - s >= GAP && swing[s] && hi[s] >= maxHi) {
                        val near = top >= hi[s] - 0.25 * a && top <= hi[s] + 0.75 * a    // reached it, at most a small poke through
                        val failed = cl[i] <= hi[s] - 0.5 * a && cl[i - 1] <= hi[s] + 0.1 * a && cl[i - 2] <= hi[s] + 0.1 * a
                        if (near && failed && hi[s] - minLo >= 1.5 * a) { best = s; break }  // it had really moved away in between
                    }
                    maxHi = max(maxHi, hi[s]); minLo = min(minLo, lo[s])
                }
                if (best < 0) continue
                last = i
                out.add(StoryHit(i, dir, sg * hi[best], best, sg * top, a, up[i] == (dir > 0)))
            }
        }
        return out.sortedBy { it.i }
    }

    /** What happened in the next [HORIZON] candles; null while they are not all there. A candle touching both sides counts against. */
    fun outcome(cs: List<Candle>, i: Int, dir: Int, atr: Double, cost: Double = 0.0): StoryOut? {
        if (i < 0 || i + HORIZON >= cs.size) return null
        val e = cs[i].c
        for (j in i + 1..i + HORIZON) {
            val fav = if (dir > 0) cs[j].h - e else e - cs[j].l
            val adv = if (dir > 0) e - cs[j].l else cs[j].h - e
            if (adv >= atr) return StoryOut(-1, -1.0 - cost / atr, -atr)
            if (fav >= atr) return StoryOut(1, 1.0 - cost / atr, atr)
        }
        val m = (cs[i + HORIZON].c - e) * dir
        return StoryOut(0, (m - cost) / atr, m)
    }

    /** History of one direction: the same-trend cases when there are enough of them, otherwise all of them. */
    fun stat(cs: List<Candle>, hits: List<StoryHit>, dir: Int, withTrend: Boolean, cost: Double): StoryStat {
        fun done(l: List<StoryHit>) = l.filter { it.dir == dir }.mapNotNull { h -> outcome(cs, h.i, dir, h.atr, cost * cs[h.i].c / cs.last().c) }   // today's spread, scaled to the price back then
        val same = done(hits.filter { it.withTrend == withTrend })
        val useSame = same.size >= MIN_N
        val o = if (useSame) same else done(hits)
        // how often gold does this at ANY hour — the number the pattern has to beat
        val atr = atrs(cs); val up = trendUp(cs); var bn = 0; var bg = 0
        for (i in WARM until cs.size - HORIZON) {
            if (useSame && (up[i] == (dir > 0)) != withTrend) continue
            bn++; if (outcome(cs, i, dir, atr[i])!!.move > 0) bg++
        }
        val n = o.size; val avg = if (n > 0) o.sumOf { it.r } / n else 0.0
        val sd = if (n > 1) sqrt(o.sumOf { (it.r - avg) * (it.r - avg) } / (n - 1)) else 0.0
        fun m(l: List<StoryOut>) = if (l.isEmpty()) 0.0 else l.sumOf { it.r } / l.size
        return StoryStat(n, o.count { it.move > 0 }, o.count { it.move < 0 }, o.count { it.move == 0 }, avg, if (n > 0) sd / sqrt(n.toDouble()) else 0.0,
            m(o.take(n / 2)), m(o.drop(n / 2)), if (bn > 0) bg * 100.0 / bn else 0.0, useSame)
    }

    /**
     * Green only when the past was clearly good after the spread: enough cases, average above zero by 2 standard errors,
     * positive in the older AND the newer half, and better than any random hour. Red = clearly losing, or big news is close.
     */
    fun light(s: StoryStat, newsSoon: Boolean): StoryLight = when {
        newsSoon -> StoryLight.RED
        s.n < MIN_N -> StoryLight.YELLOW
        s.avgR + 2 * s.se < 0 -> StoryLight.RED
        s.n >= GREEN_N && s.avgR - 2 * s.se > 0 && s.oldR > 0 && s.newR > 0 && s.goodPct > s.basePct -> StoryLight.GREEN
        else -> StoryLight.YELLOW
    }

    private val MON = listOf("ม.ค.", "ก.พ.", "มี.ค.", "เม.ย.", "พ.ค.", "มิ.ย.", "ก.ค.", "ส.ค.", "ก.ย.", "ต.ค.", "พ.ย.", "ธ.ค.")
    fun day(t: Long): String { val c = Session.cal(t); return "${c.get(Calendar.DAY_OF_MONTH)} ${MON[c.get(Calendar.MONTH)]}" }
    fun clock(t: Long): String { val c = Session.cal(t); return "%02d:%02d".format(c.get(Calendar.HOUR_OF_DAY), c.get(Calendar.MINUTE)) }
    fun px(v: Double) = "%,.2f".format(v)

    /** The price that proves the reading wrong. */
    fun wrongAt(h: StoryHit) = if (h.dir < 0) max(h.level, h.extreme) else min(h.level, h.extreme)

    fun meaning(h: StoryHit, off: Double, levelT: Long): String =
        if (h.dir < 0) "ราคาขึ้นไปชนยอดเก่า ${px(h.level + off)} (${day(levelT)}) แล้วไม่ผ่าน โดนขายตบลงมา\n👉 แปลว่า: คนซื้อเริ่มดันไม่ไหว"
        else "ราคาลงไปชนก้นเก่า ${px(h.level + off)} (${day(levelT)}) แล้วไม่หลุด มีคนซื้อดันกลับขึ้นมา\n👉 แปลว่า: คนขายเริ่มกดไม่ลง"

    fun statText(dir: Int, atr: Double, s: StoryStat): String {
        if (s.n < MIN_N) return "📚 อดีตเจอแบบนี้แค่ ${s.n} ครั้ง — ข้อมูลน้อย เชื่อไม่ได้"
        val go = if (dir < 0) "🔴 ลงต่อ" else "🟢 ขึ้นต่อ"; val back = if (dir < 0) "🟢 เด้งขึ้น" else "🔴 กลับลง"
        fun p(k: Int) = "%.0f%%".format(k * 100.0 / s.n)
        val diff = s.goodPct - s.basePct
        return "📚 อดีตเจอแบบนี้ ${"%,d".format(s.n)} ครั้ง ใน $HORIZON ชม.ถัดมา\n" +
            "$go ${"%,d".format(s.good)} ครั้ง (${p(s.good)})\n$back ${"%,d".format(s.bad)} ครั้ง (${p(s.bad)})\n⚪ ไม่ไปไหน ${"%,d".format(s.flat)} ครั้ง (${p(s.flat)})\n" +
            "เทียบกับชั่วโมงทั่วไป: %.0f%% → %s\n".format(s.basePct, when { diff >= 5 -> "ดีกว่าปกติ"; diff >= 2 -> "ดีกว่าปกตินิดเดียว"; diff > -2 -> "แทบไม่ต่างจากปกติ"; else -> "แย่กว่าปกติ" }) +
            "(นับเมื่อวิ่งเกิน %.1f ดอลลาร์)".format(atr)
    }

    fun advice(l: StoryLight, s: StoryStat, newsSoon: Boolean): String = when {
        newsSoon -> "ข่าวแรงใกล้ออก สถิติใช้ไม่ได้ช่วงนี้ อยู่เฉย ๆ ดีกว่า"
        s.n < MIN_N -> "ดูไว้เป็นความรู้ อย่าเพิ่งใช้ตัดสินใจ"
        l == StoryLight.GREEN -> "สถิติเข้าข้าง แต่ยังต้องตั้งจุดตัดขาดทุนทุกครั้ง"
        l == StoryLight.RED -> "อดีตทำตามแบบนี้แล้วขาดทุนหลังหักสเปรด"
        else -> "สถิติยังไม่ชัดพอ ไม่ใช่จุดที่ต้องรีบ"
    }

    fun text(h: StoryHit, s: StoryStat, l: StoryLight, off: Double, levelT: Long, closeT: Long, newsSoon: Boolean): String =
        "${l.icon} ทอง H1 · ${clock(closeT)} น. — ${l.th}\n\n" + meaning(h, off, levelT) + "\n\n" + statText(h.dir, h.atr, s) +
            "\n\n❗ อ่านผิดเมื่อ: H1 ปิด${if (h.dir < 0) "เหนือ" else "ใต้"} ${px(wrongAt(h) + off)}\n📝 ${advice(l, s, newsSoon)}\n⏰ เฉลยใน $HORIZON ชม. · ไม่ใช่คำสั่งเทรด"

    data class Score(val good: Int = 0, val bad: Int = 0, val flat: Int = 0) {
        val n get() = good + bad + flat
        fun add(move: Int) = when { move > 0 -> copy(good = good + 1); move < 0 -> copy(bad = bad + 1); else -> copy(flat = flat + 1) }
        fun text() = if (n == 0) "ยังไม่มีรอบที่เฉลยแล้ว" else "ถูก $good · ผิด $bad · ไม่ไปไหน $flat (จาก $n รอบ)" + if (n < MIN_N) " — ยังน้อยเกินจะตัดสิน" else ""
    }

    fun reveal(dir: Int, closeT: Long, o: StoryOut, sc: Score): String {
        val said = if (dir < 0) "ลงต่อ" else "ขึ้นต่อ"
        val d = abs(o.usd)
        val what = when {
            o.move > 0 -> "${if (dir < 0) "ลง" else "ขึ้น"}ต่อจริง เกิน %.1f ดอลลาร์".format(d)
            o.move < 0 -> "กลับทาง ${if (dir < 0) "ขึ้น" else "ลง"}เกิน %.1f ดอลลาร์".format(d)
            else -> "ไม่ไปไหน ครบเวลาขยับแค่ %.1f ดอลลาร์".format(d)
        }
        return "${if (o.move > 0) "✅" else if (o.move < 0) "❌" else "⚪"} เฉลยรอบ ${day(closeT)} ${clock(closeT)} น.\nรูปแบบนี้แปลว่า: $said\nผลจริง: $what\n\n🏆 คะแนนสะสม: ${sc.text()}"
    }
}
