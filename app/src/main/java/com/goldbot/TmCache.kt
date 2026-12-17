package com.goldbot

import android.content.Context

/** The Time Machine's pool of past 5-minute bars (60 days of gold), rebuilt at most once an hour. */
object TmCache {
    @Volatile private var pool: Array<ArrayList<DoubleArray>>? = null
    @Volatile private var at = 0L

    @Synchronized fun pool(): Array<ArrayList<DoubleArray>>? {
        if (pool == null || System.currentTimeMillis() - at > 3600_000L) try {
            val cs = Market.history("5m", 60 * 288)
            if (cs.size > 5000) { pool = TimeMachine.pool(cs); at = System.currentTimeMillis() }
        } catch (_: Exception) {}
        return pool
    }

    /** Odds for a plan in broker prices (converted with the measured broker offset). */
    fun run(ctx: Context, side: Int, entry: Double, sl: Double, tp: Double, broker: Boolean = true): TimeMachine.Result? {
        val off = if (broker) ctx.getSharedPreferences("goldbot", Context.MODE_PRIVATE).getFloat("broker_off", 0f).toDouble() else 0.0
        val p = pool() ?: return null
        return TimeMachine.simulate(p, System.currentTimeMillis(), entry - off, sl - off, tp - off, side)
    }

    /** /odds buy 3650 3640 3670 */
    fun command(ctx: Context, args: List<String>): String {
        if (args.size < 4) return "ใช้แบบนี้: /odds buy 3650 3640 3670  (ฝั่ง ราคาเข้า SL TP เป็นราคาใน MT5)"
        val side = when (args[0].lowercase()) { "buy", "b", "ซื้อ" -> 1; "sell", "s", "ขาย" -> -1; else -> return "ฝั่งต้องเป็น buy หรือ sell" }
        val (e, s, t) = args.drop(1).take(3).map { it.replace(",", "").toDoubleOrNull() ?: return "ราคาไม่ถูกต้อง: $it" }
        val r = run(ctx, side, e, s, t) ?: return "คำนวณไม่ได้: SL/TP ต้องอยู่คนละฝั่งของราคาเข้า หรือโหลดข้อมูลย้อนหลังไม่ได้"
        val off = ctx.getSharedPreferences("goldbot", Context.MODE_PRIVATE).getFloat("broker_off", 0f).toDouble()
        return "${if (side > 0) "BUY" else "SELL"} %.2f · SL %.2f · TP %.2f\n".format(e, s, t) + TimeMachine.text(r, off)
    }
}
