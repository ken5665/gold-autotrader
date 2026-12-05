package com.goldbot

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent

/** Restarts the market watcher after an app update or a phone restart, if it was switched on before. */
class AutoStart : BroadcastReceiver() {
    override fun onReceive(ctx: Context, intent: Intent) {
        if (intent.action != Intent.ACTION_MY_PACKAGE_REPLACED && intent.action != Intent.ACTION_BOOT_COMPLETED) return
        if (!Store(ctx).running) return
        try { SignalService.start(ctx.applicationContext) } catch (_: Exception) {}
        TgBot.send(ctx, if (intent.action == Intent.ACTION_BOOT_COMPLETED) "🔄 มือถือเพิ่งเปิดเครื่องใหม่ — บอทกลับมาเฝ้าตลาดแล้ว" else "🔄 อัปเดตแอปเสร็จ — บอทกลับมาเฝ้าตลาดแล้ว")
    }
}
