package com.goldbot

import android.content.Context
import android.content.SharedPreferences
import org.json.JSONArray
import org.json.JSONObject
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.TimeZone

class Store(ctx: Context) {
    private val p: SharedPreferences = ctx.getSharedPreferences("goldbot", Context.MODE_PRIVATE)
    private val autoNews: List<Long> = News.times(ctx)

    private fun d(k: String, def: Double) = p.getString(k, null)?.toDoubleOrNull() ?: def
    private fun putD(k: String, v: Double) = p.edit().putString(k, v.toString()).apply()

    var running: Boolean
        get() = p.getBoolean("running", false)
        set(v) = p.edit().putBoolean("running", v).apply()
    var interval: String
        get() = p.getString("interval", "15m")!!
        set(v) = p.edit().putString("interval", v).apply()
    var mode: String
        get() = p.getString("mode", "Auto")!!
        set(v) = p.edit().putString("mode", v).apply()
    var newsMode: String
        get() = p.getString("newsMode", "AVOID")!!
        set(v) = p.edit().putString("newsMode", v).apply()
    var tgMode: String
        get() = p.getString("tgMode", "AGREE")!!
        set(v) = p.edit().putString("tgMode", v).apply()
    var tgKeyword: String
        get() = p.getString("tgKey", "Gold miner premium")!!
        set(v) = p.edit().putString("tgKey", v).apply()
    /** no new entries this many minutes before / after a high-impact USD release */
    var newsBefore: Int
        get() = p.getInt("news_before", 30)
        set(v) = p.edit().putInt("news_before", v.coerceIn(5, 240)).apply()
    var newsAfter: Int
        get() = p.getInt("news_after", 30)
        set(v) = p.edit().putInt("news_after", v.coerceIn(5, 240)).apply()
    var newsList: String
        get() = p.getString("newsList", "")!!
        set(v) = p.edit().putString("newsList", v).apply()

    var balance: Double get() = d("balance", 1000.0); set(v) = putD("balance", v)
    /** daily profit goal in USD, 0 = automatic (1% of the portfolio) */
    var dailyTarget: Double get() = d("daily_target", 0.0); set(v) = putD("daily_target", v.coerceAtLeast(0.0))
    fun targetUsd() = if (dailyTarget > 0) dailyTarget else balance * 0.01
    /**
     * Risk per trade. Lowering it works at once; raising it waits 24 hours (a decision made in the heat of
     * the moment has to survive a night's sleep).
     */
    var riskPct: Double
        get() {
            val pend = d("risk_pending", 0.0)
            if (pend > 0 && System.currentTimeMillis() - p.getLong("risk_pending_at", 0) >= 24 * 3600_000L) { putD("risk", pend); putD("risk_pending", 0.0) }
            return d("risk", 1.0).let { if (it <= 0 || it > 5) 1.0 else it }
        }
        set(v) {
            val cur = d("risk", 1.0)
            if (v > cur + 1e-9) { putD("risk_pending", v); p.edit().putLong("risk_pending_at", System.currentTimeMillis()).apply() }
            else { putD("risk", v); putD("risk_pending", 0.0) }
        }
    fun riskPendingText(): String { val v = d("risk_pending", 0.0); if (v <= 0) return ""
        val left = 24 * 3600_000L - (System.currentTimeMillis() - p.getLong("risk_pending_at", 0))
        return "⏳ ขอเพิ่มความเสี่ยงเป็น %.1f%% — มีผลในอีก %d ชม. (กันการตัดสินใจตอนอารมณ์ร้อน)".format(v, maxOf(0L, left / 3600_000L)) }
    var tp1R: Double get() = d("tp1R", 1.0); set(v) = putD("tp1R", v)
    var tp2R: Double get() = d("tp2R", 2.0); set(v) = putD("tp2R", v)
    /** Gold: 1 lot = 100 oz. Values outside 1..1000 are treated as a typo and reset to 100. */
    var contract: Double get() = d("contract", 100.0).let { if (it < 1 || it > 1000) 100.0 else it }; set(v) = putD("contract", v)
    var maxDayR: Double get() = d("maxDayR", 3.0); set(v) = putD("maxDayR", v)
    /** Risk % chosen by the brain (half-Kelly, drawdown throttle). */
    var riskDyn: Double get() = d("risk_dyn", riskPct); set(v) = putD("risk_dyn", v)
    var cost: Double get() = d("cost", 0.3); set(v) = putD("cost", v)

    var lastEventTime: Long
        get() = p.getLong("lastEvt", 0)
        set(v) = p.edit().putLong("lastEvt", v).apply()
    var status: String
        get() = p.getString("status", "ยังไม่เริ่ม")!!
        set(v) = p.edit().putString("status", v).apply()
    var dash: String
        get() = p.getString("dash", "")!!
        set(v) = p.edit().putString("dash", v).apply()
    var report: String
        get() = p.getString("report", "")!!
        set(v) = p.edit().putString("report", v).apply()
    var backtest: String
        get() = p.getString("backtest", "")!!
        set(v) = p.edit().putString("backtest", v).apply()
    var lastScan: String
        get() = p.getString("scan", "")!!
        set(v) = p.edit().putString("scan", v).apply()

    /** "2026-12-05 20:30, 2026-12-10 20:30" (Bangkok time) → epoch millis */
    fun newsTimes(): List<Long> {
        val f = SimpleDateFormat("yyyy-MM-dd HH:mm", Locale.US).apply { timeZone = TimeZone.getTimeZone("Asia/Bangkok") }
        return newsList.split(",", "\n").mapNotNull {
            val s = it.trim()
            if (s.isEmpty()) null else try { f.parse(s)?.time } catch (_: Exception) { null }
        }
    }

    fun cfg() = BrainCfg(
        mode = mode, newsMode = newsMode, news = newsTimes() + autoNews, newsBefore = newsBefore, newsAfter = newsAfter,
        balance = balance, riskPct = riskPct, tp1R = tp1R, tp2R = tp2R,
        contract = contract, maxDayR = maxDayR, cost = cost, disabled = disabled,
        councilMin = d("t_council", 5.0).toInt(), minSlAtr = d("t_minsl", 0.8), sessStartH = d("t_sess", 8.0).toInt(), quantVeto = d("t_qveto", 0.1),
        blockHours = (p.getString("t_block", "") ?: "").split(",").mapNotNull { it.toIntOrNull() }.toSet(), allowCounter = p.getBoolean("t_counter", true),
        rsi4Gate = p.getBoolean("t_rsi4", false), rsi4Chase = d("t_chase", 0.0), fvgConfirm = p.getBoolean("t_fvg", false), sweepMss = p.getBoolean("t_mss", false)
    )
    /** values tuned by the night lab */
    fun applyTuned(c: BrainCfg) { putD("t_council", c.councilMin.toDouble()); putD("t_minsl", c.minSlAtr); putD("t_sess", c.sessStartH.toDouble()); putD("t_qveto", c.quantVeto); tp1R = c.tp1R; tp2R = c.tp2R
        p.edit().putString("t_block", c.blockHours.joinToString(",")).putBoolean("t_counter", c.allowCounter).putBoolean("t_rsi4", c.rsi4Gate).putBoolean("t_fvg", c.fvgConfirm).putBoolean("t_mss", c.sweepMss).apply(); putD("t_chase", c.rsi4Chase); disabled = c.disabled }
    fun tunedJson(): String = JSONObject().put("c", d("t_council", 5.0)).put("m", d("t_minsl", 0.8)).put("s", d("t_sess", 8.0)).put("q", d("t_qveto", 0.1)).put("t1", tp1R).put("t2", tp2R)
        .put("b", p.getString("t_block", "")).put("ct", p.getBoolean("t_counter", true)).put("off", disabled.joinToString(",")).put("r4", p.getBoolean("t_rsi4", false)).put("ch", d("t_chase", 0.0)).put("fvg", p.getBoolean("t_fvg", false)).put("mss", p.getBoolean("t_mss", false)).toString()
    fun restoreTuned(js: String) { val o = JSONObject(js); putD("t_council", o.optDouble("c", 5.0)); putD("t_minsl", o.optDouble("m", 0.8)); putD("t_sess", o.optDouble("s", 8.0)); putD("t_qveto", o.optDouble("q", 0.1)); tp1R = o.optDouble("t1", 1.0); tp2R = o.optDouble("t2", 2.0)
        p.edit().putString("t_block", o.optString("b", "")).putBoolean("t_counter", o.optBoolean("ct", true)).putBoolean("t_rsi4", o.optBoolean("r4", false)).putBoolean("t_fvg", o.optBoolean("fvg", false)).putBoolean("t_mss", o.optBoolean("mss", false)).apply(); putD("t_chase", o.optDouble("ch", 0.0)); disabled = o.optString("off", "").split(",").filter { it.isNotBlank() }.toSet() }
    /** modules switched off by the last real-data backtest */
    var disabled: Set<String>
        get() = (p.getString("mods_off", "") ?: "").split(",").filter { it.isNotBlank() }.toSet()
        set(v) = p.edit().putString("mods_off", v.joinToString(",")).apply()

    fun addLog(text: String) {
        val arr = JSONArray(p.getString("log", "[]"))
        val out = JSONArray().put(JSONObject().put("t", System.currentTimeMillis()).put("m", text))
        for (i in 0 until minOf(arr.length(), 59)) out.put(arr.get(i))
        p.edit().putString("log", out.toString()).apply()
    }

    fun logs(): List<String> {
        val arr = JSONArray(p.getString("log", "[]"))
        val f = SimpleDateFormat("dd/MM HH:mm", Locale.getDefault())
        return (0 until arr.length()).map {
            val o = arr.getJSONObject(it)
            f.format(Date(o.getLong("t"))) + "  " + o.getString("m")
        }
    }

    fun clearLog() = p.edit().putString("log", "[]").apply()
}
