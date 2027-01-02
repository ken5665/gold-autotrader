package com.goldbot

import android.content.Context
import org.json.JSONArray
import org.json.JSONObject
import java.util.Calendar
import java.util.concurrent.Executors
import kotlin.math.abs

/**
 * Plan mode: keeps the one game plan, asks before every bot order (Telegram buttons), says why when it may not enter,
 * and logs every plan — entered or not — with its paper result.
 */
object PlanDesk {
    private const val EXPIRE = 10 * 60_000L
    private val pool = Executors.newSingleThreadExecutor()

    private fun prefs(ctx: Context) = ctx.getSharedPreferences("goldbot", Context.MODE_PRIVATE)
    fun on(ctx: Context) = prefs(ctx).getBoolean("plan_mode", true)
    fun setOn(ctx: Context, v: Boolean) = prefs(ctx).edit().putBoolean("plan_mode", v).apply()
    private fun off(ctx: Context) = prefs(ctx).getFloat("broker_off", 0f).toDouble()
    fun h1() = Market.candles("1h", 700).filter { Story.goldOpen(it.t) }
    fun m15() = Market.candles("15m", 500).filter { Story.goldOpen(it.t) }

    // ---------------------------------------------------------------- storage
    private fun arr(ctx: Context, key: String) = try { JSONArray(prefs(ctx).getString(key, "[]")) } catch (_: Exception) { JSONArray() }

    @Synchronized private fun records(ctx: Context): MutableList<PlanRec> {
        val a = arr(ctx, "plan_log")
        return (0 until a.length()).map { a.getJSONObject(it) }.map {
            PlanRec(it.getInt("id"), it.getLong("t"), it.getInt("side"), it.getDouble("entry"), it.getDouble("sl"), it.getDouble("tp"),
                it.getString("src"), it.getString("d"), it.optString("why"), if (it.has("r")) it.getDouble("r") else null)
        }.toMutableList()
    }

    @Synchronized private fun save(ctx: Context, l: List<PlanRec>) {
        val a = JSONArray()
        for (p in l.takeLast(400)) a.put(JSONObject().put("id", p.id).put("t", p.t).put("side", p.side).put("entry", p.entry)
            .put("sl", p.sl).put("tp", p.tp).put("src", p.src).put("d", p.decision).put("why", p.reason).apply { p.r?.let { put("r", it) } })
        prefs(ctx).edit().putString("plan_log", a.toString()).apply()
    }

    @Synchronized private fun add(ctx: Context, side: Int, entry: Double, sl: Double, tp: Double, src: String, d: String, why: String = ""): Int {
        val id = prefs(ctx).getInt("plan_seq", 0) + 1
        prefs(ctx).edit().putInt("plan_seq", id).apply()
        save(ctx, records(ctx) + PlanRec(id, System.currentTimeMillis(), side, entry, sl, tp, src, d, why))
        return id
    }

    /** Changes one record's decision, only when it is still in [from] (so a card is answered once). */
    @Synchronized private fun decide(ctx: Context, id: Int, from: String, d: String, why: String = ""): PlanRec? {
        val l = records(ctx); val i = l.indexOfFirst { it.id == id && it.decision == from }
        if (i < 0) return null
        l[i] = l[i].copy(decision = d, reason = why); save(ctx, l); return l[i]
    }

    fun opened(ctx: Context, id: Int) { decide(ctx, id, "approved", "opened") }

    // ---------------------------------------------------------------- the veto
    private fun veto(ctx: Context, r: TradeReq, checks: List<Check>): List<String> {
        val named = listOf("💰", "🛡️", "🔢")          // already said by the rules
        return guard(ctx, abs(r.entry - r.sl), r.sizeMult) + checks.filter { !it.ok && it.hard && named.none { p -> it.name.startsWith(p) } }.map { it.name }
    }

    /** The fixed rules alone, for an order with this stop distance. */
    fun guard(ctx: Context, slDist: Double, sizeMult: Double = 1.0): List<String> {
        val st = Store(ctx); val now = System.currentTimeMillis()
        val news = when {
            now - prefs(ctx).getLong("news_at3", 0) > 24 * 3600_000L -> "ไม่มีข้อมูลปฏิทินข่าวล่าสุด"
            RiskRules.inNewsWindow(now, News.times(ctx) + st.newsTimes(), st.newsBefore, st.newsAfter) -> "อยู่ในช่วงข่าวแรง (ก่อน ${st.newsBefore} / หลัง ${st.newsAfter} นาที)"
            else -> null
        }
        return RiskRules.veto(RiskRules.In(AutoTrader.isDemo(ctx), Session.open(now), news, AutoTrader.breaker(ctx, st.balance),
            AutoTrader.tradesToday(ctx), false, AutoTrader.lotFor(ctx, slDist, sizeMult).second))
    }

    // ---------------------------------------------------------------- ask before every order
    /** A signal from any part of the bot: show a card with buttons, or say why it may not be entered. */
    fun ask(ctx: Context, r: TradeReq, note: String = "") {
        val app = ctx.applicationContext
        pool.execute {
            try {
                // the card's numbers are the order's numbers: fix SL/TP now, in the candle source's price scale
                val (slD, tpD) = if (r.confirmed) abs(r.entry - r.sl) to abs(r.tp - r.entry)
                    else AutoTrader.planStops(abs(r.entry - r.sl), abs(r.tp - r.entry)).let { it.first to it.second }
                val entry = if (r.paxgPrices) r.entry else r.entry - off(app)
                card(app, TradeReq(r.side, entry, entry - r.side * slD, entry + r.side * tpD, r.source, true,
                    sizeMult = r.sizeMult, confirmed = true), note, null)
            } catch (e: Exception) { TgBot.send(app, "❌ ไม่เข้า: ตรวจออเดอร์ไม่สำเร็จ (${e.javaClass.simpleName})") }
        }
    }

    /** [png] = zone picture for plan cards. */
    private fun card(ctx: Context, r: TradeReq, note: String, png: ByteArray?) {
        val off = off(ctx); val up = r.side > 0
        fun px(v: Double) = Story.px(v + off)
        val checks = try { AutoTrader.preChecks(ctx, r) } catch (e: Exception) { listOf(Check("เช็คลิสต์ทำงานผิดพลาด", false, true, "")) }
        val bad = veto(ctx, r, checks)
        val head = "${if (up) "🟢 BUY" else "🔴 SELL"} ทอง · ${r.source}"
        if (bad.isNotEmpty()) {
            add(ctx, r.side, r.entry, r.sl, r.tp, r.source, "blocked", bad.joinToString(" · "))
            val key = "${r.side}|${bad.joinToString()}"; val now = System.currentTimeMillis()
            if (key == prefs(ctx).getString("block_key", "") && now - prefs(ctx).getLong("block_at", 0) < 3600_000L) return
            prefs(ctx).edit().putString("block_key", key).putLong("block_at", now).apply()
            TgBot.send(ctx, "❌ ไม่เข้า $head\n" + bad.joinToString("\n") { "• $it" })
            return
        }
        val st = Store(ctx); val slD = abs(r.entry - r.sl); val tpD = abs(r.tp - r.entry)
        val lot = AutoTrader.lotFor(ctx, slD, r.sizeMult).first
        val id = add(ctx, r.side, r.entry, r.sl, r.tp, r.source, "asked")
        val soft = checks.filter { !it.ok && !it.hard }.take(2).joinToString("") { "\n⚠️ ${it.name}" }
        val text = "❓ #$id $head\nเข้า ~${px(r.entry)} · SL ${px(r.sl)} · TP ${px(r.tp)}\n" +
            "lot %.2f · เสียสูงสุด $%.2f · ได้ $%.2f".format(lot, slD * lot * st.contract, tpD * lot * st.contract) +
            (if (r.source == "PLAN") "\n" + Planner.TESTED else "") + soft + (if (note.isNotEmpty()) "\nหมายเหตุ: $note" else "") +
            (if (off == 0.0) "\n⚠️ ราคายังไม่ปรับให้ตรง MT5 (/price)" else "") + "\nตอบใน 10 นาที ไม่ตอบ = ไม่เข้า"
        prefs(ctx).edit().putString("plan_ask_$id", JSONObject().put("size", r.sizeMult).put("src", r.source).toString()).apply()
        if (png != null) TgBot.sendPhoto(ctx, png, "กรอบของแผน #$id")
        if (!TgBot.sendButtons(ctx, text, "✅ เข้า" to "ok:$id", "❌ ไม่เข้า" to "no:$id")) decide(ctx, id, "asked", "expired", "ส่ง Telegram ไม่สำเร็จ")
        else MeetDesk.after(ctx, "ประชุมการ์ด #$id", Ask(r.side, r.entry, r.sl, r.tp, r.source))
    }

    /** A button press or /ok, /no. */
    fun answer(ctx: Context, id: Int, yes: Boolean) {
        val app = ctx.applicationContext
        pool.execute {
            try {
                val rec = records(app).firstOrNull { it.id == id && it.decision == "asked" }
                    ?: return@execute TgBot.send(app, "การ์ด #$id ตอบไปแล้วหรือหมดอายุ")
                if (!yes) { decide(app, id, "asked", "rejected"); return@execute TgBot.send(app, "👌 #$id ไม่เข้า — บันทึกไว้แล้ว") }
                fun stop(why: String, d: String) { decide(app, id, "asked", d, why); TgBot.send(app, "❌ ไม่เข้า #$id: $why") }
                if (System.currentTimeMillis() - rec.t > EXPIRE) return@execute stop("เกิน 10 นาทีแล้ว", "expired")
                val price = Market.price() ?: return@execute stop("อ่านราคาปัจจุบันไม่ได้", "blocked")
                if (abs(price - rec.entry) > 0.2 * abs(rec.entry - rec.sl)) return@execute stop("ราคาวิ่งห่างจากการ์ดเกินไป ตัวเลขใช้ไม่ได้แล้ว", "expired")
                val extra = JSONObject(prefs(app).getString("plan_ask_$id", "{}")!!)
                val r = TradeReq(rec.side, rec.entry, rec.sl, rec.tp, rec.src, true, approved = true, confirmed = true,
                    planId = id, sizeMult = extra.optDouble("size", 1.0))
                val bad = veto(app, r, AutoTrader.preChecks(app, r))
                if (bad.isNotEmpty()) return@execute stop(bad.joinToString(" · "), "blocked")
                if (decide(app, id, "asked", "approved") == null) return@execute
                TgBot.send(app, "👌 #$id กำลังส่งเข้า MT5 (เดโม)…")
                AutoTrader.request(app, r)
            } catch (e: Exception) { TgBot.send(app, "❌ ไม่เข้า #$id: ${e.javaClass.simpleName}") }
        }
    }

    // ---------------------------------------------------------------- the game plan
    private fun load(ctx: Context): GamePlan? {
        val s = prefs(ctx).getString("game_plan", "") ?: ""
        if (s.isEmpty()) return null
        return try {
            val o = JSONObject(s)
            GamePlan(o.getInt("side"), SDZone("1h", o.getInt("side") > 0, o.getDouble("lo"), o.getDouble("hi"), o.getLong("zt"), 0.0, 0),
                o.getDouble("entry"), o.getDouble("sl"), o.getDouble("tp"), o.getLong("born"), PlanState.valueOf(o.getString("state")), o.optString("why"))
                .also { it.atr = o.getDouble("atr") }
        } catch (_: Exception) { null }
    }

    private fun store(ctx: Context, p: GamePlan?) = prefs(ctx).edit().putString("game_plan", if (p == null) "" else JSONObject()
        .put("side", p.side).put("lo", p.zone.lo).put("hi", p.zone.hi).put("zt", p.zone.t).put("entry", p.entry).put("sl", p.sl)
        .put("tp", p.tp).put("born", p.born).put("state", p.state.name).put("why", p.why).put("atr", p.atr).toString()).apply()

    private fun used(ctx: Context) = (prefs(ctx).getString("used_zones", "") ?: "").split(",").mapNotNull { it.toLongOrNull() }

    /** A picture that cannot be drawn must never stop the plan: the text goes out without it. */
    private fun picture(ctx: Context, cs: List<Candle>, p: GamePlan) = try { PlanChart.png(cs.takeLast(400), p, off(ctx)) } catch (_: Throwable) { null }

    /** Nearest liquidity above and below, for the /plan text. Display only. */
    private fun liquidity(ctx: Context, cs: List<Candle>) = try {
        "\n\n" + PlanMarks.text(PlanMarks.liquidity(Liquidity.build(cs.takeLast(400)), cs.last().c), cs.last().c, off(ctx))
    } catch (_: Exception) { "" }

    private fun say(ctx: Context, cs: List<Candle>, p: GamePlan, text: String) {
        val png = picture(ctx, cs, p)
        if (png == null || !TgBot.sendPhoto(ctx, png, text)) TgBot.send(ctx, text)
    }

    /** The running plan, or what a new plan would be (or why there is none). */
    fun current(ctx: Context, h: List<Candle>, m: List<Candle>): Pair<GamePlan?, Draft> {
        val p = if (on(ctx)) load(ctx) else null
        return p to if (p != null) Draft(null, "") else Planner.draft(h, m, used(ctx).toSet())
    }

    fun since(ctx: Context, t: Long) = records(ctx).filter { it.t >= t }

    /** /plan */
    fun show(ctx: Context) {
        val cs = h1(); val p = load(ctx)
        if (p != null) return say(ctx, cs, p, "🗺️ แผนตอนนี้ (${if (p.state == PlanState.INSIDE) "ราคาอยู่ในโซน" else "รอราคาเข้าโซน"})\n" + Planner.text(p, off(ctx)) + liquidity(ctx, cs))
        val d = Planner.draft(cs, m15(), used(ctx).toSet())
        TgBot.send(ctx, "⏳ ยังไม่มีแผน รอก่อน\n" + d.why.ifEmpty { "รอแท่ง H1 ปิดเพื่อยืนยันแผน" } + liquidity(ctx, cs))
    }

    /** Called every minute by the service loop; works once per closed H1 candle, during trading hours. */
    fun tick(ctx: Context) {
        val app = ctx.applicationContext
        if (!on(app) || !TgBot.ready(app)) return
        pool.execute { try { run(app) } catch (_: Exception) {} }
    }

    private fun run(ctx: Context) {
        val now = System.currentTimeMillis()
        for (r in records(ctx)) if (r.decision == "asked" && now - r.t > EXPIRE) decide(ctx, r.id, "asked", "expired", "ไม่ได้ตอบ")
        val hour = now / 3600_000L
        if (now % 3600_000L < 20_000L || prefs(ctx).getLong("plan_hour", 0) == hour) return
        val cs = h1(); val m = m15()
        if (cs.size < 100 || now - cs.last().ct > 10 * 60_000L) return     // the newest candle is not published yet
        prefs(ctx).edit().putLong("plan_hour", hour).apply()
        settle(ctx, m)
        weekly(ctx)
        val old = load(ctx)
        if (old == null) {
            if (!Session.open(now)) return
            val p = Planner.draft(cs, m, used(ctx).toSet()).plan ?: return
            store(ctx, p)
            say(ctx, cs, p, "🗺️ แผนใหม่\n" + Planner.text(p, off(ctx)))
            return MeetDesk.after(ctx, "ประชุมแผนใหม่", null)
        }
        val p = Planner.step(old, cs)
        fun drop() { prefs(ctx).edit().putString("used_zones", (used(ctx) + p.zone.t).takeLast(30).joinToString(",")).apply(); store(ctx, null) }
        when (p.state) {
            PlanState.CANCELLED -> { drop(); add(ctx, p.side, 0.0, 0.0, 0.0, "PLAN", "cancelled", p.why); say(ctx, cs, p, "🚫 ยกเลิกแผน: ${p.why}") }
            PlanState.READY -> {
                drop()
                card(ctx, TradeReq(p.side, p.entry, p.sl, p.tp, "PLAN", true, confirmed = true), "เงื่อนไขครบ", picture(ctx, cs, p))
            }
            else -> {
                store(ctx, p)
                if (p.state == PlanState.INSIDE && old.state == PlanState.WAIT) say(ctx, cs, p, "👀 ราคาเข้าโซนแล้ว รอแท่งยืนยัน\n" + Planner.text(p, off(ctx)))
            }
        }
    }

    // ---------------------------------------------------------------- paper results and the weekly summary
    private fun settle(ctx: Context, m: List<Candle>) {
        val cost = Store(ctx).cost
        val l = records(ctx)
        var changed = false
        for (i in l.indices) {
            val r = l[i]
            if (r.r != null || r.entry <= 0 || m.isEmpty() || m.first().t > r.t + 900_000L) continue
            val v = Paper.outcome(r.side, r.entry, r.sl, r.tp, m.filter { it.t >= r.t }, cost) ?: continue
            l[i] = r.copy(r = v); changed = true
        }
        if (changed) synchronized(this) {
            // keep decisions made while the results were being worked out
            val done = l.associateBy { it.id }
            save(ctx, records(ctx).map { it.copy(r = done[it.id]?.r ?: it.r) })
        }
    }

    fun week(ctx: Context): String {
        try { settle(ctx, m15()) } catch (_: Exception) {}
        val since = System.currentTimeMillis() - 7 * 86_400_000L
        return Paper.summary(records(ctx).filter { it.t >= since }, "🗓️ สรุปแผน 7 วัน") +
            "\n\n" + Journal.stats(Journal.week(Manager.journal(ctx), System.currentTimeMillis()), "💼 ไม้จริงใน MT5 (เดโม)")
    }

    /** Monday after 08:00, once. */
    private fun weekly(ctx: Context) {
        val c = Calendar.getInstance()
        val key = c.get(Calendar.YEAR) * 100 + c.get(Calendar.WEEK_OF_YEAR)
        if (c.get(Calendar.DAY_OF_WEEK) != Calendar.MONDAY || !Session.open(c.timeInMillis) || prefs(ctx).getInt("week_sent", 0) == key) return
        prefs(ctx).edit().putInt("week_sent", key).apply()
        TgBot.send(ctx, week(ctx))
    }
}
