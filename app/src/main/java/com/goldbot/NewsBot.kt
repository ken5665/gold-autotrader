package com.goldbot

import android.content.Context

/**
 * News-trading bot: backtests the two post-release strategies on real 5-minute gold history,
 * and trades live only the ones that passed (win ≥ 70 %, positive average R after costs, ≥ 20 trades).
 */
object NewsBot {
    private fun prefs(ctx: Context) = ctx.getSharedPreferences("goldbot", Context.MODE_PRIVATE)
    fun on(ctx: Context) = prefs(ctx).getBoolean("newsbot_on", true)
    fun setOn(ctx: Context, v: Boolean) = prefs(ctx).edit().putBoolean("newsbot_on", v).apply()
    fun passed(ctx: Context): Set<String> = (prefs(ctx).getString("newsbot_ok", "") ?: "").split(",").filter { it.isNotBlank() }.toSet()
    fun lastReport(ctx: Context) = prefs(ctx).getString("newsbot_report", "ยังไม่เคย Backtest เทรดข่าว — พิมพ์ /newsbt") ?: ""

    /** About 8 months of 5-minute bars (≈70 requests to the price feed). Blocking. */
    fun backtest(ctx: Context, bars: Int = 70_000): String {
        val d = RealGold.load(ctx, "5m", bars, withHigher = false); val cs = d.cs
        if (cs.size < 5000) return "📰 โหลดราคาย้อนหลังไม่พอ (${cs.size} แท่ง) ลองใหม่อีกครั้ง"
        val (_, stats) = NewsLab.run(cs)
        val days = (cs.last().t - cs.first().t) / 86_400_000.0
        val rep = NewsLab.report(stats, NewsLab.events(cs).size, days) + "\n📊 ข้อมูล: ${d.source}"
        prefs(ctx).edit().putString("newsbot_ok", stats.filter { it.passed }.joinToString(",") { it.name }).putString("newsbot_report", rep).apply()
        return rep
    }

    /** Called every loop near releases: FADE at +5 min, CONT at +15 min, once each. */
    fun check(ctx: Context, releases: List<Long>, sent: MutableList<String>) {
        if (!on(ctx)) return
        val ok = passed(ctx); if (ok.isEmpty()) return
        val now = System.currentTimeMillis()
        for (t in releases) {
            val barT = t / 300_000L * 300_000L
            for ((strat, wait) in listOf("FADE" to 5L, "CONT" to 15L)) {
                val k = "nb$strat@$t"
                if (strat !in ok || k in sent || now < barT + wait * 60_000L || now > barT + (wait + 6) * 60_000L) continue
                sent.add(k)
                val cs = try { Market.candles("5m", 40) } catch (_: Exception) { continue }
                val i = cs.indexOfFirst { it.t == barT }; if (i < 0) continue
                val s = (if (strat == "FADE") NewsLab.fade(cs, i) else NewsLab.cont(cs, i)) ?: continue
                TgBot.send(ctx, "📰🤖 บอทเทรดข่าว: เจอท่า ${if (strat == "FADE") "พุ่งแล้วตบกลับ" else "ตามทิศหลังข่าว"} → ${if (s.side == 1) "BUY" else "SELL"} (ผ่านการ Backtest แล้ว) กำลังตรวจเช็คลิสต์…")
                AutoTrader.request(ctx, TradeReq(s.side, s.entry, s.sl, s.tp, "NEWS $strat", true))
            }
        }
    }
}
