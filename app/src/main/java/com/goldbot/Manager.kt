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
        val list = tracked(ctx)
        if (list.isEmpty() || busy) return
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
                val res = Mt5.closeAll(ctx, list.map { it.side }.toSet(), close.second.why)
                TgBot.send(ctx, "🛡️ ${close.second.why}\n$res"); syncNow(ctx)
            }
            move != null -> run(ctx) {
                val (t, a) = move
                val res = Mt5.modifySl(ctx, t.side, a.sl, a.why)
                if (res.startsWith("✅")) save(ctx, tracked(ctx).map { if (it.side == t.side) it.copy(sl = a.sl, be = true, lastMod = now) else it })
                else if (res.startsWith("ℹ️")) syncNow(ctx)
                TgBot.send(ctx, "🎯 " + res + "\nราคา ~%.2f · ไม้ %s %.2f lot".format(price, if (t.side == 1) "BUY" else "SELL", t.lot))
            }
            gone || now > p.getLong("sync_due", 0) || now - p.getLong("last_sync", 0) > 30 * 60_000L -> run(ctx) { syncNow(ctx) }
        }
    }

    private fun run(ctx: Context, task: () -> Unit) {
        busy = true
        AutoTrader.runExclusive { try { task() } catch (_: Exception) {} finally { busy = false } }
    }

    /** Read MT5 and reconcile: real balance, closed trades → journal + message, the real open price of new trades. */
    fun syncNow(ctx: Context): String {
        val p = prefs(ctx); val now = System.currentTimeMillis()
        p.edit().putLong("last_sync", now).putLong("sync_due", Long.MAX_VALUE).apply()
        val snap = Mt5.snapshot(ctx, withQuote = true)
        if (snap.error != null) return "⚠️ ซิงก์ MT5 ไม่ได้: ${snap.error}"
        snap.account?.let { AutoTrader.recordEquity(ctx, it.balance); p.edit().putFloat("mt5_equity", it.equity.toFloat()).putLong("mt5_at", now).apply() }
        snap.quote?.let { q ->
            p.edit().putInt("spread_last", q.spreadPts).apply()
            SignalService.lastBrain?.let { b -> if (now - b.lastTime < 20 * 60_000L) p.edit().putFloat("broker_off", ((q.bid + q.ask) / 2 - b.price).toFloat()).apply() }
        }
        val gold = snap.positions.filter { AutoTrader.isGold(it.symbol) }
        val list = tracked(ctx)
        val still = ArrayList<Tracked>(); val closed = ArrayList<Tracked>()
        for (t in list) {
            val m = gold.firstOrNull { it.side == t.side }
            if (m == null) closed.add(t)
            else still.add(if (m.open > 0 && kotlin.math.abs(m.open - t.entry) > 0.05 && !t.be) {
                val d = m.open - t.entry   // re-anchor to the real fill
                t.copy(entry = m.open, sl = t.sl + d, tp = t.tp + d, beAt = t.beAt + d)
            } else t)
        }
        save(ctx, still)
        // manual positions = gold positions the bot did not open → the bot must never trade against them
        val manual = gold.filter { g -> list.none { it.side == g.side } }.map { it.side }.distinct()
        p.edit().putString("manual_sides", manual.joinToString(",")).apply()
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
            val w = Journal.week(journal(ctx), now)
            val txt = Journal.stats(w, "📊 สรุปเทรดสัปดาห์นี้") + "\n\n🧑‍🏫 บทเรียน\n" + Journal.coach(w) + "\n\n" + Forward.summary(ctx, "ULTRA")
            TgBot.sendOk(ctx, txt)
            if (AiBrain.key(ctx).isNotEmpty() && w.isNotEmpty())
                TgBot.sendOk(ctx, AiBrain.ask(ctx, "ช่วยเป็นโค้ชทบทวนการเทรดสัปดาห์นี้ของฉัน: วิเคราะห์ไม้ที่เสียมากสุด จุดแข็ง จุดอ่อน และเสนอปรับกฎ 1–3 ข้อ (เปลี่ยนทีละข้อ)\n\n$txt\n\nรายการไม้: " +
                    w.joinToString("; ") { "%s %s %.2f lot %+.2f USD (%+.1fR) เปิด %02d:00".format(it.src, if (it.side == 1) "BUY" else "SELL", it.lot, it.pnl, it.r, Session.hour(it.t0)) }))
        }.start()
    }
}
