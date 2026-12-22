package com.goldbot

import android.content.Context
import org.json.JSONArray
import org.json.JSONObject
import java.util.Calendar

/**
 * Runs every loop (about once a minute):
 *  • watchdog — tells the group when Android froze the app for a while
 *  • manages the bot's own MT5 positions (close before news, break-even at TP1, trailing)
 *  • syncs with MT5's Trade tab (real balance, closed trades → journal, manual positions)
 *  • weekly report + coaching on Saturday morning
 */
object Manager {
    private fun prefs(ctx: Context) = ctx.getSharedPreferences("goldbot", Context.MODE_PRIVATE)
    @Volatile private var busy = false

    // ------------------------------------------------------------------ tracked positions
    fun tracked(ctx: Context): List<Tracked> = try {
        val a = JSONArray(prefs(ctx).getString("tracked", "[]"))
        (0 until a.length()).map { a.getJSONObject(it) }.map {
            Tracked(it.getLong("id"), it.getInt("side"), it.getDouble("lot"), it.getDouble("entry"), it.getDouble("sl"), it.getDouble("tp"),
                it.getDouble("risk"), it.getDouble("beAt"), it.getInt("leg"), it.getString("src"), it.getLong("t"), it.getDouble("bal"),
                it.optBoolean("be"), it.optLong("lastMod"))
        }
    } catch (_: Exception) { emptyList() }
    private fun save(ctx: Context, l: List<Tracked>) {
        val a = JSONArray()
        l.forEach { a.put(JSONObject().put("id", it.id).put("side", it.side).put("lot", it.lot).put("entry", it.entry).put("sl", it.sl).put("tp", it.tp)
            .put("risk", it.risk).put("beAt", it.beAt).put("leg", it.leg).put("src", it.src).put("t", it.t).put("bal", it.balAtOpen).put("be", it.be).put("lastMod", it.lastMod)) }
        prefs(ctx).edit().putString("tracked", a.toString()).apply()
    }
    /** Called by AutoTrader right after MT5 accepted an order. */
    fun track(ctx: Context, side: Int, lot: Double, entry: Double, slDist: Double, tpDist: Double, beDist: Double, leg: Int, src: String) {
        val l = tracked(ctx).toMutableList()
        l.add(Tracked(System.currentTimeMillis(), side, lot, entry, entry - side * slDist, entry + side * tpDist, slDist, entry + side * beDist, leg, src,
            System.currentTimeMillis(), Store(ctx).balance))
        save(ctx, l)
        prefs(ctx).edit().putLong("sync_due", System.currentTimeMillis() + 3 * 60_000L).apply()   // confirm the real open price soon
    }

    // ------------------------------------------------------------------ journal
    fun journal(ctx: Context): List<JTrade> = try {
        val a = JSONArray(prefs(ctx).getString("journal", "[]"))
        (0 until a.length()).map { a.getJSONObject(it) }.map { JTrade(it.getLong("t0"), it.getLong("t1"), it.getInt("side"), it.getDouble("lot"), it.getString("src"), it.getDouble("pnl"), it.getDouble("r")) }
    } catch (_: Exception) { emptyList() }
    private fun addJournal(ctx: Context, j: JTrade) {
        val a = try { JSONArray(prefs(ctx).getString("journal", "[]")) } catch (_: Exception) { JSONArray() }
        a.put(JSONObject().put("t0", j.t0).put("t1", j.t1).put("side", j.side).put("lot", j.lot).put("src", j.src).put("pnl", j.pnl).put("r", j.r))
        val keep = JSONArray(); for (i in maxOf(0, a.length() - 300) until a.length()) keep.put(a.get(i))
        prefs(ctx).edit().putString("journal", keep.toString()).apply()
    }

    // ------------------------------------------------------------------ the tick
    fun tick(ctx: Context) {
        val p = prefs(ctx); val now = System.currentTimeMillis()
        watchdog(ctx, now)
        weekly(ctx, now)
        try { NightLab.maybeStart(ctx) } catch (_: Exception) {}
        try { NightLab.maybeStartWeekend(ctx) } catch (_: Exception) {}
        if (busy || AutoTrader.busy()) return
        val list = tracked(ctx)
        // strict mode: look for hand-opened trades shortly after the user leaves MT5, and every 2 hours anyway
        if (list.isEmpty()) {
            val u = ScreenService.userMt5At; val ls = p.getLong("last_sync", 0)
            val userWasInMt5 = strict(ctx) && u > ls && now - u > 90_000L && ScreenService.lastPackage != "net.metaquotes.metatrader5"
            val periodic = strict(ctx) && now - ls > 2 * 3600_000L
            if (userWasInMt5 || periodic || now > p.getLong("sync_due", Long.MAX_VALUE)) run(ctx) { syncNow(ctx) }
            return
        }
        val r = SignalService.lastBrain ?: return
        if (now - r.lastTime > 20 * 60_000L) return                     // stale price: do not act on it
        val price = r.price + p.getFloat("broker_off", 0f)
        val newsMin = News.events(ctx).map { (it.t - now) / 60_000L }.filter { it >= 0 }.minOrNull()
        val acts = list.mapNotNull { t -> ManageRules.decide(t, price, newsMin, now)?.let { t to it } }
        val close = acts.firstOrNull { it.second.kind == "close" }
        val move = acts.firstOrNull { it.second.kind == "sl" }
        val gone = acts.any { it.second.kind == "gone" }
        when {
            close != null -> run(ctx) {
                // close only positions that match the bot's own trades (side + lot + open price), never the user's
                val keys = list.map { PosMatch.Key(it.side, it.lot, it.entry) }
                val res = Mt5.closeWhere(ctx, close.second.why) { p -> PosMatch.assign(keys, listOf(PosMatch.Key(p.side, p.lot, p.open))).isNotEmpty() }
                TgBot.send(ctx, "🛡️ ${close.second.why}\n$res"); syncNow(ctx)
            }
            move != null -> run(ctx) {
                val (t, a) = move
                val res = Mt5.modifySl(ctx, t.side, a.sl, a.why, t.entry, t.lot)
                if (res.startsWith("✅")) save(ctx, tracked(ctx).map { if (it.id == t.id) it.copy(sl = a.sl, be = true, lastMod = now) else it })
                else if (res.startsWith("ℹ️")) syncNow(ctx)
                TgBot.send(ctx, "🎯 " + res + "\nราคา ~%.2f · ไม้ %s %.2f lot".format(price, if (t.side == 1) "BUY" else "SELL", t.lot))
            }
            gone || now > p.getLong("sync_due", 0) || now - p.getLong("last_sync", 0) > 30 * 60_000L -> run(ctx) { syncNow(ctx) }
        }
    }

    private fun run(ctx: Context, task: () -> Unit) {
        busy = true
        AutoTrader.runExclusive { try { task() } catch (_: Exception) {} finally { busy = false; ScreenService.botLeftAt = System.currentTimeMillis() } }
    }

    /** Read MT5 and reconcile: real balance, closed trades → journal + message, the real open price of new trades. */
    fun syncNow(ctx: Context): String {
        val p = prefs(ctx); val now = System.currentTimeMillis()
        p.edit().putLong("last_sync", now).putLong("sync_due", Long.MAX_VALUE).apply()
        val snap = Mt5.snapshot(ctx, withQuote = true)
        // a background check: leave MT5 afterwards so it does not stay open on screen
        if (ScreenService.userMt5At < now - 60_000L) try { ScreenService.instance?.performGlobalAction(android.accessibilityservice.AccessibilityService.GLOBAL_ACTION_HOME) } catch (_: Exception) {}
        ScreenService.botLeftAt = System.currentTimeMillis()
        if (snap.error != null) return "⚠️ ซิงก์ MT5 ไม่ได้: ${snap.error}"
        snap.account?.let { AutoTrader.recordEquity(ctx, if (it.equity > 0) minOf(it.balance, it.equity) else it.balance); p.edit().putFloat("mt5_equity", it.equity.toFloat()).putLong("mt5_at", now).apply() }
        snap.quote?.let { q ->
            p.edit().putInt("spread_last", q.spreadPts).apply()
            SignalService.lastBrain?.let { b -> if (q.hasPrice && now - b.lastTime < 20 * 60_000L) p.edit().putFloat("broker_off", ((q.bid + q.ask) / 2 - b.price).toFloat()).apply() }
        }
        val gold = snap.positions.filter { AutoTrader.isGold(it.symbol) }
        // MT5 draws Quotes prices as images, but an open position shows the current price as text: use it for the offset
        gold.firstOrNull { it.now > 100 }?.let { g -> SignalService.lastBrain?.let { b -> if (now - b.lastTime < 20 * 60_000L && kotlin.math.abs(g.now - b.price) < b.price * 0.02) p.edit().putFloat("broker_off", (g.now - b.price).toFloat()).apply() } }
        val list = tracked(ctx)
        val still = ArrayList<Tracked>(); val closed = ArrayList<Tracked>()
        val match = PosMatch.assign(list.map { PosMatch.Key(it.side, it.lot, it.entry) }, gold.map { PosMatch.Key(it.side, it.lot, it.open) })
        for ((i, t) in list.withIndex()) {
            val m = match[i]?.let { gold[it] }
            if (m == null) closed.add(t)
            else still.add(if (m.open > 0 && kotlin.math.abs(m.open - t.entry) > 0.05 && !t.be) {
                val d = m.open - t.entry   // re-anchor to the real fill
                t.copy(entry = m.open, sl = t.sl + d, tp = t.tp + d, beAt = t.beAt + d)
            } else t)
        }
        save(ctx, still)
        // manual positions = gold positions the bot did not open → the bot must never trade against them
        val mine = match.values.toSet()
        val manualPos = gold.filterIndexed { j, _ -> j !in mine }
        val manual = manualPos.map { it.side }.distinct()
        p.edit().putString("manual_sides", manual.joinToString(",")).apply()
        policeManual(ctx, manualPos, still.map { it.side }.toSet(), snap.account?.balance ?: Store(ctx).balance, now)
        if (closed.isNotEmpty()) {
            val bal = snap.account?.balance ?: Store(ctx).balance
            val totalLot = closed.sumOf { it.lot }
            val pnlAll = bal - closed.minOf { it.balAtOpen }
            for (t in closed) {
                val pnl = pnlAll * t.lot / totalLot
                val r = if (t.risk > 0) pnl / (t.risk * t.lot * Store(ctx).contract) else 0.0
                addJournal(ctx, JTrade(t.t, now, t.side, t.lot, t.src, pnl, r))
            }
            TgBot.send(ctx, "📕 ปิดไม้แล้ว: " + closed.joinToString(", ") { "${if (it.side == 1) "BUY" else "SELL"} %.2f".format(it.lot) } +
                "\nผลรวม %+.2f USD (คำนวณจากยอดเงินจริงใน MT5) · ยอดเงินตอนนี้ $%.2f".format(pnlAll, bal) +
                (if (manual.isNotEmpty()) "\nℹ️ พบไม้ทองที่คุณเปิดเองค้างอยู่ — บอทจะไม่เปิดสวน" else ""))
        }
        return "✅ ซิงก์ MT5 แล้ว: ยอด " + (snap.account?.let { "%.2f".format(it.balance) } ?: "?") + " · ไม้ทอง ${gold.size} ไม้" + (snap.quote?.let { " · สเปรด ${it.spreadPts} จุด" } ?: "")
    }

    // ------------------------------------------------------------------ strict mode (โหมดคุมเข้ม)
    fun strict(ctx: Context): Boolean {
        val p = prefs(ctx); val off = p.getLong("strict_off_at", 0)
        if (off > 0 && System.currentTimeMillis() - off >= 24 * 3600_000L) p.edit().putBoolean("strict", false).putLong("strict_off_at", 0).apply()
        return p.getBoolean("strict", true)
    }
    fun strictOn(ctx: Context) = prefs(ctx).edit().putBoolean("strict", true).putLong("strict_off_at", 0).apply()
    fun requestStrictOff(ctx: Context): String {
        val p = prefs(ctx); if (!p.getBoolean("strict", true)) return "โหมดคุมเข้มปิดอยู่แล้ว (/strict_on เพื่อเปิด)"
        if (p.getLong("strict_off_at", 0) == 0L) p.edit().putLong("strict_off_at", System.currentTimeMillis()).apply()
        return "⏳ รับคำขอปิดโหมดคุมเข้มแล้ว — จะปิดจริงในอีก 24 ชั่วโมง ถ้าเปลี่ยนใจพิมพ์ /strict_on\n(ตั้งไว้แบบนี้เพื่อกันการตัดสินใจตอนอารมณ์ร้อน)"
    }
    fun strictStatus(ctx: Context): String {
        val p = prefs(ctx); val st = Store(ctx); val off = p.getLong("strict_off_at", 0)
        val j = journal(ctx); val w = Journal.week(j, System.currentTimeMillis())
        val mine = w.filter { it.src == "MANUAL" }; val bot = w.filter { it.src != "MANUAL" }
        return "🛡️ โหมดคุมเข้ม: " + (if (strict(ctx)) "เปิด" else "ปิด") + (if (off > 0) " (คำขอปิดจะมีผลในอีก ${maxOf(0L, (24 * 3600_000L - (System.currentTimeMillis() - off)) / 3600_000L)} ชม.)" else "") +
            "\n\nกฎสำหรับไม้ที่คุณเปิดเอง (ผิด → เตือน แล้วปิดให้ใน 5 นาที):\n• ต้องมี SL\n• ล็อตไม่เกิน %.2f (เสี่ยง ≤2%% ที่ SL 600 จุด)\n• ห้ามเปิดภายใน 2 ชม.หลังขาดทุน\n• ห้ามเปิดสวนไม้ของบอท\n• เทรดเฉพาะ 08:00–00:00\n• ห้ามเทรดตอนเบรกขาดทุนทำงาน".format(Discipline.maxLot(st.balance, st.contract)) +
            "\n\n📊 7 วันล่าสุด: คุณเปิดเอง ${mine.size} ไม้ %+.2f USD · บอท ${bot.size} ไม้ %+.2f USD".format(mine.sumOf { it.pnl }, bot.sumOf { it.pnl }) +
            (st.riskPendingText().takeIf { it.isNotEmpty() }?.let { "\n$it" } ?: "") + "\n\nคำสั่ง: /strict_off (มีผลใน 24 ชม.) · /strict_on"
    }

    /** Warn about hand-opened gold trades that break the rules; close them if still broken after 5 minutes. */
    private fun policeManual(ctx: Context, manual: List<Mt5Pos>, botSides: Set<Int>, balance: Double, now: Long) {
        val p = prefs(ctx)
        val known = try { JSONObject(p.getString("manual_pos", "{}")) } catch (_: Exception) { JSONObject() }
        val st = Store(ctx)
        val lastLoss = journal(ctx).filter { it.pnl < 0 }.maxOfOrNull { it.t1 } ?: 0L
        val mainDir = SignalService.lastBrain?.mainTrend?.dir ?: 0
        val halted = AutoTrader.breaker(ctx, balance) != null
        val next = JSONObject()
        for (m in manual) {
            val key = "${m.side}|${m.lot}|${"%.2f".format(m.open)}"
            val o = known.optJSONObject(key) ?: JSONObject().put("seen", now).put("deadline", 0L)
            val seen = o.getLong("seen")
            val viol = Discipline.check(m.side, m.lot, m.sl, seen, balance, lastLoss, mainDir, botSides, halted, st.contract)
            val desc = "${if (m.side == 1) "BUY" else "SELL"} %.2f lot @%.2f".format(m.lot, m.open)
            if (!known.has(key)) {
                if (viol.isEmpty()) TgBot.send(ctx, "👀 เห็นไม้ที่คุณเปิดเอง: $desc — ผ่านกฎ ✅ บอทจะไม่เปิดสวนไม้นี้")
                else if (strict(ctx)) {
                    o.put("deadline", now + 5 * 60_000L)
                    p.edit().putLong("sync_due", now + 5 * 60_000L + 20_000L).apply()
                    TgBot.send(ctx, "🚨 โหมดคุมเข้ม: เจอไม้ที่คุณเปิดเอง $desc\nผิดกฎ:\n" + viol.joinToString("\n") { "• $it" } +
                        "\n\nแก้ภายใน 5 นาที (ใส่ SL / ปิดเอง) — ถ้ายังผิดกฎ บอทจะปิดไม้นี้ให้ 🛑\nหายใจลึก ๆ ไม้นี้ไม่ใช่ไม้สุดท้ายของชีวิต ตลาดเปิดทุกวัน")
                } else TgBot.send(ctx, "⚠️ ไม้ที่คุณเปิดเอง $desc ผิดกฎ: " + viol.joinToString(" · "))
            } else if (o.getLong("deadline") in 1..now) {
                o.put("deadline", 0L)
                if (viol.isNotEmpty() && strict(ctx)) {
                    val res = Mt5.closeWhere(ctx, "โหมดคุมเข้ม") { it.side == m.side && kotlin.math.abs(it.lot - m.lot) < 1e-6 && kotlin.math.abs(it.open - m.open) < 0.05 }
                    TgBot.send(ctx, "🛑 ครบ 5 นาที ไม้ $desc ยังผิดกฎ (" + viol.first() + ")\n$res\nไม่เป็นไรนะครับ ปิดไม้ที่ผิดแผนได้ คือวินัยที่ดี 💪")
                } else TgBot.send(ctx, "✅ ไม้ $desc แก้แล้ว ผ่านกฎ — ขอบคุณที่ทำตามแผน")
            }
            o.put("side", m.side).put("lot", m.lot).put("profit", m.profit)
            next.put(key, o)
        }
        // hand-opened trades that are gone → journal (profit = last value seen in MT5)
        known.keys().forEach { k ->
            if (!next.has(k)) {
                val o = known.getJSONObject(k)
                val pnl = o.optDouble("profit", 0.0); val lot = o.optDouble("lot", 0.01)
                addJournal(ctx, JTrade(o.optLong("seen", now), now, o.optInt("side", 1), lot, "MANUAL", pnl, pnl / (lot * st.contract * 6.0)))
                TgBot.send(ctx, "📕 ไม้ที่คุณเปิดเองปิดแล้ว ~%+.2f USD (ค่าล่าสุดที่บอทเห็น)".format(pnl))
            }
        }
        p.edit().putString("manual_pos", next.toString()).apply()
    }

    // ------------------------------------------------------------------ watchdog
    private fun watchdog(ctx: Context, now: Long) {
        val p = prefs(ctx); val last = p.getLong("last_tick", 0)
        p.edit().putLong("last_tick", now).apply()
        if (last > 0 && now - last > 20 * 60_000L) {
            val f = java.text.SimpleDateFormat("HH:mm", java.util.Locale.US).apply { timeZone = java.util.TimeZone.getTimeZone("Asia/Bangkok") }
            TgBot.send(ctx, "⚠️ บอทหลับไป %d นาที (%s–%s) — Android หยุดแอปไว้ ช่วงนี้บอทไม่ได้เฝ้าตลาด/ข่าว\nแก้: ตั้งค่า → แบตเตอรี่ → Gold AutoTrader → ไม่จำกัด และล็อกแอปไว้ในหน้าแอปล่าสุด".format((now - last) / 60_000L, f.format(java.util.Date(last)), f.format(java.util.Date(now))))
        }
    }
    fun status(ctx: Context): String {
        val p = prefs(ctx); val now = System.currentTimeMillis()
        fun ago(t: Long) = if (t == 0L) "ยังไม่เคย" else "${(now - t) / 60_000L} นาทีที่แล้ว"
        val tr = tracked(ctx)
        return "🫀 บอททำงานล่าสุด ${ago(p.getLong("last_tick", 0))} · ซิงก์ MT5 ${ago(p.getLong("last_sync", 0))}" +
            (if (p.getInt("spread_last", 0) > 0) " · สเปรดล่าสุด ${p.getInt("spread_last", 0)} จุด" else "") +
            "\n📌 ไม้ที่บอทดูแล: " + (if (tr.isEmpty()) "ไม่มี" else tr.joinToString(" · ") { "${if (it.side == 1) "BUY" else "SELL"} %.2f SL %.2f TP %.2f%s".format(it.lot, it.sl, it.tp, if (it.be) " 🛡️บังทุนแล้ว" else "") })
    }

    // ------------------------------------------------------------------ weekly report (Saturday after 09:00)
    private fun weekly(ctx: Context, now: Long) {
        val c = Session.cal(now)
        if (c.get(Calendar.DAY_OF_WEEK) != Calendar.SATURDAY || c.get(Calendar.HOUR_OF_DAY) < 9) return
        val p = prefs(ctx); val wk = c.get(Calendar.YEAR) * 100 + c.get(Calendar.WEEK_OF_YEAR)
        if (p.getInt("weekly_sent", 0) == wk || !TgBot.ready(ctx)) return
        p.edit().putInt("weekly_sent", wk).apply()
        Thread {
            // real-data backtest every week → prune losing modules
            try { TgBot.sendOk(ctx, "🧪 Backtest ราคาจริงประจำสัปดาห์ (6000 แท่ง)\n" + Backtest.run(ctx, 6000) {}) } catch (_: Exception) {}
            try { TgBot.sendOk(ctx, NewsBot.backtest(ctx)) } catch (_: Exception) {}
            val w = Journal.week(journal(ctx), now)
            val txt = Journal.stats(w, "📊 สรุปเทรดสัปดาห์นี้") + "\n\n🧑‍🏫 บทเรียน\n" + Journal.coach(w) + "\n\n" + Forward.summary(ctx, "ULTRA")
            TgBot.sendOk(ctx, txt)
            if (AiBrain.key(ctx).isNotEmpty() && w.isNotEmpty())
                TgBot.sendOk(ctx, AiBrain.ask(ctx, "ช่วยเป็นโค้ชทบทวนการเทรดสัปดาห์นี้ของฉัน: วิเคราะห์ไม้ที่เสียมากสุด จุดแข็ง จุดอ่อน และเสนอปรับกฎ 1–3 ข้อ (เปลี่ยนทีละข้อ)\n\n$txt\n\nรายการไม้: " +
                    w.joinToString("; ") { "%s %s %.2f lot %+.2f USD (%+.1fR) เปิด %02d:00".format(it.src, if (it.side == 1) "BUY" else "SELL", it.lot, it.pnl, it.r, Session.hour(it.t0)) }))
        }.start()
    }
}
