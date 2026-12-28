package com.goldbot

import android.accessibilityservice.AccessibilityService
import android.app.Activity
import android.content.Context
import android.content.Intent
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.view.WindowManager
import android.view.accessibility.AccessibilityNodeInfo
import java.util.Calendar
import java.util.Locale
import java.util.concurrent.Executors
import kotlin.math.abs
import kotlin.math.floor
import kotlin.math.min

/** One order to place in MT5. Prices are either broker prices (Telegram) or PAXG prices (ULTRA). */
data class TradeReq(
    val side: Int, val entry: Double, val sl: Double, val tp: Double,
    val source: String, val paxgPrices: Boolean,
    /** first target; when the lot allows, the order is split: 70% to TP1, 30% runner to TP. */
    val tp1: Double = Double.NaN,
    /** 0 = normal, 2 = runner leg of a split order (skips the one-position checks) */
    val leg: Int = 0, val lotOverride: Double = 0.0, val slDistOverride: Double = 0.0,
    /** 0.5 for counter-trend trades, 0.75 when the main trend is unclear */
    val sizeMult: Double = 1.0,
    /** approved by the user with /take: skip the soft pre-trade checks (hard safety rules still apply) */
    val approved: Boolean = false,
    /** the user pressed "เข้า" on a card: use exactly the card's SL/TP distances */
    val confirmed: Boolean = false, val planId: Int = 0
)

/**
 * Places market orders in the MetaTrader 5 Android app through the accessibility service.
 * Flow (from the user's own screen scans):
 *   Chart tab → "Pending Order" sheet (reads current price) → "Market Execution"
 *   → classic order screen: amount_edit, sl/price_edit, tp/price_edit → BUY/SELL BY MARKET
 */
object AutoTrader {
    private const val PKG = "net.metaquotes.metatrader5"
    private const val ID = "$PKG:id/"
    private val worker = java.util.concurrent.ThreadPoolExecutor(1, 1, 0L, java.util.concurrent.TimeUnit.MILLISECONDS, java.util.concurrent.LinkedBlockingQueue())
    /** True while the bot itself is driving MT5 (so screen events are not mistaken for the user). */
    fun busy() = worker.activeCount > 0 || worker.queue.isNotEmpty()
    @Volatile private var pendingRunner: TradeReq? = null
    /** Every MT5 automation (orders, closing, stop moves, syncing) runs one at a time on this worker. */
    fun runExclusive(task: () -> Unit) = worker.execute(task)
    fun logExternal(ctx: Context, s: String) = log(ctx, s)
    /** A gold position the user opened by hand in MT5 on the other side (seen at the last sync). */
    private fun manualOpposite(ctx: Context, side: Int) = (prefs(ctx).getString("manual_sides", "") ?: "").split(",").mapNotNull { it.toIntOrNull() }.contains(-side)
    /** SL distance limits in price units (gold: 1.00 = 100 points). */
    const val MIN_SL = 6.0
    const val MAX_AUTO_SL = 10.0

    /**
     * The bot's own SL/TP: at least the signal's SL, at least 600 points, and wide enough for current
     * volatility (1.5 × ATR of M15, kept between 600 and 1000 points). TP keeps at least 1.5 × SL.
     */
    fun planStops(signalSl: Double, signalTp: Double): Triple<Double, Double, String> {
        val atr = try {
            val cs = Market.candles("15m", 120)
            var a = 0.0
            for (i in 1 until cs.size) {
                val tr = maxOf(cs[i].h - cs[i].l, abs(cs[i].h - cs[i - 1].c), abs(cs[i].l - cs[i - 1].c))
                a = if (i <= 14) a + tr / 14 else (a * 13 + tr) / 14
            }
            a
        } catch (_: Exception) { 0.0 }
        val atrSl = (atr * 1.5).coerceIn(MIN_SL, MAX_AUTO_SL)
        val sl = maxOf(signalSl, MIN_SL, if (atr > 0) atrSl else MIN_SL)
        val tp = maxOf(signalTp, sl * 1.5)
        val why = "SL %d จุด (สัญญาณ %d · ATR M15 %.2f → %d)".format(
            Math.round(sl * 100), Math.round(signalSl * 100), atr, Math.round(atrSl * 100))
        return Triple(sl, tp, why)
    }

    private fun prefs(ctx: Context) = ctx.getSharedPreferences("goldbot", Context.MODE_PRIVATE)
    fun enabled(ctx: Context) = prefs(ctx).getBoolean("auto_on_v2", false)
    fun setEnabled(ctx: Context, v: Boolean) = prefs(ctx).edit().putBoolean("auto_on_v2", v).apply()
    fun isGold(s: String) = Regex("XAU|GOLD", RegexOption.IGNORE_CASE).containsMatchIn(s)
    fun symbol(ctx: Context) = prefs(ctx).getString("mt5_symbol", "XAUUSD")!!
    fun setSymbol(ctx: Context, v: String) = prefs(ctx).edit().putString("mt5_symbol", v.trim()).apply()
    /** Which signals are traded automatically: TG, ULTRA or BOTH */
    fun source(ctx: Context) = prefs(ctx).getString("auto_src_v2", "TG")!!
    fun setSource(ctx: Context, v: String) = prefs(ctx).edit().putString("auto_src_v2", v).apply()
    fun lastLog(ctx: Context) = prefs(ctx).getString("auto_log", "")!!

    private fun log(ctx: Context, s: String) {
        val old = lastLog(ctx).lines().take(30).joinToString("\n")
        val t = String.format(Locale.US, "%tH:%<tM", Calendar.getInstance())
        prefs(ctx).edit().putString("auto_log", "$t $s\n$old").apply()
    }

    fun tradesToday(ctx: Context): Int {
        val p = prefs(ctx)
        val today = Calendar.getInstance().get(Calendar.DAY_OF_YEAR)
        if (p.getInt("auto_day", -1) != today) p.edit().putInt("auto_day", today).putInt("auto_cnt", 0).apply()
        return p.getInt("auto_cnt", 0)
    }

    private fun countTrade(ctx: Context) = prefs(ctx).edit().putInt("auto_cnt", tradesToday(ctx) + 1).apply()

    /** Remember the side of the last order so the bot never hedges against itself. */
    private fun rememberSide(ctx: Context, side: Int) =
        prefs(ctx).edit().putInt("last_side", side).putLong("last_side_t", System.currentTimeMillis()).apply()
    private fun recentOpposite(ctx: Context, side: Int): Boolean {
        val p = prefs(ctx)
        val last = p.getInt("last_side", 0)
        val t = p.getLong("last_side_t", 0)
        return last == -side && System.currentTimeMillis() - t < 6 * 3600_000L
    }

    // ---------------------------------------------------------------- real-money guards
    /**
     * Called when MT5 shows free margin with no position open (= equity). Keeps the portfolio
     * size in sync with the real account and updates the day/week/peak marks for the breakers.
     */
    fun recordEquity(ctx: Context, eq: Double) {
        if (eq <= 0) return
        val st = Store(ctx)
        st.balance = eq
        val p = prefs(ctx)
        val cal = Calendar.getInstance()
        val day = cal.get(Calendar.YEAR) * 1000 + cal.get(Calendar.DAY_OF_YEAR)
        val week = cal.get(Calendar.YEAR) * 100 + cal.get(Calendar.WEEK_OF_YEAR)
        val e = p.edit()
        if (p.getInt("eq_day", -1) != day) e.putInt("eq_day", day).putFloat("eq_day_start", eq.toFloat())
        if (p.getInt("eq_week", -1) != week) e.putInt("eq_week", week).putFloat("eq_week_start", eq.toFloat())
        if (eq > p.getFloat("eq_peak", 0f)) e.putFloat("eq_peak", eq.toFloat()).putBoolean("half_size", false)
        e.apply()
    }

    /** Returns a reason to stop, or null. Daily −2%, weekly −5%, −15% from peak (needs /start to resume). */
    fun breaker(ctx: Context, eq: Double): String? {
        val p = prefs(ctx)
        if (p.getBoolean("hard_halt", false)) return "🛑 หยุดทั้งระบบ (เคยขาดทุน 15% จากจุดสูงสุด) — พิมพ์ /start ในกลุ่มเพื่อเริ่มใหม่แบบครึ่งขนาด"
        val ds = p.getFloat("eq_day_start", 0f).toDouble()
        val ws = p.getFloat("eq_week_start", 0f).toDouble()
        val pk = p.getFloat("eq_peak", 0f).toDouble()
        if (pk > 0 && eq < pk * 0.85) { p.edit().putBoolean("hard_halt", true).putLong("halt_at", System.currentTimeMillis()).apply(); return "🛑 พอร์ตลด 15% จากจุดสูงสุด — หยุดทั้งระบบ" }
        if (ws > 0 && eq < ws * 0.95) return "⏸️ ขาดทุนสัปดาห์นี้เกิน 5% — พักถึงสัปดาห์หน้า"
        if (ds > 0 && eq < ds * 0.98) return "⏸️ ขาดทุนวันนี้เกิน 2% — พักถึงพรุ่งนี้"
        return null
    }

    /** /start after the −15% stop: only after a 12-hour cool-down (no restarting in the heat of the moment). */
    fun resumeAfterHalt(ctx: Context): String? {
        val p = prefs(ctx)
        if (!p.getBoolean("hard_halt", false)) return null
        val left = 12 * 3600_000L - (System.currentTimeMillis() - p.getLong("halt_at", 0))
        if (left > 0) return "🧊 ช่วงพักใจหลังพอร์ตลด 15% — เริ่มใหม่ได้ในอีก ${left / 3600_000L} ชม. ${(left / 60_000L) % 60} นาที"
        p.edit().putBoolean("hard_halt", false).putBoolean("half_size", true)
            .putFloat("eq_peak", Store(ctx).balance.toFloat()).apply()
        return null
    }

    fun isDemo(ctx: Context) = prefs(ctx).getBoolean("is_demo", false)
    fun setDemo(ctx: Context, v: Boolean) = prefs(ctx).edit().putBoolean("is_demo", v).apply()

    /** Go-live gate: real money only after ≥40 forward trades with positive expectancy and DD ≤ 15R·1%. */
    fun gate(ctx: Context): String? {
        if (isDemo(ctx)) return null
        val rs = Forward.results(ctx, source(ctx))
        if (rs.size < 40) return "ยังทดสอบเดินหน้าไม่ครบ: ${rs.size}/40 ไม้ (หรือติ๊กว่าเป็นบัญชี Demo)"
        val exp = rs.average()
        var cum = 0.0; var pk = 0.0; var dd = 0.0
        for (r in rs) { cum += r; pk = maxOf(pk, cum); dd = maxOf(dd, pk - cum) }
        if (exp <= 0) return "ผลเดินหน้ายังขาดทุน (เฉลี่ย %+.2fR/ไม้)".format(exp)
        if (dd > 15) return "ผลเดินหน้า DD %.1fR เกินเกณฑ์".format(dd)
        return null
    }

    /** Lot from the portfolio's risk %; no order when even 0.01 would risk more than that (RiskRules). */
    fun lotFor(ctx: Context, dist: Double, sizeMult: Double = 1.0): Pair<Double, String?> {
        val st = Store(ctx)
        val half = if (prefs(ctx).getBoolean("half_size", false)) 0.5 else 1.0
        val set = min(st.riskPct, st.riskDyn).coerceAtLeast(0.1)
        // the small-portfolio test uses the full risk %, the size is then reduced by the half/counter-trend factors
        val (full, err) = RiskRules.lot(st.balance, set, dist, st.contract)
        if (err != null) return 0.0 to err
        return maxOf(0.01, floor(full * half * sizeMult / 0.01 + 1e-9) * 0.01) to null
    }

    // ---------------------------------------------------------------- pre-trade checklist
    fun preChecks(ctx: Context, r: TradeReq): List<Check> {
        val b = SignalService.lastBrain
        val st = Store(ctx)
        val (slD, tpD) = if (r.paxgPrices || r.confirmed) abs(r.entry - r.sl) to abs(r.tp - r.entry)
            else planStops(abs(r.entry - r.sl), abs(r.tp - r.entry)).let { it.first to it.second }
        // the news bot trades right after a release on purpose; everyone else waits 30 min around it
        val news = !r.source.startsWith("NEWS") && ((b?.newsBlock ?: false) || RiskRules.inNewsWindow(System.currentTimeMillis(), News.times(ctx), st.newsBefore, st.newsAfter))
        val room = SignalService.lastLiq?.room(r.side) ?: Double.NaN
        return PreTrade.evaluate(System.currentTimeMillis(), r.side, slD, tpD, news,
            b?.mainTrend?.dir ?: 0, b?.mainExhausted ?: false, r.sizeMult, room, st.balance,
            lotFor(ctx, slD, r.sizeMult).second, breaker(ctx, st.balance), tradesToday(ctx), recentOpposite(ctx, r.side) || manualOpposite(ctx, r.side), gate(ctx),
            dayPnl(ctx), st.targetUsd()) + flipCheck(ctx, r.side) + tmCheck(ctx, r) + chaseCheck(r.side)
    }

    /** Soft check: buying right after a spike (RSI4 ≥ 90 on M5/M15) or selling right after a dump (≤ 10) is chasing. */
    private fun chaseCheck(side: Int): List<Check> {
        val hot = listOf("5m", "15m").mapNotNull { tf -> ZoneWatch.rsi4[tf]?.lastOrNull()?.let { tf to it } }
            .firstOrNull { (_, v) -> if (side > 0) v >= 90 else v <= 10 } ?: return emptyList()
        return listOf(Check("ไม่ไล่ราคา (RSI4)", false, false, "${ZoneScan.tfName(hot.first)} RSI4 %.0f — ตึงแล้ว รอย่อก่อน".format(hot.second)))
    }

    /** Soft check: 10,000 replays from gold's own recent bars must not lean toward the stop. */
    private fun tmCheck(ctx: Context, r: TradeReq): List<Check> {
        val res = try { TmCache.run(ctx, r.side, r.entry, r.sl, r.tp, broker = !r.paxgPrices) } catch (_: Exception) { null } ?: return emptyList()
        val d = TimeMachine.lean(res) ?: return emptyList()
        return listOf(Check("ไทม์แมชชีน", d > -0.05, false, "TP ก่อน %.0f%% / SL ก่อน %.0f%% (10,000 รอบ) — %s".format(100 * res.pTarget, 100 * res.pStop, TimeMachine.verdict(res).substringBefore(":"))))
    }

    /** Soft check: H1/H4 structure turned against this side in the last 12 h (sends the order to the user instead). */
    private fun flipCheck(ctx: Context, side: Int): List<Check> {
        val p = prefs(ctx); val at = p.getLong("flip_at_${-side}", 0)
        if (System.currentTimeMillis() - at > 12 * 3600_000L) return emptyList()
        return listOf(Check("โครงสร้างกลับหน้า", false, false, "${p.getString("flip_txt_${-side}", "")} เพิ่งกลับไป${if (side > 0) "ขาลง" else "ขาขึ้น"} — ไม้นี้สวนทางใหม่"))
    }

    /** Today's realized P/L: equity now (last read from MT5) minus equity at the first read of the day. */
    fun dayPnl(ctx: Context): Double {
        val p = prefs(ctx)
        val cal = Calendar.getInstance()
        val day = cal.get(Calendar.YEAR) * 1000 + cal.get(Calendar.DAY_OF_YEAR)
        if (p.getInt("eq_day", -1) != day) return 0.0
        return Store(ctx).balance - p.getFloat("eq_day_start", 0f).toDouble()
    }

    /**
     * Sends an order the bot will not place by itself to the user's group with the full checklist,
     * so the user can decide. If no hard safety rule fails, the user can type /take N to let the bot place it.
     */
    fun review(ctx: Context, r: TradeReq, checks: List<Check>?, why: String) {
        val app = ctx.applicationContext
        if (PlanDesk.on(app)) { PlanDesk.ask(app, r, why); return }       // plan mode: one kind of card, with buttons
        worker.execute {
            val cs = try { checks ?: preChecks(app, r) } catch (_: Exception) { emptyList() }
            val p = prefs(app)
            val id = p.getInt("review_id", 0) % 99 + 1
            val arr = org.json.JSONArray(p.getString("reviews", "[]"))
            val o = org.json.JSONObject().put("id", id).put("t", System.currentTimeMillis()).put("side", r.side)
                .put("entry", r.entry).put("sl", r.sl).put("tp", r.tp).put("tp1", if (r.tp1.isNaN()) -1.0 else r.tp1)
                .put("src", r.source).put("paxg", r.paxgPrices).put("size", r.sizeMult)
            val keep = org.json.JSONArray().put(o)
            for (i in 0 until minOf(arr.length(), 4)) keep.put(arr.get(i))
            p.edit().putInt("review_id", id).putString("reviews", keep.toString()).apply()
            val off = if (r.paxgPrices) p.getFloat("broker_off", 0f).toDouble() else 0.0
            val takeOk = cs.none { !it.ok && it.hard }
            val side = if (r.side == 1) "🟢 BUY" else "🔴 SELL"
            val msg = "🟡 ออเดอร์ให้คุณตัดสินใจ #$id\n$side ทองคำ · ${r.source}\n" +
                "เข้า ~${fmt(r.entry + off)} · SL ${fmt(r.sl + off)} · TP ${fmt(r.tp + off)}" +
                (if (!r.tp1.isNaN()) " (TP1 ${fmt(r.tp1 + off)})" else "") +
                (if (r.paxgPrices && off == 0.0) "\n(ราคาอ้างอิง PAXG อาจต่างจากโบรกเล็กน้อย)" else "") +
                "\n\n" + reviewMoney(app, r) +
                "\n\nเหตุผลที่บอทไม่เข้าเอง: $why\n\n📋 เช็คลิสต์ก่อนเข้า\n" + PreTrade.text(cs) +
                "\n\nความเห็นบอท: " + PreTrade.verdict(cs) +
                (if (takeOk) "\n\n👉 ถ้าเห็นด้วย พิมพ์ /take $id ภายใน 15 นาที ให้บอทเข้าแทน (หรือกดเองใน MT5)"
                 else "\n\n⛔ ไม้นี้บอทกดให้ไม่ได้ (ติดกฎความปลอดภัย) — ถ้าจะเข้า ต้องกดเองใน MT5 และรับความเสี่ยงเอง")
            log(app, "🟡 ส่งออเดอร์ #$id ให้คุณตัดสินใจ: $why")
            TgBot.send(app, msg)
        }
    }

    /** Money plan for an order sent to the user: lot the bot would use, money at SL and TP. */
    private fun reviewMoney(ctx: Context, r: TradeReq): String = try {
        val st = Store(ctx)
        val (slD, tpD) = if (r.paxgPrices) abs(r.entry - r.sl) to abs(r.tp - r.entry)
            else planStops(abs(r.entry - r.sl), abs(r.tp - r.entry)).let { it.first to it.second }
        val lot = lotFor(ctx, slD, r.sizeMult).first.takeIf { it > 0 } ?: 0.01
        MoneyCalc.block(lot, slD * 100, tpD * 100, st.contract, st.balance) +
            (if (!r.paxgPrices) "\n(บอทขยาย SL/TP ตามกฎขั้นต่ำ 600 จุดแล้ว)" else "")
    } catch (_: Exception) { "" }

    /** /take N from the group: place a reviewed order (soft checks skipped, hard rules still apply). */
    fun take(ctx: Context, id: Int): String {
        val arr = org.json.JSONArray(prefs(ctx).getString("reviews", "[]"))
        for (i in 0 until arr.length()) {
            val o = arr.getJSONObject(i)
            if (o.getInt("id") != id) continue
            if (System.currentTimeMillis() - o.getLong("t") > 15 * 60_000L) return "⌛ ออเดอร์ #$id เกิน 15 นาทีแล้ว ราคาเปลี่ยนไป ไม่เข้าให้"
            val tp1 = o.getDouble("tp1")
            request(ctx, TradeReq(o.getInt("side"), o.getDouble("entry"), o.getDouble("sl"), o.getDouble("tp"), o.getString("src"),
                o.getBoolean("paxg"), tp1 = if (tp1 < 0) Double.NaN else tp1, sizeMult = o.getDouble("size"), approved = true))
            return "👌 รับทราบ กำลังเข้าออเดอร์ #$id ให้ใน MT5 (ยังเช็คกฎความปลอดภัยของพอร์ตก่อนกดทุกครั้ง)"
        }
        return "ไม่พบออเดอร์ #$id"
    }

    /** Queue an order. dryRun = fill everything but do not press BUY/SELL. */
    fun request(ctx: Context, r: TradeReq, dryRun: Boolean = false) {
        val app = ctx.applicationContext
        if (!dryRun && !r.approved) {
            val src = source(app)
            val isTg = r.source.startsWith("TG")
            if (r.source.startsWith("NEWS")) { if (!NewsBot.on(app)) return }      // the news bot has its own switch
            else if (src == "TG" && !isTg || src == "ULTRA" && isTg) return
        }
        // plan mode: nothing is sent to MT5 until the user presses "เข้า" on a card
        if (!dryRun && r.leg != 2 && !r.confirmed && PlanDesk.on(app)) { PlanDesk.ask(app, r); return }
        worker.execute {
            // check everything before every order; anything the bot will not do alone goes to the user
            if (!dryRun && r.leg != 2) {
                // fail-closed: a checklist that crashes is a failed checklist, never an empty (= passed) one
                val cs = try { preChecks(app, r) } catch (e: Exception) { listOf(Check("เช็คลิสต์ทำงานผิดพลาด", false, true, "${e.javaClass.simpleName} — ไม่เปิดไม้")) }
                val hardBad = cs.filter { !it.ok && it.hard }
                val softBad = cs.filter { !it.ok && !it.hard }
                val why = when {
                    hardBad.isNotEmpty() -> hardBad.joinToString(" · ") { it.name }
                    !r.approved && !enabled(app) -> "ปิดการกดเทรดอัตโนมัติอยู่"
                    !r.approved && softBad.isNotEmpty() -> softBad.joinToString(" · ") { it.name }
                    else -> null
                }
                if (why != null) {
                    if (r.approved) { TgBot.send(app, "⛔ เข้าออเดอร์ให้ไม่ได้: $why"); return@execute }
                    review(app, r, cs, why); return@execute
                }
                // second opinion from the AI risk manager before real money (only when a Claude key is set)
                if (!r.approved && AiBrain.key(app).isNotEmpty() && !isDemo(app)) {
                    val plan = "${if (r.side == 1) "BUY" else "SELL"} ทองคำ จาก ${r.source} · เข้า ~${fmt(r.entry)} SL ${fmt(r.sl)} TP ${fmt(r.tp)}" + (if (r.paxgPrices) " (ราคา PAXG)" else " (ราคาโบรก)")
                    val (ok, reason) = AiBrain.verdict(app, plan)
                    if (ok == false) { review(app, r, cs, "🧠 AI ผู้จัดการความเสี่ยงไม่อนุมัติ: $reason"); return@execute }
                    if (ok == true) log(app, "🧠 AI อนุมัติ: $reason")
                }
            }
            pendingRunner = null
            var msg = try { execute(app, r, dryRun) } catch (e: Exception) { "❌ ผิดพลาด: ${e.javaClass.simpleName} ${e.message ?: ""}" }
            val run2 = pendingRunner
            if (!dryRun && run2 != null && msg.startsWith("✅")) {
                pendingRunner = null
                Thread.sleep(2000)
                val m2 = try { execute(app, run2, false) } catch (e: Exception) { "❌ ไม้วิ่งต่อผิดพลาด: ${e.javaClass.simpleName}" }
                msg += "\n— ไม้วิ่งต่อ —\n" + m2
            }
            log(app, msg)
            if (r.planId > 0 && msg.startsWith("✅")) PlanDesk.opened(app, r.planId)
            if (!dryRun) TgBot.send(app, "🤖 สั่งเทรดใน MT5\n$msg")
            Handler(Looper.getMainLooper()).post {
                android.widget.Toast.makeText(app, msg.lines().first(), android.widget.Toast.LENGTH_LONG).show()
            }
        }
    }

    // ---------------------------------------------------------------- accessibility helpers
    private fun svc() = ScreenService.instance
    private fun root(): AccessibilityNodeInfo? {
        val s = svc() ?: return null
        s.windows?.forEach { w -> w.root?.let { if (it.packageName == PKG) return it } }
        return s.rootInActiveWindow?.takeIf { it.packageName == PKG }
    }
    private fun byId(node: AccessibilityNodeInfo?, id: String) =
        node?.findAccessibilityNodeInfosByViewId(ID + id)?.firstOrNull()
    private fun find(id: String) = byId(root(), id)
    private fun byText(text: String) =
        root()?.findAccessibilityNodeInfosByText(text)?.firstOrNull { it.text?.toString()?.trim() == text }

    private fun click(n: AccessibilityNodeInfo?): Boolean {
        var x = n
        while (x != null) {
            if (x.isClickable) return x.performAction(AccessibilityNodeInfo.ACTION_CLICK)
            x = x.parent
        }
        return false
    }

    private fun setText(n: AccessibilityNodeInfo?, v: String): Boolean {
        if (n == null) return false
        n.performAction(AccessibilityNodeInfo.ACTION_FOCUS)
        val b = Bundle().apply { putCharSequence(AccessibilityNodeInfo.ACTION_ARGUMENT_SET_TEXT_CHARSEQUENCE, v) }
        return n.performAction(AccessibilityNodeInfo.ACTION_SET_TEXT, b)
    }

    private fun waitFor(id: String, ms: Long = 6000): AccessibilityNodeInfo? {
        val end = System.currentTimeMillis() + ms
        while (System.currentTimeMillis() < end) {
            find(id)?.let { return it }
            Thread.sleep(300)
        }
        return null
    }

    /** Save what MT5 shows right now, so a failed run can be diagnosed from "แชร์ผลหน้าจอ". */
    private fun snap(ctx: Context, step: String) {
        ScreenService.instance?.let { Store(ctx).lastScan = "STEP: $step\n" + it.dump() }
    }

    private fun back() { svc()?.performGlobalAction(AccessibilityService.GLOBAL_ACTION_BACK); Thread.sleep(700) }
    /** MT5 writes "3 658.41" with a thin/no-break space as thousands separator, and may use a unicode minus. */
    private fun clean(s: String) = s.replace('\u2212', '-').replace(Regex("[^0-9.\\-]"), "")
    private fun num(s: CharSequence?) = s?.toString()?.let { clean(it) }?.toDoubleOrNull()
    private fun fmt(v: Double) = String.format(Locale.US, "%.2f", v)

    // ---------------------------------------------------------------- bottom-sheet order form
    private fun money(t: CharSequence?): Double? =
        clean((t?.toString() ?: "").substringBefore("USD").substringBefore("THB")).toDoubleOrNull()

    private fun expandSheet() {
        val sc = find("trade_dialog_scroll") ?: return
        var n: AccessibilityNodeInfo? = sc
        repeat(3) {
            n?.performAction(AccessibilityNodeInfo.AccessibilityAction.ACTION_EXPAND.id)
            n = n?.parent
        }
        Thread.sleep(800)
        if (find("bid_price") == null) {
            // drag the handle upwards as a last resort
            val h = find("drag_handle") ?: return
            val b = android.graphics.Rect(); h.getBoundsInScreen(b)
            val path = android.graphics.Path().apply { moveTo(b.exactCenterX(), b.exactCenterY()); lineTo(b.exactCenterX(), 300f) }
            val g = android.accessibilityservice.GestureDescription.Builder()
                .addStroke(android.accessibilityservice.GestureDescription.StrokeDescription(path, 0, 500)).build()
            svc()?.dispatchGesture(g, null, null)
            Thread.sleep(1200)
        }
    }

    private fun inSheet(id: String) = byId(find("trade_dialog_scroll"), id) ?: find(id)

    /** Submit button in the sheet whose text says BUY / SELL (not the order-type chips). */
    private fun submitButton(side: Int): AccessibilityNodeInfo? {
        val sheet = find("trade_dialog_scroll") ?: return null
        val want = if (side == 1) listOf("BUY", "ซื้อ") else listOf("SELL", "ขาย")
        val out = ArrayList<AccessibilityNodeInfo>()
        fun walk(n: AccessibilityNodeInfo) {
            val t = n.text?.toString()?.uppercase() ?: ""
            val id = n.viewIdResourceName ?: ""
            if (n.isClickable && !id.endsWith("action_text") && want.any { t.contains(it) } &&
                !t.contains("LIMIT") && !t.contains("STOP")) out.add(n)
            for (i in 0 until n.childCount) n.getChild(i)?.let { walk(it) }
        }
        walk(sheet)
        return out.firstOrNull()
    }

    fun sheet(ctx: Context, r: TradeReq, dry: Boolean, sym: String): String {
        val side = if (r.side == 1) "BUY" else "SELL"
        fun abort(m: String): String { snap(ctx, "ยกเลิก: $m"); back(); back(); return m }
        find("trade_dialog_scroll")?.performAction(AccessibilityNodeInfo.ACTION_SCROLL_FORWARD)
        Thread.sleep(800)
        val name = inSheet("symbol_name")?.text?.toString() ?: ""
        if (!name.startsWith(sym, true)) return abort("❌ แผ่นออเดอร์เป็น \"$name\" ไม่ใช่ $sym — ยกเลิก")
        // Distance-based order: SL/TP are entered in MT5's "Pip" mode, so no live price has to be read.
        // MT5's own "loss at SL" figure is used to calibrate the pip size and to verify the final values.
        val contract = Store(ctx).contract
        val sigSl = abs(r.entry - r.sl)
        val sigTp = abs(r.tp - r.entry)
        if (sigSl <= 0 || sigTp <= 0) return abort("❌ SL/TP ของสัญญาณผิดปกติ — ยกเลิก")
        var (slDist, tpDist, stopWhy) = if (r.source == "ทดสอบ") Triple(sigSl, sigTp, "ทดสอบ")
            else if (r.confirmed) Triple(sigSl, sigTp, "SL/TP ตามการ์ดที่คุณยืนยัน") else planStops(sigSl, sigTp)
        if (r.slDistOverride > 0) slDist = r.slDistOverride

        // real account state: free margin with no open position = equity
        run {
            val curVol = num(inSheet("volume_lots_input")?.text) ?: 0.01
            val m = money(inSheet("margin_value")?.text)
            val free = money(inSheet("free_margin_value")?.text)
            if (m != null && free != null && m > 0 && curVol > 0) {
                val maxLot = floor(free / (m / curVol) * 0.9 / 0.01) * 0.01
                if (maxLot < 0.01) return abort("⏭️ ข้าม $side: หลักประกันไม่พอ (ว่าง $free USD) — มีไม้เปิดค้างอยู่")
                if (r.leg != 2) {
                    val bal = Store(ctx).balance
                    // one position at a time: if a lot of margin is already in use, wait
                    if (free < bal * 0.6) return abort("⏭️ ข้าม $side: มีไม้เปิดอยู่แล้ว (หลักประกันว่าง $free จาก ~$bal USD) — บอทเปิดทีละไม้")
                    if (!dry) {
                        recordEquity(ctx, free)
                        breaker(ctx, free)?.let { return abort(it) }
                    }
                }
            }
        }

        var (lot, why) = if (r.lotOverride > 0) r.lotOverride to null else lotFor(ctx, slDist, r.sizeMult)
        if (lot <= 0) return abort("⏭️ ข้าม $side: $why")
        if (lot > 1.0) { val st = Store(ctx); return abort("❌ lot คำนวณได้ ${fmt(lot)} สูงผิดปกติ (พอร์ต ${st.balance}, เสี่ยง ${st.riskPct}%, SL ห่าง ${fmt(slDist)}, สัญญา ${st.contract}) — ยกเลิก") }

        // staged exit: 70% to TP1, 30% runner to TP (sent as a second order right after this one)
        val tpFull = tpDist; val lotAll = lot
        var runner: TradeReq? = null
        if (r.leg == 0 && !r.tp1.isNaN() && r.source != "ทดสอบ") {
            val tp1Dist = maxOf(abs(r.tp1 - r.entry), slDist * 0.6)
            if (lot >= 0.02) {
                val lotA = maxOf(0.01, floor(lot * 0.7 / 0.01) * 0.01)
                val lotB = Math.round((lot - lotA) * 100) / 100.0
                if (lotB >= 0.01) {
                    runner = r.copy(leg = 2, lotOverride = lotB, slDistOverride = slDist)
                    lot = lotA; tpDist = tp1Dist
                    stopWhy += " · แบ่งไม้: ${fmt(lotA)} lot ที่ TP1 + ${fmt(lotB)} lot วิ่งต่อ"
                }
            } else if (r.paxgPrices) {
                // single minimum lot from the brain: take profit at 1R instead of a far target
                tpDist = slDist
                stopWhy += " · lot เดียว: TP ที่ 1R"
            }
        }
        if (r.leg == 2) stopWhy += " · ไม้วิ่งต่อ (runner)"
        val riskUsd = slDist * lot * contract
        val rewardUsd = tpDist * lot * contract

        val vol = inSheet("volume_lots_input") ?: return abort("❌ หาช่อง Volume ไม่เจอ")
        setText(vol, fmt(lot)); Thread.sleep(600)
        if (inSheet("sl_input") == null) { click(inSheet("add_stops_btn")); Thread.sleep(1200) }
        inSheet("stops_mode_pips")?.let { if (!it.isChecked) { click(it); Thread.sleep(800) } }
            ?: return abort("❌ หาปุ่มโหมด Pip ไม่เจอ")

        fun settledLoss(prev: String?): String? {
            var last: String? = null
            for (k in 0 until 8) {
                Thread.sleep(500)
                val t = inSheet("sl_calc_loss")?.text?.toString()
                if (t != null && t == last && t != prev) return t
                last = t
            }
            return null
        }
        // calibrate: 100 pips → how many USD at this lot?
        val before = inSheet("sl_calc_loss")?.text?.toString()
        setText(inSheet("sl_input") ?: return abort("❌ หาช่อง SL ไม่เจอ — ไม่เปิดไม้ที่ไม่มี SL"), "100")
        val calTxt = settledLoss(before) ?: return abort("❌ MT5 ไม่คำนวณขาดทุนให้ (ช่อง SL) — ยกเลิก")
        val usdPerPip = (money(calTxt)?.let { abs(it) } ?: 0.0) / 100.0
        if (usdPerPip <= 0) return abort("❌ อ่านตัวเลขขาดทุนจาก MT5 ไม่ได้ ($calTxt) — ยกเลิก")
        val slPips = Math.round(riskUsd / usdPerPip).toInt()
        val tpPips = Math.round(rewardUsd / usdPerPip).toInt()
        if (slPips < 1 || tpPips < 1) return abort("❌ ระยะ SL/TP เล็กเกินไป — ยกเลิก")

        setText(inSheet("sl_input")!!, slPips.toString()); Thread.sleep(400)
        val loss = settledLoss(calTxt) ?: inSheet("sl_calc_loss")?.text?.toString() ?: "?"
        setText(inSheet("tp_input") ?: return abort("❌ หาช่อง TP ไม่เจอ"), tpPips.toString())
        Thread.sleep(1500)
        val prof = inSheet("tp_calc_profit")?.text?.toString() ?: "?"

        val gotLot = num(inSheet("volume_lots_input")?.text)
        val gotSl = num(inSheet("sl_input")?.text)
        val gotTp = num(inSheet("tp_input")?.text)
        val mtLoss = money(loss)?.let { abs(it) }
        val bal = Store(ctx).balance
        val moneyTxt = if (runner != null) MoneyCalc.block(lotAll, slDist * 100, tpFull * 100, contract, bal, tpDist * 100, lot, lotAll - lot)
            else if (r.leg == 2) "💵 ไม้วิ่งต่อ ${fmt(lot)} lot: SL −$%.2f · TP +$%.2f".format(riskUsd, rewardUsd)
            else MoneyCalc.block(lot, slDist * 100, tpDist * 100, contract, bal)
        val summary = "$side $sym ${fmt(lot)} lot · SL $slPips จุด ($loss) · TP $tpPips จุด ($prof) [${r.source}]\n$stopWhy\n\n$moneyTxt"
        val ok = gotLot != null && abs(gotLot - lot) < 0.001 && gotSl != null && abs(gotSl - slPips) < 0.5 &&
            gotTp != null && abs(gotTp - tpPips) < 0.5
        if (!ok) return abort("❌ ใส่ค่าไม่ติด (lot=$gotLot SL=$gotSl TP=$gotTp pip) — ยกเลิก\n$summary")
        if (mtLoss == null || abs(mtLoss - riskUsd) > riskUsd * 0.15 + 0.5)
            return abort("❌ MT5 บอกขาดทุนที่ SL = $loss แต่บอทคาด ~$%.2f — ไม่ตรง ยกเลิก\n$summary".format(riskUsd))

        find("trade_dialog_scroll")?.performAction(AccessibilityNodeInfo.ACTION_SCROLL_FORWARD)
        Thread.sleep(600)
        val btn = inSheet(if (r.side == 1) "buy_btn" else "sell_btn") ?: submitButton(r.side) ?: return abort("❌ หาปุ่มส่งคำสั่ง $side ไม่เจอ — ยกเลิก\n$summary")
        if (dry) {
            snap(ctx, "5 กรอกครบ (ทดสอบ) ปุ่ม=\"${btn.text}\"")
            Thread.sleep(1500)
            back(); back()
            return "🧪 ทดสอบผ่าน (ไม่ได้กดส่งจริง) ปุ่มที่จะกด: \"${btn.text}\"\n$summary"
        }
        val tradeTabBefore = find("bottom_bar_trade")?.contentDescription?.toString()
        click(btn)
        rememberSide(ctx, r.side)
        Thread.sleep(3500)
        snap(ctx, "6 หลังกดส่งคำสั่ง")
        if (r.leg != 2) countTrade(ctx)
        // read what MT5 answered (error dialogs, "done", etc.)
        val keys = listOf("ผิดพลาด", "ไม่สำเร็จ", "ปฏิเสธ", "ไม่เพียงพอ", "ตลาดปิด", "error", "reject", "invalid",
            "not enough", "no money", "market closed", "off quotes", "requote", "สำเร็จ", "done", "executed")
        val said = ArrayList<String>()
        fun walk(n: AccessibilityNodeInfo?) {
            if (n == null) return
            val t = n.text?.toString() ?: ""
            if (t.isNotBlank() && keys.any { t.contains(it, true) }) said.add(t.take(80))
            for (i in 0 until n.childCount) walk(n.getChild(i))
        }
        walk(root())
        val bad = said.any { t -> listOf("ผิดพลาด", "ไม่สำเร็จ", "ปฏิเสธ", "ไม่เพียงพอ", "ตลาดปิด", "error", "reject", "invalid", "not enough", "no money", "market closed", "off quotes", "requote").any { t.contains(it, true) } }
        back()
        // only a position that really appeared in the Trade tab counts as opened (and only then the runner follows)
        val got = if (bad) null else Mt5.confirmNew(r.side, lot)
        if (got != null) {
            pendingRunner = runner
            val off = prefs(ctx).getFloat("broker_off", 0f).toDouble()
            val entry = if (got.open > 0) got.open else if (r.paxgPrices) r.entry + off else r.entry
            val beDist = if (r.leg == 2 && !r.tp1.isNaN()) maxOf(abs(r.tp1 - r.entry), slDist * 0.6) else slDist
            Manager.track(ctx, r.side, lot, entry, slDist, tpDist, beDist, r.leg, r.source)
        } else prefs(ctx).edit().putLong("sync_due", System.currentTimeMillis() + 60_000L).apply()
        val noSl = got != null && got.sl == 0.0
        if (noSl) TgBot.send(ctx, "🚨 ไม้ใหม่ใน MT5 แสดง SL = 0 (ไม่มี SL)! เปิด MT5 ใส่ SL ${fmt(got!!.open - r.side * slDist)} ทันที หรือพิมพ์ /closeall")
        Mt5.backToChart()
        return when {
            bad -> "⚠️ กดส่งแล้วแต่ MT5 แจ้งว่า: ${said.joinToString(" / ")}\n$summary — เช็คในแท็บ Trade"
            got == null -> "⚠️ กดส่งแล้ว แต่ไม่พบไม้ใหม่ในแท็บเทรด — บอทไม่นับว่าเปิดสำเร็จ (จะซิงก์ MT5 อีกครั้งใน 1 นาที)\n$summary"
            else -> "✅ เปิดไม้แล้ว — ยืนยันจากแท็บเทรด (ราคาเปิด ${fmt(got.open)}${if (got.sl > 0) " · SL ${fmt(got.sl)}" else ""}): $summary" +
                (if (said.isNotEmpty()) "\nMT5: ${said.joinToString(" / ")}" else "") + (tradeTabBefore?.let { "\n(ยอดแท็บ Trade ก่อนส่ง: $it)" } ?: "")
        }
    }

    // ---------------------------------------------------------------- the flow
    private fun execute(ctx: Context, r: TradeReq, dry: Boolean): String {
        if (svc() == null) return "❌ ยังไม่ได้เปิดสิทธิ์ Accessibility ให้ Gold AutoTrader"
        if (!dry && r.leg != 2 && tradesToday(ctx) >= 3) return "⏸️ ครบ 3 ไม้ต่อวันแล้ว ไม่เปิดเพิ่ม"
        if (!dry && r.leg != 2 && gate(ctx) != null) return "🔒 ยังไม่ปลดล็อกเงินจริง: ${gate(ctx)}"
        if (!dry && r.leg != 2 && recentOpposite(ctx, r.side)) return "⏭️ ข้าม: ไม้ล่าสุดเป็นฝั่งตรงข้าม (ภายใน 6 ชม.) — บอทไม่เปิดไม้สวนกันเอง"
        var sym = symbol(ctx)
        val side = if (r.side == 1) "BUY" else "SELL"

        // 1) wake the screen and open MT5
        ctx.startActivity(Intent(ctx, WakeActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
        Thread.sleep(1200)
        val launch = ctx.packageManager.getLaunchIntentForPackage(PKG)
            ?: Intent(Intent.ACTION_MAIN).addCategory(Intent.CATEGORY_LAUNCHER).setPackage(PKG)
        ctx.startActivity(launch.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_REORDER_TO_FRONT))
        Thread.sleep(2500)
        // MT5 sometimes opens as a small floating window — press the system "maximize" button
        svc()?.windows?.forEach { w ->
            w.root?.findAccessibilityNodeInfosByViewId("com.android.systemui:id/maximize_window")?.firstOrNull()?.let {
                it.performAction(AccessibilityNodeInfo.ACTION_CLICK); Thread.sleep(1200)
            }
        }
        snap(ctx, "1 เปิด MT5")
        if (root() == null) return "❌ เปิด MT5 ไม่ขึ้น (จอล็อกอยู่?) — ตั้งล็อกจอเป็น 'ไม่มี' ตอนให้บอทเทรด"
        // 1b) real positions + spread straight from MT5 before every new order
        if (!dry) Mt5.preEntry(ctx, r.side, r.leg)?.let { return it }

        // 2) go back to the main tabs, then the chart tab
        var tries = 0
        while (find("bottom_bar_chart") == null && tries < 4) { back(); tries++ }
        click(find("bottom_bar_chart") ?: return "❌ หาแท็บกราฟใน MT5 ไม่เจอ")
        Thread.sleep(1500)
        snap(ctx, "2 แท็บกราฟ")
        val info = waitFor("chart_info")?.text?.toString() ?: ""
        // MT5 writes the session state under the symbol (seen on the user's phone: "ตลาดซื้อขายปิด") — holidays included
        if (Regex("ตลาดซื้อขายปิด|ตลาดปิด|market closed|trade disabled", RegexOption.IGNORE_CASE).containsMatchIn(info))
            return "⏸️ ไม่เปิดออเดอร์: MT5 แจ้งว่าตลาดทองปิดอยู่ (วันหยุด/นอกเวลาโบรก)"
        // each broker names gold differently (XAUUSD, GOLD, GOLD.wis, XAUUSDm …): use whatever gold chart is open
        val chartSym = info.trim().lines().firstOrNull()?.substringBefore('▾')?.trim()?.substringBefore(' ') ?: ""
        if (!isGold(chartSym)) return "❌ กราฟที่เปิดใน MT5 คือ \"$chartSym\" ไม่ใช่ทองคำ — เปิดกราฟทองคำ (XAUUSD / GOLD) ค้างไว้"
        if (!chartSym.equals(sym, true)) { setSymbol(ctx, chartSym); log(ctx, "ℹ️ โบรกใช้ชื่อทองคำว่า $chartSym — จำไว้แล้ว") }
        sym = chartSym

        // 3) open the order sheet, read the live broker price, switch to Market Execution
        click(find("menu_chart_new_limit_order") ?: return "❌ หาปุ่ม Pending Order ไม่เจอ")
        Thread.sleep(1500)
        snap(ctx, "3 หน้า Pending Order")
        val brokerPx = num(find("price_order_input")?.text)
        val mkt = byText("Market Execution") ?: run { back(); return "❌ หาปุ่ม Market Execution ไม่เจอ" }
        click(mkt)
        Thread.sleep(1500)
        snap(ctx, "4 หลังกด Market Execution")
        if (waitFor("amount_edit", 2500) == null) return sheet(ctx, r, dry, sym)
        var amount = waitFor("amount_edit") ?: run { back(); return "❌ หน้าเปิดออเดอร์ไม่ขึ้น" }
        snap(ctx, "4 หน้า Market Execution")
        var title = find("left_title")?.text?.toString() ?: ""
        if (!title.startsWith(sym, true)) {
            // MT5 opened the order screen on the last-used symbol: switch it to XAUUSD
            click(find("order_symbol") ?: run { back(); back(); return "❌ หน้าออเดอร์เป็น $title และหาปุ่มเปลี่ยนสัญลักษณ์ไม่เจอ" })
            Thread.sleep(1800)
            snap(ctx, "4b รายการสัญลักษณ์")
            val pick = root()?.findAccessibilityNodeInfosByText(sym)
                ?.firstOrNull { it.text?.toString()?.trim()?.startsWith(sym, true) == true }
                ?: run { back(); back(); back(); return "❌ หน้าออเดอร์เป็น $title และหา $sym ในรายการไม่เจอ — ยกเลิก" }
            click(pick)
            Thread.sleep(1500)
            amount = waitFor("amount_edit") ?: run { back(); back(); return "❌ เปลี่ยนเป็น $sym แล้วหน้าออเดอร์ไม่ขึ้น" }
            snap(ctx, "4c หลังเปลี่ยนสัญลักษณ์")
            title = find("left_title")?.text?.toString() ?: ""
            if (!title.startsWith(sym, true)) { back(); back(); return "❌ หน้าออเดอร์ยังเป็น $title ไม่ใช่ $sym — ยกเลิก" }
        }

        // 4) prices in broker terms
        val px = brokerPx ?: r.entry
        var sl = r.sl; var tp = r.tp
        if (r.paxgPrices) {
            if (brokerPx == null) { back(); back(); return "❌ อ่านราคาจากโบรกไม่ได้ เลยแปลง SL/TP ไม่ได้ — ยกเลิก" }
            val off = brokerPx - r.entry
            sl += off; tp += off
            prefs(ctx).edit().putFloat("broker_off", off.toFloat()).apply()
        }
        val dist = abs(px - sl)
        if ((r.side == 1 && !(sl < px && tp > px)) || (r.side == -1 && !(sl > px && tp < px))) {
            back(); back(); return "⏭️ ข้าม $side: ราคาตอนนี้ ${fmt(px)} วิ่งเลย SL/TP ไปแล้ว (SL ${fmt(sl)} TP ${fmt(tp)})"
        }
        if (!r.paxgPrices && abs(px - r.entry) > abs(r.entry - r.sl)) {
            back(); back(); return "⏭️ ข้าม $side: ราคาวิ่งห่างจุดเข้า ${fmt(r.entry)} มากเกินไปแล้ว (ตอนนี้ ${fmt(px)})"
        }
        val (lot, why) = lotFor(ctx, dist)
        if (lot <= 0) { back(); back(); return "⏭️ ข้าม $side: $why" }

        // 5) fill lot / SL / TP
        setText(amount, fmt(lot)); Thread.sleep(400)
        val slEdit = byId(find("sl"), "price_edit")
        val tpEdit = byId(find("tp"), "price_edit")
        if (slEdit == null || tpEdit == null) { back(); back(); return "❌ หาช่อง SL/TP ไม่เจอ — ยกเลิก (ไม่เปิดไม้ที่ไม่มี SL)" }
        setText(slEdit, fmt(sl)); Thread.sleep(400)
        setText(tpEdit, fmt(tp)); Thread.sleep(600)
        val gotLot = num(find("amount_edit")?.text)
        val gotSl = num(byId(find("sl"), "price_edit")?.text)
        val gotTp = num(byId(find("tp"), "price_edit")?.text)
        val ok = gotLot != null && abs(gotLot - lot) < 0.001 && gotSl != null && abs(gotSl - sl) < 0.02 && gotTp != null && abs(gotTp - tp) < 0.02
        val summary = "$side $sym ${fmt(lot)} lot @~${fmt(px)} · SL ${fmt(sl)} · TP ${fmt(tp)} · เสี่ยง ~$%.2f [${r.source}]".format(dist * lot * Store(ctx).contract)
        if (!ok) { back(); back(); return "❌ ใส่ค่าไม่ติด (lot=$gotLot SL=$gotSl TP=$gotTp) — ยกเลิก\n$summary" }

        if (dry) {
            snap(ctx, "5 กรอกครบ (ทดสอบ)")
            Thread.sleep(1500)
            back(); back()
            return "🧪 ทดสอบผ่าน (ไม่ได้กดส่งจริง)\n$summary"
        }

        // 6) send
        click(find(if (r.side == 1) "button_buy" else "button_sell") ?: run { back(); back(); return "❌ หาปุ่ม $side ไม่เจอ" })
        Thread.sleep(3000)
        ScreenService.instance?.let { Store(ctx).lastScan = it.dump() }
        countTrade(ctx)
        back()
        val got = Mt5.confirmNew(r.side, lot)
        Mt5.backToChart()
        if (got == null) { prefs(ctx).edit().putLong("sync_due", System.currentTimeMillis() + 60_000L).apply(); return "⚠️ กดส่งแล้ว แต่ไม่พบไม้ใหม่ในแท็บเทรด — บอทไม่นับว่าเปิดสำเร็จ\n$summary" }
        return "✅ เปิดไม้แล้ว — ยืนยันจากแท็บเทรด: $summary"
    }
}

/** Turns the screen on (and dismisses a non-secure lock screen) so MT5 can be operated. */
class WakeActivity : Activity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        if (Build.VERSION.SDK_INT >= 27) {
            setShowWhenLocked(true)
            setTurnScreenOn(true)
            getSystemService(android.app.KeyguardManager::class.java)?.requestDismissKeyguard(this, null)
        } else {
            @Suppress("DEPRECATION")
            window.addFlags(WindowManager.LayoutParams.FLAG_SHOW_WHEN_LOCKED or WindowManager.LayoutParams.FLAG_TURN_SCREEN_ON or WindowManager.LayoutParams.FLAG_DISMISS_KEYGUARD)
        }
        window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        Handler(Looper.getMainLooper()).postDelayed({ finish() }, 1000)
    }
}
