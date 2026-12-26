package com.goldbot

import java.util.Calendar
import java.util.TimeZone
import kotlin.math.abs
import kotlin.math.max
import kotlin.math.min

/** Trading hours of the user: 08:00–00:00 Bangkok time. */
object Session {
    private val TZ: TimeZone = TimeZone.getTimeZone("Asia/Bangkok")
    fun cal(t: Long): Calendar = Calendar.getInstance(TZ).apply { timeInMillis = t }
    fun hour(t: Long) = cal(t).get(Calendar.HOUR_OF_DAY)
    fun open(t: Long) = hour(t) >= 8
    fun dayKey(t: Long): Int { val c = cal(t); return c.get(Calendar.YEAR) * 10000 + (c.get(Calendar.MONTH) + 1) * 100 + c.get(Calendar.DAY_OF_MONTH) }
}

/** Liquidity levels traders watch: previous day/week high-low, today's range, Asia range, equal highs/lows, last swings. */
data class LiqMap(
    val price: Double, val atr: Double,
    val pdh: Double, val pdl: Double, val todayH: Double, val todayL: Double,
    val asiaH: Double, val asiaL: Double, val pwh: Double, val pwl: Double,
    val eqHighs: List<Double>, val eqLows: List<Double>, val swingH: Double, val swingL: Double
) {
    /** (name, level, isHigh): buy-side liquidity sits at highs, sell-side liquidity at lows. */
    fun levels(): List<Triple<String, Double, Boolean>> = (listOf(
        Triple("High เมื่อวาน (PDH)", pdh, true), Triple("Low เมื่อวาน (PDL)", pdl, false),
        Triple("High วันนี้", todayH, true), Triple("Low วันนี้", todayL, false),
        Triple("High เอเชีย", asiaH, true), Triple("Low เอเชีย", asiaL, false),
        Triple("High สัปดาห์ก่อน", pwh, true), Triple("Low สัปดาห์ก่อน", pwl, false),
        Triple("High เก่า (สวิง)", swingH, true), Triple("Low เก่า (สวิง)", swingL, false)
    ) + eqHighs.map { Triple("Equal highs (กองสต็อป)", it, true) } + eqLows.map { Triple("Equal lows (กองสต็อป)", it, false) })
        .filter { !it.second.isNaN() }

    /** nearest high above the price (buy-side liquidity) */
    fun above(px: Double = price) = levels().filter { it.third && it.second > px }.minByOrNull { it.second }?.let { it.first to it.second }
    /** nearest low below the price (sell-side liquidity) */
    fun below(px: Double = price) = levels().filter { !it.third && it.second < px }.maxByOrNull { it.second }?.let { it.first to it.second }
    /** Room to the next liquidity in the trade direction (price units). */
    fun room(side: Int, px: Double = price): Double =
        if (side == 1) above(px)?.let { it.second - px } ?: Double.NaN else below(px)?.let { px - it.second } ?: Double.NaN
}

object Liquidity {
    fun build(cs: List<Candle>): LiqMap {
        val n = cs.size
        val atrArr = Ind.rma(Ind.tr(cs), 14)
        val atr = atrArr.last().let { if (it.isNaN()) 1.0 else it }
        val px = cs.last().c
        val today = Session.dayKey(cs.last().t)
        // previous trading day = the last day key before today that has bars
        var prevDay = -1
        for (i in n - 1 downTo 0) { val d = Session.dayKey(cs[i].t); if (d != today) { prevDay = d; break } }
        var pdh = Double.NaN; var pdl = Double.NaN; var th = Double.NaN; var tl = Double.NaN
        var ah = Double.NaN; var al = Double.NaN
        val wkNow = week(cs.last().t)
        var prevWk = -1
        for (i in n - 1 downTo 0) { val w = week(cs[i].t); if (w != wkNow) { prevWk = w; break } }
        var wh = Double.NaN; var wl = Double.NaN
        for (c in cs) {
            val d = Session.dayKey(c.t)
            if (d == prevDay) { pdh = mx(pdh, c.h); pdl = mn(pdl, c.l) }
            if (d == today) {
                th = mx(th, c.h); tl = mn(tl, c.l)
                val hr = Session.hour(c.t)
                if (hr in 6..13) { ah = mx(ah, c.h); al = mn(al, c.l) }
            }
            if (week(c.t) == prevWk) { wh = mx(wh, c.h); wl = mn(wl, c.l) }
        }
        // swings and equal highs/lows that are still untouched since they formed
        val (sw, _) = Zones.swings(cs, 5)
        fun untouched(s: Swing): Boolean {
            for (k in s.idx + 1 until n) if (if (s.high) cs[k].h > s.price else cs[k].l < s.price) return false
            return true
        }
        val freshH = sw.filter { it.high && untouched(it) && it.idx > n - 300 }
        val freshL = sw.filter { !it.high && untouched(it) && it.idx > n - 300 }
        val swingH = freshH.filter { it.price > px }.minByOrNull { it.price }?.price ?: Double.NaN
        val swingL = freshL.filter { it.price < px }.maxByOrNull { it.price }?.price ?: Double.NaN
        fun equal(list: List<Swing>, high: Boolean): List<Double> {
            val out = ArrayList<Double>()
            for (a in list.indices) for (b in a + 1 until list.size)
                if (abs(list[a].price - list[b].price) <= atr * 0.15 && abs(list[a].idx - list[b].idx) >= 4)
                    out.add(if (high) max(list[a].price, list[b].price) else min(list[a].price, list[b].price))
            return out.distinct().sorted().let { if (high) it.take(2) else it.takeLast(2) }
        }
        return LiqMap(px, atr, pdh, pdl, th, tl, ah, al, wh, wl, equal(freshH, true), equal(freshL, false), swingH, swingL)
    }

    private fun week(t: Long): Int { val c = Session.cal(t); c.firstDayOfWeek = Calendar.MONDAY; return c.get(Calendar.YEAR) * 100 + c.get(Calendar.WEEK_OF_YEAR) }
    private fun mx(a: Double, b: Double) = if (a.isNaN()) b else max(a, b)
    private fun mn(a: Double, b: Double) = if (a.isNaN()) b else min(a, b)
}

/** One item of the pre-trade checklist. hard = the bot must not trade even if the user approves. */
data class Check(val name: String, val ok: Boolean, val hard: Boolean, val note: String)

object PreTrade {
    fun evaluate(
        t: Long, side: Int, slDist: Double, tpDist: Double,
        newsBlock: Boolean, mainDir: Int, mainExh: Boolean, sizeMult: Double,
        room: Double, balance: Double, lotErr: String?, breaker: String?,
        tradesToday: Int, opposite: Boolean, gate: String?,
        dayPnl: Double = 0.0, target: Double = 0.0
    ): List<Check> {
        val withTrend = mainDir == 0 || mainDir == side
        return listOf(
            Check("⏰ เวลาเทรด 08:00–00:00", Session.open(t), false, "ตอนนี้ %02d:%02d น.".format(Session.hour(t), Session.cal(t).get(Calendar.MINUTE))),
            Check("📰 ไม่มีข่าวแรง/ตลาดช็อก", !newsBlock, false, if (newsBlock) "อยู่ในช่วงข่าวแรง USD หรือแท่งช็อก" else "ปลอดข่าว"),
            Check("📈 ตามเทรนด์หลัก", withTrend || sizeMult < 1.0 || mainExh, false,
                when { withTrend -> "ไปทางเดียวกับเทรนด์หลัก"; mainExh || sizeMult < 1.0 -> "สวนเทรนด์ แต่เทรนด์ยืดเกินไป (ไม้ครึ่งขนาด)"; else -> "สวนเทรนด์หลักที่ยังแข็งแรง" }),
            Check("💧 มีที่ว่างก่อนชนแนวสภาพคล่อง", room.isNaN() || room >= slDist, false,
                if (room.isNaN()) "ไม่มีแนวขวางใกล้ ๆ" else "ห่างแนวถัดไป %.0f จุด (SL %.0f จุด)".format(room * 100, slDist * 100)),
            Check("🎯 กำไร:ขาดทุน ≥ 1.5", slDist > 0 && tpDist >= slDist * 1.5, false, "RR 1:%.1f".format(if (slDist > 0) tpDist / slDist else 0.0)),
            Check("🏁 ยังไม่ถึงเป้ากำไรวันนี้", target <= 0 || dayPnl < target, false,
                "วันนี้ %+.2f / เป้า $%.2f".format(dayPnl, target)),
            Check("💰 พอร์ตรับความเสี่ยงไหว", balance > 0 && lotErr == null, true, lotErr ?: "พอร์ต $%.2f".format(balance)),
            Check("🛡️ ไม่ติดเบรกขาดทุน", breaker == null, true, breaker ?: "วัน/สัปดาห์ยังไม่ถึงลิมิต"),
            Check("🔢 ไม่เกิน 3 ไม้/วัน", tradesToday < 3, true, "วันนี้เข้าไปแล้ว $tradesToday ไม้"),
            Check("↔️ ไม่เปิดสวนไม้ก่อนหน้า", !opposite, true, if (opposite) "ไม้ล่าสุดเป็นฝั่งตรงข้ามภายใน 6 ชม." else "โอเค"),
            Check("🔒 ปลดล็อกเงินจริงแล้ว", gate == null, true, gate ?: "ผ่าน")
        )
    }

    fun verdict(cs: List<Check>): String {
        val bad = cs.filter { !it.ok }
        return when {
            bad.isEmpty() -> "✅ ผ่านครบ — เข้าได้"
            bad.any { it.hard && !it.name.startsWith("🔒") } -> "❌ ไม่ควรเข้า (ผิดกฎความปลอดภัยของพอร์ต)"
            bad.size == 1 && bad[0].name.startsWith("🏁") -> "🏁 ถึงเป้าวันนี้แล้ว — แนะนำพัก เก็บกำไรไว้"
            bad.any { it.name.startsWith("📰") || it.name.startsWith("📈") } -> "⚠️ ไม่แนะนำ — เสี่ยงสูง"
            bad.size == 1 && bad.all { it.name.startsWith("🔒") } -> "👍 ไม้นี้ดี แต่บอทยังไม่ได้รับสิทธิ์เงินจริง — เข้าเองได้ถ้าเห็นด้วย"
            else -> "🤔 พอเข้าได้ถ้ามั่นใจ (ลดขนาดลง)"
        }
    }

    fun text(cs: List<Check>) = cs.joinToString("\n") { (if (it.ok) "✅ " else if (it.hard) "⛔ " else "❌ ") + it.name + " — " + it.note }
}

/** Morning plan in the user's style: "ขึ้นไม่พ้นแล้วตบลง" at old highs (and "ลงไม่พ้นแล้วเด้งขึ้น" at old lows). */
object TradePlan {
    fun text(lq: LiqMap, main: MainTrend, mainWhy: String, off: Double): String {
        fun p(v: Double) = if (v.isNaN()) "—" else "%.2f".format(v + off)
        val sb = StringBuilder()
        sb.append("💧 แนวสภาพคล่อง (ราคาโบรกโดยประมาณ)\n")
        sb.append("High เมื่อวาน ${p(lq.pdh)} · Low เมื่อวาน ${p(lq.pdl)}\n")
        sb.append("วันนี้ ${p(lq.todayL)} – ${p(lq.todayH)} · เอเชีย ${p(lq.asiaL)} – ${p(lq.asiaH)}\n")
        sb.append("สัปดาห์ก่อน ${p(lq.pwl)} – ${p(lq.pwh)}\n")
        if (lq.eqHighs.isNotEmpty()) sb.append("Equal highs (กองสต็อปด้านบน): ${lq.eqHighs.joinToString(", ") { p(it) }}\n")
        if (lq.eqLows.isNotEmpty()) sb.append("Equal lows (กองสต็อปด้านล่าง): ${lq.eqLows.joinToString(", ") { p(it) }}\n")
        sb.append("ราคาตอนนี้ ~${p(lq.price)}\n\n")
        sb.append("📈 เทรนด์หลัก: ${main.th}\n$mainWhy\n\n🗺️ แผนวันนี้\n")
        val up = lq.above(); val dn = lq.below()
        val up2 = up?.let { lq.above(it.second + 0.01) }
        val dn2 = dn?.let { lq.below(it.second - 0.01) }
        val buf = lq.atr * 0.3
        when {
            main.dir < 0 -> {
                sb.append("ฝั่งหลัก SELL — ท่า \"ขึ้นไม่พ้นแล้วตบลง\"\n")
                if (up != null) sb.append("• รอราคาขึ้นไปแตะ ${up.first} ${p(up.second)}\n• ถ้าไส้ทะลุแต่ปิดแท่งกลับต่ำกว่าแนว + แท่งแดงไส้บนยาว → SELL\n" +
                    "• SL เหนือไส้ ~${p(up.second + buf)}+ (บอทคำนวณขั้นต่ำ 600 จุด)\n")
                if (dn != null) sb.append("• เป้า 1: ${dn.first} ${p(dn.second)}" + (dn2?.let { " · เป้า 2: ${it.first} ${p(it.second)}" } ?: "") + "\n")
                if (up != null) sb.append("• ยกเลิกแผน: ปิดแท่ง H1 เหนือ ${p(up2?.second ?: (up.second + lq.atr * 2))} = ขึ้นพ้นแล้ว ไม่ SELL\n")
            }
            main.dir > 0 -> {
                sb.append("ฝั่งหลัก BUY — ท่า \"ลงไม่พ้นแล้วเด้งขึ้น\"\n")
                if (dn != null) sb.append("• รอราคาลงไปแตะ ${dn.first} ${p(dn.second)}\n• ถ้าไส้ทะลุแต่ปิดแท่งกลับเหนือแนว + แท่งเขียวไส้ล่างยาว → BUY\n" +
                    "• SL ใต้ไส้ ~${p(dn.second - buf)}- (บอทคำนวณขั้นต่ำ 600 จุด)\n")
                if (up != null) sb.append("• เป้า 1: ${up.first} ${p(up.second)}" + (up2?.let { " · เป้า 2: ${it.first} ${p(it.second)}" } ?: "") + "\n")
                if (dn != null) sb.append("• ยกเลิกแผน: ปิดแท่ง H1 ใต้ ${p(dn2?.second ?: (dn.second - lq.atr * 2))} = ลงพ้นแล้ว ไม่ BUY\n")
            }
            else -> {
                sb.append("เทรนด์หลักยังไม่ชัด — เล่นสองขอบ ไม่เทรดกลางกรอบ ใช้ไม้ 75%\n")
                if (up != null) sb.append("• ขอบบน ${up.first} ${p(up.second)}: ขึ้นไม่พ้น → SELL\n")
                if (dn != null) sb.append("• ขอบล่าง ${dn.first} ${p(dn.second)}: ลงไม่พ้น → BUY\n")
            }
        }
        if (off == 0.0) sb.append("\n(ราคาอ้างอิงจาก PAXG — จะปรับเป็นราคาโบรกอัตโนมัติหลังบอทเปิดหน้าออเดอร์ครั้งแรก)")
        return sb.toString()
    }
}

/** Morning message: quote, playful fortune, lucky number, daily goals. Seeded by date → same all day. */
object DailyBrief {
    private val quotes = listOf(
        "ตลาดไม่ได้ให้รางวัลคนที่เทรดเยอะ แต่ให้รางวัลคนที่รอเป็น",
        "วันนี้ไม่ต้องชนะทุกไม้ ขอแค่ทำตามแผนทุกไม้",
        "เงินทุนคือกระสุน อย่ายิงทิ้งเพราะอารมณ์",
        "ขาดทุนเล็ก ๆ คือค่าเรียน ขาดทุนใหญ่คือค่าดื้อ",
        "ความสม่ำเสมอเล็ก ๆ ทุกวัน ชนะความโชคดีครั้งใหญ่ครั้งเดียว",
        "ใจนิ่งก่อน มือถึงกดได้",
        "เป้าหมายวันนี้คือดีกว่าเมื่อวานนิดเดียวก็พอ",
        "ไม่มีไม้ไหนสำคัญจนต้องเสี่ยงทั้งพอร์ต",
        "แผนที่ดีทำให้ตัดสินใจง่าย ใจที่ดีทำให้ทำตามแผนได้",
        "หยุดเมื่อถึงเป้า ก็เป็นชัยชนะแบบหนึ่ง",
        "ราคาไม่ได้รู้ว่าเราซื้อที่เท่าไหร่ อย่าเอาใจไปผูกกับมัน",
        "พักได้ แต่อย่าเลิก",
        "คนที่อยู่รอดนานที่สุดในตลาด คือคนที่เคารพความเสี่ยงที่สุด",
        "ทุกเช้าคือหน้ากระดาษใหม่ เขียนให้สวยกว่าเมื่อวาน",
        "รอแท่งยืนยัน ดีกว่ารีบแล้วมานั่งเสียใจ",
        "ความอดทนคืออินดิเคเตอร์ที่แม่นที่สุด",
        "ดูแลร่างกายให้ดี สมองถึงจะเทรดได้ดี",
        "ไม่มีสัญญาณ ก็คือสัญญาณให้รอ",
        "กำไรเล็ก ๆ ที่เก็บได้จริง ดีกว่ากำไรใหญ่ในจินตนาการ",
        "วันนี้ขอบคุณตัวเองที่ยังพยายามอยู่",
        "เทรนด์คือเพื่อน จนกว่ามันจะขึ้นไม่พ้น",
        "ยิ้มให้ความผิดพลาด แล้วจดไว้ไม่ให้ซ้ำ",
        "ความมั่นใจมาจากการเตรียมตัว ไม่ใช่จากการเดา",
        "เงินที่ไม่เสีย ก็คือเงินที่ได้",
        "ทำวันนี้ให้ดีที่สุด แล้วปล่อยผลลัพธ์ให้เป็นไปตามสถิติ",
        "ใจเย็นในวันที่ตลาดร้อน คือความได้เปรียบ",
        "คนเก่งไม่ใช่คนไม่เคยแพ้ แต่คือคนที่แพ้แล้วยังยืนได้",
        "ชีวิตก็เหมือนกราฟ มีย่อมีพัก แต่ภาพใหญ่ยังไปข้างหน้า",
        "ความสุขไม่ได้อยู่แค่ในพอร์ต อย่าลืมคนข้างตัว",
        "เริ่มเช้านี้ด้วยลมหายใจลึก ๆ สามครั้ง แล้วไปลุยกัน"
    )
    private val fortunes = listOf(
        "การงาน: มีเรื่องให้ตัดสินใจ ใช้เหตุผลนำอารมณ์แล้วจะออกมาดี",
        "การเงิน: เงินเข้าแบบไม่คาดฝัน แต่ระวังรายจ่ายจุกจิกช่วงบ่าย",
        "ความรัก: คนใกล้ตัวอยากได้เวลาจากคุณ ส่งข้อความหาสักนิดจะชื่นใจ",
        "สุขภาพ: ร่างกายขอพัก ดื่มน้ำเยอะ ๆ นอนให้พอ",
        "โชคลาภ: มีผู้ใหญ่ให้คำแนะนำดี ๆ ฟังให้จบก่อนตัดสินใจ",
        "การงาน: ความขยันเมื่อวานเริ่มเห็นผล ทำต่อไปอย่าหยุด",
        "การเงิน: วันนี้เหมาะกับการเก็บมากกว่าการใช้",
        "ความรัก: พูดน้อยฟังมาก วันนี้คำพูดดี ๆ มีพลังกว่าปกติ",
        "เดินทาง: ออกจากบ้านเผื่อเวลา จะเจอเรื่องดีระหว่างทาง",
        "มิตรภาพ: เพื่อนเก่าอาจติดต่อมา มีข่าวดีมาฝาก",
        "ภาพรวม: ช่วงเช้าเรียบ ๆ บ่ายเริ่มมีโอกาสดี อย่ารีบ",
        "ภาพรวม: วันนี้ความใจเย็นจะพาคุณไปไกลกว่าความเร็ว",
        "การเงิน: มีโอกาสเข้ามา แต่อันที่ดีจริงจะไม่เร่งให้ตัดสินใจ",
        "สุขภาพ: ออกไปเดินรับแดดเช้าสัก 10 นาที พลังจะกลับมาเต็ม",
        "ความรัก: ความใส่ใจเล็ก ๆ จะได้ใจคนสำคัญมากกว่าของขวัญชิ้นใหญ่"
    )
    private val numMeaning = mapOf(
        0 to "การเริ่มต้นใหม่ ศักยภาพไม่จำกัด", 1 to "ผู้นำ ความกล้า ลงมือก่อนได้เปรียบ",
        2 to "ความร่วมมือ ความสมดุล คนรอบตัวช่วยเสริม", 3 to "ความคิดสร้างสรรค์ การสื่อสาร ความสนุก",
        4 to "ความมั่นคง วินัย ค่อย ๆ สร้างอย่างแข็งแรง", 5 to "การเปลี่ยนแปลง โอกาสใหม่ ความคล่องตัว",
        6 to "ความรัก ครอบครัว ความรับผิดชอบที่ให้ผลดี", 7 to "ปัญญา สมาธิ การวิเคราะห์ลึก",
        8 to "ความสำเร็จ เงินทอง อำนาจในการตัดสินใจ", 9 to "ความสมบูรณ์ ความเมตตา ปิดงานเก่าให้จบสวย"
    )
    private val lifeGoals = listOf(
        "ดื่มน้ำให้ครบ 8 แก้ว", "เดินหรือยืดเส้น 15 นาที", "ส่งข้อความขอบคุณใครสักคน",
        "อ่านหนังสือ 10 หน้า", "นอนก่อนเที่ยงคืน", "จดสิ่งดี ๆ วันนี้ 3 อย่าง",
        "กินข้าวให้ตรงเวลา", "เก็บโต๊ะ/ห้องให้เรียบร้อย 10 นาที", "พักสายตาจากจอทุกชั่วโมง",
        "โทรหาครอบครัวสักสาย", "ไม่เปิดกราฟระหว่างกินข้าว", "ออกกำลังกายเบา ๆ 20 นาที"
    )

    /** How realistic a daily goal is for this portfolio. */
    fun targetAdvice(target: Double, balance: Double): String {
        if (balance <= 0) return ""
        val pct = target / balance * 100
        return when {
            pct <= 1.0 -> "เป้า %.1f%% ต่อวัน — สมเหตุสมผล ✅".format(pct)
            pct <= 3.0 -> "เป้า %.1f%% ต่อวัน — ค่อนข้างสูง ต้องชนะเกือบทุกวัน ⚠️".format(pct)
            else -> "เป้า %.1f%% ต่อวัน — สูงเกินไป ❗ เทรดเดอร์มืออาชีพได้เฉลี่ย 0.5–1%%/วันก็ถือว่าดีมาก บอทจะไม่เพิ่มล็อตเพื่อไล่เป้า".format(pct)
        }
    }

    fun luckyNumber(day: Int): Int = (Math.floorMod(day.toLong() * 2654435761L, 100L)).toInt()

    fun build(day: Int, balance: Double, main: MainTrend, plan: String, news: String, goal: Double = 0.0,
              chart: String = "", newsToday: String = "", lab: String = ""): String {
        val rnd = java.util.Random(day.toLong() * 31 + 7)
        val q = quotes[rnd.nextInt(quotes.size)]
        val f1 = fortunes[rnd.nextInt(fortunes.size)]
        var f2 = fortunes[rnd.nextInt(fortunes.size)]
        if (f2 == f1) f2 = fortunes[(fortunes.indexOf(f1) + 1) % fortunes.size]
        val num = luckyNumber(day)
        val root = if (num == 0) 0 else ((num - 1) % 9) + 1
        val g = lifeGoals[rnd.nextInt(lifeGoals.size)]
        val target = if (goal > 0) goal else balance * 0.01
        val maxLoss = balance * 0.02
        val d = day % 100; val m = (day / 100) % 100; val y = day / 10000
        return buildString {
            append("☀️ อรุณสวัสดิ์ ${"%02d/%02d/%d".format(d, m, y + 543)}\n\n")
            append("💬 คำคมวันนี้\n“$q”\n\n")
            append("🔮 ดวงวันนี้ (เพื่อความบันเทิง ไม่ใช่สัญญาณเทรด)\n• $f1\n• $f2\n\n")
            append("🎲 เลขประจำวัน: ${"%02d".format(num)}\n")
            append("ความหมาย: ${numMeaning[num / 10]} + ${numMeaning[num % 10]}\nพลังรวม ($root): ${numMeaning[root]}\n\n")
            append("🎯 เป้าหมายวันนี้\n")
            append("• เทรด: เป้ากำไร +$%.2f · หยุดถ้าขาดทุนถึง −$%.2f (2%%) · ไม่เกิน 3 ไม้\n".format(target, maxLoss))
            append("  ${targetAdvice(target, balance)} · ถึงเป้าแล้วบอทหยุดเทรดวันนั้น\n")
            append("• วินัย: เข้าเฉพาะไม้ที่ผ่านเช็คลิสต์ครบ ถึงเป้าแล้วพัก\n")
            append("• ชีวิต: $g\n\n")
            append("🔍 เช็คก่อนเทรด\n• พอร์ต: $%.2f\n• เทรนด์หลัก: ${main.th}\n• ข่าวแรง USD: $news\n• เวลาเทรด: 08:00–00:00\n\n".format(balance))
            if (chart.isNotBlank()) append("📈 วิเคราะห์กราฟ 08:00\n$chart\n\n")
            if (lab.isNotBlank()) append(lab.lines().let { l -> l.first() + "\n" + l.last() } + "\n\n")
            if (newsToday.isNotBlank()) append("📰 ข่าววันนี้ (บอทจะวิเคราะห์ละเอียดก่อนข่าว 30 นาที)\n$newsToday\n\n")
            append(plan)
            append("\n\n💪 สู้ ๆ นะครับ วันนี้เป็นวันที่ดีของคุณ ✨")
        }
    }
}

/**
 * "สมองคิดเงิน": converts gold points into USD for a lot size.
 * Gold: 1 point = 0.01 in price; 1.00 lot = contract (100 oz) → 0.01 lot × 100 points = $1.
 */
object MoneyCalc {
    fun usd(points: Double, lot: Double, contract: Double = 100.0) = points * 0.01 * contract * lot
    private fun m(v: Double) = "$%,.2f".format(v)

    /** Money plan of one order. tp1Pts/lotA/lotB describe a split order (70% to TP1, 30% runner to TP2). */
    fun block(lot: Double, slPts: Double, tpPts: Double, contract: Double, balance: Double,
              tp1Pts: Double = Double.NaN, lotA: Double = 0.0, lotB: Double = 0.0): String {
        val sb = StringBuilder()
        sb.append("💵 สมองคิดเงิน (%.2f lot · 1 จุด = %s)\n".format(lot, m(usd(1.0, lot, contract))))
        val loss = usd(slPts, lot, contract)
        sb.append("🛑 SL %.0f จุด → −%s".format(slPts, m(loss)))
        if (balance > 0) sb.append(" (%.1f%% ของพอร์ต)".format(loss / balance * 100))
        sb.append("\n")
        val win = if (!tp1Pts.isNaN() && lotA > 0 && lotB > 0) {
            val a = usd(tp1Pts, lotA, contract); val b = usd(tpPts, lotB, contract)
            sb.append("🎯 TP1 %.0f จุด (%.2f lot) → +%s\n".format(tp1Pts, lotA, m(a)))
            sb.append("🎯 TP2 %.0f จุด (%.2f lot) → +%s\n".format(tpPts, lotB, m(b)))
            sb.append("✅ ถึงทุกเป้า → +%s · ถ้าได้แค่ TP1 แล้วไม้ที่เหลือโดนทุน → +%s\n".format(m(a + b), m(a)))
            a + b
        } else {
            val a = usd(tpPts, lot, contract)
            sb.append("🎯 TP %.0f จุด → +%s\n".format(tpPts, m(a)))
            a
        }
        if (loss > 0) sb.append("⚖️ ได้:เสีย = 1:%.1f\n".format(win / loss))
        sb.append("📏 ทุก 100 จุด = %s".format(m(usd(100.0, lot, contract))))
        return sb.toString()
    }

    /** Table: points → USD for a lot. */
    fun ladder(lot: Double, contract: Double = 100.0): String =
        "📏 %.2f lot (1 จุด = %s)\n".format(lot, m(usd(1.0, lot, contract))) +
            listOf(100, 200, 300, 500, 600, 800, 1000, 1500, 2000, 3000).joinToString("\n") { "%,5d จุด → %s".format(it, m(usd(it.toDouble(), lot, contract))) }

    /** "/calc 0.02 500" → money for 500 points; "/calc 0.02" → table; "/calc" → table for 0.01. */
    fun command(arg: String, contract: Double = 100.0): String {
        val a = arg.trim().split(Regex("\\s+")).filter { it.isNotEmpty() }.mapNotNull { it.replace(",", "").toDoubleOrNull() }
        val lot = a.getOrNull(0)?.takeIf { it > 0 && it <= 100 } ?: 0.01
        val pts = a.getOrNull(1)
        return if (pts != null && pts > 0)
            "🧮 %.2f lot × %,.0f จุด = %s\n(ราคาทองวิ่ง %.2f ดอลลาร์)".format(lot, pts, m(usd(pts, lot, contract)), pts * 0.01)
        else ladder(lot, contract) + "\n\nพิมพ์ /calc 0.02 500 = 0.02 lot ได้/เสีย 500 จุด เป็นเงินเท่าไหร่"
    }
}

/** One high-impact USD calendar event. */
data class NewsEvent(val t: Long, val title: String, val forecast: String, val previous: String, val impact: String = "High")

/**
 * "สมองวิเคราะห์ข่าว": what the release is, what the market expects, how gold usually reacts,
 * and — after the release — how price actually reacted (the free calendar has no actual figures,
 * so the reaction of price is the verdict).
 */
object NewsBrain {
    /** thaiName, what it measures, +1 = a higher number is good for USD (bad for gold), -1 = the reverse, 0 = tone-based */
    data class Info(val th: String, val what: String, val usdUp: Int)

    fun info(title: String): Info {
        val t = title.lowercase()
        return when {
            "non-farm" in t || "nonfarm" in t || "nfp" in t -> Info("ตัวเลขจ้างงานนอกภาคเกษตร (NFP)", "จำนวนงานใหม่ในสหรัฐฯ — ข่าวแรงที่สุดของเดือน", 1)
            "unemployment rate" in t -> Info("อัตราว่างงาน", "สัดส่วนคนตกงาน", -1)
            "unemployment claims" in t || "jobless" in t -> Info("ผู้ขอรับสวัสดิการว่างงานรายสัปดาห์", "คนตกงานใหม่", -1)
            "adp" in t -> Info("จ้างงานภาคเอกชน ADP", "งานใหม่ภาคเอกชน (ตัวบอกล่วงหน้า NFP)", 1)
            "jolts" in t || "job openings" in t -> Info("ตำแหน่งงานว่าง JOLTS", "ความต้องการแรงงาน", 1)
            "average hourly" in t || "earnings" in t -> Info("ค่าจ้างเฉลี่ยรายชั่วโมง", "ค่าแรง = แรงกดดันเงินเฟ้อ", 1)
            "core pce" in t || "pce" in t -> Info("ดัชนี PCE (เงินเฟ้อที่ Fed ใช้)", "เงินเฟ้อ", 1)
            "cpi" in t -> Info("ดัชนีราคาผู้บริโภค (CPI)", "เงินเฟ้อ — ข่าวแรงมาก", 1)
            "ppi" in t -> Info("ดัชนีราคาผู้ผลิต (PPI)", "เงินเฟ้อฝั่งต้นทุน", 1)
            "federal funds" in t || "fomc statement" in t || "rate decision" in t -> Info("ประกาศดอกเบี้ย Fed", "ดอกเบี้ยนโยบาย — ข่าวแรงที่สุด", 1)
            "fomc" in t && "minutes" in t -> Info("รายงานการประชุม Fed", "ท่าทีของ Fed", 0)
            "powell" in t || "fed chair" in t || "speaks" in t -> Info("ประธาน Fed / เจ้าหน้าที่ Fed แถลง", "ท่าทีดอกเบี้ย (คำพูด)", 0)
            "press conference" in t -> Info("แถลงข่าว Fed", "ท่าทีดอกเบี้ย", 0)
            "gdp" in t -> Info("GDP สหรัฐฯ", "การเติบโตเศรษฐกิจ", 1)
            "retail sales" in t -> Info("ยอดค้าปลีก", "การใช้จ่ายผู้บริโภค", 1)
            "ism" in t && "services" in t -> Info("ISM ภาคบริการ", "ความแข็งแรงภาคบริการ", 1)
            "ism" in t || "pmi" in t -> Info("ดัชนี PMI/ISM", "ความแข็งแรงภาคธุรกิจ", 1)
            "confidence" in t || "sentiment" in t -> Info("ความเชื่อมั่นผู้บริโภค", "ความมั่นใจในการใช้จ่าย", 1)
            "durable" in t -> Info("ยอดสั่งซื้อสินค้าคงทน", "การลงทุนภาคธุรกิจ", 1)
            "housing" in t || "home sales" in t || "building permits" in t -> Info("ข้อมูลภาคอสังหาฯ", "ตลาดบ้าน", 1)
            else -> Info(title, "ข่าวเศรษฐกิจสหรัฐฯ ผลกระทบสูง", 0)
        }
    }

    /** "3.1%" → 3.1, "180K" → 180000, "-0.2%" → -0.2, "1.2M" → 1.2e6, "" → NaN */
    fun num(s: String): Double {
        val m = Regex("(-?[0-9]+(?:\\.[0-9]+)?)\\s*([KMB%]?)", RegexOption.IGNORE_CASE).find(s.replace(",", "")) ?: return Double.NaN
        val v = m.groupValues[1].toDouble()
        return when (m.groupValues[2].uppercase()) { "K" -> v * 1e3; "M" -> v * 1e6; "B" -> v * 1e9; else -> v }
    }

    private fun hhmm(t: Long) = "%02d:%02d".format(Session.hour(t), Session.cal(t).get(Calendar.MINUTE))

    /** Most market-moving first: Fed > NFP > CPI/PCE > the rest. */
    private fun rank(title: String): Int { val t = title.lowercase(); return when {
        "federal funds" in t || "fomc" in t || "rate decision" in t -> 0; "non-farm" in t -> 1; "cpi" in t || "pce" in t -> 2
        "unemployment rate" in t || "average hourly" in t -> 3; else -> 4 } }

    /** Message before the release; every event at the same minute goes into one message. */
    fun pre(e: NewsEvent, main: MainTrend, lq: LiqMap?, off: Double, hasPos: Boolean, now: Long = e.t - 30 * 60_000L): String =
        preGroup(listOf(e), main, lq, off, hasPos, now)

    fun preGroup(evs: List<NewsEvent>, main: MainTrend, lq: LiqMap?, off: Double, hasPos: Boolean, now: Long): String {
        val list = evs.sortedBy { rank(it.title) }
        val t = list.first().t
        val mins = ((t - now) / 60_000L).coerceAtLeast(0)
        fun px(v: Double) = "%.2f".format(v + off)
        val sb = StringBuilder()
        sb.append("📰 อีก $mins นาที ข่าวแรง USD (${hhmm(t)} น.)" + (if (list.size > 1) " — ออกพร้อมกัน ${list.size} ตัว" else "") + "\n")
        var score = 0
        for (e in list) {
            val i = info(e.title); val f = num(e.forecast); val p = num(e.previous)
            sb.append("\n▪️ ${i.th}\n(${e.title}) — ${i.what}\n📊 คาด ${e.forecast.ifBlank { "—" }} · ครั้งก่อน ${e.previous.ifBlank { "—" }}\n")
            when (i.usdUp) {
                1 -> sb.append("สูงกว่าคาด = ดอลลาร์แข็ง ทองลง 🔻 · ต่ำกว่าคาด = ทองขึ้น 🔺\n")
                -1 -> sb.append("สูงกว่าคาด = เศรษฐกิจแย่ ทองขึ้น 🔺 · ต่ำกว่าคาด = ทองลง 🔻\n")
                else -> sb.append("ฟังน้ำเสียง: เข้มงวด (hawkish) ทองลง 🔻 · ผ่อนคลาย (dovish) ทองขึ้น 🔺\n")
            }
            if (!f.isNaN() && !p.isNaN() && i.usdUp != 0) {
                val exp = when { f > p -> 1; f < p -> -1; else -> 0 } * i.usdUp
                score += exp * (if (rank(e.title) <= 1) 2 else 1)
                sb.append(when (exp) { 1 -> "→ ตลาดคาดดอลลาร์ได้แรงหนุน (กดดันทอง)\n"; -1 -> "→ ตลาดคาดดอลลาร์อ่อน (หนุนทอง)\n"; else -> "→ คาดทรงตัว ตัวเลขจริงที่ห่างจากคาดคือตัวตัดสิน\n" })
            }
        }
        sb.append("\n🧭 ภาพรวมที่ตลาดคาด: " + when { score > 0 -> "ดอลลาร์แข็ง → ทองมีแรงกดดัน ⬇️"; score < 0 -> "ดอลลาร์อ่อน → ทองมีแรงหนุน ⬆️"; else -> "ก้ำกึ่ง → ตัวเลขจริงเทียบกับคาดการณ์จะชี้ทาง" } + "\n")
        sb.append("⚠️ ราคามักไปทางที่ \"ผิดจากคาด\" — ถ้าตัวเลขจริงออกมาตรงข้ามกับที่ตลาดคาด ราคาจะวิ่งแรง\n")
        list.firstOrNull { info(it.title).usdUp != 0 && !num(it.forecast).isNaN() }?.let { sb.append(scenarioText(it, main, lq, off)).append("\n") }
        if (lq != null) {
            val up = lq.above(); val dn = lq.below()
            sb.append("\n💧 ช่วงข่าวทองมักเหวี่ยง %.0f–%.0f จุด กวาดสต็อปทั้งสองฝั่งก่อนเลือกทาง\n".format(lq.atr * 300, lq.atr * 600))
            if (up != null) sb.append("• สต็อปฝั่งบน: ${up.first} ${px(up.second)}\n")
            if (dn != null) sb.append("• สต็อปฝั่งล่าง: ${dn.first} ${px(dn.second)}\n")
        }
        sb.append("\n🤖 บอทจะทำอะไร\n• หยุดเปิดไม้ใหม่ 30 นาทีก่อน–หลังข่าว\n")
        sb.append("• ไม้ที่บอทเปิดใน MT5 จะถูกปิดอัตโนมัติก่อนข่าว 20 นาที (ไม้ที่คุณเปิดเอง ให้ตัดสินใจเอง)\n")
        sb.append("• หลังข่าว 15 นาที จะส่งสรุปว่าราคาตอบสนองยังไง แล้วค่อยหาจังหวะตามสไตล์ \"ขึ้นไม่พ้นแล้วตบลง\"\n")
        sb.append("• เทรนด์หลักตอนนี้: ${main.th}")
        return sb.toString()
    }

    data class Scenario(val name: String, val cond: String, val goldDir: Int, val prob: Int, val target: String, val plan: String)

    /** How far from the forecast counts as a surprise: 0.1 for percentages, else 10% of the forecast (min 20K for job numbers). */
    fun surpriseBand(e: NewsEvent): Double {
        val f = num(e.forecast)
        return if (e.forecast.contains("%")) 0.1 else if (f.isNaN()) Double.NaN else maxOf(kotlin.math.abs(f) * 0.10, if (kotlin.math.abs(f) >= 1e4) 2e4 else 0.0)
    }

    /**
     * Three most likely outcomes for the headline release: hotter than forecast, in line, softer.
     * Probabilities are rules of thumb (about half of big US releases land near the forecast), tilted 5 points toward the
     * side the main trend already favours. They describe likelihood, not certainty.
     */
    fun scenarios(e: NewsEvent, main: MainTrend, lq: LiqMap?, off: Double): List<Scenario> {
        val i = info(e.title); val f = num(e.forecast); val band = surpriseBand(e)
        if (i.usdUp == 0 || f.isNaN() || band.isNaN()) return emptyList()
        fun fmt(v: Double) = if (e.forecast.contains("%")) "%.1f%%".format(v) else if (kotlin.math.abs(v) >= 1e3) "%.0fK".format(v / 1e3) else "%.2f".format(v)
        // goldDir when the number comes out HIGH
        val highGold = -i.usdUp
        var pHigh = 27; var pLow = 28; val pMid = 45
        if (main.dir == highGold) { pHigh += 5; pLow -= 5 } else if (main.dir == -highGold) { pHigh -= 5; pLow += 5 }
        fun tgt(dir: Int): String {
            if (lq == null) return "—"
            val lv = lq.levels().filter { if (dir > 0) it.third && it.second > lq.price else !it.third && it.second < lq.price }
                .sortedBy { kotlin.math.abs(it.second - lq.price) }.take(2)
            return if (lv.isEmpty()) "ไม่มีแนวใกล้ ๆ — ระวังวิ่งยาว" else lv.joinToString(" → ") { "${it.first} %.2f".format(it.second + off) }
        }
        fun plan(dir: Int) = if (main.dir == dir) "ตามเทรนด์หลัก: รอ 5–15 นาทีให้ไส้แรกจบ แล้วหาจังหวะย่อตามทาง ${if (dir > 0) "BUY" else "SELL"}"
            else "สวนเทรนด์หลัก: มักวิ่งไปกวาดสต็อปแล้วกลับ — อย่าไล่ราคา รอดูว่า \"ขึ้นไม่พ้นแล้วตบลง\" หรือไม่"
        val hi = Scenario("${if (highGold < 0) "🔻" else "🔺"} ออกสูงกว่าคาด", "ตัวเลข ≥ ${fmt(f + band)}", highGold, pHigh, tgt(highGold), plan(highGold))
        val mid = Scenario("↔️ ออกตามคาด", if (e.forecast.contains("%")) "ตัวเลข = ${fmt(f)} ตรงคาด" else "ตัวเลข ${fmt(f - band)} ถึง ${fmt(f + band)}", 0, pMid,
            "เหวี่ยงสองฝั่ง กวาด ${tgt(1).substringBefore(" →")} / ${tgt(-1).substringBefore(" →")} แล้วกลับเข้ากรอบ",
            "ไส้ยาวทั้งสองทางแล้วกลับไปตามเทรนด์หลัก (${main.th}) — ห้ามเข้าตอนแท่งแรก")
        val lo = Scenario("${if (-highGold < 0) "🔻" else "🔺"} ออกต่ำกว่าคาด", "ตัวเลข ≤ ${fmt(f - band)}", -highGold, pLow, tgt(-highGold), plan(-highGold))
        return listOf(hi, mid, lo).sortedByDescending { it.prob }
    }

    fun scenarioText(e: NewsEvent, main: MainTrend, lq: LiqMap?, off: Double): String {
        val sc = scenarios(e, main, lq, off); if (sc.isEmpty()) return ""
        val sb = StringBuilder("\n🎯 3 ฉากทัศน์ที่เป็นไปได้มากที่สุด (${info(e.title).th})\n")
        for ((k, c) in sc.withIndex()) sb.append("\n${k + 1}) ${c.name} — โอกาส ~${c.prob}%\n   เงื่อนไข: ${c.cond}\n   ทอง: ${when (c.goldDir) { 1 -> "ขึ้น ⬆️"; -1 -> "ลง ⬇️"; else -> "เหวี่ยงแล้วกลับ ↕️" }} · เป้า/แนว: ${c.target}\n   แผน: ${c.plan}\n")
        sb.append("\n(โอกาสเป็นตัวเลขประมาณจากสถิติทั่วไป ไม่ใช่คำทำนาย — แท่งแรก 1–3 นาทีมักหลอกทั้งสองทาง)")
        return sb.toString()
    }

    /** Post-release summary for a group (named after the most important release). */
    fun postGroup(evs: List<NewsEvent>, cs: List<Candle>, main: MainTrend, lq: LiqMap?, off: Double): String {
        val list = evs.sortedBy { rank(it.title) }
        val head = post(list.first(), cs, main, lq, off)
        return if (list.size > 1) head.replaceFirst("\n", " + อีก ${list.size - 1} ข่าว\n") else head
    }

    /** Message ~15 minutes after the release, from how price reacted. cs = 1-5 min candles around the release. */
    fun post(e: NewsEvent, cs: List<Candle>, main: MainTrend, lq: LiqMap?, off: Double): String {
        val i = info(e.title)
        val before = cs.lastOrNull { it.ct <= e.t } ?: return "📰 ${i.th}: ยังไม่มีข้อมูลราคาหลังข่าว"
        val after = cs.filter { it.t >= e.t }
        if (after.isEmpty()) return "📰 ${i.th}: ยังไม่มีข้อมูลราคาหลังข่าว"
        val p0 = before.c; val now = after.last().c
        val hi = after.maxOf { it.h }; val lo = after.minOf { it.l }
        val move = now - p0
        val atr = lq?.atr ?: 1.0
        val strong = abs(move) >= atr * 2
        val dir = when { move > atr * 0.5 -> 1; move < -atr * 0.5 -> -1; else -> 0 }
        fun px(v: Double) = "%.2f".format(v + off)
        val sb = StringBuilder()
        sb.append("📰 สรุปหลังข่าว ${i.th} (${hhmm(e.t)} น.)\n\n")
        sb.append("ก่อนข่าว ${px(p0)} → ตอนนี้ ${px(now)} (%+.0f จุด)\n".format(move * 100))
        sb.append("เหวี่ยง ${px(lo)} – ${px(hi)} (%.0f จุด)\n\n".format((hi - lo) * 100))
        sb.append("🧠 ตีความ: ")
        sb.append(when (dir) {
            1 -> "ทองขึ้น → ตลาดมองว่าข่าวออกมา" + (if (i.usdUp != 0) "แย่ต่อดอลลาร์" else "ผ่อนคลาย (dovish)")
            -1 -> "ทองลง → ตลาดมองว่าข่าวออกมา" + (if (i.usdUp != 0) "ดีต่อดอลลาร์" else "เข้มงวด (hawkish)")
            else -> "ราคาไม่เลือกทาง → ข่าวออกมาใกล้คาดการณ์ หรือตลาดยังลังเล"
        })
        sb.append(if (strong) " · แรงมาก 💥\n" else "\n")
        val sweptUp = (hi - p0) > atr && now < p0 + (hi - p0) * 0.4
        val sweptDn = (p0 - lo) > atr && now > p0 - (p0 - lo) * 0.4
        if (sweptUp) sb.append("👀 ขึ้นไปกวาดสต็อปด้านบนแล้วตบกลับ = ขึ้นไม่พ้น → ระวังลงต่อ\n")
        if (sweptDn) sb.append("👀 ลงไปกวาดสต็อปด้านล่างแล้วเด้งกลับ = ลงไม่พ้น → ระวังขึ้นต่อ\n")
        sb.append("\n🗺️ แผนหลังข่าว\n")
        val with = dir != 0 && dir == main.dir
        sb.append(when {
            sweptUp && main.dir <= 0 -> "• ขึ้นไม่พ้นที่ ${px(hi)} + เทรนด์หลัก${if (main.dir < 0) "ขาลง" else "ไม่ชัด"} → จังหวะ SELL ตามสไตล์คุณ รอแท่งแดงยืนยัน · SL เหนือ ${px(hi + atr * 0.3)}\n"
            sweptDn && main.dir >= 0 -> "• ลงไม่พ้นที่ ${px(lo)} + เทรนด์หลัก${if (main.dir > 0) "ขาขึ้น" else "ไม่ชัด"} → จังหวะ BUY รอแท่งเขียวยืนยัน · SL ใต้ ${px(lo - atr * 0.3)}\n"
            dir == 0 -> "• ยังไม่ชัด รอแท่ง M15 ปิดยืนเหนือ ${px(hi)} หรือใต้ ${px(lo)} ก่อน\n"
            with -> "• ข่าวไปทางเดียวกับเทรนด์หลัก (${main.th}) → รอย่อแล้วตามทิศข่าว อย่าไล่ราคา\n"
            main.dir == 0 -> "• เทรนด์หลักยังไม่ชัด → ใช้ขอบ ${px(lo)} / ${px(hi)} เป็นกรอบ เล่นขึ้นไม่พ้น/ลงไม่พ้น\n"
            else -> "• ข่าวสวนเทรนด์หลัก (${main.th}) → มักเป็นแค่การกวาดสต็อป ถ้าขึ้นไม่พ้น/ลงไม่พ้นที่ ${px(if (dir > 0) hi else lo)} คือจังหวะตามเทรนด์หลัก\n"
        })
        sb.append("• บอทกลับมาหาไม้หลังพ้น 30 นาทีจากเวลาข่าว และยังเช็คลิสต์ครบทุกไม้")
        return sb.toString()
    }

    /**
     * Live updates around a release. stage: T-10, T-5, T-1, T+1, T+3, T+5, T+30.
     * pre = price just before the release (NaN before it), hi/lo = range since the release, move = price change
     * over the last few minutes (before the release).
     */
    fun live(stage: String, evs: List<NewsEvent>, price: Double, pre: Double, hi: Double, lo: Double, move: Double,
             lq: LiqMap?, off: Double, main: MainTrend): String {
        val list = evs.sortedBy { rank(it.title) }; val e = list.first(); val i = info(e.title)
        val names = list.joinToString(" + ") { info(it.title).th }
        val medium = list.all { it.impact != "High" }
        fun px(v: Double) = "%.2f".format(v + off)
        fun pts(v: Double) = "%+.0f จุด".format(v * 100)
        val atr = lq?.atr ?: 1.0
        val sb = StringBuilder()
        val tag = if (medium) "ข่าวกลาง" else "ข่าวแรง"
        when (stage) {
            "T-10", "T-5" -> {
                sb.append("⏳ อีก ${stage.drop(2)} นาที $tag USD (${hhmm(e.t)} น.): $names\n")
                sb.append("ราคาตอนนี้ ${px(price)}" + (if (!move.isNaN()) " (${pts(move)} ใน 30 นาที)" else "") + "\n")
                lq?.above()?.let { sb.append("สต็อปบน ${it.first} ${px(it.second)}\n") }
                lq?.below()?.let { sb.append("สต็อปล่าง ${it.first} ${px(it.second)}\n") }
                sb.append(if (medium) "ข่าวกลางมักขยับ 100–300 จุด — ระวังไม้ที่ SL แคบ" else "บอทหยุดเปิดไม้ใหม่แล้ว · ไม้ของบอทใน MT5 ถูกปิดก่อนข่าว")
            }
            "T-1" -> {
                sb.append("⏱️ 1 นาทีสุดท้ายก่อน $names (${hhmm(e.t)} น.)\n")
                sb.append("ราคา ${px(price)}" + (if (!move.isNaN()) " · 5 นาทีล่าสุด ${pts(move)}" else "") + "\n")
                if (!move.isNaN() && abs(move) > atr * 0.3) sb.append(if (move > 0) "ตลาดเอียงขึ้นก่อนข่าว (เก็งว่าออกมาแย่ต่อดอลลาร์)\n" else "ตลาดเอียงลงก่อนข่าว (เก็งว่าออกมาดีต่อดอลลาร์)\n")
                val up = lq?.above(); val dn = lq?.below()
                when (i.usdUp) {
                    1 -> { sb.append("🔺 ตัวเลขต่ำกว่าคาด → ทองมักพุ่ง" + (up?.let { " ไปทดสอบ ${px(it.second)}" } ?: "") + "\n"); sb.append("🔻 สูงกว่าคาด → ทองมักลง" + (dn?.let { " ไปทดสอบ ${px(it.second)}" } ?: "") + "\n") }
                    -1 -> { sb.append("🔺 ตัวเลขสูงกว่าคาด → ทองมักพุ่ง" + (up?.let { " ไปทดสอบ ${px(it.second)}" } ?: "") + "\n"); sb.append("🔻 ต่ำกว่าคาด → ทองมักลง" + (dn?.let { " ไปทดสอบ ${px(it.second)}" } ?: "") + "\n") }
                    else -> sb.append("🔺 น้ำเสียงผ่อนคลาย → ทองขึ้น · 🔻 น้ำเสียงเข้ม → ทองลง\n")
                }
                sb.append("⚠️ อย่ากดตอนนี้: สเปรดถ่าง ราคากระชากทั้งสองทาง")
            }
            "T+1", "T+3", "T+5" -> {
                val m = stage.drop(2)
                val mv = price - pre
                val dir = when { mv > atr * 0.4 -> 1; mv < -atr * 0.4 -> -1; else -> 0 }
                sb.append("⚡ ${if (medium) "ข่าวกลาง" else "ข่าว"}ออกแล้ว $m นาที: $names\n")
                sb.append("ก่อนข่าว ${px(pre)} → ตอนนี้ ${px(price)} (${pts(mv)})\n")
                sb.append("เหวี่ยง ${px(lo)}–${px(hi)} (%.0f จุด)\n".format((hi - lo) * 100))
                sb.append("ทิศ: " + when (dir) { 1 -> "ขึ้น 🔺 (ตลาดมองว่าแย่ต่อดอลลาร์)"; -1 -> "ลง 🔻 (ตลาดมองว่าดีต่อดอลลาร์)"; else -> "ยังไม่เลือกทาง ↔️" } + (if (abs(mv) > atr * 2) " · แรงมาก 💥" else "") + "\n")
                if (hi - pre > atr && price < pre + (hi - pre) * 0.4) sb.append("👀 พุ่งขึ้นแล้วตบกลับ = ขึ้นไม่พ้น → ระวังลงต่อ\n")
                if (pre - lo > atr && price > pre - (pre - lo) * 0.4) sb.append("👀 ทุบลงแล้วเด้งกลับ = ลงไม่พ้น → ระวังขึ้นต่อ\n")
                sb.append(if (stage == "T+5") "อย่าไล่ราคา — รอสรุปเต็ม 15 นาทีหลังข่าว" else "อัปเดตถัดไปอีก ${if (stage == "T+1") 2 else 2} นาที")
            }
            "T+30" -> {
                val mv = price - pre
                sb.append("🧭 30 นาทีหลัง $names\nก่อนข่าว ${px(pre)} → ตอนนี้ ${px(price)} (${pts(mv)}) · กรอบหลังข่าว ${px(lo)}–${px(hi)}\n")
                sb.append(when {
                    mv > atr && main.dir >= 0 -> "ทิศหลังข่าวขึ้น และไปทางเดียวกับเทรนด์หลัก — รอย่อเข้าแนวแล้วตาม"
                    mv < -atr && main.dir <= 0 -> "ทิศหลังข่าวลง และไปทางเดียวกับเทรนด์หลัก — รอเด้งขึ้นไม่พ้นแล้วตาม"
                    abs(mv) <= atr -> "ราคากลับมาใกล้จุดก่อนข่าว — ข่าวถูกกลืนแล้ว กลับไปเทรดตามแผนเดิม"
                    else -> "ข่าวดันสวนเทรนด์หลัก (${main.th}) — มักเป็นแค่กวาดสต็อป รอสัญญาณขึ้นไม่พ้น/ลงไม่พ้นที่ขอบ ${px(if (mv > 0) hi else lo)}"
                } + "\nบอทกลับมาหาไม้ได้แล้ว (ยังเช็คลิสต์ครบทุกไม้)")
            }
        }
        return sb.toString()
    }

    /** Which live stages each release gets: high impact → 7 updates, medium → 2. */
    fun stages(high: Boolean): List<Pair<String, Long>> = if (high)
        listOf("T-10" to -10L, "T-1" to -1L, "T+1" to 1L, "T+3" to 3L, "T+5" to 5L, "T+30" to 30L).map { it.first to it.second * 60_000L }
    else listOf("T-5" to -5L, "T+5" to 5L).map { it.first to it.second * 60_000L }

    /** Short list of today's releases for the morning message. */
    fun today(events: List<NewsEvent>, now: Long): String {
        val d = Session.dayKey(now)
        val list = events.filter { Session.dayKey(it.t) == d }.sortedBy { it.t }
        if (list.isEmpty()) return "วันนี้ไม่มีข่าวแรง USD ✅ เทรดได้ตามแผน"
        return list.joinToString("\n") { e ->
            val i = info(e.title)
            "• ${hhmm(e.t)} น. ${i.th} (คาด ${e.forecast.ifBlank { "—" }} / ก่อน ${e.previous.ifBlank { "—" }})\n  งดเทรด ${hhmm(e.t - 30 * 60_000L)}–${hhmm(e.t + 30 * 60_000L)} น. · " +
                when (i.usdUp) { 1 -> "สูงกว่าคาด = ทองลง"; -1 -> "สูงกว่าคาด = ทองขึ้น"; else -> "ดูน้ำเสียง Fed" }
        }
    }
}

/** A position the bot opened in MT5 (broker prices). beAt = price where the stop moves to break-even. */
data class Tracked(
    val id: Long, val side: Int, val lot: Double, val entry: Double, val sl: Double, val tp: Double,
    val risk: Double, val beAt: Double, val leg: Int, val src: String, val t: Long, val balAtOpen: Double,
    val be: Boolean = false, val lastMod: Long = 0L
)
data class MAction(val kind: String, val sl: Double = 0.0, val why: String = "")   // kind: close | sl | gone

/**
 * Live management of the bot's own positions:
 * 1) high-impact USD news within 20 min → close (gold can jump 300–700 points and skip the stop)
 * 2) price reached TP1 (or +1R for a single order) → stop to entry + 30 points (covers the spread)
 * 3) after break-even, every further 1R locks in more (stop trails 1R behind price, only tightens, at most every 10 min)
 * 4) price beyond the stop or target → MT5 has probably closed it: check the Trade tab
 */
object ManageRules {
    fun decide(p: Tracked, price: Double, newsMin: Long?, now: Long): MAction? {
        if (price <= 0) return null
        if (newsMin != null && newsMin in 0..20) return MAction("close", why = "ข่าวแรง USD ในอีก $newsMin นาที")
        if (p.side * (price - p.sl) <= 0 || p.side * (price - p.tp) >= 0) return MAction("gone", why = "ราคาแตะ SL/TP แล้ว")
        val prog = p.side * (price - p.entry)
        if (!p.be && p.side * (price - p.beAt) >= 0) {
            val ns = p.entry + p.side * 0.30
            if (p.side * (ns - p.sl) > 0) return MAction("sl", ns, "ถึง TP1 แล้ว เลื่อน SL บังทุน (ไม้นี้ไม่ขาดทุนแล้ว)")
        }
        if (p.be && p.risk > 0 && prog >= 2 * p.risk && now - p.lastMod > 10 * 60_000L) {
            val ns = price - p.side * p.risk
            if (p.side * (ns - p.sl) >= 0.3 * p.risk) return MAction("sl", ns, "ราคาวิ่ง +%.1fR ล็อกกำไรเพิ่ม".format(prog / p.risk))
        }
        return null
    }
}

/** One closed trade in the journal. */
data class JTrade(val t0: Long, val t1: Long, val side: Int, val lot: Double, val src: String, val pnl: Double, val r: Double)

object Journal {
    fun week(list: List<JTrade>, now: Long) = list.filter { now - it.t1 < 7 * 86_400_000L }

    fun stats(list: List<JTrade>, title: String): String {
        if (list.isEmpty()) return "$title\nยังไม่มีไม้ที่ปิดแล้ว"
        val w = list.filter { it.pnl > 0 }; val l = list.filter { it.pnl <= 0 }
        val pf = if (l.sumOf { -it.pnl } > 0) w.sumOf { it.pnl } / l.sumOf { -it.pnl } else Double.POSITIVE_INFINITY
        val sb = StringBuilder(title).append('\n')
        sb.append("ไม้ทั้งหมด %d · ชนะ %d (%.0f%%) · แพ้ %d\n".format(list.size, w.size, w.size * 100.0 / list.size, l.size))
        sb.append("กำไรสุทธิ %+.2f USD · เฉลี่ย %+.2fR/ไม้ · Profit factor %s\n".format(list.sumOf { it.pnl }, list.map { it.r }.average(), if (pf.isInfinite()) "∞" else "%.2f".format(pf)))
        sb.append("ไม้ที่ดีที่สุด %+.2f · แย่ที่สุด %+.2f\n".format(list.maxOf { it.pnl }, list.minOf { it.pnl }))
        list.groupBy { it.src.substringBefore(' ') }.forEach { (s, ts) -> sb.append("• %s: %d ไม้ %+.2f USD (ชนะ %.0f%%)\n".format(s, ts.size, ts.sumOf { it.pnl }, ts.count { it.pnl > 0 } * 100.0 / ts.size)) }
        var streak = 0; var worst = 0
        for (t in list.sortedBy { it.t1 }) { streak = if (t.pnl <= 0) streak + 1 else 0; worst = maxOf(worst, streak) }
        sb.append("แพ้ติดกันสูงสุด $worst ไม้")
        return sb.toString()
    }

    /** Plain-language coaching from the numbers (used when there is no AI key, and as context for the AI). */
    fun coach(list: List<JTrade>): String {
        if (list.size < 3) return "ข้อมูลยังน้อย (ไม่ถึง 3 ไม้) — ยังสรุปบทเรียนไม่ได้"
        val tips = ArrayList<String>()
        val bySrc = list.groupBy { it.src.substringBefore(' ') }
        bySrc.filter { (_, ts) -> ts.size >= 3 && ts.sumOf { it.pnl } < 0 }.forEach { (s, _) -> tips.add("• แหล่ง $s ขาดทุนรวม — พิจารณาหยุดตามแหล่งนี้ชั่วคราว") }
        val avgW = list.filter { it.pnl > 0 }.map { it.r }.average().takeIf { !it.isNaN() } ?: 0.0
        val avgL = list.filter { it.pnl <= 0 }.map { -it.r }.average().takeIf { !it.isNaN() } ?: 0.0
        if (avgW < avgL) tips.add("• กำไรเฉลี่ย %.2fR น้อยกว่าขาดทุนเฉลี่ย %.2fR — ปล่อยไม้กำไรให้วิ่งนานขึ้น อย่าปิดเร็ว".format(avgW, avgL))
        val win = list.count { it.pnl > 0 } * 1.0 / list.size
        if (win < 0.4) tips.add("• ชนะแค่ %.0f%% — คัดไม้ให้น้อยลง เข้าเฉพาะที่เช็คลิสต์ผ่านครบ".format(win * 100))
        val night = list.count { Session.hour(it.t0) in 0..7 }
        if (night > 0) tips.add("• มี $night ไม้ที่เปิดนอกเวลา 08:00–00:00")
        if (tips.isEmpty()) tips.add("• ตัวเลขสัปดาห์นี้ดี — ทำแบบเดิม อย่าเพิ่มล็อตเร็วเกินไป")
        return tips.joinToString("\n")
    }
}

/**
 * "โหมดคุมเข้ม": rules for gold positions the user opened by hand. Each returned line is a broken rule;
 * an empty list means the trade is within the plan. sl: −1 unknown (MT5 row did not show it), 0 none, >0 price.
 */
object Discipline {
    /** Largest lot that risks ≤ 2% of the account with a 600-point stop (never below the 0.01 minimum). */
    fun maxLot(balance: Double, contract: Double = 100.0): Double = maxOf(0.01, Math.floor(balance * 0.02 / (6.0 * contract) / 0.01) * 0.01)

    fun check(side: Int, lot: Double, sl: Double, seenAt: Long, balance: Double, lastLossAt: Long, mainDir: Int,
              botSides: Set<Int>, halted: Boolean, contract: Double = 100.0): List<String> {
        val out = ArrayList<String>()
        if (sl == 0.0) out.add("ไม่มี SL — ข่าวเดียวพอร์ตหายได้")
        val ml = maxLot(balance, contract)
        if (lot > ml + 1e-9) out.add("ล็อต %.2f เกินพอร์ต (พอร์ต $%.0f ควรไม่เกิน %.2f)".format(lot, balance, ml))
        val revenge = lastLossAt > 0 && seenAt - lastLossAt in 0..2 * 3600_000L
        if (revenge) out.add("เปิดภายใน 2 ชั่วโมงหลังขาดทุน — สัญญาณเทรดเอาคืน")
        if (revenge && mainDir != 0 && side == -mainDir) out.add("สวนเทรนด์หลักตอนเพิ่งขาดทุน")
        if (-side in botSides) out.add("สวนไม้ที่บอทถืออยู่ — เปิดสวนกันเองแบบที่ทำพอร์ตแตกครั้งก่อน")
        if (!Session.open(seenAt)) out.add("นอกเวลาเทรด 08:00–00:00 ที่ตั้งไว้")
        if (halted) out.add("เบรกขาดทุนประจำวัน/สัปดาห์ทำงานอยู่ — วันนี้ควรพัก")
        return out
    }
}

/**
 * Weekly self-pruning on real data: a module whose stress-test result (costs ×2) is negative over enough
 * trades is switched off; it comes back automatically when a later backtest shows it positive again.
 */
object Prune {
    data class Mod(val name: String, val n: Int, val r: Double)
    fun decide(stress: List<Mod>, minTrades: Int = 15): Set<String> = stress.filter { it.n >= minTrades && it.r < 0 }.map { it.name }.toSet()
}

/**
 * "บอทเทรดข่าว" research lab. Trading the exact second of a release is not possible for a phone bot
 * (10–20 s to place an order, spreads blow out), so it trades AFTER the release on 5-minute bars:
 *  • FADE — the release bar spikes one way and closes back ≥ half of the spike (ขึ้นไม่พ้น/ลงไม่พ้น):
 *           enter against the spike, stop beyond the spike, target a little past the pre-release price.
 *  • CONT — 15 minutes after the release price still holds well beyond the pre-release price:
 *           enter with the move, stop at half the move, target 1.2R.
 * Past releases are found without a calendar: 5-minute bars at the usual US release times (UTC
 * 12:30/13:30/14:00/15:00/18:00/19:00) whose range is ≥ k× the normal bar.
 */
data class NewsTrade(val strat: String, val t: Long, val side: Int, val r: Double)
data class StratStat(val name: String, val n: Int, val win: Double, val avgR: Double, val pf: Double) {
    /** live trading is allowed only for a strategy that proved itself on enough past releases */
    val passed get() = n >= 20 && win >= 0.70 && avgR > 0
}
data class NewsSetup(val strat: String, val side: Int, val entry: Double, val sl: Double, val tp: Double)

object NewsLab {
    private val CAND = setOf(12 * 60 + 30, 13 * 60 + 30, 14 * 60, 15 * 60, 18 * 60, 19 * 60)
    private fun minuteUtc(t: Long) = ((t / 60_000L) % 1440).toInt()

    fun events(cs: List<Candle>, k: Double = 3.0): List<Int> {
        val out = ArrayList<Int>()
        for (i in 48 until cs.size - 30) {
            if (minuteUtc(cs[i].t) !in CAND) continue
            val dow = ((cs[i].t / 86_400_000L + 4) % 7).toInt()     // 0 = Sunday
            if (dow == 0 || dow == 6) continue
            val med = cs.subList(i - 48, i).map { it.h - it.l }.sorted()[24]
            if (med > 0 && cs[i].h - cs[i].l >= k * med) out.add(i)
        }
        return out
    }

    fun fade(cs: List<Candle>, i: Int): NewsSetup? {
        val e = cs[i]; val range = e.h - e.l; if (range <= 0) return null
        val up = e.h - e.o; val dn = e.o - e.l
        return if (up >= dn && up >= 0.6 * range && e.h - e.c >= 0.5 * up) {
            val sl = e.h + 0.15 * range; val tp = e.o - 0.25 * range
            if (e.c - tp < 0.4 * (sl - e.c)) null else NewsSetup("FADE", -1, e.c, sl, tp)
        } else if (dn > up && dn >= 0.6 * range && e.c - e.l >= 0.5 * dn) {
            val sl = e.l - 0.15 * range; val tp = e.o + 0.25 * range
            if (tp - e.c < 0.4 * (e.c - sl)) null else NewsSetup("FADE", 1, e.c, sl, tp)
        } else null
    }

    fun cont(cs: List<Candle>, i: Int): NewsSetup? {
        if (i + 2 >= cs.size) return null
        val o = cs[i].o; val r0 = cs[i].h - cs[i].l; val c2 = cs[i + 2].c; val mv = c2 - o
        val side = if (mv > 0) 1 else -1
        if (abs(mv) < 0.6 * r0 || (i..i + 2).any { (cs[it].c - o) * side <= 0 } || (cs[i + 2].c - cs[i + 2].o) * side <= 0) return null
        val sl = c2 - side * 0.5 * abs(mv)
        return NewsSetup("CONT", side, c2, sl, c2 + side * 1.2 * abs(c2 - sl))
    }

    /** R of one trade: stop checked before target inside a bar (conservative), cost in price units, flat after 2 h. */
    fun simulate(cs: List<Candle>, from: Int, s: NewsSetup, cost: Double, maxBars: Int = 24): Double {
        val risk = abs(s.entry - s.sl); if (risk <= 0) return 0.0
        var exit = cs[minOf(cs.size - 1, from + maxBars)].c
        for (j in from + 1..minOf(cs.size - 1, from + maxBars)) {
            val b = cs[j]
            if ((s.side == 1 && b.l <= s.sl) || (s.side == -1 && b.h >= s.sl)) { exit = s.sl; break }
            if ((s.side == 1 && b.h >= s.tp) || (s.side == -1 && b.l <= s.tp)) { exit = s.tp; break }
        }
        return ((exit - s.entry) * s.side - cost) / risk
    }

    fun run(cs: List<Candle>, cost: Double = 0.5): Pair<List<NewsTrade>, List<StratStat>> {
        val trades = ArrayList<NewsTrade>()
        for (i in events(cs)) {
            fade(cs, i)?.let { trades.add(NewsTrade("FADE", cs[i].t, it.side, simulate(cs, i, it, cost))) }
            cont(cs, i)?.let { trades.add(NewsTrade("CONT", cs[i].t, it.side, simulate(cs, i + 2, it, cost))) }
        }
        val stats = listOf("FADE", "CONT").map { nm ->
            val ts = trades.filter { it.strat == nm }
            val w = ts.filter { it.r > 0 }; val l = ts.filter { it.r <= 0 }
            StratStat(nm, ts.size, if (ts.isEmpty()) 0.0 else w.size.toDouble() / ts.size, if (ts.isEmpty()) 0.0 else ts.map { it.r }.average(),
                if (l.sumOf { -it.r } > 0) w.sumOf { it.r } / l.sumOf { -it.r } else 0.0)
        }
        return trades to stats
    }

    fun report(stats: List<StratStat>, events: Int, days: Double): String {
        val th = mapOf("FADE" to "พุ่งแล้วตบกลับ (ขึ้น/ลงไม่พ้น)", "CONT" to "ตามทิศหลังข่าว 15 นาที")
        return "📰 Backtest เทรดข่าว: เจอข่าวแรงในอดีต $events ครั้ง ใน %.0f วัน (หักค่าสเปรด/สลิป 50 จุดต่อไม้)\n".format(days) +
            stats.joinToString("\n") { s -> "%s %s: %d ไม้ · ชนะ %.0f%% · เฉลี่ย %+.2fR · PF %.2f → %s".format(if (s.passed) "✅" else "❌", th[s.name], s.n, s.win * 100, s.avgR, s.pf,
                when { s.passed -> "ผ่าน เปิดเทรดข่าวท่านี้"; s.n < 20 -> "ไม้น้อยไป (<20) ยังสรุปไม่ได้"; s.avgR <= 0 -> "ขาดทุนหลังหักต้นทุน"; else -> "ชนะไม่ถึง 70%" }) } +
            "\n(บอทเทรดข่าวเองเฉพาะท่าที่ผ่าน: ชนะ ≥70% และกำไรเฉลี่ยเป็นบวก จากอย่างน้อย 20 ไม้)"
    }
}

/**
 * "ห้องวิจัยกลางคืน": walk-forward research. A candidate setting is judged only on data the brain had not
 * seen yet: for each fold, stats(run up to split + 15 %) − stats(run up to split) — the brain is causal, so the
 * trades before the split are identical in both runs and the difference is exactly the unseen period.
 * A change is adopted only if it beats the current setting out of sample, has enough trades, and still makes
 * money with doubled costs.
 */
data class LabStat(val trades: Int, val wins: Int, val r: Double) {
    val exp get() = if (trades > 0) r / trades else 0.0
    operator fun plus(o: LabStat) = LabStat(trades + o.trades, wins + o.wins, r + o.r)
}
data class LabCand(val name: String, val apply: (BrainCfg) -> BrainCfg)
data class LabResult(val name: String, val stat: LabStat)

object Lab {
    val FOLDS = listOf(0.55, 0.70, 0.85)

    fun candidates(base: BrainCfg, extra: List<LabCand> = emptyList()): List<LabCand> = listOf(
        LabCand("ไม่เทรดสวนเทรนด์หลักเลย") { it.copy(allowCounter = false) },
        LabCand("RSI4 รอย่อ/เด้งก่อนเข้า") { it.copy(rsi4Gate = true) },
        LabCand("ต้องมี FVG ยืนยันแรงก่อนเข้า") { it.copy(fvgConfirm = true) },
        LabCand("Sweep รอ MSS + FVG") { it.copy(sweepMss = true) },
        LabCand("ปิดท่าโซน/Order Block (ZONE)") { it.copy(disabled = it.disabled + "ZONE") },
        LabCand("RSI4 ห้ามไล่ราคา (>90 / <10)") { it.copy(rsi4Chase = 90.0) },
        LabCand("RSI4 ห้ามไล่ราคา (>80 / <20)") { it.copy(rsi4Chase = 80.0) },
        LabCand("สภาโหวต ≥3") { it.copy(councilMin = 3) }, LabCand("สภาโหวต ≥4") { it.copy(councilMin = 4) },
        LabCand("สภาโหวต ≥6") { it.copy(councilMin = 6) },
        LabCand("TP1 0.8R") { it.copy(tp1R = 0.8) }, LabCand("TP1 1.3R") { it.copy(tp1R = 1.3) },
        LabCand("TP2 1.5R") { it.copy(tp2R = 1.5) }, LabCand("TP2 2.5R") { it.copy(tp2R = 2.5) }, LabCand("TP2 3R") { it.copy(tp2R = 3.0) },
        LabCand("SL ขั้นต่ำ 0.6 ATR") { it.copy(minSlAtr = 0.6) }, LabCand("SL ขั้นต่ำ 1.2 ATR") { it.copy(minSlAtr = 1.2) },
        LabCand("SL ขั้นต่ำ 1.5 ATR") { it.copy(minSlAtr = 1.5) },
        LabCand("เทรดเฉพาะ 14:00–00:00") { it.copy(sessStartH = 14) },
        LabCand("Quant veto 0") { it.copy(quantVeto = 0.0) }, LabCand("Quant veto 0.2") { it.copy(quantVeto = 0.2) },
    ).plus(extra).filter { c -> c.apply(base) != base }

    /** One closed backtest trade: entry time, module, R. */
    data class BtTrade(val t: Long, val module: String, val side: Int, val r: Double, val counter: Boolean)

    fun trades(r: BrainResult): List<BtTrade> {
        val out = ArrayList<BtTrade>(); var open: BrainEvent? = null
        for (e in r.events) when (e.kind) {
            "ENTRY" -> open = e
            "EXIT" -> { open?.let { out.add(BtTrade(it.time, it.module, it.side, e.r, it.text.contains("สวนเทรนด์"))) }; open = null }
        }
        return out
    }

    /**
     * Weekend review: where do the losses cluster? Looks at 2-hour windows (Bangkok), modules and counter-trend
     * trades. Each cluster with ≥ 10 trades and an average below −0.2R becomes a candidate fix, which still has to
     * pass the same out-of-sample test as everything else.
     */
    fun mine(ts: List<BtTrade>): Pair<String, List<LabCand>> {
        val sb = StringBuilder(); val fixes = ArrayList<LabCand>()
        val byHour = ts.groupBy { Session.hour(it.t) / 2 * 2 }
        for ((h, g) in byHour.toSortedMap()) {
            val exp = g.map { it.r }.average()
            if (g.size >= 10 && exp < -0.2) {
                sb.append("• %02d:00–%02d:00 น.: %d ไม้ เฉลี่ย %+.2fR ← เสียบ่อย\n".format(h, h + 2, g.size, exp))
                fixes.add(LabCand("งดเข้าไม้ %02d:00–%02d:00".format(h, h + 2)) { it.copy(blockHours = it.blockHours + setOf(h, h + 1)) })
            }
        }
        for ((m, g) in ts.groupBy { it.module }) {
            val exp = g.map { it.r }.average()
            if (g.size >= 10 && exp < -0.2) { sb.append("• ท่า %s: %d ไม้ เฉลี่ย %+.2fR ← ขาดทุน\n".format(m, g.size, exp)); fixes.add(LabCand("ปิดท่า $m") { it.copy(disabled = it.disabled + m) }) }
        }
        val ct = ts.filter { it.counter }
        if (ct.size >= 10 && ct.map { it.r }.average() < -0.2) sb.append("• ไม้สวนเทรนด์: %d ไม้ เฉลี่ย %+.2fR ← ขาดทุน\n".format(ct.size, ct.map { it.r }.average()))
        val worst = ts.sortedBy { it.r }.take(3)
        if (worst.isNotEmpty()) sb.append("ไม้ที่เสียหนักสุด: " + worst.joinToString(" · ") { "%s %s %02d:00 %+.1fR".format(it.module, if (it.side == 1) "BUY" else "SELL", Session.hour(it.t), it.r) } + "\n")
        return (if (sb.isEmpty()) "ไม่พบจุดที่เสียซ้ำ ๆ อย่างมีนัย\n" else sb.toString()) to fixes
    }

    private fun stat(r: BrainResult) = LabStat(r.trades, r.wins, r.totalR)

    /**
     * Live, the brain only sees about 1,000 candles, so a module paused for losing comes back within days. On a long
     * history it would stay paused for good and the test would end after a few dozen trades.
     */
    fun research(c: BrainCfg) = c.copy(adaptOn = false)

    /** Out-of-sample stats of one setting over all folds. */
    fun walkForward(cs: List<Candle>, c1: List<Candle>, c2: List<Candle>, eur: List<Candle>?, cfg: BrainCfg): LabStat {
        @Suppress("NAME_SHADOWING") val cfg = research(cfg)
        var total = LabStat(0, 0, 0.0)
        for (f in FOLDS) {
            val a = (cs.size * f).toInt(); val b = minOf(cs.size, (cs.size * (f + 0.15)).toInt())
            val seen = stat(Brain(cfg).run(cs.subList(0, a), c1, c2, eur))
            val upto = stat(Brain(cfg).run(cs.subList(0, b), c1, c2, eur))
            total += LabStat(upto.trades - seen.trades, upto.wins - seen.wins, upto.r - seen.r)
        }
        return total
    }

    data class Verdict(val base: LabStat, val tested: List<LabResult>, val pick: LabResult?, val why: String)

    /** The last 15% of the history is never used to choose — only to confirm the choice afterwards. */
    const val HOLDOUT = 0.85

    /** Stats of [cfg] on the final holdout only (run to the end − run to the holdout start; the brain is causal). */
    fun holdout(cs: List<Candle>, c1: List<Candle>, c2: List<Candle>, eur: List<Candle>?, cfg: BrainCfg): LabStat {
        @Suppress("NAME_SHADOWING") val cfg = research(cfg)
        val a = (cs.size * HOLDOUT).toInt()
        val seen = stat(Brain(cfg).run(cs.subList(0, a), c1, c2, eur)); val all = stat(Brain(cfg).run(cs, c1, c2, eur))
        return LabStat(all.trades - seen.trades, all.wins - seen.wins, all.r - seen.r)
    }

    /**
     * Tests candidates until [deadline]. Selection uses walk-forward folds inside the first 85% only; the winner must
     * then (1) not do worse than the current setting on the untouched last 15% and (2) stay profitable with costs ×2.
     * This guards against picking the luckiest of many candidates (selection bias).
     */
    fun search(cs: List<Candle>, c1: List<Candle>, c2: List<Candle>, eur: List<Candle>?, base: BrainCfg,
               deadline: Long = Long.MAX_VALUE, minTrades: Int = 20, extra: List<LabCand> = emptyList(), progress: (String) -> Unit = {}): Verdict {
        val sel = cs.subList(0, (cs.size * HOLDOUT).toInt())
        val b = walkForward(sel, c1, c2, eur, base)
        val tested = ArrayList<LabResult>()
        for (c in candidates(base, extra)) {
            if (System.currentTimeMillis() > deadline) break
            progress(c.name)
            tested.add(LabResult(c.name, walkForward(sel, c1, c2, eur, c.apply(base))))
        }
        val ok = tested.filter { it.stat.trades >= minTrades && it.stat.exp > b.exp + 0.05 && it.stat.r > b.r }.sortedByDescending { it.stat.r }
        if (ok.isEmpty()) return Verdict(b, tested, null, "ไม่มีค่าไหนชนะค่าปัจจุบันบนข้อมูลที่ไม่เคยเห็นอย่างมีนัย — คงค่าเดิม")
        val baseHold = holdout(cs, c1, c2, eur, base)
        var reason = ""
        for (best in ok.take(3)) {
            val cand = candidates(base, extra).first { it.name == best.name }.apply(base)
            val h = holdout(cs, c1, c2, eur, cand)
            if (h.r < baseHold.r || (h.trades >= 5 && h.r <= 0)) { reason = "ผ่านรอบคัดเลือก แต่แย่ลงบนข้อมูลสำรองช่วงท้ายที่ไม่ได้ใช้คัด (%+.1fR เทียบค่าเดิม %+.1fR) — คงค่าเดิม".format(h.r, baseHold.r); continue }
            val stress = Brain(research(cand).copy(cost = cand.cost * 2)).run(cs, c1, c2, eur)
            if (stress.totalR > 0) return Verdict(b, tested, best, "ชนะค่าเดิมบนข้อมูลที่ไม่เคยเห็น ยืนยันซ้ำบนข้อมูลสำรองช่วงท้าย (%+.1fR) และยังกำไรเมื่อคิดค่าใช้จ่าย ×2".format(h.r))
            reason = "ค่าที่ดีกว่าขาดทุนเมื่อคิดค่าใช้จ่าย ×2 — คงค่าเดิม"
        }
        return Verdict(b, tested, null, reason)
    }

    /** /sweeptest: the plain SWEEP entry against Sweep + MSS + FVG on the same history. */
    fun compareSweep(cs: List<Candle>, c1: List<Candle>, c2: List<Candle>, eur: List<Candle>?, base: BrainCfg): String {
        fun line(name: String, cfg: BrainCfg): String {
            val w = walkForward(cs.subList(0, (cs.size * HOLDOUT).toInt()), c1, c2, eur, cfg)
            val h = holdout(cs, c1, c2, eur, cfg)
            val sw = trades(Brain(research(cfg)).run(cs, c1, c2, eur)).filter { it.module == "SWEEP" }
            fun pct(win: Int, n: Int) = if (n > 0) win * 100.0 / n else 0.0
            return "\n$name\n" +
                "• ทั้งระบบ (ทดสอบนอกตัวอย่าง): %d ไม้ · ชนะ %.0f%% · รวม %+.1fR\n".format(w.trades, pct(w.wins, w.trades), w.r) +
                "• ช่วงท้าย 15%%: %d ไม้ · ชนะ %.0f%% · รวม %+.1fR\n".format(h.trades, pct(h.wins, h.trades), h.r) +
                "• เฉพาะท่า Sweep (ทั้งช่วง): %d ไม้ · ชนะ %.0f%% · รวม %+.1fR\n".format(sw.size, pct(sw.count { it.r > 0 }, sw.size), sw.sumOf { it.r })
        }
        return line("1) ของเดิม", base.copy(sweepMss = false)) + line("2) Sweep+MSS+FVG", base.copy(sweepMss = true))
    }

    fun report(v: Verdict, minutes: Long): String {
        val sb = StringBuilder("🌙 ห้องวิจัย (ใช้เวลา $minutes นาที, ทดสอบ ${v.tested.size} แบบ: walk-forward 3 รอบ + ยืนยันบนข้อมูลสำรอง 15% ช่วงท้าย)\n")
        sb.append("ค่าปัจจุบัน: %d ไม้ · ชนะ %.0f%% · เฉลี่ย %+.2fR (ข้อมูลที่บอทไม่เคยเห็น)\n".format(v.base.trades, if (v.base.trades > 0) v.base.wins * 100.0 / v.base.trades else 0.0, v.base.exp))
        v.tested.sortedByDescending { it.stat.r }.take(5).forEach { sb.append("• %s: %d ไม้ %+.2fR/ไม้\n".format(it.name, it.stat.trades, it.stat.exp)) }
        sb.append(if (v.pick != null) "✅ ปรับใช้: ${v.pick.name} — ${v.why}\n(จะย้อนกลับเองถ้าผลจริง 2 สัปดาห์แย่ลง)" else "➖ ${v.why}")
        return sb.toString()
    }
}

/**
 * Real spot gold (XAU/USD) from Twelve Data for research only. Pure parsing / merging so it can be tested.
 * Response: {"meta":{...},"values":[{"datetime":"2026-12-04 15:35:00","open":"4200.1","high":..,"low":..,"close":..}],"status":"ok"}
 * Error:    {"code":403,"message":"...","status":"error"}
 */
object TwelveParse {
    private val fmt = java.text.SimpleDateFormat("yyyy-MM-dd HH:mm:ss", java.util.Locale.US).apply { timeZone = java.util.TimeZone.getTimeZone("UTC") }
    private val fmtD = java.text.SimpleDateFormat("yyyy-MM-dd", java.util.Locale.US).apply { timeZone = java.util.TimeZone.getTimeZone("UTC") }
    private fun field(obj: String, k: String) = Regex("\"$k\"\\s*:\\s*\"([^\"]*)\"").find(obj)?.groupValues?.get(1)

    fun interval(tf: String): String? = mapOf("1m" to "1min", "5m" to "5min", "15m" to "15min", "30m" to "30min", "1h" to "1h",
        "2h" to "2h", "4h" to "4h", "1d" to "1day", "1w" to "1week")[tf]

    fun tfMs(tf: String): Long = mapOf("1m" to 60_000L, "5m" to 300_000L, "15m" to 900_000L, "30m" to 1_800_000L, "1h" to 3_600_000L,
        "2h" to 7_200_000L, "4h" to 14_400_000L, "1d" to 86_400_000L, "1w" to 604_800_000L)[tf] ?: 300_000L

    fun dateText(t: Long): String = synchronized(fmt) { fmt.format(java.util.Date(t)) }

    /** Candles oldest-first with ct = open + bar length, or an error message. */
    fun parse(body: String, tf: String): Pair<List<Candle>, String?> {
        if (Regex("\"status\"\\s*:\\s*\"error\"").containsMatchIn(body)) return emptyList<Candle>() to (field(body, "message") ?: "error")
        val i = body.indexOf("\"values\""); if (i < 0) return emptyList<Candle>() to "no values"
        val len = tfMs(tf); val out = ArrayList<Candle>()
        for (m in Regex("\\{[^{}]*\\}").findAll(body.substring(i))) {
            val o = m.value
            val dt = field(o, "datetime") ?: continue
            val t = try { synchronized(fmt) { if (dt.length > 10) fmt.parse(dt)!!.time else fmtD.parse(dt)!!.time } } catch (_: Exception) { continue }
            val op = field(o, "open")?.toDoubleOrNull(); val h = field(o, "high")?.toDoubleOrNull()
            val l = field(o, "low")?.toDoubleOrNull(); val c = field(o, "close")?.toDoubleOrNull()
            if (op == null || h == null || l == null || c == null || h < l || op <= 0) continue
            out.add(Candle(t, op, h, l, c, field(o, "volume")?.toDoubleOrNull() ?: 0.0, t + len))
        }
        return out.sortedBy { it.t } to null
    }

    /** Union by open time, oldest first, newest copy wins. */
    fun merge(a: List<Candle>, b: List<Candle>): List<Candle> = (a + b).associateBy { it.t }.values.sortedBy { it.t }

    /** A feed is usable when its last close is within 3% of the reference price (catches wrong symbol / units). */
    fun sane(cs: List<Candle>, ref: Double?): Boolean = cs.isNotEmpty() && (ref == null || kotlin.math.abs(cs.last().c - ref) <= ref * 0.03)
}

/** A supply (sell) or demand (buy) zone: the small base candles right before a strong move away. */
data class SDZone(val tf: String, val demand: Boolean, val lo: Double, val hi: Double, val t: Long, val strength: Double, val tests: Int) {
    val mid get() = (lo + hi) / 2
}

data class ZoneEvent(val tf: String, val kind: String, val dir: Int, val zone: SDZone?, val level: Double, val price: Double, val text: String) {
    /** unique per zone/level and event, for de-duplication */
    val key get() = "$tf|$kind|${zone?.t ?: level.toLong()}|$dir"
}

object ZoneScan {
    fun atr(cs: List<Candle>, end: Int = cs.size, n: Int = 14): Double {
        val from = maxOf(1, end - n); if (end - from < 1) return (cs.getOrNull(end - 1)?.let { it.h - it.l } ?: 1.0).coerceAtLeast(1e-9)
        var s = 0.0
        for (i in from until end) { val c = cs[i]; val pc = cs[i - 1].c; s += maxOf(c.h - c.l, kotlin.math.abs(c.h - pc), kotlin.math.abs(c.l - pc)) }
        return (s / (end - from)).coerceAtLeast(1e-9)
    }

    /**
     * Zones still alive at the end of [cs]: an impulse of ≥ 2 ATR within 3 candles, launched from 1–3 small base candles.
     * Demand = base under an up-move (low of base → top of base bodies); supply mirrors it. A close 0.1 ATR through the
     * far side kills a zone; each later visit counts as a test (fresh zones = 0 tests are the strongest).
     */
    fun zones(cs: List<Candle>, tf: String): List<SDZone> {
        val out = ArrayList<SDZone>(); val n = cs.size
        if (n < 30) return out
        var i = 16
        while (i < n - 3) {
            val a = atr(cs, i); val b = cs[i]
            val move = cs[i + 2].c - b.o
            val body = kotlin.math.abs(b.c - b.o)
            if (kotlin.math.abs(move) >= 2.0 * a && body >= 0.8 * a && kotlin.math.sign(b.c - b.o) == kotlin.math.sign(move)) {
                val up = move > 0
                var j = i - 1; val base = ArrayList<Candle>()
                while (j >= i - 3 && j >= 0 && kotlin.math.abs(cs[j].c - cs[j].o) <= 0.6 * a) { base.add(cs[j]); j-- }
                if (base.isEmpty()) base.add(cs[i - 1])
                var lo: Double; var hi: Double
                if (up) { lo = base.minOf { it.l }; hi = base.maxOf { maxOf(it.o, it.c) } } else { hi = base.maxOf { it.h }; lo = base.minOf { minOf(it.o, it.c) } }
                if (hi - lo < 0.2 * a) { if (up) hi = lo + 0.2 * a else lo = hi - 0.2 * a }
                if (hi - lo > 1.5 * a) { if (up) hi = lo + 1.5 * a else lo = hi - 1.5 * a }
                // life after the impulse
                var tests = 0; var dead = false; var inside = false
                for (k in i + 3 until n) {
                    val c = cs[k]; val ak = atr(cs, k)
                    if (up && c.c < lo - 0.1 * ak || !up && c.c > hi + 0.1 * ak) { dead = true; break }
                    val touch = c.l <= hi && c.h >= lo
                    if (touch && !inside) tests++
                    inside = touch
                }
                if (!dead) out.add(SDZone(tf, up, lo, hi, base.minOf { it.t }, kotlin.math.abs(move) / a, tests))
                i += 3; continue
            }
            i++
        }
        // overlapping zones of the same kind: keep the stronger one
        val kept = ArrayList<SDZone>()
        for (z in out.sortedByDescending { it.strength }) if (kept.none { it.demand == z.demand && it.lo <= z.hi && z.lo <= it.hi }) kept.add(z)
        return kept
    }

    /** Nearest demand at/under the price and supply at/over it, up to [k] each. */
    fun nearest(zs: List<SDZone>, px: Double, k: Int = 2): Pair<List<SDZone>, List<SDZone>> =
        zs.filter { it.demand && it.lo <= px }.sortedByDescending { it.hi }.take(k) to zs.filter { !it.demand && it.hi >= px }.sortedBy { it.lo }.take(k)

    /**
     * What the last closed candle did: REVERSAL (rejection from a zone), BREAK (closed through a zone), TOUCH (first
     * visit to a fresh zone), SWING (close beyond the 20-candle high/low). Zones come from the candles BEFORE it.
     */
    fun events(cs: List<Candle>, tf: String, touches: Boolean = true): List<ZoneEvent> {
        if (cs.size < 40) return emptyList()
        val hist = cs.dropLast(1); val b = cs.last(); val p = hist.last(); val a = atr(hist)
        val ev = ArrayList<ZoneEvent>()
        val bull = b.c > b.o; val bear = b.c < b.o; val body = kotlin.math.abs(b.c - b.o).coerceAtLeast(a * 0.05)
        for (z in zones(hist, tf)) {
            val touched = b.l <= z.hi && b.h >= z.lo
            if (z.demand) {
                if (b.c < z.lo - 0.1 * a) ev.add(ZoneEvent(tf, "BREAK", -1, z, z.lo, b.c, "เบรกดีมานลง — แนวรับแตก"))
                else if (touched && bull && b.c > z.mid && (minOf(b.o, b.c) - b.l >= 1.5 * body || (p.c < p.o && b.c > p.o)))
                    ev.add(ZoneEvent(tf, "REVERSAL", 1, z, z.hi, b.c, "กลับตัวขึ้นที่ดีมาน (ไส้ล่าง/กลืนกิน)"))
                else if (touches && touched && z.tests == 0) ev.add(ZoneEvent(tf, "TOUCH", 1, z, z.hi, b.c, "ราคาเข้าโซนดีมานสด (ยังไม่เคยถูกทดสอบ)"))
            } else {
                if (b.c > z.hi + 0.1 * a) ev.add(ZoneEvent(tf, "BREAK", 1, z, z.hi, b.c, "เบรกซัพพลายขึ้น — แนวต้านแตก"))
                else if (touched && bear && b.c < z.mid && (b.h - maxOf(b.o, b.c) >= 1.5 * body || (p.c > p.o && b.c < p.o)))
                    ev.add(ZoneEvent(tf, "REVERSAL", -1, z, z.lo, b.c, "กลับตัวลงที่ซัพพลาย (ไส้บน/กลืนกิน) — ขึ้นไม่พ้นแล้วตบลง"))
                else if (touches && touched && z.tests == 0) ev.add(ZoneEvent(tf, "TOUCH", -1, z, z.lo, b.c, "ราคาเข้าโซนซัพพลายสด (ยังไม่เคยถูกทดสอบ)"))
            }
        }
        val w = hist.takeLast(20); val hh = w.maxOf { it.h }; val ll = w.minOf { it.l }
        if (b.c > hh + 0.05 * a && p.c <= hh) ev.add(ZoneEvent(tf, "SWING", 1, null, hh, b.c, "เบรกเอาท์ High 20 แท่ง"))
        if (b.c < ll - 0.05 * a && p.c >= ll) ev.add(ZoneEvent(tf, "SWING", -1, null, ll, b.c, "เบรกดาวน์ Low 20 แท่ง"))
        return ev
    }

    /** RSI(4) of the last [k] closed candles (newest last). */
    fun rsi4(cs: List<Candle>, k: Int = 3): List<Double> = Ind.rsi(DoubleArray(cs.size) { cs[it].c }, 4).toList().takeLast(k).filter { !it.isNaN() }

    fun rsi4Label(v: Double) = when { v >= 90 -> "พุ่งสุดตึง"; v >= 75 -> "ตึงบน"; v <= 10 -> "ดิ่งสุดตึง"; v <= 25 -> "ตึงล่าง"; else -> "กลาง" }

    /**
     * Quality 1–5 stars: fresh zone, with the main trend, RSI4 stretched the right way (a pullback into the zone, not a
     * chase), higher timeframe, strong impulse. Breakouts get the RSI4 star when they are NOT already overstretched.
     */
    fun stars(e: ZoneEvent, main: MainTrend, r4: List<Double>): Int {
        var s = 0
        if (e.zone?.tests == 0) s++
        if (main.dir == e.dir) s++
        val pull = if (e.dir > 0) r4.any { it <= 25 } else r4.any { it >= 75 }
        val chase = r4.lastOrNull()?.let { if (e.dir > 0) it >= 90 else it <= 10 } ?: false
        if (if (e.kind == "REVERSAL" || e.kind == "TOUCH") pull else !chase) s++
        if (e.tf == "1h" || e.tf == "4h" || e.tf == "1d") s++
        if ((e.zone?.strength ?: 0.0) >= 3.0 || e.kind == "SWING" && e.tf != "5m") s++
        return s.coerceIn(1, 5)
    }

    fun tfName(tf: String) = mapOf("5m" to "M5", "15m" to "M15", "1h" to "H1", "4h" to "H4", "1d" to "D1")[tf] ?: tf

    /** Alert text with a plan sketch: stop beyond the zone, first target at the next opposite zone. */
    fun alert(e: ZoneEvent, all: List<SDZone>, main: MainTrend, off: Double, atr: Double, r4: List<Double> = emptyList()): String {
        fun px(v: Double) = "%.2f".format(v + off)
        val st = stars(e, main, r4)
        val icon = when (e.kind) { "REVERSAL" -> if (e.dir > 0) "🟢" else "🔴"; "BREAK", "SWING" -> if (e.dir > 0) "🚀" else "📉"; else -> "📍" }
        val sb = StringBuilder("$icon [${tfName(e.tf)}] ${e.text} ${"★".repeat(st)}${"☆".repeat(5 - st)}\n")
        e.zone?.let { sb.append("โซน ${if (it.demand) "ดีมาน" else "ซัพพลาย"} ${px(it.lo)}–${px(it.hi)} · แรงส่ง %.1f ATR · ทดสอบแล้ว %d ครั้ง\n".format(it.strength, it.tests)) }
            ?: sb.append("แนว ${px(e.level)}\n")
        r4.lastOrNull()?.let { v -> sb.append("RSI4 %.0f (%s)%s\n".format(v, rsi4Label(v),
            if (e.dir > 0 && v >= 90 || e.dir < 0 && v <= 10) " ⚠️ ตึงแล้ว อย่าไล่ — รอย่อ" else if (e.dir > 0 && r4.any { it <= 25 } || e.dir < 0 && r4.any { it >= 75 }) " ✅ ย่อ/เด้งมาพอดี" else "")) }
        sb.append("ราคาปิด ${px(e.price)} · เทรนด์หลัก: ${main.th}${if (main.dir != 0 && main.dir != e.dir) " ⚠️ สวนเทรนด์" else if (main.dir == e.dir) " ✅ ตามเทรนด์" else ""}\n")
        if (e.kind != "TOUCH") {
            val sl = when { e.zone != null && e.kind == "REVERSAL" -> if (e.dir > 0) e.zone.lo - 0.2 * atr else e.zone.hi + 0.2 * atr
                e.dir > 0 -> e.level - 0.5 * atr; else -> e.level + 0.5 * atr }
            val (dem, sup) = nearest(all, e.price, 1)
            val tp = if (e.dir > 0) sup.firstOrNull()?.lo else dem.firstOrNull()?.hi
            sb.append("ไอเดีย: ${if (e.dir > 0) "BUY" else "SELL"} · SL ~${px(sl)}" + (tp?.let { " · เป้าแรก ${px(it)} (โซนถัดไป)" } ?: "") + "\n")
            if (e.kind == "BREAK" || e.kind == "SWING") sb.append("เบรกเอาท์มักย่อกลับมาทดสอบ — รอรีเทสต์ดีกว่าไล่ราคา\n")
        }
        return sb.toString()
    }
}

/** Market structure: swing highs/lows and the moment a trend flips (change of character → confirmation). */
data class FlipEvent(val tf: String, val stage: String, val dir: Int, val level: Double, val price: Double, val invalid: Double)

object Structure {
    /** Confirmed swing points (k candles on each side): (index, isHigh). */
    fun swings(cs: List<Candle>, k: Int = 3): List<Pair<Int, Boolean>> {
        val out = ArrayList<Pair<Int, Boolean>>()
        for (i in k until cs.size - k) {
            val w = (i - k..i + k)
            // strictly beyond the candles before, at least equal to those after (a top's high is often shared by the next candle)
            if (w.all { it == i || (if (it < i) cs[it].h < cs[i].h else cs[it].h <= cs[i].h) }) out.add(i to true)
            if (w.all { it == i || (if (it < i) cs[it].l > cs[i].l else cs[it].l >= cs[i].l) }) out.add(i to false)
        }
        return out
    }

    /** −1 lower highs + lower lows, +1 higher highs + higher lows, 0 mixed — using the swings before [end]. */
    fun trend(cs: List<Candle>, sw: List<Pair<Int, Boolean>>): Int {
        val hs = sw.filter { it.second }.takeLast(2).map { cs[it.first].h }; val ls = sw.filter { !it.second }.takeLast(2).map { cs[it.first].l }
        if (hs.size < 2 || ls.size < 2) return 0
        return when { hs[1] < hs[0] && ls[1] < ls[0] -> -1; hs[1] > hs[0] && ls[1] > ls[0] -> 1; else -> 0 }
    }

    /**
     * On the last closed candle:
     *  WARN     — in a down-structure the close breaks above the last lower high (change of character), or mirror;
     *  CONFIRM  — after such a break, a higher low formed and the close now breaks the high made after the break;
     *  MOMENTUM — a move of ≥ 4 ATR against the structure inside 8 candles (a spike like 3613 → 3685).
     */
    fun flip(cs: List<Candle>, tf: String): FlipEvent? {
        if (cs.size < 60) return null
        val hist = cs.dropLast(1); val b = cs.last(); val a = ZoneScan.atr(hist)
        val sw = swings(hist).filter { it.first < hist.size - 3 }
        // structure as it was ~30 candles ago, so a fresh flip is measured against the old trend
        val old = sw.filter { it.first < hist.size - 30 }
        val oldTr = trend(hist, old)
        val tr = trend(hist, sw)
        for (dir in listOf(1, -1)) {
            val against = if (tr != 0) tr == -dir else oldTr == -dir
            if (!against && oldTr != -dir) continue
            // last swing in the old trend direction that price must break: last lower high (dir=+1) / higher low (dir=−1)
            val key = sw.lastOrNull { it.second == (dir == 1) } ?: continue
            val lvl = if (dir == 1) hist[key.first].h else hist[key.first].l
            val crossed = if (dir == 1) b.c > lvl && hist.last().c <= lvl else b.c < lvl && hist.last().c >= lvl
            val extreme = if (dir == 1) hist.subList(maxOf(0, key.first - 20), hist.size).minOf { it.l } else hist.subList(maxOf(0, key.first - 20), hist.size).maxOf { it.h }
            if (crossed && tr == -dir) return FlipEvent(tf, "WARN", dir, lvl, b.c, extreme)
            // confirmation: the old trend's last swing was broken, price pulled back (≥ 1 ATR, not to a new extreme)
            // and now closes beyond the high/low made after the break — the first such close only
            if (oldTr == -dir) {
                val ko = old.lastOrNull { it.second == (dir == 1) } ?: continue
                val lvlO = if (dir == 1) hist[ko.first].h else hist[ko.first].l
                val n = cs.size
                val c = (ko.first + 1 until n - 1).firstOrNull { if (dir == 1) cs[it].c > lvlO else cs[it].c < lvlO } ?: continue
                val seg = (c until n - 1)
                val hIdx = if (dir == 1) seg.maxByOrNull { cs[it].h }!! else seg.minByOrNull { cs[it].l }!!
                val ext = if (dir == 1) cs[hIdx].h else cs[hIdx].l
                if (hIdx >= n - 2) continue
                val after = (hIdx + 1 until n - 1)
                val pull = if (dir == 1) after.minOf { cs[it].l } else after.maxOf { cs[it].h }
                val deep = if (dir == 1) ext - pull >= a && pull > extreme else pull - ext >= a && pull < extreme
                val first = after.none { if (dir == 1) cs[it].c > ext else cs[it].c < ext }
                if (deep && first && (if (dir == 1) b.c > ext else b.c < ext)) return FlipEvent(tf, "CONFIRM", dir, ext, b.c, pull)
            }
        }
        val w = cs.takeLast(8)
        if (tr != 0 || oldTr != 0) {
            val st = if (tr != 0) tr else oldTr
            val run = if (st == -1) b.c - w.minOf { it.l } else w.maxOf { it.h } - b.c
            val prevRun = if (st == -1) hist.last().c - w.dropLast(1).minOf { it.l } else w.dropLast(1).maxOf { it.h } - hist.last().c
            if (run >= 4 * a && prevRun < 4 * a) return FlipEvent(tf, "MOMENTUM", -st, if (st == -1) w.minOf { it.l } else w.maxOf { it.h }, b.c, if (st == -1) w.minOf { it.l } else w.maxOf { it.h })
        }
        return null
    }

    fun text(e: FlipEvent, main: MainTrend, off: Double): String {
        fun px(v: Double) = "%.2f".format(v + off)
        val nd = if (e.dir > 0) "BUY ⬆️" else "SELL ⬇️"; val od = if (e.dir > 0) "SELL" else "BUY"
        val tf = ZoneScan.tfName(e.tf)
        return when (e.stage) {
            "WARN" -> "⚠️ [$tf] เทรนด์เดิมเริ่มเสีย (CHoCH): ราคาปิด ${px(e.price)} ทะลุ${if (e.dir > 0) " High ล่าสุดของขาลง" else " Low ล่าสุดของขาขึ้น"} ${px(e.level)}\n" +
                "• หยุดเปิด $od ใหม่ก่อน · ไม้ $od ที่ถืออยู่: ขยับ SL ให้แคบ/พิจารณาปิด\n• ยังไม่ใช่สัญญาณ $nd — รอยืนยัน (ย่อแล้วไม่หลุด ${px(e.invalid)} และทำ${if (e.dir > 0) " High" else " Low"} ใหม่)\n• เทรนด์หลักของบอทตอนนี้: ${main.th}"
            "CONFIRM" -> "🔄 [$tf] ยืนยันกลับหน้าเทรดเป็น $nd: โครงสร้างเปลี่ยนแล้ว + ปิดทะลุ ${px(e.level)}\n" +
                "• แผน: รอย่อมาที่ดีมาน/ซัพพลายฝั่งใหม่ แล้วเข้า $nd · SL เลย ${px(e.invalid)} (จุดที่ถ้าหลุด = กลับหน้าผิด)\n• ไม้ $od ที่เหลือ: ควรปิด\n• เทรนด์หลักของบอทตอนนี้: ${main.th}${if (main.dir == -e.dir) " (ยังไม่เปลี่ยน — บอทจะส่งไม้ $nd ให้คุณตัดสินใจเองก่อน)" else ""}"
            else -> "🚨 [$tf] แรงสวนเทรนด์รุนแรง: ราคาวิ่ง${if (e.dir > 0) "ขึ้น" else "ลง"}จาก ${px(e.level)} ถึง ${px(e.price)} ใน 8 แท่ง (≥ 4 ATR)\n" +
                "• ไม้ $od: ขยับ SL/ลดขนาดทันที อย่าเปิด $od สวนแรงนี้\n• อย่าไล่ $nd ตอนพุ่ง — รอย่อ/โครงสร้างยืนยันก่อน"
        }
    }
}

/**
 * Time Machine: before a trade, replay the rest of the move 10,000 times from gold's own recent 5-minute bars and count
 * how often the target comes before the stop. Method adapted from Jake Schincariol's day-trader-skill (MIT):
 * each replay steps bar by bar, drawing a past bar from the same time of day (±2 bars), scaled to the current price;
 * stop is checked before target (a bar touching both counts as a loss). A simulation, not a prediction.
 */
object TimeMachine {
    const val SLOTS = 288                       // 5-minute slots in a UTC day
    data class Result(val replays: Int, val pTarget: Double, val pStop: Double, val pNeither: Double, val avgR: Double, val rTarget: Double,
                      val p5: Double, val median: Double, val p95: Double, val bars: Int, val seed: Int)

    /** pool[slot] = (o,h,l,c) / previous close for every past bar whose previous bar is exactly 5 minutes earlier. */
    fun pool(cs: List<Candle>): Array<ArrayList<DoubleArray>> {
        val pool = Array(SLOTS) { ArrayList<DoubleArray>() }
        for (i in 1 until cs.size) {
            val p = cs[i - 1]; val b = cs[i]
            if (b.t - p.t != 300_000L || p.c <= 0) continue
            pool[((b.t / 300_000L) % SLOTS).toInt()].add(doubleArrayOf(b.o / p.c, b.h / p.c, b.l / p.c, b.c / p.c))
        }
        return pool
    }

    fun simulate(pool: Array<ArrayList<DoubleArray>>, startT: Long, entry: Double, stop: Double, target: Double, side: Int,
                 bars: Int = 72, replays: Int = 10_000, seed: Int = 19, window: Int = 2): Result? {
        val risk = if (side > 0) entry - stop else stop - entry
        val rew = if (side > 0) target - entry else entry - target
        if (risk <= 0 || rew <= 0 || pool.count { it.size >= 10 } < SLOTS / 2) return null
        val rT = rew / risk
        val rng = java.util.Random(seed.toLong())
        val s0 = ((startT / 300_000L) % SLOTS).toInt()
        var nT = 0; var nS = 0; var sumR = 0.0
        val closes = DoubleArray(replays)
        for (n in 0 until replays) {
            var p = entry; var out = 0
            for (k in 1..bars) {
                var slot = (s0 + k + (if (window == 0) 0 else rng.nextInt(2 * window + 1) - window)) % SLOTS
                if (slot < 0) slot += SLOTS
                var cell = pool[slot]; var tries = 0
                while (cell.isEmpty() && tries < SLOTS) { slot = (slot + 1) % SLOTS; cell = pool[slot]; tries++ }
                val r = cell[rng.nextInt(cell.size)]
                val hi = p * r[1]; val lo = p * r[2]; val cl = p * r[3]
                if (out == 0) {
                    if (side > 0) { if (lo <= stop) out = -1 else if (hi >= target) out = 1 }
                    else { if (hi >= stop) out = -1 else if (lo <= target) out = 1 }
                }
                p = cl
            }
            closes[n] = p
            when (out) { 1 -> { nT++; sumR += rT }; -1 -> { nS++; sumR -= 1.0 }; else -> sumR += (if (side > 0) p - entry else entry - p) / risk }
        }
        closes.sort()
        fun pc(q: Double) = closes[minOf(replays - 1, (q * replays).toInt())]
        return Result(replays, nT.toDouble() / replays, nS.toDouble() / replays, (replays - nT - nS).toDouble() / replays, sumR / replays, rT,
            pc(0.05), pc(0.5), pc(0.95), bars, seed)
    }

    /** Target's share of the replays that hit a side, minus the break-even share 1/(1+R). null when none hit a side. */
    fun lean(r: Result): Double? { val hit = r.pTarget + r.pStop; return if (hit <= 0) null else r.pTarget / hit - 1.0 / (1.0 + r.rTarget) }

    fun verdict(r: Result): String {
        val d = lean(r) ?: return "ไม่มีรอบไหนชน TP หรือ SL ภายใน ${r.bars * 5 / 60} ชม. — ราคาปิดตอนนั้นเป็นตัวตัดสิน"
        val be = 100.0 / (1 + r.rTarget); val share = 100 * r.pTarget / (r.pTarget + r.pStop)
        val head = when { kotlin.math.abs(d) < 0.05 -> if (kotlin.math.abs(r.rTarget - 1) < 0.01) "พอ ๆ กับโยนเหรียญ" else "ใกล้จุดคุ้มทุน"
            kotlin.math.abs(d) < 0.15 -> if (d > 0) "เอียงไปทาง TP" else "เอียงไปทาง SL"
            else -> if (d > 0) "เอียงไปทาง TP ชัดเจน" else "เอียงไปทาง SL ชัดเจน" }
        return "$head: RR 1:%.1f ต้องชน TP ก่อน ≥ %.0f%% ของรอบที่ชนด้านใดด้านหนึ่ง — ได้ %.0f%%".format(r.rTarget, be, share)
    }

    fun text(r: Result, off: Double): String =
        "⏳ ไทม์แมชชีน (จำลอง %,d รอบจากแท่ง 5 นาทีย้อนหลังของทองเอง · %d ชม. ข้างหน้า · seed %d)\n".format(r.replays, r.bars * 5 / 60, r.seed) +
        "• ชน TP ก่อน %.1f%% · ชน SL ก่อน %.1f%% · ไม่ชนทั้งคู่ %.1f%%\n".format(100 * r.pTarget, 100 * r.pStop, 100 * r.pNeither) +
        "• ราคาปลายทาง: กลาง %.2f (5%%–95%%: %.2f–%.2f) · R เฉลี่ย %+.2f\n".format(r.median + off, r.p5 + off, r.p95 + off, r.avgR) +
        "• " + verdict(r) + "\n(สร้างจากข้อมูลย้อนหลัง ไม่ใช่คำทำนาย)"
}

/**
 * Which MT5 position belongs to which bot trade. MT5 mobile shows no ticket number in the list, so a position is the
 * bot's only if side and lot match exactly and the open price is within [tol] of the bot's entry (slippage); each
 * position is used once, closest first. Everything left over is the user's own.
 */
object PosMatch {
    data class Key(val side: Int, val lot: Double, val open: Double)

    /** tracked index → position index */
    fun assign(tracked: List<Key>, pos: List<Key>, tol: Double = 3.0): Map<Int, Int> {
        val pairs = ArrayList<Triple<Int, Int, Double>>()
        for ((i, t) in tracked.withIndex()) for ((j, p) in pos.withIndex()) {
            if (p.side != t.side || kotlin.math.abs(p.lot - t.lot) > 1e-6) continue
            val d = if (p.open > 0) kotlin.math.abs(p.open - t.open) else tol   // open price unreadable: weakest match
            if (d <= tol) pairs.add(Triple(i, j, d))
        }
        val out = HashMap<Int, Int>(); val used = HashSet<Int>()
        for ((i, j, _) in pairs.sortedBy { it.third }) if (i !in out && j !in used) { out[i] = j; used.add(j) }
        return out
    }
}

/** Full trade statistics from a list of R results (oldest first). */
data class Metrics(val n: Int, val winRate: Double, val pf: Double, val exp: Double, val avgWin: Double, val avgLoss: Double,
                   val maxDdR: Double, val recovery: Double, val maxLossStreak: Int, val sharpe: Double, val sortino: Double, val totalR: Double) {
    fun text(): String = if (n == 0) "ยังไม่มีไม้" else
        ("%d ไม้ · ชนะ %.0f%% · PF %.2f · เฉลี่ย %+.2fR\n" +
         "ชนะเฉลี่ย %+.2fR · แพ้เฉลี่ย %.2fR · รวม %+.1fR\n" +
         "DD สูงสุด %.1fR · Recovery %.1f · แพ้ติดกันสูงสุด %d ไม้\n" +
         "Sharpe %.2f · Sortino %.2f (ต่อไม้)").format(n, winRate * 100, pf, exp, avgWin, avgLoss, totalR, maxDdR, recovery, maxLossStreak, sharpe, sortino)

    companion object {
        fun of(rs: List<Double>): Metrics {
            if (rs.isEmpty()) return Metrics(0, 0.0, 0.0, 0.0, 0.0, 0.0, 0.0, 0.0, 0, 0.0, 0.0, 0.0)
            val w = rs.filter { it > 0 }; val l = rs.filter { it <= 0 }
            val gw = w.sum(); val gl = -l.sum()
            var cum = 0.0; var pk = 0.0; var dd = 0.0; var streak = 0; var worst = 0
            for (r in rs) { cum += r; pk = maxOf(pk, cum); dd = maxOf(dd, pk - cum); if (r <= 0) { streak++; worst = maxOf(worst, streak) } else streak = 0 }
            val mean = rs.average()
            val sd = kotlin.math.sqrt(rs.sumOf { (it - mean) * (it - mean) } / maxOf(1, rs.size - 1))
            val down = kotlin.math.sqrt(rs.sumOf { if (it < 0) it * it else 0.0 } / rs.size)
            return Metrics(rs.size, w.size.toDouble() / rs.size, if (gl > 0) gw / gl else if (gw > 0) 99.0 else 0.0, mean,
                if (w.isEmpty()) 0.0 else w.average(), if (l.isEmpty()) 0.0 else l.average(), dd, if (dd > 0) cum / dd else 0.0, worst,
                if (sd > 0) mean / sd else 0.0, if (down > 0) mean / down else 0.0, cum)
        }
    }
}

/** Fair value gap: a 3-candle gap left by a fast move (candle k's low above candle k−2's high for a bullish gap). */
object Fvg {
    /** Is there an unfilled gap in direction [dir] formed within the last [look] candles before index [i]? */
    fun recent(h: DoubleArray, l: DoubleArray, i: Int, dir: Int, look: Int = 12): Boolean {
        for (k in maxOf(2, i - look)..i) {
            if (dir == 1 && l[k] > h[k - 2]) { val top = h[k - 2]; if ((k + 1..i).all { l[it] > top }) return true }
            if (dir == -1 && h[k] < l[k - 2]) { val bot = l[k - 2]; if ((k + 1..i).all { h[it] < bot }) return true }
        }
        return false
    }
}

/** Difference between the broker's gold price and our PAXG feed, from a price the user reads off MT5. */
object PriceOffset {
    /** null when the text is not a price or is more than 3% from the feed (most likely a typo). */
    fun from(typed: String, paxg: Double): Double? {
        val v = typed.replace(",", "").trim().toDoubleOrNull() ?: return null
        val off = Math.round((v - paxg) * 100) / 100.0
        return if (kotlin.math.abs(off) <= paxg * 0.03) off else null
    }
}

/** After a liquidity sweep: wait for the market structure to shift, with a fair value gap, before entering. */
class SweepMss {
    companion object { const val WAIT = 8 }
    private var dir = 0
    private var at = 0
    private var level = 0.0
    /** the sweep's own high (sell) or low (buy): the idea is wrong beyond it */
    var extreme = 0.0; private set

    fun arm(dir: Int, i: Int, extreme: Double, level: Double) { this.dir = dir; at = i; this.extreme = extreme; this.level = level }

    /** Returns [dir] on the candle that confirms the entry, otherwise 0. */
    fun step(i: Int, h: DoubleArray, l: DoubleArray, c: DoubleArray): Int {
        if (dir == 0 || i <= at) return 0
        if (i - at > WAIT || (dir == -1 && h[i] > extreme) || (dir == 1 && l[i] < extreme)) { dir = 0; return 0 }
        val shifted = if (dir == -1) c[i] < level else c[i] > level
        if (!shifted || !Fvg.recent(h, l, i, dir, i - at - 1)) return 0
        return dir.also { dir = 0 }
    }
}
