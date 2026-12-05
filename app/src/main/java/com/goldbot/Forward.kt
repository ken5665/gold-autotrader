package com.goldbot

import android.content.Context
import org.json.JSONArray
import org.json.JSONObject
import java.net.URL
import java.text.SimpleDateFormat
import java.util.Locale

/** Forward-test log: results (in R) of signals that happened live, after the app was installed. */
object Forward {
    private fun prefs(ctx: Context) = ctx.getSharedPreferences("goldbot", Context.MODE_PRIVATE)

    @Synchronized
    fun add(ctx: Context, source: String, r: Double) {
        val a = JSONArray(prefs(ctx).getString("fwd", "[]"))
        a.put(JSONObject().put("s", source).put("r", r).put("t", System.currentTimeMillis()))
        val out = JSONArray()
        for (i in maxOf(0, a.length() - 300) until a.length()) out.put(a.get(i))
        prefs(ctx).edit().putString("fwd", out.toString()).apply()
    }

    fun results(ctx: Context, source: String): List<Double> {
        val a = JSONArray(prefs(ctx).getString("fwd", "[]"))
        return (0 until a.length()).map { a.getJSONObject(it) }
            .filter { source == "BOTH" || it.getString("s") == source }
            .map { it.getDouble("r") }
    }

    fun summary(ctx: Context, source: String): String {
        val rs = results(ctx, source)
        if (rs.isEmpty()) return "ทดสอบเดินหน้า: ยังไม่มีไม้ที่ปิดแล้ว"
        val w = rs.count { it > 0 }
        return "ทดสอบเดินหน้า: %d ไม้ · Win %.0f%% · เฉลี่ย %+.2fR · รวม %+.1fR".format(rs.size, w * 100.0 / rs.size, rs.average(), rs.sum())
    }
}

/** High-impact USD events from the public ForexFactory weekly calendar feed (refreshed every 6 h). */
object News {
    private const val FEED = "https://nfs.faireconomy.media/ff_calendar_thisweek.json"

    /** Refresh every 3 h; after a failure wait 10 min (hammering the feed every minute gets the phone blocked). */
    fun refresh(ctx: Context) {
        val p = ctx.getSharedPreferences("goldbot", Context.MODE_PRIVATE)
        val now = System.currentTimeMillis()
        if (now - p.getLong("news_at3", 0) < 3 * 3600_000L) return
        if (now - p.getLong("news_fail_at", 0) < 10 * 60_000L) return
        try {
            val con = URL(FEED).openConnection() as java.net.HttpURLConnection
            con.connectTimeout = 15000; con.readTimeout = 20000
            con.setRequestProperty("User-Agent", "Mozilla/5.0 (Linux; Android 14) GoldAutoTrader")
            con.setRequestProperty("Accept", "application/json")
            if (con.responseCode != 200) throw java.io.IOException("HTTP " + con.responseCode)
            val arr = JSONArray(con.inputStream.bufferedReader().readText())
            val f = SimpleDateFormat("yyyy-MM-dd'T'HH:mm:ssXXX", Locale.US)
            val out = JSONArray()
            for (i in 0 until arr.length()) {
                val o = arr.getJSONObject(i)
                val imp = o.optString("impact")
                if ((imp != "High" && imp != "Medium") || o.optString("country") != "USD") continue
                val t = try { f.parse(o.getString("date"))?.time } catch (_: Exception) { null } ?: continue
                out.put(JSONObject().put("t", t).put("title", o.optString("title")).put("impact", imp)
                    .put("forecast", o.optString("forecast")).put("previous", o.optString("previous")))
            }
            p.edit().putString("news_auto", out.toString()).putLong("news_at3", now).putString("news_err", "").apply()
            NewsAlarm.schedule(ctx, events(ctx).map { it.t }.distinct().filter { it > now })
        } catch (e: Exception) {
            p.edit().putLong("news_fail_at", now).putString("news_err", e.javaClass.simpleName + " " + (e.message ?: "")).apply()
        }
    }

    /** One line for the dashboard and /news. */
    fun status(ctx: Context): String {
        val p = ctx.getSharedPreferences("goldbot", Context.MODE_PRIVATE)
        val ok = p.getLong("news_at3", 0); val err = p.getString("news_err", "") ?: ""
        val f = SimpleDateFormat("EEE HH:mm", Locale("th"))
        return when {
            ok == 0L -> "⚠️ ยังดึงปฏิทินข่าวไม่สำเร็จ" + (if (err.isNotEmpty()) " ($err)" else "")
            err.isNotEmpty() -> "อัปเดตล่าสุด ${f.format(java.util.Date(ok))} · ⚠️ รอบล่าสุดดึงไม่ได้ ($err)"
            else -> "อัปเดต ${f.format(java.util.Date(ok))} ✅ · ข่าวแรง USD สัปดาห์นี้ ${events(ctx).size} ข่าว"
        }
    }

    /** High-impact USD releases (what the trading rules react to). */
    fun events(ctx: Context): List<NewsEvent> = eventsAll(ctx).filter { it.impact == "High" }

    /** High + medium impact USD releases (live updates). */
    fun eventsAll(ctx: Context): List<NewsEvent> {
        val a = JSONArray(ctx.getSharedPreferences("goldbot", Context.MODE_PRIVATE).getString("news_auto", "[]"))
        return (0 until a.length()).map { a.getJSONObject(it) }
            .map { NewsEvent(it.getLong("t"), it.optString("title"), it.optString("forecast"), it.optString("previous"), it.optString("impact", "High")) }
    }

    fun times(ctx: Context): List<Long> {
        val a = JSONArray(ctx.getSharedPreferences("goldbot", Context.MODE_PRIVATE).getString("news_auto", "[]"))
        return (0 until a.length()).map { a.getJSONObject(it) }.filter { it.optString("impact", "High") == "High" }.map { it.getLong("t") }
    }

    fun upcoming(ctx: Context, n: Int = 3): String {
        val a = JSONArray(ctx.getSharedPreferences("goldbot", Context.MODE_PRIVATE).getString("news_auto", "[]"))
        val now = System.currentTimeMillis()
        val f = SimpleDateFormat("EEE HH:mm", Locale("th"))
        return (0 until a.length()).map { a.getJSONObject(it) }.filter { it.getLong("t") > now && it.optString("impact", "High") == "High" }
            .sortedBy { it.getLong("t") }.take(n)
            .joinToString(" · ") { f.format(java.util.Date(it.getLong("t"))) + " " + it.getString("title") }
            .ifEmpty { "—" }
    }
}
