package com.goldbot

import android.content.Context

/**
 * Watches supply/demand zones, reversals and breakouts on M5 … D1 and alerts the Telegram group by itself.
 * Each timeframe is fetched only after a new candle has closed. Alerts: 08:00–24:00, one message per check,
 * at most 10 per hour, never the same zone/event twice. M5 only alerts reversals and zone breaks (too noisy otherwise).
 */
object ZoneWatch {
    val TFS = listOf("5m", "15m", "1h", "4h", "1d")
    private val nextAt = HashMap<String, Long>()
    @Volatile var latest: Map<String, List<SDZone>> = emptyMap()
    @Volatile var lastPrice = 0.0
    /** latest RSI4 per timeframe (last 3 closed candles) */
    @Volatile var rsi4: Map<String, List<Double>> = emptyMap()

    private fun prefs(ctx: Context) = ctx.getSharedPreferences("goldbot", Context.MODE_PRIVATE)
    fun on(ctx: Context) = prefs(ctx).getBoolean("zones_on", true)
    fun setOn(ctx: Context, v: Boolean) = prefs(ctx).edit().putBoolean("zones_on", v).apply()

    fun tick(ctx: Context) {
        val now = System.currentTimeMillis()
        val p = prefs(ctx); val off = p.getFloat("broker_off", 0f).toDouble()
        val main = SignalService.lastBrain?.mainTrend ?: MainTrend.NEUTRAL
        val msgs = ArrayList<String>()
        val map = HashMap(latest)
        for (tf in TFS) {
            if (now < (nextAt[tf] ?: 0L)) continue
            val cs = try { Market.candles(tf, 400) } catch (_: Exception) { nextAt[tf] = now + 60_000L; continue }
            if (cs.size < 40) { nextAt[tf] = now + 60_000L; continue }
            nextAt[tf] = cs.last().ct + TwelveParse.tfMs(tf) + 5_000L
            map[tf] = ZoneScan.zones(cs, tf); lastPrice = cs.last().c
            val r4 = ZoneScan.rsi4(cs); rsi4 = HashMap(rsi4).apply { put(tf, r4) }
            if (!on(ctx) || !Session.open(now) || now - cs.last().ct > 10 * 60_000L) continue
            val atr = ZoneScan.atr(cs)
            // the condition on the zone card has just been met on H1
            if (tf == "1h") for (z in ZonePlans.plans(cs.filter { Story.goldOpen(it.t) }, map["4h"] ?: emptyList()))
                if (z.state == ZoneState.READY && fresh(ctx, "READY|${z.zone.t}|${z.dir}|${cs.last().t / 28_800_000L}", now)) msgs.add(0, ZonePlans.ready(z, cs.last().c, off))
            if (tf == "15m" || tf == "1h" || tf == "4h") Structure.flip(cs, tf)?.let { f ->
                if (tf == "15m" && f.stage == "CONFIRM") return@let            // M15 only for early warnings
                if (fresh(ctx, "FLIP|$tf|${f.stage}|${f.dir}|${f.level.toLong()}", now)) {
                    msgs.add(0, Structure.text(f, main, off))
                    if (tf != "15m") p.edit().putLong("flip_at_${f.dir}", now).putString("flip_txt_${f.dir}", "${ZoneScan.tfName(tf)} ${f.stage}").apply()
                }
            }
            for (e in ZoneScan.events(cs, tf, touches = tf != "5m" && tf != "15m")) {
                if (tf == "5m" && e.kind == "SWING") continue
                // fewer, better alerts on the small timeframes: M5 needs ★★★, M15 ★★
                val st = ZoneScan.stars(e, main, r4)
                if (tf == "5m" && st < 3 || tf == "15m" && st < 2) continue
                if (!fresh(ctx, e.key, now)) continue
                msgs.add(ZoneScan.alert(e, map[tf] ?: emptyList(), main, off, atr, r4))
            }
        }
        latest = map
        if (msgs.isEmpty()) return
        val hour = now / 3_600_000L
        if (p.getLong("zone_hr", 0) != hour) p.edit().putLong("zone_hr", hour).putInt("zone_n", 0).apply()
        val room = 10 - p.getInt("zone_n", 0); if (room <= 0) return
        val send = msgs.take(room)
        p.edit().putInt("zone_n", p.getInt("zone_n", 0) + send.size).apply()
        if (PlanDesk.on(ctx)) return      // plan mode: levels are still tracked for the checks, but only the plan is announced
        TgBot.send(ctx, "🧱 โครงสร้าง/ดีมาน/ซัพพลาย อัปเดต\n\n" + send.joinToString("\n") + "\n(แจ้งเตือนอัตโนมัติ ไม่ใช่คำสั่งเทรด — บอทเข้าไม้เองเฉพาะเมื่อผ่านเช็คลิสต์)")
        ZoneCard.push(ctx)
    }

    /** true the first time a key is seen (kept 3 days). */
    private fun fresh(ctx: Context, key: String, now: Long): Boolean {
        val p = prefs(ctx)
        val keep = (p.getString("zone_seen", "") ?: "").split(";").filter { it.isNotBlank() }
            .mapNotNull { s -> s.substringAfterLast("@").toLongOrNull()?.let { t -> if (now - t < 3 * 86_400_000L) s else null } }
        if (keep.any { it.substringBeforeLast("@") == key }) return false
        p.edit().putString("zone_seen", (keep.takeLast(300) + "$key@$now").joinToString(";")).apply()
        return true
    }

    /** /zones: nearest demand and supply per timeframe. */
    fun text(ctx: Context): String {
        val off = prefs(ctx).getFloat("broker_off", 0f).toDouble()
        if (latest.isEmpty()) return "🧱 ยังไม่มีข้อมูลโซน — รอบอททำงานสัก 1–2 นาที"
        val px = SignalService.lastBrain?.price ?: lastPrice
        val sb = StringBuilder("🧱 ดีมาน/ซัพพลาย ทุกกรอบเวลา (ราคา %.2f)\n".format(px + off))
        for (tf in TFS.reversed()) {
            val zs = latest[tf] ?: continue
            val (dem, sup) = ZoneScan.nearest(zs, px)
            sb.append("\n[${ZoneScan.tfName(tf)}]" + (rsi4[tf]?.lastOrNull()?.let { " RSI4 %.0f %s".format(it, ZoneScan.rsi4Label(it)) } ?: "") + "\n")
            sup.reversed().forEach { sb.append("  🔴 ซัพพลาย %.2f–%.2f%s\n".format(it.lo + off, it.hi + off, if (it.tests == 0) " · สด" else " · ทดสอบ ${it.tests}")) }
            if (sup.isEmpty()) sb.append("  🔴 ไม่มีซัพพลายเหนือราคา\n")
            dem.forEach { sb.append("  🟢 ดีมาน %.2f–%.2f%s\n".format(it.lo + off, it.hi + off, if (it.tests == 0) " · สด" else " · ทดสอบ ${it.tests}")) }
            if (dem.isEmpty()) sb.append("  🟢 ไม่มีดีมานใต้ราคา\n")
        }
        sb.append("\nแจ้งเตือนอัตโนมัติ: ${if (on(ctx)) "เปิด (/zones_off ปิด)" else "ปิด (/zones_on เปิด)"}")
        return sb.toString()
    }
}
