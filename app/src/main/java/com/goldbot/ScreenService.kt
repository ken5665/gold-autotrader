package com.goldbot

import android.accessibilityservice.AccessibilityService
import android.graphics.Rect
import android.os.Handler
import android.os.Looper
import android.view.accessibility.AccessibilityEvent
import android.view.accessibility.AccessibilityNodeInfo

/**
 * Version 1: only reads the MT5 screen layout when the user asks for a scan.
 * It never taps anything yet. The scan result is used to build auto-trading in version 2.
 */
class ScreenService : AccessibilityService() {

    companion object {
        @Volatile var userMt5At = 0L
        /** when the bot last finished an MT5 visit (events right after it are MT5 itself, not the user) */
        @Volatile var botLeftAt = 0L
        @Volatile var instance: ScreenService? = null
        var lastPackage: String = ""

        fun scheduleScan(delayMs: Long, done: (String) -> Unit): Boolean {
            val s = instance ?: return false
            Handler(Looper.getMainLooper()).postDelayed({ done(s.dump()) }, delayMs)
            return true
        }
    }

    override fun onServiceConnected() {
        instance = this
    }

    override fun onAccessibilityEvent(event: AccessibilityEvent?) {
        event?.packageName?.let {
            lastPackage = it.toString()
            // the user (not the bot) is in MT5: remember it, so the strict mode checks for hand-opened trades afterwards
            // only real user actions count (taps, scrolls, screen changes) — MT5 refreshing prices after the bot's own
            // visit used to look like "the user was in MT5" and made the bot reopen MT5 again and again
            val userAction = event.eventType == AccessibilityEvent.TYPE_VIEW_CLICKED || event.eventType == AccessibilityEvent.TYPE_VIEW_LONG_CLICKED ||
                event.eventType == AccessibilityEvent.TYPE_VIEW_SCROLLED || event.eventType == AccessibilityEvent.TYPE_WINDOW_STATE_CHANGED
            if (AutoTrader.busy()) botLeftAt = System.currentTimeMillis()
            if (lastPackage == "net.metaquotes.metatrader5" && userAction && !AutoTrader.busy() && System.currentTimeMillis() - botLeftAt > 20_000L)
                userMt5At = System.currentTimeMillis()
        }
    }

    override fun onInterrupt() {}

    override fun onDestroy() {
        instance = null
        super.onDestroy()
    }

    fun dump(): String {
        val sb = StringBuilder()
        val dm = resources.displayMetrics
        sb.append("screen ${dm.widthPixels}x${dm.heightPixels} density ${dm.density}\n")
        val wins = windows
        if (wins.isNullOrEmpty()) {
            val root = rootInActiveWindow
            if (root == null) return sb.append("ไม่พบหน้าต่าง").toString()
            sb.append("== app ${root.packageName}\n")
            walk(root, 0, sb)
        } else {
            for (w in wins) {
                val root = w.root ?: continue
                if (root.packageName?.toString() == packageName) continue
                sb.append("== window type=${w.type} app=${root.packageName}\n")
                walk(root, 0, sb)
            }
        }
        return sb.toString()
    }

    private fun walk(n: AccessibilityNodeInfo, depth: Int, sb: StringBuilder) {
        if (depth > 40 || sb.length > 200_000) return
        val r = Rect()
        n.getBoundsInScreen(r)
        sb.append("  ".repeat(depth))
        sb.append(n.className?.toString()?.substringAfterLast('.') ?: "?")
        n.viewIdResourceName?.let { sb.append(" id=").append(it.substringAfter(":id/")) }
        n.text?.let { if (it.isNotBlank()) sb.append(" text=\"").append(it.toString().take(40)).append('"') }
        n.contentDescription?.let { if (it.isNotBlank()) sb.append(" desc=\"").append(it.toString().take(40)).append('"') }
        if (n.isClickable) sb.append(" [click]")
        if (n.isEditable) sb.append(" [edit]")
        if (n.isScrollable) sb.append(" [scroll]")
        sb.append(" ").append(r.toShortString()).append('\n')
        for (i in 0 until n.childCount) {
            val c = n.getChild(i) ?: continue
            walk(c, depth + 1, sb)
        }
    }
}
