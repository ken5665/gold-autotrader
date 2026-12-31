package com.goldbot

import android.content.Context

/** /levels and the alerts when a closed M30 candle changes the status of yesterday's high or low. Sent in plan mode too; places no orders. */
object LevelWatch {
    private const val M30 = 30 * 60_000L
    private var nextAt = 0L

    private fun prefs(ctx: Context) = ctx.getSharedPreferences("goldbot", Context.MODE_PRIVATE)
    private fun off(ctx: Context) = prefs(ctx).getFloat("broker_off", 0f).toDouble()
    private fun view() = DayLevels.view(DayLevels.bars(Market.candles("30m", 700)))
    private fun warn(ctx: Context) = if (off(ctx) == 0.0) "\n⚠️ ราคายังไม่ปรับให้ตรง MT5 (/price)" else ""

    /** Warning for the current H1 trend; left out when H1 candles cannot be loaded. */
    private fun note() = try {
        "\n\n" + DayLevels.trendNote(Planner.trend(Market.candles("1h", 700).filter { Story.goldOpen(it.t) }.takeLast(400)))
    } catch (_: Exception) { "" }

    /** Picture with the text as caption; the text alone when the picture cannot be drawn or sent. */
    private fun say(ctx: Context, v: DayView, text: String): Boolean {
        val png = try { LevelChart.png(v, off(ctx)) } catch (_: Throwable) { null }
        return png != null && TgBot.sendPhoto(ctx, png, text) || TgBot.sendOk(ctx, text)
    }

    fun show(ctx: Context) {
        val v = try { view() } catch (_: Exception) { null }
        if (v == null) { TgBot.send(ctx, "📏 โหลดราคาไม่ได้ ลอง /levels ใหม่อีกครั้ง"); return }
        say(ctx, v, "📏 2 เส้นเมื่อวาน\n" + DayLevels.text(v, off(ctx)) + note() + "\n\n" + DayLevels.slText(v, off(ctx)) + "\n" + DayLevels.SL_TESTED + "\n\n" + DayLevels.TESTED + warn(ctx))
    }

    /** Called every minute; works once per closed M30 candle, 08:00–24:00. Each line sends each status at most once a day. */
    fun tick(ctx: Context) {
        val now = System.currentTimeMillis()
        if (now < nextAt || !Session.open(now) || !TgBot.ready(ctx)) return
        val v = view() ?: return
        val last = v.today.last().ct
        if (now - last > M30 + 60_000L) return                 // old candles only: market closed or feed behind
        val p = prefs(ctx)
        val sent = (p.getString("level_sent", "") ?: "").split(",").filter { it.startsWith("${v.day}|") }
        val news = DayLevels.news(v, sent)
        if (news.isNotEmpty()) {
            val head = news.joinToString("\n") { (high, st) -> "🔔 ${if (high) "จุดสูงเมื่อวาน" else "จุดต่ำเมื่อวาน"}: ${st.th}" }
            if (!say(ctx, v, "$head\n\n" + DayLevels.text(v, off(ctx)) + note() + "\n\n" + DayLevels.slText(v, off(ctx)) + "\n(แจ้งให้ดู ไม่ใช่สัญญาณเข้า)" + warn(ctx))) return      // try again next minute
            p.edit().putString("level_sent", (sent + news.map { DayLevels.key(v.day, it.first, it.second) }).joinToString(",")).apply()
        }
        nextAt = last + M30 + 5_000L
    }
}
