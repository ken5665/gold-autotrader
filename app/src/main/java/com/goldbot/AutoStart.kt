package com.goldbot

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent

/** Restarts the market watcher after an app update or a phone restart, if it was switched on before. */
class AutoStart : BroadcastReceiver() {
    override fun onReceive(ctx: Context, intent: Intent) {
        if (intent.action != Intent.ACTION_MY_PACKAGE_REPLACED && intent.action != Intent.ACTION_BOOT_COMPLETED) return
        if (!Store(ctx).running) return
        val err = try { SignalService.start(ctx.applicationContext); null } catch (e: Exception) { e.javaClass.simpleName }
        val what = if (intent.action == Intent.ACTION_BOOT_COMPLETED) "มือถือเพิ่งเปิดเครื่องใหม่" else "อัปเดตแอปเสร็จ"
        // only claim it is back when the service actually started; the heartbeat watchdog reports if it dies later
        TgBot.send(ctx, if (err == null) "🔄 $what — บอทกลับมาเฝ้าตลาดแล้ว" else "⚠️ $what แต่เริ่มบอทเองไม่ได้ ($err) — เปิดแอป Gold AutoTrader หนึ่งครั้งเพื่อเริ่มใหม่")
    }
}
