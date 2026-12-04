package com.goldbot

import android.app.AlarmManager
import android.app.PendingIntent
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent

/**
 * Backup wake-up for news: Android may freeze the app's loop in deep sleep, but an
 * allow-while-idle alarm still fires (within a few minutes) and gets a short network window.
 * Fires at release −30 min and +16 min; the receiver runs the same newsWatch as the loop.
 */
class NewsAlarm : BroadcastReceiver() {
    override fun onReceive(ctx: Context, intent: Intent) {
        val pending = goAsync()
        Thread {
            try { SignalService.newsWatch(ctx.applicationContext) } catch (_: Exception) {}
            finally { pending.finish() }
        }.start()
    }

    companion object {
        fun schedule(ctx: Context, times: List<Long>) {
            val am = ctx.getSystemService(Context.ALARM_SERVICE) as AlarmManager
            val now = System.currentTimeMillis()
            for (t in times.take(20)) {
                for ((k, at) in listOf(0 to t - 30 * 60_000L, 1 to t + 16 * 60_000L)) {
                    if (at <= now) continue
                    val pi = PendingIntent.getBroadcast(ctx, ((t / 60_000L) % 100000).toInt() * 2 + k,
                        Intent(ctx, NewsAlarm::class.java), PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE)
                    try { am.setAndAllowWhileIdle(AlarmManager.RTC_WAKEUP, at, pi) } catch (_: Exception) {}
                }
            }
        }
    }
}
