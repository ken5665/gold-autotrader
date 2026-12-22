package com.goldbot

import android.accessibilityservice.AccessibilityService
import android.content.Context
import android.content.Intent
import android.os.Bundle
import android.view.accessibility.AccessibilityNodeInfo
import kotlin.math.abs

/** One open position as MT5's Trade tab shows it. */
data class Mt5Pos(val symbol: String, val side: Int, val lot: Double, val open: Double, val now: Double, val profit: Double, val row: String, val sl: Double = -1.0)
data class Mt5Account(val balance: Double, val equity: Double, val free: Double, val raw: String)
/** bid/ask may be NaN: MT5 draws the price itself (no text), but the spread is a plain text field. */
data class Mt5Quote(val bid: Double, val ask: Double, val spreadRaw: Int = -1) {
    val spreadPts get() = if (spreadRaw >= 0) spreadRaw else Math.round((ask - bid) * 100).toInt()
    val hasPrice get() = !bid.isNaN() && !ask.isNaN()
}

/**
 * Reads and operates MT5's Trade and Quotes tabs through the accessibility service.
 * Only the chart / order sheet screens were mapped by view id; the Trade tab, the position sheet and the
 * modify screen are found by their visible texts, so every step saves a screen dump for diagnosis.
 * All calls are blocking and must run on AutoTrader's single worker (never two automations at once).
 */
object Mt5 {
    private const val PKG = "net.metaquotes.metatrader5"
    private const val ID = "$PKG:id/"
    private val GOLD = Regex("XAU|GOLD", RegexOption.IGNORE_CASE)
    private val SIDE = Regex("\\b(buy|sell)\\b|ซื้อ|ขาย", RegexOption.IGNORE_CASE)

    private fun svc() = ScreenService.instance
    private fun root(): AccessibilityNodeInfo? {
        val s = svc() ?: return null
        s.windows?.forEach { w -> w.root?.let { if (it.packageName == PKG) return it } }
        return s.rootInActiveWindow?.takeIf { it.packageName == PKG }
    }
    private fun find(id: String) = root()?.findAccessibilityNodeInfosByViewId(ID + id)?.firstOrNull()
    private fun click(n: AccessibilityNodeInfo?): Boolean {
        var x = n
        while (x != null) { if (x.isClickable) return x.performAction(AccessibilityNodeInfo.ACTION_CLICK); x = x.parent }
        return false
    }
    private fun longClick(n: AccessibilityNodeInfo?): Boolean {
        var x = n
        while (x != null) { if (x.isLongClickable) return x.performAction(AccessibilityNodeInfo.ACTION_LONG_CLICK); x = x.parent }
        return false
    }
    private fun setText(n: AccessibilityNodeInfo?, v: String): Boolean {
        if (n == null) return false
        n.performAction(AccessibilityNodeInfo.ACTION_FOCUS)
        return n.performAction(AccessibilityNodeInfo.ACTION_SET_TEXT, Bundle().apply { putCharSequence(AccessibilityNodeInfo.ACTION_ARGUMENT_SET_TEXT_CHARSEQUENCE, v) })
    }
    private fun back() { svc()?.performGlobalAction(AccessibilityService.GLOBAL_ACTION_BACK); Thread.sleep(700) }
    private fun clean(s: String) = s.replace('−', '-').replace(Regex("[\\s\\u00a0\\u2009\\u202f]"), "").replace(Regex("[^0-9.\\-]"), "")
    fun num(s: String?): Double? = s?.let { clean(it) }?.takeIf { it.isNotEmpty() && it != "-" && it != "." }?.toDoubleOrNull()

    /** All nodes carrying text or a description, in screen order. */
    private fun nodes(n: AccessibilityNodeInfo? = root(), out: MutableList<AccessibilityNodeInfo> = ArrayList()): List<AccessibilityNodeInfo> {
        if (n == null) return out
        if (!n.text.isNullOrBlank() || !n.contentDescription.isNullOrBlank()) out.add(n)
        for (i in 0 until n.childCount) nodes(n.getChild(i), out)
        return out
    }
    private fun label(n: AccessibilityNodeInfo) = (n.text ?: n.contentDescription)?.toString()?.trim() ?: ""
    private fun byLabel(re: Regex) = nodes().firstOrNull { re.containsMatchIn(label(it)) }

    // ------------------------------------------------------------------ diagnostics
    private val trail = StringBuilder()
    private fun snap(step: String) { svc()?.let { trail.append("\n===== STEP: $step =====\n").append(it.dump()) } }
    private fun keepTrail(ctx: Context) { if (trail.isNotEmpty()) Store(ctx).lastScan = trail.toString().takeLast(60000) }

    // ------------------------------------------------------------------ navigation
    /** Wake the phone, bring MT5 to the front and land on the main tabs. Returns an error or null. */
    fun open(ctx: Context): String? {
        if (svc() == null) return "ยังไม่ได้เปิดสิทธิ์ Accessibility"
        ctx.startActivity(Intent(ctx, WakeActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
        Thread.sleep(1200)
        val launch = ctx.packageManager.getLaunchIntentForPackage(PKG) ?: Intent(Intent.ACTION_MAIN).addCategory(Intent.CATEGORY_LAUNCHER).setPackage(PKG)
        ctx.startActivity(launch.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_REORDER_TO_FRONT))
        Thread.sleep(2500)
        svc()?.windows?.forEach { w -> w.root?.findAccessibilityNodeInfosByViewId("com.android.systemui:id/maximize_window")?.firstOrNull()?.let { it.performAction(AccessibilityNodeInfo.ACTION_CLICK); Thread.sleep(1200) } }
        if (root() == null) return "เปิด MT5 ไม่ขึ้น (จอล็อก?)"
        var tries = 0
        while (find("bottom_bar_trade") == null && tries < 4) { back(); tries++ }
        return if (find("bottom_bar_trade") == null) "หาแถบเมนูล่างของ MT5 ไม่เจอ" else null
    }
    private fun tab(id: String): Boolean { val ok = click(find(id)); Thread.sleep(1500); return ok }

    // ------------------------------------------------------------------ reading
    /** Trade tab header: balance / equity / free margin, matched by label text (Thai or English). */
    /** true when the last read showed Balance and Equity both 0.00 (empty account / not logged in). */
    @Volatile var lastZero = false

    fun readAccount(): Mt5Account? {
        lastZero = false
        // MT5 build seen on the user's phone: TextViews with ids balance / equity / margin_free
        val bi = num(find("balance")?.text?.toString()); val ei = num(find("equity")?.text?.toString())
        if (bi != null || ei != null) {
            val fi = num(find("margin_free")?.text?.toString())
            if ((bi ?: 0.0) <= 0 && (ei ?: 0.0) <= 0) { lastZero = true; return null }   // never feed a 0 balance into risk/breaker maths
            return Mt5Account(bi ?: ei!!, ei ?: bi!!, fi ?: -1.0, "ids")
        }
        val ns = nodes().map { label(it) }
        fun after(re: Regex): Double? {
            for (i in ns.indices) if (re.containsMatchIn(ns[i])) {
                num(ns[i].substringAfter(':', "").ifBlank { null })?.let { return it }   // "Balance: 1 000.00"
                for (j in i + 1 until minOf(i + 3, ns.size)) num(ns[j])?.let { return it }
            }
            return null
        }
        val bal = after(Regex("balance|ยอดเงิน|ยอดคงเหลือ|เงินคงเหลือ|ยอดบัญชี", RegexOption.IGNORE_CASE))
        val eq = after(Regex("equity|อิควิตี้|มูลค่าสุทธิ|ส่วนของเจ้าของ|ทุนสุทธิ", RegexOption.IGNORE_CASE))
        val free = after(Regex("free margin|หลักประกันที่เหลือ|มาร์จิ้นว่าง|มาร์จิ้นอิสระ|มาร์จิ้นที่ใช้ได้|มาร์จิ้นคงเหลือ|มาร์จิ้นฟรี", RegexOption.IGNORE_CASE))
        if (bal == null && eq == null) return null
        if ((bal ?: 0.0) <= 0 && (eq ?: 0.0) <= 0) { lastZero = true; return null }
        return Mt5Account(bal ?: eq!!, eq ?: bal!!, free ?: -1.0, ns.take(30).joinToString(" | "))
    }

    /** Positions in the Trade tab: a row = a symbol node "GOLD.wis, sell 0.01" plus the price/profit texts next to it. */
    fun readPositions(): List<Mt5Pos> {
        val out = ArrayList<Mt5Pos>()
        for (n in nodes()) {
            val t = label(n)
            if (!GOLD.containsMatchIn(t) || !SIDE.containsMatchIn(t)) continue
            val side = if (Regex("buy|ซื้อ", RegexOption.IGNORE_CASE).containsMatchIn(t)) 1 else -1
            val lot = Regex("(\\d+\\.\\d+)\\s*$|(?:buy|sell|ซื้อ|ขาย)\\s*([0-9.]+)", RegexOption.IGNORE_CASE).find(t)?.groupValues?.drop(1)?.firstOrNull { it.isNotEmpty() }?.toDoubleOrNull() ?: 0.0
            // the row: climb to the nearest parent holding several texts
            var row: AccessibilityNodeInfo? = n.parent
            var texts = emptyList<String>()
            for (k in 0 until 3) { if (row == null) break; texts = nodes(row).map { label(it) }; if (texts.size >= 3) break; row = row.parent }
            val slRe = Regex("(?:S/L|SL|หยุดขาดทุน|ตัดขาดทุน)\\s*:?\\s*(-?[0-9][0-9\\s\\u00a0\\u2009,]*\\.?[0-9]*)", RegexOption.IGNORE_CASE)
            val sl = texts.firstNotNullOfOrNull { s -> slRe.find(s)?.groupValues?.get(1)?.let { num(it) } } ?: -1.0
            val nums = texts.filter { it != t && !Regex("S/L|T/P|SL|TP|หยุดขาดทุน|ทำกำไร", RegexOption.IGNORE_CASE).containsMatchIn(it) }.flatMap { s -> Regex("-?[0-9][0-9\\s\\u00a0\\u2009,]*\\.?[0-9]*").findAll(s.replace('−', '-')).map { num(it.value) }.filterNotNull() }
            val prices = nums.filter { it > 100 }
            val profit = nums.lastOrNull { abs(it) < 100000 && it !in prices } ?: nums.lastOrNull() ?: 0.0
            out.add(Mt5Pos(t.substringBefore(',').trim(), side, lot, prices.getOrElse(0) { 0.0 }, prices.getOrElse(1) { 0.0 }, profit, texts.joinToString(" | "), sl))
        }
        return out.distinctBy { it.row }
    }

    /** Bid / ask of the gold symbol in the Quotes tab. */
    fun readQuote(sym: String): Mt5Quote? {
        // Quotes rows (seen on the user's phone): symbol_view > symbolName / spreadValue; bid/ask are drawn, not text
        root()?.findAccessibilityNodeInfosByViewId(ID + "symbol_view")?.forEach { row ->
            val name = row.findAccessibilityNodeInfosByViewId(ID + "symbolName")?.firstOrNull()?.text?.toString() ?: return@forEach
            if (!name.startsWith(sym, true) && !GOLD.containsMatchIn(name)) return@forEach
            val spr = num(row.findAccessibilityNodeInfosByViewId(ID + "spreadValue")?.firstOrNull()?.text?.toString())?.toInt() ?: -1
            val ps = nodes(row).mapNotNull { num(label(it)) }.filter { it > 100 }
            return if (ps.size >= 2) Mt5Quote(minOf(ps[0], ps[1]), maxOf(ps[0], ps[1]), spr) else if (spr >= 0) Mt5Quote(Double.NaN, Double.NaN, spr) else null
        }
        val n = nodes().firstOrNull { label(it).startsWith(sym, true) } ?: nodes().firstOrNull { GOLD.containsMatchIn(label(it)) } ?: return null
        var row: AccessibilityNodeInfo? = n.parent
        for (k in 0 until 3) {
            if (row == null) break
            val ps = nodes(row).mapNotNull { num(label(it)) }.filter { it > 100 }
            if (ps.size >= 2) { val a = ps[0]; val b = ps[1]; return Mt5Quote(minOf(a, b), maxOf(a, b)) }
            row = row.parent
        }
        return null
    }

    /**
     * Called inside an order flow with MT5 already open. Reads the Trade tab (real balance, open gold positions)
     * and the Quotes tab (spread). Returns a reason to skip, or null. Fail-closed: if the Trade tab or the account
     * cannot be read, the order is skipped (an unread screen could hide an open position).
     */
    /** positions seen just before the order (to recognise the new one afterwards; row texts change with the price) */
    @Volatile var before: List<Mt5Pos> = emptyList()
    fun preEntry(ctx: Context, side: Int, leg: Int): String? {
        var tries = 0
        while (find("bottom_bar_trade") == null && tries < 4) { back(); tries++ }
        if (find("bottom_bar_trade") == null) return "⛔ ข้าม: หาแท็บเทรดใน MT5 ไม่เจอ — ไม่เปิดไม้ตอนที่ตรวจไม้เดิมไม่ได้"
        tab("bottom_bar_trade")
        val a = readAccount() ?: return if (lastZero) "⛔ ข้าม: บัญชีใน MT5 ยอด 0.00 (ไม่มีเงิน/ยังไม่ล็อกอิน)" else "⛔ ข้าม: อ่านยอดเงินในแท็บเทรดไม่ได้ — ไม่เปิดไม้ตอนอ่านบัญชีไม่ได้"
        // equity includes floating profit/loss: the breakers must see open losses too
        val eq = if (a.equity > 0) minOf(a.balance, a.equity) else a.balance
        AutoTrader.recordEquity(ctx, eq); AutoTrader.breaker(ctx, eq)?.let { return "⛔ $it" }
        val all = readPositions()
        before = all
        val gold = all.filter { GOLD.containsMatchIn(it.symbol) }
        if (gold.any { it.side == -side }) return "⏭️ ข้าม: มีไม้ทองฝั่งตรงข้ามเปิดอยู่ใน MT5 — บอทไม่เปิดสวนไม้ที่มีอยู่"
        if (leg != 2 && gold.any { it.side == side }) return "⏭️ ข้าม: มีไม้ทองฝั่งเดียวกันเปิดอยู่แล้ว — บอทเปิดทีละไม้"
        tab("bottom_bar_quotes")
        val q = readQuote(AutoTrader.symbol(ctx))
        val p = ctx.getSharedPreferences("goldbot", Context.MODE_PRIVATE)
        val b = SignalService.lastBrain
        val ref = b?.let { it.price + p.getFloat("broker_off", 0f) }
        if (q != null && q.spreadPts in 1..600 && (!q.hasPrice || ref == null || abs(q.bid - ref) < ref * 0.02)) {
            val hist = (p.getString("spreads", "") ?: "").split(",").mapNotNull { it.toIntOrNull() }
            val med = hist.sorted().getOrNull(hist.size / 2) ?: 30
            p.edit().putString("spreads", (hist + q.spreadPts).takeLast(30).joinToString(",")).putInt("spread_last", q.spreadPts).apply()
            if (q.hasPrice && b != null && System.currentTimeMillis() - b.lastTime < 20 * 60_000L) p.edit().putFloat("broker_off", ((q.bid + q.ask) / 2 - b.price).toFloat()).apply()
            val max = maxOf(60, med * 3)
            if (q.spreadPts > max) return "⏭️ ข้าม: สเปรดกว้างผิดปกติ ${q.spreadPts} จุด (ปกติ ~$med) — มักเกิดช่วงข่าว/ตลาดเปลี่ยนวัน"
        }
        tab("bottom_bar_chart")
        return null
    }

    // ------------------------------------------------------------------ high level (each opens MT5 itself)
    data class Snapshot(val account: Mt5Account?, val positions: List<Mt5Pos>, val quote: Mt5Quote?, val error: String?)

    /** Trade tab + Quotes tab in one visit. */
    fun snapshot(ctx: Context, withQuote: Boolean = true): Snapshot {
        trail.setLength(0)
        open(ctx)?.let { return Snapshot(null, emptyList(), null, it) }
        tab("bottom_bar_trade"); snap("แท็บเทรด")
        val acc = readAccount(); val pos = readPositions()
        var q: Mt5Quote? = null
        if (withQuote) { tab("bottom_bar_quotes"); snap("แท็บราคา"); q = readQuote(AutoTrader.symbol(ctx)) }
        tab("bottom_bar_chart")
        keepTrail(ctx)
        return Snapshot(acc, pos, q, if (acc == null && pos.isEmpty()) (if (lastZero) "บัญชีใน MT5 ยอด 0.00 (ไม่มีเงิน/ยังไม่ได้ล็อกอินบัญชีที่ใช้เทรด)" else "อ่านแท็บเทรดไม่ได้ (ดูผลสแกน)") else null)
    }

    private fun openPositionSheet(p: Mt5Pos): Boolean {
        val n = nodes().firstOrNull { label(it) == p.row.substringBefore(" | ") } ?: nodes().firstOrNull { GOLD.containsMatchIn(label(it)) && SIDE.containsMatchIn(label(it)) && (if (p.side == 1) Regex("buy|ซื้อ", RegexOption.IGNORE_CASE) else Regex("sell|ขาย", RegexOption.IGNORE_CASE)).containsMatchIn(label(it)) } ?: return false
        click(n); Thread.sleep(1500)
        if (closeButton() == null) { longClick(n); Thread.sleep(1200); byLabel(Regex("^(ปิดสถานะ|close position|ปิดออเดอร์)", RegexOption.IGNORE_CASE))?.let { click(it); Thread.sleep(1500) } }
        return true
    }
    private fun closeButton() = nodes().firstOrNull { val t = label(it); Regex("^(CLOSE|ปิด)\\s*(BUY|SELL|ซื้อ|ขาย|สถานะ|ออเดอร์)", RegexOption.IGNORE_CASE).containsMatchIn(t) && it.className?.contains("Button") != false }

    /** Close every gold position on [sides]. Returns a report. */
    fun closeAll(ctx: Context, sides: Set<Int>, why: String): String = closeWhere(ctx, why) { it.side in sides }

    /** Close the gold positions matching [match]. */
    fun closeWhere(ctx: Context, why: String, match: (Mt5Pos) -> Boolean): String {
        val sides = setOf(1, -1)
        trail.setLength(0)
        open(ctx)?.let { return "❌ ปิดไม้ไม่ได้: $it" }
        tab("bottom_bar_trade"); snap("ก่อนปิดไม้")
        var closed = 0; val notes = ArrayList<String>()
        repeat(6) {
            val p = readPositions().firstOrNull { GOLD.containsMatchIn(it.symbol) && match(it) } ?: return@repeat
            if (!openPositionSheet(p)) { notes.add("แตะไม้ไม่ได้"); return@repeat }
            snap("หน้าไม้ ${p.row.take(30)}")
            val b = closeButton() ?: run { notes.add("หาปุ่มปิดไม่เจอ"); back(); return@repeat }
            click(b); Thread.sleep(2000)
            byLabel(Regex("^(OK|ตกลง|ยืนยัน|ใช่|CLOSE)$", RegexOption.IGNORE_CASE))?.let { click(it); Thread.sleep(1500) }
            snap("หลังกดปิด")
            if (find("bottom_bar_trade") == null) back()
            tab("bottom_bar_trade")
            if (readPositions().none { it.row == p.row }) closed++ else { notes.add("กดแล้วไม้ยังอยู่"); return@repeat }
        }
        val left = readPositions().count { GOLD.containsMatchIn(it.symbol) && it.side in sides && match(it) }
        tab("bottom_bar_chart"); keepTrail(ctx)
        return (if (left == 0) "✅ ปิดไม้แล้ว $closed ไม้ ($why)" else "⚠️ ปิดได้ $closed ไม้ ยังเหลือ $left ไม้ — ${notes.joinToString(", ")} (กดปิดเองใน MT5 ด้วย)")
    }

    /** Move the stop loss of the bot's gold position(s) on [side] to [sl]. Only ever tightens. */
    fun modifySl(ctx: Context, side: Int, sl: Double, why: String, entry: Double = 0.0, lot: Double = 0.0): String {
        trail.setLength(0)
        open(ctx)?.let { return "❌ เลื่อน SL ไม่ได้: $it" }
        tab("bottom_bar_trade")
        // only gold, only this side; with several, the one whose lot and open price match the bot's trade
        val cands = readPositions().filter { GOLD.containsMatchIn(it.symbol) && it.side == side }
        val pick = if (entry > 0 && lot > 0) PosMatch.assign(listOf(PosMatch.Key(side, lot, entry)), cands.map { PosMatch.Key(it.side, it.lot, it.open) })[0]?.let { cands[it] }
                   else cands.singleOrNull()
        val p = pick ?: run { tab("bottom_bar_chart"); keepTrail(ctx); return if (cands.isEmpty()) "ℹ️ ไม่พบไม้ฝั่งนี้ใน MT5 แล้ว (อาจปิดไปแล้ว)" else "⏭️ ไม่เลื่อน SL: หาไม้ของบอทไม่ชัด (${cands.size} ไม้ฝั่งเดียวกัน) — ไม่แตะไม้ที่ไม่แน่ใจ" }
        if (p.now > 0 && ((side == 1 && sl >= p.now - 0.3) || (side == -1 && sl <= p.now + 0.3))) { tab("bottom_bar_chart"); return "⏭️ ไม่เลื่อน SL: ${"%.2f".format(sl)} ใกล้/เลยราคาปัจจุบัน ${"%.2f".format(p.now)}" }
        if (!openPositionSheet(p)) { keepTrail(ctx); return "❌ แตะไม้ใน MT5 ไม่ได้" }
        byLabel(Regex("ปรับเปลี่ยนสถานะ|แก้ไขสถานะ|modify", RegexOption.IGNORE_CASE))?.let { click(it); Thread.sleep(1500) }
        snap("หน้าแก้ไขสถานะ")
        // the SL field: same ids as the order screen if MT5 reuses them, else the first edit box after an SL label
        val edits = ArrayList<AccessibilityNodeInfo>()
        fun walk(n: AccessibilityNodeInfo?) { if (n == null) return; if (n.isEditable) edits.add(n); for (i in 0 until n.childCount) walk(n.getChild(i)) }
        walk(root())
        val slEdit = root()?.findAccessibilityNodeInfosByViewId(ID + "sl")?.firstOrNull()?.findAccessibilityNodeInfosByViewId(ID + "price_edit")?.firstOrNull()
            ?: edits.firstOrNull { e -> val l = label(e); Regex("sl|stop|หยุดขาดทุน|ตัดขาดทุน", RegexOption.IGNORE_CASE).containsMatchIn((e.hintText ?: "").toString() + l) }
            ?: edits.firstOrNull()
        if (slEdit == null) { back(); back(); keepTrail(ctx); return "❌ หาช่อง SL ในหน้าแก้ไขไม่เจอ — ส่งผลสแกนให้ผมดู" }
        setText(slEdit, "%.2f".format(java.util.Locale.US, sl)); Thread.sleep(600)
        val got = num(slEdit.text?.toString())
        if (got == null || abs(got - sl) > 0.02) { back(); back(); keepTrail(ctx); return "❌ ใส่ SL ไม่ติด (ได้ $got) — ยกเลิก" }
        val btn = nodes().firstOrNull { Regex("^(MODIFY|ปรับเปลี่ยน|แก้ไข|บันทึก|ยืนยัน)", RegexOption.IGNORE_CASE).containsMatchIn(label(it)) && it.className?.contains("Button") != false && !label(it).contains("สถานะ") }
            ?: run { back(); back(); keepTrail(ctx); return "❌ หาปุ่มยืนยันการแก้ไขไม่เจอ" }
        click(btn); Thread.sleep(2000)
        snap("หลังกดแก้ไข")
        if (find("bottom_bar_trade") == null) back()
        if (find("bottom_bar_trade") == null) back()
        // read it back
        tab("bottom_bar_trade")
        val after = readPositions().filter { GOLD.containsMatchIn(it.symbol) && it.side == side && abs(it.lot - p.lot) < 1e-6 && abs(it.open - p.open) < 0.05 }
        val seen = after.map { it.sl }.firstOrNull { it > 0 }
        tab("bottom_bar_chart"); keepTrail(ctx)
        return when {
            seen != null && abs(seen - sl) <= 0.05 -> "✅ เลื่อน SL เป็น ${"%.2f".format(sl)} แล้ว — ยืนยันจาก MT5 ($why)"
            seen != null -> "⚠️ กดแก้ SL แล้ว แต่ MT5 ยังแสดง SL ${"%.2f".format(seen)} (ต้องการ ${"%.2f".format(sl)}) — เช็คใน MT5"
            else -> "✅ เลื่อน SL เป็น ${"%.2f".format(sl)} แล้ว ($why) · ยืนยันค่าจากหน้าจอไม่ได้ (MT5 ไม่แสดง SL ในรายการ)"
        }
    }

    /**
     * After pressing BUY/SELL: is there a NEW gold position on [side] with [lot] that was not in the list before?
     * Returns it, or null when none appeared within ~6 s.
     */
    fun confirmNew(side: Int, lot: Double): Mt5Pos? {
        repeat(3) { if (find("bottom_bar_trade") == null) back() }
        repeat(3) {
            tab("bottom_bar_trade")
            fun same(p: Mt5Pos) = GOLD.containsMatchIn(p.symbol) && p.side == side && abs(p.lot - lot) < 1e-6
            val now = readPositions().filter { same(it) }; val was = before.filter { same(it) }
            if (now.size > was.size) return now.firstOrNull { n -> was.none { abs(it.open - n.open) < 0.005 } } ?: now.last()
            Thread.sleep(1500)
        }
        return null
    }

    fun backToChart() { if (find("bottom_bar_chart") != null) tab("bottom_bar_chart") }

    /** Diagnostic tour with no trading action: Trade tab → tap the first position → modify tab → back → Quotes. */
    fun diag(ctx: Context): String {
        trail.setLength(0)
        open(ctx)?.let { return "❌ $it" }
        tab("bottom_bar_trade"); snap("1 แท็บเทรด")
        val acc = readAccount(); val pos = readPositions()
        if (pos.isNotEmpty()) {
            openPositionSheet(pos[0]); snap("2 แตะไม้แรก (ไม่ได้กดปิด)")
            byLabel(Regex("ปรับเปลี่ยนสถานะ|แก้ไขสถานะ|modify", RegexOption.IGNORE_CASE))?.let { click(it); Thread.sleep(1500); snap("3 แท็บแก้ไขสถานะ (ไม่ได้กดยืนยัน)") }
            back(); if (find("bottom_bar_trade") == null) back()
        }
        tab("bottom_bar_quotes"); snap("4 แท็บราคา")
        val q = readQuote(AutoTrader.symbol(ctx))
        tab("bottom_bar_chart"); keepTrail(ctx)
        val zero = lastZero
        return "🧪 อ่าน MT5:\nบัญชี: " + (acc?.let { "ยอด %.2f · Equity %.2f · มาร์จิ้นว่าง %.2f".format(it.balance, it.equity, it.free) } ?: if (zero) "ยอด 0.00 ⚠️ บัญชีนี้ไม่มีเงิน/ยังไม่ได้ล็อกอินบัญชีที่ใช้เทรด" else "อ่านไม่ได้") +
            "\nไม้ที่เปิด: " + (if (pos.isEmpty()) "ไม่มี / อ่านไม่ได้" else pos.joinToString("\n") { "${if (it.side == 1) "BUY" else "SELL"} ${it.lot} @${it.open} → ${it.now} กำไร ${it.profit}" }) +
            "\nราคา: " + (q?.let { if (it.hasPrice) "Bid %.2f Ask %.2f สเปรด %d จุด".format(it.bid, it.ask, it.spreadPts) else "สเปรด ${it.spreadPts} จุด (ราคา MT5 วาดเป็นภาพ ใช้ราคาจาก Binance+ส่วนต่างแทน)" } ?: "อ่านไม่ได้ (ไม่เจอแถว ${AutoTrader.symbol(ctx)} ในแท็บราคา)") +
            "\n(ไม่ได้กดซื้อขายหรือแก้ไขอะไร) กด \"แชร์ผลหน้าจอ\" ส่งให้ผมดูเพื่อปรับให้แม่น"
    }
}
