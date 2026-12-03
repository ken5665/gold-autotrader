package com.goldbot

import android.app.Notification
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.media.RingtoneManager
import android.os.Bundle
import android.service.notification.NotificationListenerService
import android.service.notification.StatusBarNotification
import org.json.JSONArray
import org.json.JSONObject
import kotlin.math.abs

/** A parsed message from the signal channel. */
data class TgMsg(
    val kind: String,              // ENTRY, TP1, TP2, SL, BE
    val tf: String,                // M5, M15, M30, H1 ...
    val side: Int = 0,
    val entry: Double = Double.NaN, val sl: Double = Double.NaN,
    val tp1: Double = Double.NaN, val tp2: Double = Double.NaN,
    val price: Double = Double.NaN
)

/**
 * Parser for the "Gold miner premium" format, e.g.
 *   ⏱ TF M5 · Gold Miner Premium · XAUUSD
 *   🟢 Buy ได้เลยครับ / เข้าที่ 3,625 / SL 3,618 / TP1 3,631 / TP2 3,638
 *   ✅ TP1 แล้วครับ ที่ 3,609 เลื่อน SL มาไว้ที่ทุนได้เลย
 *   ✅ TP2 แล้วครับ ที่ 3,616 ครบทุกเป้า ปิดไม้นี้ได้เลย
 *   ❌ โดน SL ครับ ที่ 3,590
 *   ⚪ ราคากลับมาที่ทุนครับ 3,605 ไม้นี้ปิดเสมอตัว
 */
object TgParser {
    private const val NUM = "([0-9][0-9,]*(?:\\.[0-9]+)?)"
    private val rTf = Regex("TF\\s*([MHDW]\\d{1,3})", RegexOption.IGNORE_CASE)
    private val rEntry = Regex("เข้าที่\\s*$NUM")
    private val rSl = Regex("(?m)^\\s*SL\\s*:?\\s*$NUM")
    private val rTp1 = Regex("TP\\s*1\\s*:?\\s*$NUM", RegexOption.IGNORE_CASE)
    private val rTp2 = Regex("TP\\s*2\\s*:?\\s*$NUM", RegexOption.IGNORE_CASE)
    private val rAt = Regex("ที่\\s*$NUM")
    private val rAnyNum = Regex(NUM)

    private fun num(s: String?) = s?.replace(",", "")?.toDoubleOrNull() ?: Double.NaN

    fun parse(raw: String): TgMsg? {
        val t = raw.replace(" ", " ")
        if (!t.contains("XAU", true) && !t.contains("GOLD", true)) return null
        val tf = rTf.find(t)?.groupValues?.get(1)?.uppercase() ?: "?"
        val lower = t.lowercase()
        val isBuy = Regex("\\bbuy\\b").containsMatchIn(lower)
        val isSell = Regex("\\bsell\\b").containsMatchIn(lower)
        if ((isBuy || isSell) && rEntry.containsMatchIn(t)) {
            val m = TgMsg("ENTRY", tf, if (isBuy) 1 else -1,
                num(rEntry.find(t)?.groupValues?.get(1)), num(rSl.find(t)?.groupValues?.get(1)),
                num(rTp1.find(t)?.groupValues?.get(1)), num(rTp2.find(t)?.groupValues?.get(1)))
            return if (m.entry.isNaN() || m.sl.isNaN()) null else m
        }
        val at = num(rAt.find(t)?.groupValues?.get(1))
        return when {
            Regex("TP\\s*2\\s*แล้ว", RegexOption.IGNORE_CASE).containsMatchIn(t) -> TgMsg("TP2", tf, price = at)
            Regex("TP\\s*1\\s*แล้ว", RegexOption.IGNORE_CASE).containsMatchIn(t) -> TgMsg("TP1", tf, price = at)
            t.contains("โดน SL") || t.contains("ชน SL") -> TgMsg("SL", tf, price = at)
            t.contains("กลับมาที่ทุน") || t.contains("เสมอตัว") ->
                TgMsg("BE", tf, price = if (at.isNaN()) num(rAnyNum.findAll(t).lastOrNull()?.value) else at)
            else -> null
        }
    }

    fun tfToInterval(tf: String) = when (tf) {
        "M1" -> "1m"; "M5" -> "5m"; "M15" -> "15m"; "M30" -> "30m"
        "H1" -> "1h"; "H4" -> "4h"; "D1" -> "1d"; else -> "15m"
    }
}

/** Keeps the channel's trades, checks them with the ULTRA brain and keeps statistics for both modes. */
object TgEngine {
    private const val KEY = "tg_trades"

    private fun prefs(ctx: Context) = ctx.getSharedPreferences("goldbot", Context.MODE_PRIVATE)

    fun trades(ctx: Context): JSONArray = JSONArray(prefs(ctx).getString(KEY, "[]"))

    private fun save(ctx: Context, a: JSONArray) {
        val out = JSONArray()
        val from = maxOf(0, a.length() - 150)
        for (i in from until a.length()) out.put(a.get(i))
        prefs(ctx).edit().putString(KEY, out.toString()).apply()
    }

    fun clear(ctx: Context) = prefs(ctx).edit().putString(KEY, "[]").apply()

    /** Skip messages we already handled (Telegram re-posts old lines inside grouped notifications). */
    @Synchronized
    fun seen(ctx: Context, text: String): Boolean {
        val p = prefs(ctx)
        val o = JSONObject(p.getString("tg_seen", "{}"))
        val k = text.trim().hashCode().toString()
        val now = System.currentTimeMillis()
        if (o.has(k) && now - o.getLong(k) < 6 * 3600_000L) return true
        o.put(k, now)
        val keys = o.keys().asSequence().toList()
        for (key in keys) if (now - o.getLong(key) > 24 * 3600_000L) o.remove(key)
        p.edit().putString("tg_seen", o.toString()).apply()
        return false
    }

    /** Brain verdict for a channel signal: (agree, reason). */
    fun brainVerdict(ctx: Context, m: TgMsg): Pair<Boolean, String> = try {
        val st = Store(ctx)
        val tf = TgParser.tfToInterval(m.tf)
        val (h1, h2) = Market.higher(tf)
        val r = Brain(st.cfg()).run(Market.candles(tf, 1000), Market.candles(h1, 500), Market.candles(h2, 500), Market.eur(tf, 1000))
        val conf = if (m.side == 1) r.confL else r.confS
        val qs = r.quant?.score ?: 0.0
        when {
            r.newsBlock -> false to "ช่วงข่าว/ตลาดช็อก"
            qs * m.side < -0.1 -> false to "Quant สวนทาง (%+.2f)".format(qs)
            r.regDir == -m.side -> false to "สวนเทรนด์แรง (${r.regimeTxt})"
            conf < 55 -> false to "Confidence %.0f ต่ำกว่า 55".format(conf)
            else -> true to "Confidence %.0f · Quant %+.2f · %s".format(conf, qs, r.regimeTxt)
        }
    } catch (e: Exception) {
        false to "เช็คตลาดไม่ได้ (${e.javaClass.simpleName})"
    }

    @Synchronized
    fun handle(ctx: Context, text: String) {
        val st = Store(ctx)
        if (st.tgMode == "OFF") return
        val m = TgParser.parse(text) ?: return
        if (seen(ctx, text)) return
        val a = trades(ctx)
        if (m.kind == "ENTRY") {
            val risk = abs(m.entry - m.sl)
            if (risk <= 0) return
            val (agree, reason) = brainVerdict(ctx, m)
            val usd = st.balance * st.riskPct / 100
            val lot = kotlin.math.floor(usd / (risk * st.contract) / 0.01) * 0.01
            val tp1 = if (m.tp1.isNaN()) m.entry + m.side * risk else m.tp1
            val tp2 = if (m.tp2.isNaN()) m.entry + m.side * risk * 2 else m.tp2
            val o = JSONObject().put("t", System.currentTimeMillis()).put("tf", m.tf).put("side", m.side)
                .put("entry", m.entry).put("sl", m.sl).put("tp1", tp1).put("tp2", tp2)
                .put("lot", lot).put("agree", agree).put("reason", reason)
                .put("status", "OPEN").put("r", 0.0)
            a.put(o)
            save(ctx, a)
            val follow = st.tgMode == "ALL" || (st.tgMode == "AGREE" && agree)
            if (follow) AutoTrader.request(ctx, TradeReq(m.side, m.entry, m.sl, tp2, "TG ${m.tf}", false, tp1 = tp1))
            else if (st.tgMode == "AGREE") AutoTrader.review(ctx, TradeReq(m.side, m.entry, m.sl, tp2, "TG ${m.tf}", false, tp1 = tp1),
                null, "สมอง ULTRA ไม่เห็นด้วยกับสัญญาณกลุ่ม: $reason")
            o.put("follow", follow)
            save(ctx, a)
            val side = if (m.side == 1) "BUY" else "SELL"
            st.addLog("[TG ${m.tf}] $side @${m.entry} SL ${m.sl} · ULTRA ${if (agree) "เห็นด้วย" else "ไม่เห็นด้วย"} ($reason)")
            notify(ctx,
                (if (follow) (if (m.side == 1) "🟢 " else "🔴 ") + "ตาม TG: $side ทอง ${m.tf} · lot %.2f".format(lot)
                 else "⏭️ ข้ามสัญญาณ TG: $side ${m.tf}"),
                "เข้า ${m.entry} · lot %.2f\nSL ${m.sl} → ถ้าโดน SL เสีย ~$%.2f\nTP1 $tp1 → ได้ ~$%.2f (ปิดครึ่งไม้)\nTP2 $tp2 → ครบ 2 เป้า ได้รวม ~$%.2f\n".format(
                    lot, risk * lot * st.contract, abs(tp1 - m.entry) * lot * st.contract * 0.5,
                    (abs(tp1 - m.entry) * 0.5 + abs(tp2 - m.entry) * 0.5) * lot * st.contract) +
                "ULTRA: ${if (agree) "✅ เห็นด้วย" else "❌ ไม่เห็นด้วย"} — $reason" +
                    if (follow) "\nกดเพื่อเปิด MT5" else "", follow)
            return
        }
        // updates: apply to the newest open trade of the same TF
        var idx = -1
        for (i in a.length() - 1 downTo 0) {
            val o = a.getJSONObject(i)
            if (o.getString("status") != "CLOSED" && (o.getString("tf") == m.tf || m.tf == "?")) { idx = i; break }
        }
        if (idx < 0) return
        val o = a.getJSONObject(idx)
        val entry = o.getDouble("entry"); val risk = abs(entry - o.getDouble("sl"))
        val r1 = abs(o.getDouble("tp1") - entry) / risk
        val r2 = abs(o.getDouble("tp2") - entry) / risk
        val cost = st.cost / risk
        val half = 0.5
        val riskUsd = risk * o.optDouble("lot", 0.0) * st.contract
        fun money(r: Double) = if (r >= 0) "ได้ ~$%.2f (%+.2fR)".format(r * riskUsd, r) else "เสีย ~$%.2f (%+.2fR)".format(-r * riskUsd, r)
        var msg = ""
        when (m.kind) {
            "TP1" -> { o.put("status", "TP1"); msg = "🎯 TP1 แล้ว (${m.tf}) — ปิดครึ่งไม้ ${money(half * r1)} แล้วเลื่อน SL มาที่ทุน $entry" }
            "TP2" -> { o.put("status", "CLOSED").put("r", half * r1 + half * r2 - cost).put("result", "TP2"); msg = "✅ TP2 แล้ว (${m.tf}) — ปิดไม้ทั้งหมด รวม ${money(o.getDouble("r"))}" }
            "SL" -> {
                val wasTp1 = o.getString("status") == "TP1"
                o.put("status", "CLOSED").put("r", (if (wasTp1) half * r1 else -1.0) - cost).put("result", "SL")
                msg = (if (wasTp1) "⚪ กลับมาที่ทุน (${m.tf}) — " else "❌ โดน SL (${m.tf}) ที่ ${m.price} — ") + "รวม ${money(o.getDouble("r"))}"
            }
            "BE" -> {
                val wasTp1 = o.getString("status") == "TP1"
                o.put("status", "CLOSED").put("r", (if (wasTp1) half * r1 else 0.0) - cost).put("result", "BE")
                msg = "⚪ กลับมาที่ทุน (${m.tf}) — ปิดเสมอตัว รวม ${money(o.getDouble("r"))}"
            }
        }
        save(ctx, a)
        val follow = st.tgMode == "ALL" || (st.tgMode == "AGREE" && o.getBoolean("agree"))
        if (o.getString("status") == "CLOSED" && o.optBoolean("follow", follow)) Forward.add(ctx, "TG", o.getDouble("r"))
        st.addLog("[TG ${m.tf}] $msg")
        if (follow) notify(ctx, msg, "ไม้ ${if (o.getInt("side") == 1) "BUY" else "SELL"} @$entry", true)
    }

    /** Text summary of both modes. */
    fun stats(ctx: Context): String {
        val a = trades(ctx)
        fun line(name: String, pick: (JSONObject) -> Boolean): String {
            var n = 0; var w = 0; var r = 0.0; var open = 0
            for (i in 0 until a.length()) {
                val o = a.getJSONObject(i)
                if (!pick(o)) continue
                if (o.getString("status") != "CLOSED") { open++; continue }
                n++; r += o.getDouble("r"); if (o.getDouble("r") > 0) w++
            }
            val win = if (n > 0) "%.0f%%".format(w * 100.0 / n) else "—"
            return "%s: ปิดแล้ว %d ไม้ · Win %s · %+.2fR · ค้าง %d".format(name, n, win, r, open)
        }
        val sb = StringBuilder()
        sb.append(line("ตามทันที") { true }).append('\n')
        sb.append(line("ตามเมื่อ ULTRA เห็นด้วย") { it.getBoolean("agree") })
        val last = (maxOf(0, a.length() - 5) until a.length()).reversed().map { a.getJSONObject(it) }
        if (last.isNotEmpty()) sb.append("\n\nล่าสุด:")
        for (o in last) {
            sb.append("\n${o.getString("tf")} ${if (o.getInt("side") == 1) "BUY" else "SELL"} @${o.getDouble("entry")} · ${o.getString("status")}")
            if (o.getString("status") == "CLOSED") sb.append(" %+.2fR".format(o.getDouble("r")))
            sb.append(if (o.getBoolean("agree")) " · ✅" else " · ❌")
        }
        return sb.toString()
    }

    private fun notify(ctx: Context, title: String, body: String, loud: Boolean) {
        SignalService.channels(ctx)
        TgBot.send(ctx, "📡 Gold AutoTrader (ตามสัญญาณกลุ่ม)\n$title\n" + body.replace("\nกดเพื่อเปิด MT5", ""))
        val open = PendingIntent.getActivity(ctx, 2,
            ctx.packageManager.getLaunchIntentForPackage("net.metaquotes.metatrader5") ?: Intent(ctx, MainActivity::class.java),
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT)
        val n = Notification.Builder(ctx, if (loud) SignalService.CH_SIG else SignalService.CH_RUN)
            .setSmallIcon(android.R.drawable.stat_notify_chat)
            .setContentTitle(title)
            .setContentText(body.lines().first())
            .setStyle(Notification.BigTextStyle().bigText(body))
            .setContentIntent(open)
            .setAutoCancel(true)
            .build()
        ctx.getSystemService(NotificationManager::class.java).notify((System.currentTimeMillis() % 100000).toInt() + 500000, n)
        if (loud) try {
            RingtoneManager.getRingtone(ctx, RingtoneManager.getDefaultUri(RingtoneManager.TYPE_NOTIFICATION))?.play()
        } catch (_: Exception) {}
    }
}

/** Reads Telegram notifications (only from Telegram apps, only messages that match the channel keyword). */
class TgListener : NotificationListenerService() {
    private val tgPackages = setOf("org.telegram.messenger", "org.telegram.messenger.web",
        "org.telegram.plus", "org.thunderdog.challegram", "org.telegram.messenger.beta")

    override fun onNotificationPosted(sbn: StatusBarNotification?) {
        val n = sbn ?: return
        if (n.packageName !in tgPackages) return
        val st = Store(this)
        if (st.tgMode == "OFF") return
        val ex = n.notification.extras
        val title = ex.getCharSequence(Notification.EXTRA_TITLE)?.toString() ?: ""
        val texts = ArrayList<String>()
        @Suppress("DEPRECATION")
        val msgs = ex.getParcelableArray(Notification.EXTRA_MESSAGES)
        if (msgs != null) {
            for (p in msgs) (p as? Bundle)?.getCharSequence("text")?.toString()?.let { texts.add(it) }
        }
        if (texts.isEmpty()) {
            (ex.getCharSequence(Notification.EXTRA_BIG_TEXT) ?: ex.getCharSequence(Notification.EXTRA_TEXT))
                ?.toString()?.let { texts.add(it) }
        }
        val key = st.tgKeyword.trim()
        val convo = ex.getCharSequence(Notification.EXTRA_CONVERSATION_TITLE)?.toString() ?: ""
        val fromChannel = key.isEmpty() || title.contains(key, true) || convo.contains(key, true)
        for (t in texts) {
            if (!fromChannel && !t.contains(key, true)) continue
            Thread { try { TgEngine.handle(this, t) } catch (_: Exception) {} }.start()
        }
    }
}
