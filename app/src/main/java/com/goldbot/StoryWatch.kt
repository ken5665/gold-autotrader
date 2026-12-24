package com.goldbot

import android.content.Context
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicBoolean

/**
 * Reads the H1 chart after every closed candle and explains it in Telegram: picture, meaning, history, and the answer
 * 4 hours later with a running score. Runs on its own thread, so loading years of prices never delays trade management.
 * Information only: it never talks to AutoTrader.
 */
object StoryWatch {
    private const val HOUR = 3_600_000L
    private const val BARS = 40_000
    private val pool = Executors.newSingleThreadExecutor()
    private val busy = AtomicBoolean(false)
    @Volatile private var nextAt = 0L

    private class Memory(val cs: List<Candle>, val hits: List<StoryHit>, val source: String, val at: Long) {
        private val cache = HashMap<String, StoryStat>()
        @Synchronized fun stat(dir: Int, withTrend: Boolean, cost: Double) = cache.getOrPut("$dir|$withTrend|$cost") { Story.stat(cs, hits, dir, withTrend, cost) }
    }
    @Volatile private var memory: Memory? = null

    private fun prefs(ctx: Context) = ctx.getSharedPreferences("goldbot", Context.MODE_PRIVATE)
    fun on(ctx: Context) = prefs(ctx).getBoolean("story_on", true)
    fun setOn(ctx: Context, v: Boolean) = prefs(ctx).edit().putBoolean("story_on", v).apply()
    private fun off(ctx: Context) = prefs(ctx).getFloat("broker_off", 0f).toDouble()

    /** Called every minute by the service loop; returns at once. */
    fun tick(ctx: Context) {
        val now = System.currentTimeMillis()
        if (now < nextAt || !on(ctx) || !TgBot.ready(ctx) || !Session.open(now) || !busy.compareAndSet(false, true)) return
        pool.execute { try { work(ctx, now) } catch (_: Exception) { nextAt = System.currentTimeMillis() + 60_000L } finally { busy.set(false) } }
    }

    private fun live() = Market.candles("1h", 1000).filter { Story.goldOpen(it.t) }

    private fun work(ctx: Context, now: Long) {
        val cs = live()
        if (cs.size < 300) { nextAt = now + 60_000L; return }
        answers(ctx, cs)
        val b = cs.last()
        val stale = now - b.ct > 10 * 60_000L
        // the newest candle is not published yet: look again in a minute, but only just after the hour
        nextAt = if (stale && now % HOUR < 5 * 60_000L) now + 60_000L else (now / HOUR + 1) * HOUR + 10_000L
        if (stale || prefs(ctx).getLong("story_last", 0) >= b.t) return
        val h = Story.scan(cs).lastOrNull { it.i == cs.lastIndex } ?: return
        val (text, light) = explain(ctx, cs, h, System.currentTimeMillis())
        if (!publish(ctx, cs, h, light, text)) { nextAt = System.currentTimeMillis() + 60_000L; return }
        val pend = JSONArray(prefs(ctx).getString("story_pend", "[]"))
            .put(JSONObject().put("t", b.t).put("ct", b.ct).put("dir", h.dir).put("atr", h.atr))
        prefs(ctx).edit().putLong("story_last", b.t).putString("story_pend", pend.toString()).apply()
    }

    private fun explain(ctx: Context, cs: List<Candle>, h: StoryHit, now: Long): Pair<String, StoryLight> {
        val s = memory(ctx).stat(h.dir, h.withTrend, Store(ctx).cost)
        val news = News.events(ctx).any { it.t - now in -30 * 60_000L..60 * 60_000L }
        val l = Story.light(s, news)
        return Story.text(h, s, l, off(ctx), cs[h.levelAt].t, cs[h.i].ct, news) to l
    }

    private fun publish(ctx: Context, cs: List<Candle>, h: StoryHit, l: StoryLight, text: String): Boolean {
        val png = try { StoryChart.png(cs, h, l, off(ctx)) } catch (_: Throwable) { null }
        return (png != null && TgBot.sendPhoto(ctx, png, text)) || TgBot.sendOk(ctx, text)
    }

    private fun score(ctx: Context): Story.Score { val o = JSONObject(prefs(ctx).getString("story_score", "{}")!!); return Story.Score(o.optInt("g"), o.optInt("b"), o.optInt("f")) }

    /** Answers every reading whose 4 hours are over. A reading leaves the list only after Telegram accepted the answer. */
    private fun answers(ctx: Context, cs: List<Candle>) {
        val pend = JSONArray(prefs(ctx).getString("story_pend", "[]"))
        if (pend.length() == 0) return
        val keep = JSONArray(); var sc = score(ctx)
        for (k in 0 until pend.length()) {
            val o = pend.getJSONObject(k)
            val i = cs.indexOfFirst { it.t == o.getLong("t") }
            if (i < 0) continue                                  // older than the loaded candles: cannot be judged any more
            val out = Story.outcome(cs, i, o.getInt("dir"), o.getDouble("atr"))
            if (out == null) { keep.put(o); continue }
            val next = sc.add(out.move)
            if (TgBot.sendOk(ctx, Story.reveal(o.getInt("dir"), o.getLong("ct"), out, next))) sc = next else keep.put(o)
        }
        prefs(ctx).edit().putString("story_pend", keep.toString())
            .putString("story_score", JSONObject().put("g", sc.good).put("b", sc.bad).put("f", sc.flat).toString()).apply()
    }

    /** Years of H1 gold, refreshed once a day: real XAU/USD when the user's Twelve Data key works, otherwise PAXG (cached on disk). */
    @Synchronized private fun memory(ctx: Context): Memory {
        val now = System.currentTimeMillis()
        memory?.let { if (now - it.at < 24 * HOUR) return it }
        try {
            var cs: List<Candle>; var src: String
            if (RealGold.ok(ctx) && !NightLab.running) { val d = RealGold.load(ctx, "1h", BARS, false); cs = d.cs; src = d.source }
            else { cs = paxg(ctx); src = "PAXG (Binance) แทนทอง" }
            cs = cs.filter { Story.goldOpen(it.t) }
            if (cs.size < 3000) throw Exception("history too short")
            return Memory(cs, Story.scan(cs), src, now).also { memory = it }
        } catch (e: Exception) { return memory ?: throw e }
    }

    private fun paxg(ctx: Context): List<Candle> {
        val f = File(ctx.filesDir, "story_paxg_1h.csv")
        val old = try { f.readLines().map { l -> val a = l.split(','); Candle(a[0].toLong(), a[1].toDouble(), a[2].toDouble(), a[3].toDouble(), a[4].toDouble(), 0.0, a[0].toLong() + HOUR) } } catch (_: Exception) { emptyList() }
        val need = if (old.isEmpty()) BARS else ((System.currentTimeMillis() - old.last().t) / HOUR + 2).toInt().coerceIn(10, BARS)
        val cs = TwelveParse.merge(old, Market.history("1h", need)).takeLast(BARS)
        try {
            val tmp = File(ctx.filesDir, "story_paxg_1h.tmp")
            tmp.writeText(cs.joinToString("\n") { "${it.t},${it.o},${it.h},${it.l},${it.c}" }); tmp.renameTo(f)
        } catch (_: Exception) {}
        return cs
    }

    /** /story: what the history says about every shape the bot can read, plus the live score. */
    fun summary(ctx: Context): String {
        val m = memory(ctx); val cost = Store(ctx).cost
        val sb = StringBuilder("📖 สถิติรูปแบบที่บอทอ่านได้ (H1 · ดูผล ${Story.HORIZON} ชม.)\nข้อมูล: ${m.source} ${"%,d".format(m.cs.size)} แท่ง ตั้งแต่ ${Story.day(m.cs.first().t)} ${Session.cal(m.cs.first().t).get(java.util.Calendar.YEAR)}\n")
        for (dir in listOf(-1, 1)) for (tr in listOf(true, false)) {
            val s = m.stat(dir, tr, cost); val l = Story.light(s, false)
            sb.append("\n${l.icon} ${if (dir < 0) "ขึ้นไม่พ้นแล้วตบลง" else "ลงไม่หลุดแล้วดันขึ้น"} (${if (!s.sameTrend) "ทุกเทรนด์" else if (tr) "ตามเทรนด์" else "สวนเทรนด์"})\n")
            sb.append(if (s.n < Story.MIN_N) "   แค่ ${s.n} ครั้ง — ข้อมูลน้อย เชื่อไม่ได้\n"
                else "   ${s.n} ครั้ง · ไปตามทาง %.0f%% (ชั่วโมงทั่วไป %.0f%%) · เฉลี่ย %+.2fR หลังหักสเปรด\n".format(s.goodPct, s.basePct, s.avgR))
        }
        return sb.append("\n🏆 คะแนนจริงของบอท: ${score(ctx).text()}\nแจ้งเตือน: ${if (on(ctx)) "เปิด (/story_off ปิด)" else "ปิด (/story_on เปิด)"} · ดูตัวอย่างพร้อมรูป /story_demo").toString()
    }

    /** /story_demo: the most recent past case, sent exactly like a live one (not scored). */
    fun demo(ctx: Context) {
        val cs = live(); val h = Story.scan(cs).lastOrNull() ?: run { TgBot.sendOk(ctx, "ช่วงนี้ยังไม่เจอรูปแบบที่บอทรู้จัก"); return }
        val s = memory(ctx).stat(h.dir, h.withTrend, Store(ctx).cost); val l = Story.light(s, false)
        val out = Story.outcome(cs, h.i, h.dir, h.atr)
        publish(ctx, cs, h, l, "🧪 ตัวอย่างย้อนหลัง ${Story.day(cs[h.i].ct)}\n" + Story.text(h, s, l, off(ctx), cs[h.levelAt].t, cs[h.i].ct, false) +
            (out?.let { "\n\nผลจริงรอบนั้น: " + if (it.move > 0) "✅ ไปตามทาง" else if (it.move < 0) "❌ กลับทาง" else "⚪ ไม่ไปไหน" } ?: ""))
    }
}
