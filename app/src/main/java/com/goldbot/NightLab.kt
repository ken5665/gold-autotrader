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

    fun start(ctx: Context, budgetMs: Long) {
        if (running) return
        running = true
        Thread {
            try { run(ctx.applicationContext, budgetMs) } catch (e: Exception) { TgBot.send(ctx, "🌙 ห้องวิจัยสะดุด: ${e.javaClass.simpleName}") } finally { running = false }
        }.apply { priority = Thread.MIN_PRIORITY }.start()
    }

    private fun run(ctx: Context, budgetMs: Long) {
        val t0 = System.currentTimeMillis(); val deadline = t0 + budgetMs
        val st = Store(ctx); val p = prefs(ctx)
        revertCheck(ctx)
        val tf = st.interval; val (h1, h2) = Market.higher(tf)
        val cs = Market.history(tf, 20_000)
        if (cs.size < 3000) { TgBot.send(ctx, "🌙 ห้องวิจัย: โหลดราคาย้อนหลังไม่พอ (${cs.size} แท่ง)"); return }
        val span = cs.last().t - cs.first().t
        fun ms(t: String) = when (t) { "5m" -> 300_000L; "15m" -> 900_000L; "30m" -> 1_800_000L; "1h" -> 3_600_000L; "4h" -> 14_400_000L; else -> 86_400_000L }
        val c1 = Market.history(h1, (span / ms(h1)).toInt() + 200)
        val c2 = Market.history(h2, (span / ms(h2)).toInt() + 200)
        val eur = try { Market.history(tf, cs.size, "EURUSDT") } catch (_: Exception) { null }
        val base = st.cfg().copy(news = emptyList(), compound = false)
        val v = Lab.search(cs, c1, c2, eur, base, deadline)
        var rep = Lab.report(v, (System.currentTimeMillis() - t0) / 60_000L)
        v.pick?.let { pick ->
            val cand = Lab.candidates(base).first { it.name == pick.name }.apply(base)
            p.edit().putString("tune_prev", st.tunedJson()).putLong("tune_at", System.currentTimeMillis()).putString("tune_name", pick.name).apply()
            st.applyTuned(cand)
        }
        if (System.currentTimeMillis() < deadline - 20 * 60_000L && System.currentTimeMillis() - p.getLong("nb_lab_at", 0) > 3 * 86_400_000L) {
            try { rep += "\n\n" + NewsBot.backtest(ctx); p.edit().putLong("nb_lab_at", System.currentTimeMillis()).apply() } catch (_: Exception) {}
        }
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
