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

    fun refresh(ctx: Context) {
        val p = ctx.getSharedPreferences("goldbot", Context.MODE_PRIVATE)
        if (System.currentTimeMillis() - p.getLong("news_at2", 0) < 6 * 3600_000L) return
        try {
            val arr = JSONArray(URL(FEED).readText())
            val f = SimpleDateFormat("yyyy-MM-dd'T'HH:mm:ssXXX", Locale.US)
            val out = JSONArray()
            for (i in 0 until arr.length()) {
                val o = arr.getJSONObject(i)
                if (o.optString("impact") != "High" || o.optString("country") != "USD") continue
                val t = try { f.parse(o.getString("date"))?.time } catch (_: Exception) { null } ?: continue
                out.put(JSONObject().put("t", t).put("title", o.optString("title"))
                    .put("forecast", o.optString("forecast")).put("previous", o.optString("previous")))
            }
            p.edit().putString("news_auto", out.toString()).putLong("news_at2", System.currentTimeMillis()).apply()
        } catch (_: Exception) {
            // keep the previous list; try again next cycle
        }
    }

    fun events(ctx: Context): List<NewsEvent> {
        val a = JSONArray(ctx.getSharedPreferences("goldbot", Context.MODE_PRIVATE).getString("news_auto", "[]"))
        return (0 until a.length()).map { a.getJSONObject(it) }
            .map { NewsEvent(it.getLong("t"), it.optString("title"), it.optString("forecast"), it.optString("previous")) }
    }

    fun times(ctx: Context): List<Long> {
        val a = JSONArray(ctx.getSharedPreferences("goldbot", Context.MODE_PRIVATE).getString("news_auto", "[]"))
        return (0 until a.length()).map { a.getJSONObject(it).getLong("t") }
    }

    fun upcoming(ctx: Context, n: Int = 3): String {
        val a = JSONArray(ctx.getSharedPreferences("goldbot", Context.MODE_PRIVATE).getString("news_auto", "[]"))
        val now = System.currentTimeMillis()
        val f = SimpleDateFormat("EEE HH:mm", Locale("th"))
        return (0 until a.length()).map { a.getJSONObject(it) }.filter { it.getLong("t") > now }
            .sortedBy { it.getLong("t") }.take(n)
            .joinToString(" · ") { f.format(java.util.Date(it.getLong("t"))) + " " + it.getString("title") }
            .ifEmpty { "—" }
    }
}
