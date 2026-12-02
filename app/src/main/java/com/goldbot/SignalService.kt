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
        const val CH_SIG = "signals"
        const val NOTI_RUN = 1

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

        /** One check: fetch candles, analyze, notify if a new signal appeared. Returns status text. */
        fun checkOnce(ctx: Context, notifyNew: Boolean): String {
            val st = Store(ctx)
            val cs = Market.candles(st.interval)
            if (cs.size < 260) return "ข้อมูลราคาไม่พอ"
            val an = ZoneEngine.analyze(cs, st.settings())
            val f = SimpleDateFormat("HH:mm", Locale.getDefault())
            val trend = when (an.trendUp) { true -> "ขาขึ้น"; false -> "ขาลง"; null -> "-" }
            val status = "ทอง ~%.2f · TF %s · เทรนด์ %s · โซนซื้อ %d · โซนขาย %d · เช็ค %s".format(
                an.price, st.interval, trend, an.demand.size, an.supply.size, f.format(Date()))
            val sig = an.signal
            if (sig != null && sig.time > st.lastSignalTime && notifyNew) {
                st.lastSignalTime = sig.time
                val risk = st.balance * st.riskPct / 100
                val lot = ZoneEngine.lotFor(risk, sig.risk, st.contractSize)
                val text = "%s ทอง @~%.2f | SL %.2f (ห่าง $%.2f) | TP %.2f | lot %.2f".format(
                    sig.side, sig.entry, sig.sl, sig.risk, sig.tp, lot)
                st.addLog(text)
                notifySignal(ctx, sig, lot)
            }
            st.status = status
            return status
        }

        private fun notifySignal(ctx: Context, s: Signal, lot: Double) {
            val open = PendingIntent.getActivity(ctx, 0,
                ctx.packageManager.getLaunchIntentForPackage("net.metaquotes.metatrader5")
                    ?: Intent(ctx, MainActivity::class.java),
                PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT)
            val title = (if (s.side == "BUY") "🟢 BUY" else "🔴 SELL") + " ทองคำ  lot %.2f".format(lot)
            val body = "เข้า ~%.2f\nSL %.2f (ห่าง $%.2f)\nTP %.2f\nกดเพื่อเปิด MT5".format(s.entry, s.sl, s.risk, s.tp)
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
                .notify((s.time / 1000).toInt(), n)
            try {
                RingtoneManager.getRingtone(ctx,
                    RingtoneManager.getDefaultUri(RingtoneManager.TYPE_NOTIFICATION))?.play()
            } catch (_: Exception) {}
        }
    }

    @Volatile private var alive = false
    private var wake: PowerManager.WakeLock? = null

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        channels(this)
        val open = PendingIntent.getActivity(this, 1, Intent(this, MainActivity::class.java),
            PendingIntent.FLAG_IMMUTABLE)
        val n = Notification.Builder(this, CH_RUN)
            .setSmallIcon(android.R.drawable.ic_popup_sync)
            .setContentTitle("Gold AutoTrader กำลังเฝ้าตลาด")
            .setContentText("เช็คราคาทองทุก 1 นาที")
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
            Thread { loop() }.start()
        }
        return START_STICKY
    }

    private fun loop() {
        val st = Store(this)
        var first = true
        while (alive && st.running) {
            try {
                if (goldMarketOpen()) {
                    // first run only records the current state so an old signal is not re-sent
                    checkOnce(this, notifyNew = true)
                    if (first) first = false
                } else {
                    st.status = "ตลาดทองปิด (เสาร์-อาทิตย์) — รอเปิด"
                }
            } catch (e: Exception) {
                st.status = "เชื่อมต่อราคาไม่ได้: ${e.javaClass.simpleName} — จะลองใหม่"
            }
            Thread.sleep(60_000)
        }
        stopSelf()
    }

    override fun onDestroy() {
        alive = false
        try { wake?.release() } catch (_: Exception) {}
        super.onDestroy()
    }
}
