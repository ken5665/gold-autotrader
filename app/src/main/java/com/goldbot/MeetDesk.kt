package com.goldbot

import android.content.Context
import org.json.JSONArray
import org.json.JSONObject
import java.util.concurrent.Executors

/** Runs the bots' meetings: /meet, with a new plan or order card, and every evening. Talks only; it has no way to place an order. */
object MeetDesk {
    private val pool = Executors.newSingleThreadExecutor()
    private val SLOTS = listOf(8, 12, 16, 20)        // opinions are noted at fixed hours, so calling /meet often cannot bend the scores

    private fun prefs(ctx: Context) = ctx.getSharedPreferences("goldbot", Context.MODE_PRIVATE)
    fun on(ctx: Context) = prefs(ctx).getBoolean("meet_on", true)
    fun setOn(ctx: Context, v: Boolean) = prefs(ctx).edit().putBoolean("meet_on", v).apply()

    private fun notes(ctx: Context): List<Note> = try {
        val a = JSONArray(prefs(ctx).getString("meet_notes", "[]"))
        (0 until a.length()).map { a.getJSONObject(it) }.map {
            Note(it.getLong("t"), Bot.valueOf(it.getString("b")), it.getInt("s"), it.getDouble("p"), it.getDouble("a"), if (it.has("r")) it.getDouble("r") else null) }
    } catch (_: Exception) { emptyList() }

    private fun save(ctx: Context, l: List<Note>) {
        val a = JSONArray()
        for (n in l.takeLast(600)) a.put(JSONObject().put("t", n.t).put("b", n.bot.name).put("s", n.side).put("p", n.price).put("a", n.atr).apply { n.r?.let { put("r", it) } })
        prefs(ctx).edit().putString("meet_notes", a.toString()).apply()
    }

    private fun records(ctx: Context) = notes(ctx).let { l -> Bot.values().associateWith { b -> Crew.record(l.filter { it.bot == b }.mapNotNull { it.r }) } }

    private fun news(ctx: Context, now: Long): String {
        if (now - prefs(ctx).getLong("news_at3", 0) > 24 * 3600_000L) return "ไม่มีข้อมูลปฏิทินข่าวล่าสุด"
        val e = News.events(ctx).filter { it.t > now }.minByOrNull { it.t } ?: return "ไม่มีข่าวแรงเหลือในปฏิทินสัปดาห์นี้"
        val min = (e.t - now) / 60_000L
        return "${e.title} อีก " + if (min < 120) "$min นาที" else if (min < 2880) "${min / 60} ชม." else "${min / 1440} วัน"
    }

    private fun gather(ctx: Context, ask: Ask?): MeetIn? {
        val now = System.currentTimeMillis()
        val h = PlanDesk.h1(); val m = PlanDesk.m15()
        if (h.size < 100 || m.size < 100) return null
        val day = try { DayLevels.view(DayLevels.bars(Market.candles("30m", 700))) } catch (_: Exception) { null }
        val (plan, draft) = PlanDesk.current(ctx, h, m)
        val p = plan ?: draft.plan
        val dist = kotlin.math.abs(if (ask != null) ask.entry - ask.sl else if (p != null) p.entry - p.sl else Planner.MIN_SL)
        return MeetIn(now, h.takeLast(400), m.takeLast(400), day, prefs(ctx).getFloat("broker_off", 0f).toDouble(), plan, draft, ask,
            news(ctx, now), (if (Story.goldOpen(now)) emptyList() else listOf("ตลาดทองปิด")) + PlanDesk.guard(ctx, dist), records(ctx))
    }

    /** /meet */
    fun call(ctx: Context) {
        val x = try { gather(ctx, null) } catch (_: Exception) { null }
        TgBot.send(ctx, if (x == null) "🏛️ ประชุมไม่ได้: โหลดราคาไม่ครบ\n${Meeting.FOOT}" else Meeting.text(x))
    }

    /** Right after a new plan or an order card went out. Never holds the card up. */
    fun after(ctx: Context, title: String, ask: Ask?) {
        val app = ctx.applicationContext
        if (!on(app)) return
        pool.execute { try { gather(app, ask)?.let { TgBot.send(app, Meeting.text(it, title)) } } catch (_: Exception) {} }
    }

    /** Called every minute by the service loop. */
    fun tick(ctx: Context) {
        val app = ctx.applicationContext; val now = System.currentTimeMillis()
        if (!Session.open(now) || !Story.goldOpen(now)) return
        val day = Session.dayKey(now); val hour = Session.hour(now); val p = prefs(app)
        val slot = day * 100L + hour
        val late = hour == 23 && Session.cal(now).get(java.util.Calendar.MINUTE) >= 30 && p.getInt("meet_night", 0) != day
        if (hour in SLOTS && p.getLong("meet_slot", 0) != slot && now % 3600_000L in 20_000L..600_000L) pool.execute { try { note(app, slot) } catch (_: Exception) {} }
        if (late && on(app) && TgBot.ready(app)) pool.execute { try { night(app, day) } catch (_: Exception) {} }
    }

    private fun note(ctx: Context, slot: Long) {
        if (prefs(ctx).getLong("meet_slot", 0) == slot) return
        val x = gather(ctx, null) ?: return
        if (x.now - x.h1.last().ct > 10 * 60_000L) return                 // not the candle of this hour
        val last = x.h1.last(); val atr = ZoneScan.atr(x.h1)
        save(ctx, settle(ctx, x.m15) + Meeting.voices(x).filter { it.side != 0 }.map { Note(last.ct, it.bot, it.side, last.c, atr) })
        prefs(ctx).edit().putLong("meet_slot", slot).apply()
    }

    private fun settle(ctx: Context, m: List<Candle>): List<Note> {
        val cost = Store(ctx).cost
        return notes(ctx).map { n -> if (n.r != null || m.isEmpty() || m.first().t > n.t) n else n.copy(r = Crew.result(n, m, cost)) }
    }

    private fun night(ctx: Context, day: Int) {
        if (prefs(ctx).getInt("meet_night", 0) == day) return
        save(ctx, settle(ctx, PlanDesk.m15()))
        val x = gather(ctx, null) ?: return
        val from = x.now - 86_400_000L
        val text = Meeting.review(x, notes(ctx).filter { it.t + Crew.HOLD > from }, PlanDesk.since(ctx, from))
        if (TgBot.sendOk(ctx, text)) prefs(ctx).edit().putInt("meet_night", day).apply()
    }
}
