package com.goldbot

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.media.RingtoneManager
import android.os.Build
import android.os.IBinder
import android.os.PowerManager
import java.text.SimpleDateFormat
import java.util.Calendar
import java.util.Date
import java.util.Locale
import java.util.TimeZone

/** Runs in the foreground, checks gold every minute, and alerts on new zone signals. */
class SignalService : Service() {

    companion object {
        const val CH_RUN = "running"
        /** The loop really runs (heartbeat within 3 minutes), not just the saved on/off flag. */
        fun alive(ctx: Context) = System.currentTimeMillis() - ctx.getSharedPreferences("goldbot", Context.MODE_PRIVATE).getLong("last_tick", 0) < 3 * 60_000L
        const val CH_SIG = "signals"
        const val NOTI_RUN = 1
        @Volatile var lastBrain: BrainResult? = null

        fun start(ctx: Context) {
            Store(ctx).running = true
            ctx.startForegroundService(Intent(ctx, SignalService::class.java))
        }

        fun stop(ctx: Context) {
            Store(ctx).running = false
            ctx.stopService(Intent(ctx, SignalService::class.java))
        }

        fun channels(ctx: Context) {
            val nm = ctx.getSystemService(NotificationManager::class.java)
            nm.createNotificationChannel(NotificationChannel(CH_RUN, "บอททำงานอยู่", NotificationManager.IMPORTANCE_LOW))
            val sig = NotificationChannel(CH_SIG, "สัญญาณเทรด", NotificationManager.IMPORTANCE_HIGH)
            sig.enableVibration(true)
            sig.vibrationPattern = longArrayOf(0, 400, 200, 400, 200, 400)
            nm.createNotificationChannel(sig)
        }

        /** Gold (XAUUSD) is closed from Friday ~22:00 UTC to Sunday ~22:00 UTC. */
        fun goldMarketOpen(): Boolean {
            val c = Calendar.getInstance(TimeZone.getTimeZone("UTC"))
            val d = c.get(Calendar.DAY_OF_WEEK)
            val h = c.get(Calendar.HOUR_OF_DAY)
            return when (d) {
                Calendar.SATURDAY -> false
                Calendar.FRIDAY -> h < 21
                Calendar.SUNDAY -> h >= 23
                else -> true
            }
        }

        fun quantText(r: BrainResult): String {
            val q = r.quant ?: return "Quant: —"
            val top = q.features.filter { it.third != 0.0 }.sortedByDescending { kotlin.math.abs(it.third * it.second) }.take(3)
                .joinToString(", ") { "${it.first} ${if (it.second * it.third >= 0) "▲" else "▼"}" }
            return "Quant (ระดมสมอง 10 ตัวชี้วัด): %+.2f · หลังสัญญาณแบบนี้ราคาขึ้น %.0f%% ของ %d ครั้ง".format(q.score, q.probUp * 100, q.similar) +
                (if (top.isNotEmpty()) "\nปัจจัยที่ได้น้ำหนัก: $top" else "\nยังไม่มีตัวชี้วัดไหนมีเปรียบทางสถิติ → ไม่เชื่อสัญญาณมาก") +
                (if (r.vetoed > 0) "\nQuant ยับยั้งไม้สวนทาง ${r.vetoed} ครั้งในผลย้อนหลัง" else "")
        }

        @Volatile var lastLiq: LiqMap? = null

        /** Today's plan in the user's style, prices shifted to the broker by the measured PAXG→broker offset. */
        fun planText(ctx: Context): String {
            val r = lastBrain ?: return "ยังไม่มีข้อมูลตลาด รอบอทเช็คราคา 1 รอบ"
            val lq = Liquidity.build(Market.candles("1h", 500))
            val off = ctx.getSharedPreferences("goldbot", Context.MODE_PRIVATE).getFloat("broker_off", 0f).toDouble()
            return TradePlan.text(lq, r.mainTrend, r.mainWhy, off)
        }

        /** Chart analysis summary for the morning message. */
        fun chartText(ctx: Context, r: BrainResult): String {
            val tf = Store(ctx).interval
            val (h1, h2) = Market.higher(tf)
            val q = r.quant
            return listOf(
                "สภาพตลาด: ${r.regimeTxt}",
                "เทรนด์: $tf${arrow(r.t1)} · $h1${arrow(r.t2)} · $h2${arrow(r.t3)}",
                "เทรนด์หลัก: ${r.mainTrend.th}" + (if (r.mainExhausted) " (ยืดเกินไป ระวังพักตัว)" else ""),
                "ความมั่นใจ: BUY %.0f / SELL %.0f".format(r.confL, r.confS),
                q?.let { "Quant: %+.2f · ML โอกาสขึ้น %.0f%%".format(it.score, it.mlProb * 100) } ?: "Quant: —",
                "โซน: " + (r.map?.zones?.takeLast(3)?.joinToString(" · ") { (if (it.demand) "ดีมานด์ " else "ซัพพลาย ") + "%.1f–%.1f".format(it.bot, it.top) } ?: "—"),
                "ท่าที่ใช้วันนี้: " + (if (r.active.isEmpty()) "—" else r.active.joinToString(" · "))
            ).joinToString("\n")
        }

        /** 30 min before each high-impact USD release: analysis; 15 min after: price reaction. Each sent once. */
        /**
         * Before each high-impact USD release (any time in the last 35 min, so a phone that slept through
         * the 30-min mark still gets it) and 15–90 min after. Releases at the same minute are one message.
         * A message counts as sent only when Telegram confirms it.
         */
        @Synchronized fun newsWatch(ctx: Context) {
            if (!TgBot.ready(ctx)) return
            val p = ctx.getSharedPreferences("goldbot", Context.MODE_PRIVATE)
            val sent = p.getString("news_sent", "")!!.split(",").filter { it.isNotEmpty() }.toMutableList()
            val now = System.currentTimeMillis()
            val off = p.getFloat("broker_off", 0f).toDouble()
            val r = lastBrain
            val main = r?.mainTrend ?: MainTrend.NEUTRAL
            for ((t, evs) in News.events(ctx).groupBy { it.t }) {
                val kPre = "pre$t"; val kPost = "post$t"
                if (t - now in 0..35 * 60_000L && kPre !in sent) {
                    if (TgBot.sendOk(ctx, NewsBrain.preGroup(evs, main, lastLiq, off, r?.pos != null, now))) sent.add(kPre)
                } else if (now - t in 0 until 15 * 60_000L && kPre !in sent) {
                    sent.add(kPre)   // too late for a preview; the reaction summary follows at +15 min
                }
                if (now - t in 15 * 60_000L..90 * 60_000L && kPost !in sent) {
                    val cs = try { Market.candles("1m", 180) } catch (_: Exception) { emptyList() }
                    if (cs.isNotEmpty() && TgBot.sendOk(ctx, NewsBrain.postGroup(evs, cs, main, lastLiq, off))) {
                        sent.add(kPost)
                        // (actual figures are looked up at +3 min by the live updates)
                    }
                }
            }
            // minute-by-minute updates around every release (high: −10, −1, +1, +3, +5, +30 · medium: −5, +5)
            for ((t, evs0) in News.eventsAll(ctx).groupBy { it.t }) {
                val high = evs0.any { it.impact == "High" }
                for ((stage, d) in NewsBrain.stages(high)) {
                    val at = t + d; val k = "$stage@$t"
                    if (k in sent || now < at || now - at > (if (stage == "T-1") 50_000L else 3 * 60_000L)) continue
                    val px = Market.price() ?: continue
                    val m1 = try { Market.candles("1m", 60) } catch (_: Exception) { emptyList() }
                    val pre = m1.lastOrNull { it.ct <= t }?.c ?: Double.NaN
                    val after = m1.filter { it.t >= t }
                    val hi = maxOf(after.maxOfOrNull { it.h } ?: px, px); val lo = minOf(after.minOfOrNull { it.l } ?: px, px)
                    val back = if (stage == "T-1") 5 else 30
                    val move = m1.lastOrNull { it.ct <= now - back * 60_000L }?.let { px - it.c } ?: Double.NaN
                    if (stage.startsWith("T+") && pre.isNaN()) continue
                    if (TgBot.sendOk(ctx, NewsBrain.live(stage, evs0, px, pre, hi, lo, move, lastLiq, off, main))) sent.add(k)
                    // actual figures at +3 min (only with a Claude key)
                    if (stage == "T+3") Thread {
                        AiBrain.quick(ctx, "คุณคือนักวิเคราะห์ข่าวเศรษฐกิจ ค้นเว็บหาตัวเลขจริงที่เพิ่งประกาศ ตอบภาษาไทย ข้อความล้วน ไม่เกิน 6 บรรทัด",
                            "ข่าวสหรัฐที่เพิ่งออก: " + evs0.joinToString(" · ") { "${it.title} (คาด ${it.forecast} ก่อน ${it.previous})" } +
                                "\nบอกตัวเลขจริงแต่ละตัว ดีกว่า/แย่กว่าคาด และกระทบดอลลาร์และทองทางไหน ถ้ายังหาไม่เจอให้บอกตรง ๆ")?.let { TgBot.sendOk(ctx, "📊 ตัวเลขจริง (AI ค้นเว็บ)\n$it") }
                    }.start()
                }
            }
            try { NewsBot.check(ctx, News.events(ctx).map { it.t }.distinct(), sent) } catch (_: Exception) {}
            p.edit().putString("news_sent", sent.takeLast(80).joinToString(",")).apply()
        }

        /** True when a release is close: the loop then runs every 10 s so the −1 / +1 minute updates are on time. */
        fun newsClose(ctx: Context): Boolean { val now = System.currentTimeMillis(); return News.eventsAll(ctx).any { it.t - now in -35 * 60_000L..12 * 60_000L } }

        /** /news: today's list plus the analysis of the next release. */
        fun newsText(ctx: Context): String {
            val now = System.currentTimeMillis()
            val ev = News.events(ctx)
            val next = ev.filter { it.t > now }.minByOrNull { it.t }
            val off = ctx.getSharedPreferences("goldbot", Context.MODE_PRIVATE).getFloat("broker_off", 0f).toDouble()
            val r = lastBrain
            return "📰 ข่าววันนี้\n" + NewsBrain.today(ev, now) + "\n\nปฏิทินข่าว: " + News.status(ctx) +
                (if (next != null) "\n\n— ข่าวถัดไป —\n" + NewsBrain.preGroup(ev.filter { it.t == next.t }, r?.mainTrend ?: MainTrend.NEUTRAL, lastLiq, off, r?.pos != null, now) else "")
        }

        /** Morning message after 08:00 Bangkok, once per day (force = send now). */
        fun morningBrief(ctx: Context, force: Boolean): String {
            val now = System.currentTimeMillis()
            val day = Session.dayKey(now)
            val p = ctx.getSharedPreferences("goldbot", Context.MODE_PRIVATE)
            if (!force && (!Session.open(now) || p.getInt("brief_day", -1) == day || !TgBot.ready(ctx))) return ""
            val r = lastBrain ?: return "ยังไม่มีข้อมูลตลาด"
            val msg = Store(ctx).let { s -> DailyBrief.build(day, s.balance, r.mainTrend, planText(ctx), News.upcoming(ctx), s.targetUsd(),
                chartText(ctx, r), NewsBrain.today(News.events(ctx), now), NightLab.lastReport(ctx).takeIf { p.getInt("lab_day", 0) == day } ?: "") }
            if (force) { p.edit().putInt("brief_day", day).apply(); return msg }
            if (TgBot.sendOk(ctx, msg)) p.edit().putInt("brief_day", day).apply()   // retried next minute if Telegram failed
            return msg
        }

        private fun arrow(v: Int) = when (v) { 1 -> "▲"; -1 -> "▼"; else -> "■" }

        /** One check: fetch candles, run the brain, notify new events. Returns status text. */
        fun checkOnce(ctx: Context, notifyNew: Boolean): String {
            val st = Store(ctx)
            val tf = st.interval
            val (h1, h2) = Market.higher(tf)
            val cs = Market.candles(tf, 1000)
            if (cs.size < 300) return "ข้อมูลราคาไม่พอ"
            val c1 = Market.candles(h1, 500)
            val c2 = Market.candles(h2, 500)
            News.refresh(ctx)
            val r = Brain(st.cfg()).run(cs, c1, c2, Market.eur(tf, 1000))
            lastBrain = r
            val lq = try { Liquidity.build(c1.ifEmpty { cs }) } catch (_: Exception) { null }
            lastLiq = lq
            st.riskDyn = r.riskDyn
            val f = SimpleDateFormat("HH:mm", Locale.getDefault())

            val status = "ทอง ~%.2f · TF %s · เช็ค %s".format(r.price, tf, f.format(Date()))
            val pos = r.pos?.let {
                "%s %s · %.2f lot\nเข้า %.2f · SL %.2f%s · TP1 %.2f%s · TP2 %.2f".format(
                    if (it.side == 1) "🟢 BUY" else "🔴 SELL", it.module, it.lot, it.entry, it.sl,
                    if (it.hit1) " (ทุน)" else "", it.tp1, if (it.hit1) " ✓" else "", it.tp2)
            } ?: "รอสัญญาณ"
            st.dash = listOf(
                "สภาพตลาด: ${r.regimeTxt}",
                "เทรนด์: $tf${arrow(r.t1)}  $h1${arrow(r.t2)}  $h2${arrow(r.t3)}",
                "Confidence: BUY %.0f / SELL %.0f".format(r.confL, r.confS),
                "ท่าที่ใช้ตอนนี้: " + (if (r.active.isEmpty()) "—" else r.active.joinToString(" · ")),
                "ท่าที่พัก (ผลแย่): " + (if (r.paused.isEmpty()) "—" else r.paused.joinToString(" · ")),
                "สถานะ: ${r.guard}",
                "เวลาเทรด: 08:00–00:00 น. " + (if (Session.open(System.currentTimeMillis())) "(อยู่ในเวลา ✅)" else "(นอกเวลา บอทไม่เข้าไม้ 😴)"),
                "สภาพคล่อง: " + (lq?.let { l -> "บน " + (l.above()?.let { "%s %.2f".format(it.first, it.second) } ?: "—") +
                    " · ล่าง " + (l.below()?.let { "%s %.2f".format(it.first, it.second) } ?: "—") } ?: "—"),
                "เทรนด์หลัก ($h2): ${r.mainTrend.th}" + (if (r.mainExhausted) " · ⚠️ ยืดเกินไป (เปิดให้สวนได้ครึ่งขนาด)" else "") + "\n  " + r.mainWhy +
                    "\n  ผลย้อนหลัง: กันไม้สวนเทรนด์ ${r.trendBlocked} ครั้ง · อนุญาตสวนแบบยืดหยุ่น ${r.counterTrades} ไม้",
                "",
                quantText(r),
                "โซน: " + (r.map?.zones?.joinToString(" · ") { (if (it.demand) "D " else "S ") + "%.1f–%.1f".format(it.bot, it.top) } ?: "—"),
                "บริหารเงิน: เสี่ยง %.2f%% ต่อไม้ · ".format(r.riskDyn) + r.riskWhy,
                "ข่าวแรง USD ถัดไป: " + News.upcoming(ctx),
                "ปฏิทินข่าว: " + News.status(ctx),
                Forward.summary(ctx, AutoTrader.source(ctx)),
                "ML: ทายถูก %.0f%% นอกตัวอย่าง (%d ครั้ง) · ตอนนี้โอกาสขึ้น %.0f%%".format(
                    (r.quant?.mlAccuracy ?: 0.0) * 100, r.quant?.mlTested ?: 0, (r.quant?.mlProb ?: 0.5) * 100),
                "",
                "Position: $pos",
                "",
                "เงินจำลอง: $%,.2f · DD สูงสุด %.1f%%".format(r.equity, r.maxDD),
                "เสี่ยงไม้ถัดไป: $%.2f · วันนี้ %.2fR".format(r.nextRiskUsd, r.dayR),
                "ไม้ล่าสุด: ${r.lastResult}"
            ).joinToString("\n")
            val sb = StringBuilder()
            sb.append("รวม %d ไม้ · Win %s · R รวม %.2f\n".format(r.trades,
                if (r.trades > 0) "%.0f%%".format(r.wins * 100.0 / r.trades) else "—", r.totalR))
            for (m in r.mods) {
                sb.append("\n%-9s %3d ไม้ · Win %s · %+.2fR%s".format(m.name, m.n,
                    if (m.n > 0) "%.0f%%".format(m.win * 100.0 / m.n) else "—", m.r, if (m.paused) " ⏸" else ""))
            }
            st.report = sb.toString()

            // notify only events of the newest closed candle that were not sent yet
            for (e in r.events.filter { it.time == r.lastTime && it.time > st.lastEventTime }) {
                st.addLog("[${e.module}] " + e.text)
                if (notifyNew) notifyEvent(ctx, e)
                if (notifyNew && e.kind == "SKIP")
                    AutoTrader.review(ctx, TradeReq(e.side, e.price, e.sl, e.tp2, "ULTRA ${e.module}", true, tp1 = e.tp1, sizeMult = 0.5),
                        null, "สมอง ULTRA เจอท่า ${e.module} แต่ไม่เข้าเอง: ${e.text}")
                if (notifyNew && e.kind == "ENTRY")
                    AutoTrader.request(ctx, TradeReq(e.side, e.price, e.sl, e.tp2, "ULTRA ${e.module}", true, tp1 = e.tp1, sizeMult = e.size))
                if (e.kind == "EXIT") Forward.add(ctx, "ULTRA", e.r)
            }
            if (r.events.any { it.time == r.lastTime }) st.lastEventTime = r.lastTime
            st.status = status
            return status
        }

        private fun notifyEvent(ctx: Context, e: BrainEvent) {
            val open = PendingIntent.getActivity(ctx, 0,
                ctx.packageManager.getLaunchIntentForPackage("net.metaquotes.metatrader5")
                    ?: Intent(ctx, MainActivity::class.java),
                PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT)
            val side = if (e.side == 1) "BUY" else "SELL"
            if (e.kind == "SKIP") return
            if (e.kind == "TREND") {
                val n = Notification.Builder(ctx, CH_SIG).setSmallIcon(android.R.drawable.stat_notify_more)
                    .setContentTitle("🔄 " + e.text).setContentText("บอทจะเทรดตามทิศใหม่ และจำกัดไม้สวนทาง").setAutoCancel(true).build()
                ctx.getSystemService(NotificationManager::class.java).notify(((e.time / 1000) % 100000).toInt() * 10 + 9, n)
                TgBot.send(ctx, "🔄 " + e.text)
                return
            }
            val title = when (e.kind) {
                "ENTRY" -> (if (e.side == 1) "🟢 " else "🔴 ") + "$side ทองคำ · ${e.module} · lot %.2f".format(e.lot)
                "TP1" -> "🎯 TP1 แล้ว ($side ${e.module})"
                else -> (if (e.r > 0) "✅ " else "❌ ") + "ปิดไม้ $side ${e.module}"
            }
            val k = Store(ctx).contract * e.lot           // USD per 1.0 price move
            val dist = kotlin.math.abs(e.price - e.sl)
            val body = when (e.kind) {
                "ENTRY" -> ("เข้า ~%.2f · lot %.2f\nSL %.2f → ถ้าโดน SL เสีย ~$%.2f\nTP1 %.2f → ได้ ~$%.2f (ปิดครึ่งไม้)\n" +
                    "TP2 %.2f → ถ้าครบทั้ง 2 เป้า ได้รวม ~$%.2f\nกดเพื่อเปิด MT5").format(
                    e.price, e.lot, e.sl, dist * k, e.tp1, kotlin.math.abs(e.tp1 - e.price) * k * 0.5,
                    e.tp2, (kotlin.math.abs(e.tp1 - e.price) * 0.5 + kotlin.math.abs(e.tp2 - e.price) * 0.5) * k)
                "TP1" -> "ปิดครึ่งไม้ ได้ ~$%.2f แล้วเลื่อน SL มาที่ราคาเข้า (%.2f) ไม้ที่เหลือไม่ขาดทุนแล้ว".format(
                    kotlin.math.abs(e.tp1 - e.sl) * k * 0.5, e.sl)
                else -> (if (e.r >= 0) "💵 " else "💸 ") + e.text
            }
            TgBot.send(ctx, "🤖 Gold AutoTrader (ULTRA)\n$title\n" + body.replace("\nกดเพื่อเปิด MT5", ""))
            val n = Notification.Builder(ctx, CH_SIG)
                .setSmallIcon(android.R.drawable.stat_notify_more)
                .setContentTitle(title)
                .setContentText(body.lines().first())
                .setStyle(Notification.BigTextStyle().bigText(body))
                .setContentIntent(open)
                .setAutoCancel(true)
                .setCategory(Notification.CATEGORY_ALARM)
                .build()
            ctx.getSystemService(NotificationManager::class.java)
                .notify(((e.time / 1000) % 100000).toInt() * 10 + e.kind.length, n)
            try {
                RingtoneManager.getRingtone(ctx,
                    RingtoneManager.getDefaultUri(RingtoneManager.TYPE_NOTIFICATION))?.play()
            } catch (_: Exception) {}
        }
    }

    @Volatile private var alive = false
    private var wake: PowerManager.WakeLock? = null
    private var wifi: android.net.wifi.WifiManager.WifiLock? = null

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        channels(this)
        val open = PendingIntent.getActivity(this, 1, Intent(this, MainActivity::class.java),
            PendingIntent.FLAG_IMMUTABLE)
        val n = Notification.Builder(this, CH_RUN)
            .setSmallIcon(android.R.drawable.ic_popup_sync)
            .setContentTitle("Gold AutoTrader กำลังเฝ้าตลาด")
            .setContentText("สมอง ULTRA เช็คราคาทองทุก 1 นาที")
            .setContentIntent(open)
            .setOngoing(true)
            .build()
        if (Build.VERSION.SDK_INT >= 34) {
            startForeground(NOTI_RUN, n, ServiceInfo.FOREGROUND_SERVICE_TYPE_SPECIAL_USE)
        } else {
            startForeground(NOTI_RUN, n)
        }
        if (!alive) {
            alive = true
            wake = getSystemService(PowerManager::class.java)
                .newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "goldbot:loop").apply { acquire() }
            try {
                @Suppress("DEPRECATION")
                wifi = (applicationContext.getSystemService(WIFI_SERVICE) as android.net.wifi.WifiManager)
                    .createWifiLock(android.net.wifi.WifiManager.WIFI_MODE_FULL_HIGH_PERF, "goldbot:wifi").apply { acquire() }
            } catch (_: Exception) {}
            Thread { loop() }.start()
        }
        return START_STICKY
    }

    private fun loop() {
        val st = Store(this)
        var lastCheckAt = 0L
        while (alive && st.running) {
            // news, morning message and Telegram commands must not depend on the price feed working
            try { News.refresh(this) } catch (_: Exception) {}
            try { newsWatch(this) } catch (_: Exception) {}
            try { TgBot.poll(this) } catch (_: Exception) {}
            try { Manager.tick(this) } catch (_: Exception) {}
            try {
                if (goldMarketOpen() && System.currentTimeMillis() - lastCheckAt >= 55_000L) {
                    lastCheckAt = System.currentTimeMillis()
                    checkOnce(this, notifyNew = true)
                    try { ZoneWatch.tick(this) } catch (_: Exception) {}
                    try { LevelWatch.tick(this) } catch (_: Exception) {}
                    try { MeetDesk.tick(this) } catch (_: Exception) {}
                    // plan mode sends one short plan instead of the chart-story messages
                    if (!PlanDesk.on(this)) try { StoryWatch.tick(this) } catch (_: Exception) {}
                    try { PlanDesk.tick(this) } catch (_: Exception) {}
                    try { morningBrief(this, false) } catch (_: Exception) {}
                } else {
                    st.status = "ตลาดทองปิด (เสาร์-อาทิตย์) — รอเปิด"
                }
            } catch (e: Exception) {
                st.status = "เชื่อมต่อราคาไม่ได้ (มือถือตัดเน็ตแอปตอนอยู่เบื้องหลัง) — จะลองใหม่ใน 20 วิ"
                Thread.sleep(20_000)
                continue
            }
            // near a release run every 10 s so the last-minute and first-minute updates land on time
            Thread.sleep(if (try { newsClose(this) } catch (_: Exception) { false }) 10_000L else 60_000L)
        }
        stopSelf()
    }

    override fun onDestroy() {
        alive = false
        try { wake?.release() } catch (_: Exception) {}
        try { wifi?.release() } catch (_: Exception) {}
        super.onDestroy()
    }
}
