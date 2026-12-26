package com.goldbot

import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.os.BatteryManager

/**
 * Runs the walk-forward research while the user sleeps (01:00–04:00 Bangkok, at most 3 hours).
 * Adopts at most one change per night, keeps the previous values, and reverts by itself if the bot's
 * real results over the next 14 days are negative.
 */
object NightLab {
    @Volatile var running = false
    private fun prefs(ctx: Context) = ctx.getSharedPreferences("goldbot", Context.MODE_PRIVATE)
    fun lastReport(ctx: Context) = prefs(ctx).getString("lab_report", "") ?: ""

    /** Every lab run, kept (last 60), including the ones that changed nothing — so failures are remembered too. */
    private fun logRun(ctx: Context, kind: String, source: String, cs: List<Candle>, v: Lab.Verdict) {
        val p = prefs(ctx)
        val a = try { org.json.JSONArray(p.getString("lab_hist", "[]")) } catch (_: Exception) { org.json.JSONArray() }
        val top = v.tested.sortedByDescending { it.stat.r }.take(3).joinToString(" | ") { "%s %+.2fR".format(it.name, it.stat.exp) }
        a.put(org.json.JSONObject().put("t", System.currentTimeMillis()).put("k", kind).put("src", source)
            .put("days", if (cs.size > 1) (cs.last().t - cs.first().t) / 86_400_000L else 0).put("n", v.tested.size)
            .put("base", "%d ไม้ %+.2fR".format(v.base.trades, v.base.exp)).put("top", top)
            .put("pick", v.pick?.name ?: "").put("why", v.why))
        val keep = org.json.JSONArray(); for (i in maxOf(0, a.length() - 60) until a.length()) keep.put(a.get(i))
        p.edit().putString("lab_hist", keep.toString()).apply()
    }

    /** /labhistory */
    fun history(ctx: Context, last: Int = 10): String {
        val a = try { org.json.JSONArray(prefs(ctx).getString("lab_hist", "[]")) } catch (_: Exception) { org.json.JSONArray() }
        if (a.length() == 0) return "🗂️ ยังไม่มีประวัติการทดลอง — ห้องวิจัยรันคืนนี้ 01:00 หรือพิมพ์ /lab_now"
        val f = java.text.SimpleDateFormat("d MMM HH:mm", java.util.Locale("th", "TH"))
        val sb = StringBuilder("🗂️ ประวัติการทดลอง ${minOf(last, a.length())}/${a.length()} ครั้งล่าสุด\n")
        val changed = (0 until a.length()).count { a.getJSONObject(it).optString("pick").isNotEmpty() }
        sb.append("ปรับค่าไปแล้ว $changed จาก ${a.length()} ครั้ง (ที่เหลือ = ไม่มีอะไรชนะค่าเดิมจริง ซึ่งเป็นเรื่องปกติ)\n")
        for (i in a.length() - 1 downTo maxOf(0, a.length() - last)) {
            val o = a.getJSONObject(i)
            sb.append("\n${f.format(java.util.Date(o.getLong("t")))} · ${o.getString("k")} · ${o.optLong("days")} วัน · ${o.optString("src")}\n")
            sb.append("  ค่าเดิม ${o.optString("base")} · ทดสอบ ${o.optInt("n")} แบบ\n  ดีสุด: ${o.optString("top")}\n")
            sb.append(if (o.optString("pick").isNotEmpty()) "  ✅ ปรับใช้: ${o.optString("pick")}\n" else "  ➖ ${o.optString("why").take(90)}\n")
        }
        return sb.toString()
    }

    private fun battery(ctx: Context): Pair<Int, Boolean> {
        val i = ctx.registerReceiver(null, IntentFilter(Intent.ACTION_BATTERY_CHANGED)) ?: return 100 to true
        val pct = i.getIntExtra(BatteryManager.EXTRA_LEVEL, 100) * 100 / maxOf(1, i.getIntExtra(BatteryManager.EXTRA_SCALE, 100))
        return pct to (i.getIntExtra(BatteryManager.EXTRA_PLUGGED, 0) != 0)
    }

    /** Called every loop; starts tonight's run at 01:00 once. */
    fun maybeStart(ctx: Context) {
        val now = System.currentTimeMillis()
        if (running || Session.hour(now) != 1) return
        val p = prefs(ctx); val day = Session.dayKey(now)
        if (p.getInt("lab_day", 0) == day) return
        p.edit().putInt("lab_day", day).apply()
        val (pct, plugged) = battery(ctx)
        if (!plugged && pct < 40) { TgBot.send(ctx, "🌙 คืนนี้ข้ามห้องวิจัย: แบต $pct% และไม่ได้เสียบชาร์จ (กันมือถือดับตอนบอทต้องเฝ้าตลาด)"); return }
        start(ctx, 3 * 3600_000L)
    }

    /**
     * Weekend: the market is closed from Saturday ~05:00 to Monday ~05:00 (Bangkok), so the lab works in sessions
     * all weekend: each session reviews where the losses cluster, tests fixes and settings out of sample on a
     * different stretch of history, and may adopt a change (at most 2 per weekend). 20-minute rest between sessions.
     */
    fun maybeStartWeekend(ctx: Context) {
        val now = System.currentTimeMillis(); val c = Session.cal(now)
        val dow = c.get(java.util.Calendar.DAY_OF_WEEK); val h = c.get(java.util.Calendar.HOUR_OF_DAY)
        val weekend = (dow == java.util.Calendar.SATURDAY && h >= 6) || (dow == java.util.Calendar.SUNDAY && h < 23)
        val p = prefs(ctx); val wk = weekKey(now)
        if (dow == java.util.Calendar.SUNDAY && h >= 21 && p.getInt("wk_summary", 0) != wk) {
            p.edit().putInt("wk_summary", wk).apply()
            TgBot.send(ctx, "🗓️ สรุปห้องวิจัยสุดสัปดาห์: ทดสอบ ${p.getInt("wk_sessions_$wk", 0)} รอบ · ปรับใช้ ${p.getInt("wk_changes_$wk", 0)} ค่า\n" +
                (p.getString("wk_log_$wk", "") ?: "").ifEmpty { "ไม่มีการเปลี่ยนแปลง" } + "\n\nพรุ่งนี้ตลาดเปิด บอทกลับไปเทรดด้วยค่าล่าสุด (ย้อนกลับเองได้ถ้าผลจริง 14 วันแย่ลง)")
        }
        if (!weekend || running || now - p.getLong("lab_end", 0) < 20 * 60_000L) return
        val (pct, plugged) = battery(ctx)
        if (!plugged && pct < 50) {
            if (p.getInt("wk_batt_warn", 0) != wk) { p.edit().putInt("wk_batt_warn", wk).apply(); TgBot.send(ctx, "🔋 ห้องวิจัยสุดสัปดาห์พักไว้ก่อน: แบต $pct% — เสียบชาร์จแล้วบอทจะทดสอบต่อเอง") }
            return
        }
        start(ctx, 2 * 3600_000L, weekend = true)
    }
    private fun weekKey(t: Long): Int { val c = Session.cal(t); return c.get(java.util.Calendar.YEAR) * 100 + c.get(java.util.Calendar.WEEK_OF_YEAR) }

    fun start(ctx: Context, budgetMs: Long, weekend: Boolean = false) {
        if (running) return
        running = true
        Thread {
            try { if (weekend) runWeekend(ctx.applicationContext, budgetMs) else run(ctx.applicationContext, budgetMs) } catch (e: Exception) { TgBot.send(ctx, "🌙 ห้องวิจัยสะดุด: ${e.javaClass.simpleName}") } finally { running = false; prefs(ctx).edit().putLong("lab_end", System.currentTimeMillis()).apply() }
        }.apply { priority = Thread.MIN_PRIORITY }.start()
    }

    fun sweepTest(ctx: Context): String {
        val st = Store(ctx)
        val d = RealGold.load(ctx, st.interval, 20_000)
        if (d.cs.size < 3000) return "โหลดราคาย้อนหลังไม่พอ (${d.cs.size} แท่ง)"
        val days = (d.cs.last().t - d.cs.first().t) / 86_400_000L
        val base = st.cfg().copy(news = emptyList(), compound = false)
        return "🧪 เทียบท่า Sweep · ข้อมูล $days วัน · ${d.source}\n" + Lab.compareSweep(d.cs, d.c1, d.c2, d.eur, base) +
            "\nเครื่องมือนี้แค่รายงาน ไม่ได้เปลี่ยนค่า ห้องวิจัยจะเปิดใช้เองเมื่อผ่านเกณฑ์"
    }

    private fun run(ctx: Context, budgetMs: Long) {
        val t0 = System.currentTimeMillis(); val deadline = t0 + budgetMs
        val st = Store(ctx); val p = prefs(ctx)
        revertCheck(ctx)
        val tf = st.interval
        val d = RealGold.load(ctx, tf, 20_000); val cs = d.cs
        if (cs.size < 3000) { TgBot.send(ctx, "🌙 ห้องวิจัย: โหลดราคาย้อนหลังไม่พอ (${cs.size} แท่ง)"); return }
        val base = st.cfg().copy(news = emptyList(), compound = false)
        val v = Lab.search(cs, d.c1, d.c2, d.eur, base, deadline)
        var rep = Lab.report(v, (System.currentTimeMillis() - t0) / 60_000L) + "\n📊 ข้อมูล: ${d.source}"
        v.pick?.let { pick ->
            val cand = Lab.candidates(base).first { it.name == pick.name }.apply(base)
            p.edit().putString("tune_prev", st.tunedJson()).putLong("tune_at", System.currentTimeMillis()).putString("tune_name", pick.name).apply()
            st.applyTuned(cand)
        }
        logRun(ctx, "กลางคืน", d.source, cs, v)
        if (System.currentTimeMillis() < deadline - 20 * 60_000L && System.currentTimeMillis() - p.getLong("nb_lab_at", 0) > 3 * 86_400_000L) {
            try { rep += "\n\n" + NewsBot.backtest(ctx); p.edit().putLong("nb_lab_at", System.currentTimeMillis()).apply() } catch (_: Exception) {}
        }
        p.edit().putString("lab_report", rep).apply()
        TgBot.sendOk(ctx, rep)
    }

    private fun runWeekend(ctx: Context, budgetMs: Long) {
        val t0 = System.currentTimeMillis(); val deadline = t0 + budgetMs
        val st = Store(ctx); val p = prefs(ctx); val wk = weekKey(t0)
        val k = p.getInt("wk_sessions_$wk", 0); p.edit().putInt("wk_sessions_$wk", k + 1).apply()
        val bars = listOf(20_000, 40_000, 60_000)[k % 3]          // each session looks at a different stretch of history
        val tf = st.interval
        val d = RealGold.load(ctx, tf, bars); val cs = d.cs; val c1 = d.c1; val c2 = d.c2; val eur = d.eur
        if (cs.size < 3000) return
        val span = cs.last().t - cs.first().t
        val base = st.cfg().copy(news = emptyList(), compound = false)
        // 1) review: where did the current setting lose money?
        // look for mistakes only in the early part of the history (before the first test fold), so the fixes are
        // judged on data they were not built from
        val full = Brain(Lab.research(base)).run(cs.subList(0, (cs.size * Lab.FOLDS.first() * Lab.HOLDOUT).toInt()), c1, c2, eur)
        val (mistakes, fixes) = Lab.mine(Lab.trades(full))
        // 2) test fixes + settings out of sample
        val v = Lab.search(cs, c1, c2, eur, base, deadline, extra = fixes)
        val days = span / 86_400_000L
        var rep = "🧪 ห้องวิจัยสุดสัปดาห์ รอบที่ ${k + 1} (ข้อมูล $days วัน · ${d.source})\n🔍 ทบทวนจุดผิดพลาด:\n$mistakes\n" + Lab.report(v, (System.currentTimeMillis() - t0) / 60_000L)
        // 3) adopt (max 2 changes per weekend)
        val changes = p.getInt("wk_changes_$wk", 0)
        v.pick?.let { pick ->
            if (changes >= 2) { rep += "\n(สุดสัปดาห์นี้ปรับครบ 2 ค่าแล้ว — เก็บผลไว้ ไม่ปรับเพิ่ม)"; return@let }
            val cand = Lab.candidates(base, fixes).first { it.name == pick.name }.apply(base)
            if (p.getLong("tune_at", 0) == 0L) p.edit().putString("tune_prev", st.tunedJson()).putString("tune_name", pick.name).apply()
            p.edit().putLong("tune_at", System.currentTimeMillis()).putInt("wk_changes_$wk", changes + 1)
                .putString("wk_log_$wk", (p.getString("wk_log_$wk", "") ?: "") + "• ${pick.name} (%+.2fR/ไม้ นอกตัวอย่าง)\n".format(pick.stat.exp)).apply()
            st.applyTuned(cand)
        }
        logRun(ctx, "สุดสัปดาห์ #${k + 1}", d.source, cs, v)
        if (k == 0) try { rep += "\n\n" + NewsBot.backtest(ctx) } catch (_: Exception) {}
        p.edit().putString("lab_report", rep).apply()
        TgBot.sendOk(ctx, rep)
    }

    /** 14 days after a change: if the bot's real trades since then lost money, go back to the previous values. */
    private fun revertCheck(ctx: Context) {
        val p = prefs(ctx); val at = p.getLong("tune_at", 0); if (at == 0L) return
        if (System.currentTimeMillis() - at < 14 * 86_400_000L) return
        val since = Manager.journal(ctx).filter { it.src != "MANUAL" && it.t1 >= at }
        val name = p.getString("tune_name", "") ?: ""
        if (since.size >= 8 && since.sumOf { it.pnl } < 0) {
            Store(ctx).restoreTuned(p.getString("tune_prev", "{}") ?: "{}")
            TgBot.send(ctx, "↩️ ห้องวิจัย: ผลจริง 14 วันหลังปรับ \"$name\" ขาดทุน (%d ไม้ %+.2f USD) — ย้อนกลับเป็นค่าเดิมแล้ว".format(since.size, since.sumOf { it.pnl }))
        } else TgBot.send(ctx, "✅ ห้องวิจัย: ค่า \"$name\" ผ่านช่วงทดลอง 14 วัน (%d ไม้ %+.2f USD) — ใช้ต่อถาวร".format(since.size, since.sumOf { it.pnl }))
        p.edit().putLong("tune_at", 0).apply()
    }
}
