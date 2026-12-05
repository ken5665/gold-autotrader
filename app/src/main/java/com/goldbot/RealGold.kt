package com.goldbot

import android.content.Context
import java.io.File
import java.net.HttpURLConnection
import java.net.URL
import java.net.URLEncoder

/**
 * Research data: real XAU/USD from Twelve Data when the user has saved a key and the feed passed a test,
 * otherwise PAXG from Binance (as before). The live trading loop is unchanged.
 * Free plan: 8 requests/min, 800/day, 5000 bars per request → requests are paced and counted, bars cached on disk.
 */
object RealGold {
    private fun prefs(ctx: Context) = ctx.getSharedPreferences("goldbot", Context.MODE_PRIVATE)
    fun key(ctx: Context) = prefs(ctx).getString("td_key", "") ?: ""
    /** Accepts the bare key or a pasted URL containing apikey=…; keeps letters/digits only (drops spaces, quotes, newlines). */
    fun cleanKey(k: String): String = (Regex("apikey=([A-Za-z0-9]+)").find(k)?.groupValues?.get(1) ?: k).filter { it.isLetterOrDigit() }
    fun setKey(ctx: Context, k: String) = prefs(ctx).edit().putString("td_key", cleanKey(k)).putBoolean("td_ok", false).apply()
    fun ok(ctx: Context) = key(ctx).isNotBlank() && prefs(ctx).getBoolean("td_ok", false)

    data class Data(val cs: List<Candle>, val c1: List<Candle>, val c2: List<Candle>, val eur: List<Candle>?, val source: String)

    private var lastCall = 0L
    private fun get(ctx: Context, tf: String, size: Int, end: Long?): Pair<List<Candle>, String?> {
        val p = prefs(ctx); val day = System.currentTimeMillis() / 86_400_000L
        if (p.getLong("td_day", 0) != day) p.edit().putLong("td_day", day).putInt("td_used", 0).apply()
        if (p.getInt("td_used", 0) >= 700) return emptyList<Candle>() to "ใช้โควตารายวันเกือบหมดแล้ว"
        val iv = TwelveParse.interval(tf) ?: return emptyList<Candle>() to "ไม่รองรับกรอบ $tf"
        val wait = 8_000L - (System.currentTimeMillis() - lastCall); if (wait > 0) Thread.sleep(wait)   // ≤ 8 per minute
        lastCall = System.currentTimeMillis()
        p.edit().putInt("td_used", p.getInt("td_used", 0) + 1).apply()
        val q = StringBuilder("https://api.twelvedata.com/time_series?symbol=XAU%2FUSD&interval=$iv&outputsize=$size&timezone=UTC&order=asc")
        if (end != null) q.append("&end_date=").append(URLEncoder.encode(TwelveParse.dateText(end), "UTF-8"))
        q.append("&apikey=").append(URLEncoder.encode(key(ctx), "UTF-8"))
        return try {
            val con = URL(q.toString()).openConnection() as HttpURLConnection
            con.connectTimeout = 10_000; con.readTimeout = 30_000
            val body = (if (con.responseCode in 200..299) con.inputStream else con.errorStream).bufferedReader().use { it.readText() }
            val (cs, err) = TwelveParse.parse(body, tf)
            cs.filter { it.ct <= System.currentTimeMillis() } to err
        } catch (e: Exception) { emptyList<Candle>() to (e.javaClass.simpleName) }
    }

    private fun cacheFile(ctx: Context, tf: String) = File(ctx.filesDir, "xau_$tf.csv")
    private fun readCache(ctx: Context, tf: String): List<Candle> = try {
        cacheFile(ctx, tf).readLines().mapNotNull { l -> val a = l.split(','); if (a.size < 6) null else Candle(a[0].toLong(), a[1].toDouble(), a[2].toDouble(), a[3].toDouble(), a[4].toDouble(), 0.0, a[5].toLong()) }
    } catch (_: Exception) { emptyList() }
    private fun writeCache(ctx: Context, tf: String, cs: List<Candle>) = try {
        cacheFile(ctx, tf).writeText(cs.takeLast(120_000).joinToString("\n") { "${it.t},${it.o},${it.h},${it.l},${it.c},${it.ct}" })
    } catch (_: Exception) {}

    /** Up to [bars] closed bars, oldest first: refresh the recent end, then page further back if the cache is short. */
    fun history(ctx: Context, tf: String, bars: Int): List<Candle> {
        var cs = readCache(ctx, tf)
        val fresh = cs.isNotEmpty() && System.currentTimeMillis() - cs.last().ct < 6 * 3600_000L
        if (!fresh) { val (n, _) = get(ctx, tf, 5000, null); cs = TwelveParse.merge(cs, n) }
        var guard = 0
        while (cs.size < bars && guard++ < 30) {
            val (older, err) = get(ctx, tf, 5000, cs.firstOrNull()?.let { it.t - 1000 })
            val before = cs.size
            cs = TwelveParse.merge(older, cs)
            if (err != null || cs.size == before) break      // no deeper history on this plan
        }
        writeCache(ctx, tf, cs)
        return cs.takeLast(bars)
    }

    /** Test the key and the feed: 30 recent 5-minute bars, compared with the Binance gold price. */
    fun test(ctx: Context): String {
        if (key(ctx).isBlank()) return "ยังไม่ได้ใส่ Twelve Data API key"
        val n = key(ctx).length
        val (cs, err) = get(ctx, "5m", 30, null)
        val ref = Market.price()
        val good = err == null && TwelveParse.sane(cs, ref)
        prefs(ctx).edit().putBoolean("td_ok", good).apply()
        return if (good) "✅ ใช้ข้อมูลทองจริง XAU/USD ได้แล้ว: ราคาล่าสุด %.2f (PAXG %.2f) — ห้องวิจัย/แบ็คเทสต์จะใช้ข้อมูลนี้".format(cs.last().c, ref ?: 0.0)
        else "❌ ใช้ข้อมูลทองจริงไม่ได้: " + (err ?: if (cs.isEmpty()) "ไม่มีข้อมูล" else "ราคาไม่ตรงกับทอง (%.2f)".format(cs.last().c)) +
            (if (err?.contains("apikey", true) == true) "\n→ key ที่ใส่ไว้ยาว $n ตัวอักษร (ปกติ 32) — ถ้าเพิ่งสร้าง key ใหม่ ต้องใช้อันใหม่ อันเก่าที่ลบแล้วจะใช้ไม่ได้" else "") +
            "\nบอทจะใช้ PAXG จาก Binance ต่อไปเหมือนเดิม" + (if (err?.contains("plan", true) == true || err?.contains("Grow", true) == true) "\n(แพ็กเกจฟรีอาจไม่มี XAU/USD)" else "")
    }

    /** Everything a research run needs, all from ONE source (never mixes real gold with PAXG). */
    fun load(ctx: Context, tf: String, bars: Int, withHigher: Boolean = true): Data {
        val (h1, h2) = Market.higher(tf)
        if (ok(ctx)) try {
            val cs = history(ctx, tf, bars)
            if (cs.size >= minOf(bars, 3000) / 2 && TwelveParse.sane(cs.takeLast(1), Market.price()?.takeIf { System.currentTimeMillis() - cs.last().ct < 3 * 86_400_000L })) {
                if (!withHigher) return Data(cs, emptyList(), emptyList(), null, "ทองจริง XAU/USD (Twelve Data)")
                val span = cs.last().t - cs.first().t
                val c1 = history(ctx, h1, (span / TwelveParse.tfMs(h1)).toInt() + 200)
                val c2 = history(ctx, h2, (span / TwelveParse.tfMs(h2)).toInt() + 200)
                if (c1.size > 50 && c2.size > 20) return Data(cs, c1, c2, try { Market.history(tf, cs.size, "EURUSDT") } catch (_: Exception) { null }, "ทองจริง XAU/USD (Twelve Data)")
            }
        } catch (_: Exception) {}
        val cs = Market.history(tf, bars)
        if (!withHigher) return Data(cs, emptyList(), emptyList(), null, "PAXG (Binance) แทนทอง")
        val span = if (cs.size > 1) cs.last().t - cs.first().t else 0L
        val c1 = Market.history(h1, (span / TwelveParse.tfMs(h1)).toInt() + 200)
        val c2 = Market.history(h2, (span / TwelveParse.tfMs(h2)).toInt() + 200)
        return Data(cs, c1, c2, try { Market.history(tf, cs.size, "EURUSDT") } catch (_: Exception) { null }, "PAXG (Binance) แทนทอง")
    }

    fun status(ctx: Context): String = when {
        key(ctx).isBlank() -> "แหล่งข้อมูลวิจัย: PAXG (Binance) — ใส่ Twelve Data key ในแอพเพื่อใช้ทองจริง"
        ok(ctx) -> "แหล่งข้อมูลวิจัย: ทองจริง XAU/USD (Twelve Data) · ใช้วันนี้ ${prefs(ctx).getInt("td_used", 0)}/800 ครั้ง"
        else -> "แหล่งข้อมูลวิจัย: PAXG (Binance) — key ยังไม่ผ่านการทดสอบ (กดทดสอบในแอพ)"
    }
}
