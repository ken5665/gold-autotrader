package com.goldbot

import android.accessibilityservice.AccessibilityService
import android.app.Activity
import android.content.Context
import android.content.Intent
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.view.WindowManager
import android.view.accessibility.AccessibilityNodeInfo
import java.util.Calendar
import java.util.Locale
import java.util.concurrent.Executors
import kotlin.math.abs
import kotlin.math.floor

/** One order to place in MT5. Prices are either broker prices (Telegram) or PAXG prices (ULTRA). */
data class TradeReq(
    val side: Int, val entry: Double, val sl: Double, val tp: Double,
    val source: String, val paxgPrices: Boolean
)

/**
 * Places market orders in the MetaTrader 5 Android app through the accessibility service.
 * Flow (from the user's own screen scans):
 *   Chart tab → "Pending Order" sheet (reads current price) → "Market Execution"
 *   → classic order screen: amount_edit, sl/price_edit, tp/price_edit → BUY/SELL BY MARKET
 */
object AutoTrader {
    private const val PKG = "net.metaquotes.metatrader5"
    private const val ID = "$PKG:id/"
    private val worker = Executors.newSingleThreadExecutor()

    private fun prefs(ctx: Context) = ctx.getSharedPreferences("goldbot", Context.MODE_PRIVATE)
    fun enabled(ctx: Context) = prefs(ctx).getBoolean("auto_on", false)
    fun setEnabled(ctx: Context, v: Boolean) = prefs(ctx).edit().putBoolean("auto_on", v).apply()
    fun symbol(ctx: Context) = prefs(ctx).getString("mt5_symbol", "XAUUSD")!!
    fun setSymbol(ctx: Context, v: String) = prefs(ctx).edit().putString("mt5_symbol", v.trim()).apply()
    /** Which signals are traded automatically: TG, ULTRA or BOTH */
    fun source(ctx: Context) = prefs(ctx).getString("auto_src", "TG")!!
    fun setSource(ctx: Context, v: String) = prefs(ctx).edit().putString("auto_src", v).apply()
    fun lastLog(ctx: Context) = prefs(ctx).getString("auto_log", "")!!

    private fun log(ctx: Context, s: String) {
        val old = lastLog(ctx).lines().take(30).joinToString("\n")
        val t = String.format(Locale.US, "%tH:%<tM", Calendar.getInstance())
        prefs(ctx).edit().putString("auto_log", "$t $s\n$old").apply()
    }

    private fun tradesToday(ctx: Context): Int {
        val p = prefs(ctx)
        val today = Calendar.getInstance().get(Calendar.DAY_OF_YEAR)
        if (p.getInt("auto_day", -1) != today) p.edit().putInt("auto_day", today).putInt("auto_cnt", 0).apply()
        return p.getInt("auto_cnt", 0)
    }

    private fun countTrade(ctx: Context) = prefs(ctx).edit().putInt("auto_cnt", tradesToday(ctx) + 1).apply()

    /** Lot from the portfolio: 1% risk; if that is below 0.01, use 0.01 only when the loss stays ≤ 10%. */
    fun lotFor(ctx: Context, dist: Double): Pair<Double, String?> {
        val st = Store(ctx)
        val perLot = dist * st.contract
        if (perLot <= 0) return 0.0 to "SL ผิดปกติ"
        val lot = floor(st.balance * st.riskPct / 100 / perLot / 0.01) * 0.01
        if (lot >= 0.01) return lot to null
        val minLoss = 0.01 * perLot
        return if (minLoss <= st.balance * 0.10) 0.01 to null
        else 0.0 to "lot ขั้นต่ำ 0.01 จะเสีย ~$%.2f ถ้าโดน SL (เกิน 10%% ของพอร์ต $%.2f)".format(minLoss, st.balance)
    }

    /** Queue an order. dryRun = fill everything but do not press BUY/SELL. */
    fun request(ctx: Context, r: TradeReq, dryRun: Boolean = false) {
        val app = ctx.applicationContext
        if (!dryRun && !enabled(app)) return
        if (!dryRun) {
            val src = source(app)
            val isTg = r.source.startsWith("TG")
            if (src == "TG" && !isTg || src == "ULTRA" && isTg) return
        }
        worker.execute {
            val msg = try { execute(app, r, dryRun) } catch (e: Exception) { "❌ ผิดพลาด: ${e.javaClass.simpleName} ${e.message ?: ""}" }
            log(app, msg)
            if (!dryRun) TgBot.send(app, "🤖 สั่งเทรดใน MT5\n$msg")
            Handler(Looper.getMainLooper()).post {
                android.widget.Toast.makeText(app, msg.lines().first(), android.widget.Toast.LENGTH_LONG).show()
            }
        }
    }

    // ---------------------------------------------------------------- accessibility helpers
    private fun svc() = ScreenService.instance
    private fun root(): AccessibilityNodeInfo? {
        val s = svc() ?: return null
        s.windows?.forEach { w -> w.root?.let { if (it.packageName == PKG) return it } }
        return s.rootInActiveWindow?.takeIf { it.packageName == PKG }
    }
    private fun byId(node: AccessibilityNodeInfo?, id: String) =
        node?.findAccessibilityNodeInfosByViewId(ID + id)?.firstOrNull()
    private fun find(id: String) = byId(root(), id)
    private fun byText(text: String) =
        root()?.findAccessibilityNodeInfosByText(text)?.firstOrNull { it.text?.toString()?.trim() == text }

    private fun click(n: AccessibilityNodeInfo?): Boolean {
        var x = n
        while (x != null) {
            if (x.isClickable) return x.performAction(AccessibilityNodeInfo.ACTION_CLICK)
            x = x.parent
        }
        return false
    }

    private fun setText(n: AccessibilityNodeInfo?, v: String): Boolean {
        if (n == null) return false
        n.performAction(AccessibilityNodeInfo.ACTION_FOCUS)
        val b = Bundle().apply { putCharSequence(AccessibilityNodeInfo.ACTION_ARGUMENT_SET_TEXT_CHARSEQUENCE, v) }
        return n.performAction(AccessibilityNodeInfo.ACTION_SET_TEXT, b)
    }

    private fun waitFor(id: String, ms: Long = 6000): AccessibilityNodeInfo? {
        val end = System.currentTimeMillis() + ms
        while (System.currentTimeMillis() < end) {
            find(id)?.let { return it }
            Thread.sleep(300)
        }
        return null
    }

    /** Save what MT5 shows right now, so a failed run can be diagnosed from "แชร์ผลหน้าจอ". */
    private fun snap(ctx: Context, step: String) {
        ScreenService.instance?.let { Store(ctx).lastScan = "STEP: $step\n" + it.dump() }
    }

    private fun back() { svc()?.performGlobalAction(AccessibilityService.GLOBAL_ACTION_BACK); Thread.sleep(700) }
    /** MT5 writes "3 658.41" with a thin/no-break space as thousands separator, and may use a unicode minus. */
    private fun clean(s: String) = s.replace('\u2212', '-').replace(Regex("[^0-9.\\-]"), "")
    private fun num(s: CharSequence?) = s?.toString()?.let { clean(it) }?.toDoubleOrNull()
    private fun fmt(v: Double) = String.format(Locale.US, "%.2f", v)

    // ---------------------------------------------------------------- bottom-sheet order form
    private fun money(t: CharSequence?): Double? =
        clean((t?.toString() ?: "").substringBefore("USD").substringBefore("THB")).toDoubleOrNull()

    private fun expandSheet() {
        val sc = find("trade_dialog_scroll") ?: return
        var n: AccessibilityNodeInfo? = sc
        repeat(3) {
            n?.performAction(AccessibilityNodeInfo.AccessibilityAction.ACTION_EXPAND.id)
            n = n?.parent
        }
        Thread.sleep(800)
        if (find("bid_price") == null) {
            // drag the handle upwards as a last resort
            val h = find("drag_handle") ?: return
            val b = android.graphics.Rect(); h.getBoundsInScreen(b)
            val path = android.graphics.Path().apply { moveTo(b.exactCenterX(), b.exactCenterY()); lineTo(b.exactCenterX(), 300f) }
            val g = android.accessibilityservice.GestureDescription.Builder()
                .addStroke(android.accessibilityservice.GestureDescription.StrokeDescription(path, 0, 500)).build()
            svc()?.dispatchGesture(g, null, null)
            Thread.sleep(1200)
        }
    }

    private fun inSheet(id: String) = byId(find("trade_dialog_scroll"), id) ?: find(id)

    /** Submit button in the sheet whose text says BUY / SELL (not the order-type chips). */
    private fun submitButton(side: Int): AccessibilityNodeInfo? {
        val sheet = find("trade_dialog_scroll") ?: return null
        val want = if (side == 1) listOf("BUY", "ซื้อ") else listOf("SELL", "ขาย")
        val out = ArrayList<AccessibilityNodeInfo>()
        fun walk(n: AccessibilityNodeInfo) {
            val t = n.text?.toString()?.uppercase() ?: ""
            val id = n.viewIdResourceName ?: ""
            if (n.isClickable && !id.endsWith("action_text") && want.any { t.contains(it) } &&
                !t.contains("LIMIT") && !t.contains("STOP")) out.add(n)
            for (i in 0 until n.childCount) n.getChild(i)?.let { walk(it) }
        }
        walk(sheet)
        return out.firstOrNull()
    }

    fun sheet(ctx: Context, r: TradeReq, dry: Boolean, sym: String): String {
        val side = if (r.side == 1) "BUY" else "SELL"
        fun abort(m: String): String { snap(ctx, "ยกเลิก: $m"); back(); back(); return m }
        find("trade_dialog_scroll")?.performAction(AccessibilityNodeInfo.ACTION_SCROLL_FORWARD)
        Thread.sleep(800)
        val name = inSheet("symbol_name")?.text?.toString() ?: ""
        if (!name.startsWith(sym, true)) return abort("❌ แผ่นออเดอร์เป็น \"$name\" ไม่ใช่ $sym — ยกเลิก")
        // MT5 only shows Bid/Ask when the sheet is fully open; touching an input field opens it.
        fun openSheet() {
            inSheet("volume_lots_input")?.let {
                it.performAction(AccessibilityNodeInfo.ACTION_CLICK)
                setText(it, "0.01")
            }
            Thread.sleep(700)
            if (inSheet("sl_input") == null) { click(inSheet("add_stops_btn")); Thread.sleep(1000) }
            inSheet("stops_mode_price")?.let { if (!it.isChecked) { click(it); Thread.sleep(400) } }
            if (inSheet("bid_price") == null) expandSheet()
        }
        openSheet()
        var pxOrNull: Double? = null
        var raw = ""
        for (k in 0 until 6) {
            val id = if (r.side == 1) "ask_price" else "bid_price"
            val node = inSheet(id) ?: find(id)
            raw = node?.text?.toString() ?: ""
            pxOrNull = num(raw)
            if (pxOrNull != null && abs(pxOrNull - r.entry) <= r.entry * 0.03) break
            if (node == null && k % 2 == 1) openSheet()
            Thread.sleep(700)
        }
        if (pxOrNull == null || abs(pxOrNull - r.entry) > r.entry * 0.03) {
            val codes = raw.map { "%04X".format(it.code) }.joinToString(" ")
            return abort("❌ อ่านราคาไม่ได้/ไม่สมเหตุผล: \"$raw\" → $pxOrNull [$codes] — ยกเลิก")
        }
        val px = pxOrNull ?: return abort("❌ อ่านราคาจากโบรกไม่ได้ — ยกเลิก")
        // sanity: broker price must be close to the signal price (gold: within 3%)
        if (abs(px - r.entry) > r.entry * 0.03)
            return abort("❌ ราคาที่อ่านได้ (${fmt(px)}) ไม่สมเหตุผลเทียบกับสัญญาณ (${fmt(r.entry)}) — ยกเลิกเพื่อความปลอดภัย")

        var sl = r.sl; var tp = r.tp
        if (r.paxgPrices) { val off = px - r.entry; sl += off; tp += off }
        if ((r.side == 1 && !(sl < px && tp > px)) || (r.side == -1 && !(sl > px && tp < px)))
            return abort("⏭️ ข้าม $side: ราคาตอนนี้ ${fmt(px)} วิ่งเลย SL/TP ไปแล้ว (SL ${fmt(sl)} TP ${fmt(tp)})")
        if (!r.paxgPrices && abs(px - r.entry) > abs(r.entry - r.sl))
            return abort("⏭️ ข้าม $side: ราคาวิ่งห่างจุดเข้า ${fmt(r.entry)} มากไปแล้ว (ตอนนี้ ${fmt(px)})")
        val dist = abs(px - sl)
        val (lot, why) = lotFor(ctx, dist)
        if (lot <= 0) return abort("⏭️ ข้าม $side: $why")
        if (lot > 1.0) return abort("❌ lot คำนวณได้ ${fmt(lot)} สูงผิดปกติ — ยกเลิกเพื่อความปลอดภัย")

        setText(inSheet("volume_lots_input") ?: return abort("❌ หาช่อง Volume ไม่เจอ"), fmt(lot))
        Thread.sleep(500)
        if (inSheet("sl_input") == null) {
            click(inSheet("add_stops_btn"))
            Thread.sleep(1200)
            find("trade_dialog_scroll")?.performAction(AccessibilityNodeInfo.ACTION_SCROLL_FORWARD)
            Thread.sleep(600)
        }
        inSheet("stops_mode_price")?.let { if (!it.isChecked) { click(it); Thread.sleep(500) } }
        val slIn = inSheet("sl_input") ?: return abort("❌ หาช่อง SL ไม่เจอ — ไม่เปิดไม้ที่ไม่มี SL")
        val tpIn = inSheet("tp_input") ?: return abort("❌ หาช่อง TP ไม่เจอ")
        setText(slIn, fmt(sl)); Thread.sleep(500)
        setText(tpIn, fmt(tp)); Thread.sleep(800)

        val gotLot = num(inSheet("volume_lots_input")?.text)
        val gotSl = num(inSheet("sl_input")?.text)
        val gotTp = num(inSheet("tp_input")?.text)
        var loss = "?"
        for (k in 0 until 5) {
            Thread.sleep(700)
            val a = inSheet("sl_calc_loss")?.text?.toString() ?: "?"
            Thread.sleep(500)
            val b = inSheet("sl_calc_loss")?.text?.toString() ?: "?"
            loss = b
            if (a == b) break
        }
        val mtLoss = money(loss)
        val expLoss = abs(px - sl) * lot * Store(ctx).contract
        if (mtLoss != null && expLoss > 0 && (abs(abs(mtLoss) - expLoss) > expLoss * 0.35 + 1.0))
            return abort("❌ MT5 คำนวณขาดทุนที่ SL ได้ $loss แต่บอทคาด ~$%.2f — ไม่ตรงกัน ยกเลิกเพื่อความปลอดภัย".format(expLoss))
        val prof = inSheet("tp_calc_profit")?.text?.toString() ?: "?"
        val summary = "$side $sym ${fmt(lot)} lot @~${fmt(px)} · SL ${fmt(sl)} ($loss) · TP ${fmt(tp)} ($prof) [${r.source}]"
        val ok = gotLot != null && abs(gotLot - lot) < 0.001 && gotSl != null && abs(gotSl - sl) < 0.02 &&
            gotTp != null && abs(gotTp - tp) < 0.02
        if (!ok) return abort("❌ ใส่ค่าไม่ติด (lot=$gotLot SL=$gotSl TP=$gotTp) — ยกเลิก\n$summary")

        find("trade_dialog_scroll")?.performAction(AccessibilityNodeInfo.ACTION_SCROLL_FORWARD)
        Thread.sleep(600)
        val btn = inSheet(if (r.side == 1) "buy_btn" else "sell_btn") ?: submitButton(r.side) ?: return abort("❌ หาปุ่มส่งคำสั่ง $side ไม่เจอ — ยกเลิก\n$summary")
        if (dry) {
            snap(ctx, "5 กรอกครบ (ทดสอบ) ปุ่ม=\"${btn.text}\"")
            Thread.sleep(1500)
            back(); back()
            return "🧪 ทดสอบผ่าน (ไม่ได้กดส่งจริง) ปุ่มที่จะกด: \"${btn.text}\"\n$summary"
        }
        val tradeTabBefore = find("bottom_bar_trade")?.contentDescription?.toString()
        click(btn)
        Thread.sleep(3500)
        snap(ctx, "6 หลังกดส่งคำสั่ง")
        countTrade(ctx)
        // read what MT5 answered (error dialogs, "done", etc.)
        val keys = listOf("ผิดพลาด", "ไม่สำเร็จ", "ปฏิเสธ", "ไม่เพียงพอ", "ตลาดปิด", "error", "reject", "invalid",
            "not enough", "no money", "market closed", "off quotes", "requote", "สำเร็จ", "done", "executed")
        val said = ArrayList<String>()
        fun walk(n: AccessibilityNodeInfo?) {
            if (n == null) return
            val t = n.text?.toString() ?: ""
            if (t.isNotBlank() && keys.any { t.contains(it, true) }) said.add(t.take(80))
            for (i in 0 until n.childCount) walk(n.getChild(i))
        }
        walk(root())
        val bad = said.any { t -> listOf("ผิดพลาด", "ไม่สำเร็จ", "ปฏิเสธ", "ไม่เพียงพอ", "ตลาดปิด", "error", "reject", "invalid", "not enough", "no money", "market closed", "off quotes", "requote").any { t.contains(it, true) } }
        back()
        return if (bad) "⚠️ กดส่งแล้วแต่ MT5 แจ้งว่า: ${said.joinToString(" / ")}\n$summary — เช็คในแท็บ Trade"
        else "✅ ส่งคำสั่งแล้ว: $summary" + (if (said.isNotEmpty()) "\nMT5: ${said.joinToString(" / ")}" else "") +
            (tradeTabBefore?.let { "\n(ยอดแท็บ Trade ก่อนส่ง: $it)" } ?: "")
    }

    // ---------------------------------------------------------------- the flow
    private fun execute(ctx: Context, r: TradeReq, dry: Boolean): String {
        if (svc() == null) return "❌ ยังไม่ได้เปิดสิทธิ์ Accessibility ให้ Gold AutoTrader"
        if (!dry && tradesToday(ctx) >= 6) return "⏸️ ครบ 6 ไม้ต่อวันแล้ว ไม่เปิดเพิ่ม"
        val sym = symbol(ctx)
        val side = if (r.side == 1) "BUY" else "SELL"

        // 1) wake the screen and open MT5
        ctx.startActivity(Intent(ctx, WakeActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
        Thread.sleep(1200)
        val launch = ctx.packageManager.getLaunchIntentForPackage(PKG)
            ?: Intent(Intent.ACTION_MAIN).addCategory(Intent.CATEGORY_LAUNCHER).setPackage(PKG)
        ctx.startActivity(launch.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_REORDER_TO_FRONT))
        Thread.sleep(2500)
        snap(ctx, "1 เปิด MT5")
        if (root() == null) return "❌ เปิด MT5 ไม่ขึ้น (จอล็อกอยู่?) — ตั้งล็อกจอเป็น 'ไม่มี' ตอนให้บอทเทรด"

        // 2) go back to the main tabs, then the chart tab
        var tries = 0
        while (find("bottom_bar_chart") == null && tries < 4) { back(); tries++ }
        click(find("bottom_bar_chart") ?: return "❌ หาแท็บกราฟใน MT5 ไม่เจอ")
        Thread.sleep(1500)
        snap(ctx, "2 แท็บกราฟ")
        val info = waitFor("chart_info")?.text?.toString() ?: ""
        if (!info.trim().startsWith(sym, true)) return "❌ กราฟที่เปิดใน MT5 คือ \"${info.lines().firstOrNull()}\" ไม่ใช่ $sym — เปิดกราฟ $sym ค้างไว้"

        // 3) open the order sheet, read the live broker price, switch to Market Execution
        click(find("menu_chart_new_limit_order") ?: return "❌ หาปุ่ม Pending Order ไม่เจอ")
        Thread.sleep(1500)
        snap(ctx, "3 หน้า Pending Order")
        val brokerPx = num(find("price_order_input")?.text)
        val mkt = byText("Market Execution") ?: run { back(); return "❌ หาปุ่ม Market Execution ไม่เจอ" }
        click(mkt)
        Thread.sleep(1500)
        snap(ctx, "4 หลังกด Market Execution")
        if (waitFor("amount_edit", 2500) == null) return sheet(ctx, r, dry, sym)
        var amount = waitFor("amount_edit") ?: run { back(); return "❌ หน้าเปิดออเดอร์ไม่ขึ้น" }
        snap(ctx, "4 หน้า Market Execution")
        var title = find("left_title")?.text?.toString() ?: ""
        if (!title.startsWith(sym, true)) {
            // MT5 opened the order screen on the last-used symbol: switch it to XAUUSD
            click(find("order_symbol") ?: run { back(); back(); return "❌ หน้าออเดอร์เป็น $title และหาปุ่มเปลี่ยนสัญลักษณ์ไม่เจอ" })
            Thread.sleep(1800)
            snap(ctx, "4b รายการสัญลักษณ์")
            val pick = root()?.findAccessibilityNodeInfosByText(sym)
                ?.firstOrNull { it.text?.toString()?.trim()?.startsWith(sym, true) == true }
                ?: run { back(); back(); back(); return "❌ หน้าออเดอร์เป็น $title และหา $sym ในรายการไม่เจอ — ยกเลิก" }
            click(pick)
            Thread.sleep(1500)
            amount = waitFor("amount_edit") ?: run { back(); back(); return "❌ เปลี่ยนเป็น $sym แล้วหน้าออเดอร์ไม่ขึ้น" }
            snap(ctx, "4c หลังเปลี่ยนสัญลักษณ์")
            title = find("left_title")?.text?.toString() ?: ""
            if (!title.startsWith(sym, true)) { back(); back(); return "❌ หน้าออเดอร์ยังเป็น $title ไม่ใช่ $sym — ยกเลิก" }
        }

        // 4) prices in broker terms
        val px = brokerPx ?: r.entry
        var sl = r.sl; var tp = r.tp
        if (r.paxgPrices) {
            if (brokerPx == null) { back(); back(); return "❌ อ่านราคาจากโบรกไม่ได้ เลยแปลง SL/TP ไม่ได้ — ยกเลิก" }
            val off = brokerPx - r.entry
            sl += off; tp += off
        }
        val dist = abs(px - sl)
        if ((r.side == 1 && !(sl < px && tp > px)) || (r.side == -1 && !(sl > px && tp < px))) {
            back(); back(); return "⏭️ ข้าม $side: ราคาตอนนี้ ${fmt(px)} วิ่งเลย SL/TP ไปแล้ว (SL ${fmt(sl)} TP ${fmt(tp)})"
        }
        if (!r.paxgPrices && abs(px - r.entry) > abs(r.entry - r.sl)) {
            back(); back(); return "⏭️ ข้าม $side: ราคาวิ่งห่างจุดเข้า ${fmt(r.entry)} มากเกินไปแล้ว (ตอนนี้ ${fmt(px)})"
        }
        val (lot, why) = lotFor(ctx, dist)
        if (lot <= 0) { back(); back(); return "⏭️ ข้าม $side: $why" }

        // 5) fill lot / SL / TP
        setText(amount, fmt(lot)); Thread.sleep(400)
        val slEdit = byId(find("sl"), "price_edit")
        val tpEdit = byId(find("tp"), "price_edit")
        if (slEdit == null || tpEdit == null) { back(); back(); return "❌ หาช่อง SL/TP ไม่เจอ — ยกเลิก (ไม่เปิดไม้ที่ไม่มี SL)" }
        setText(slEdit, fmt(sl)); Thread.sleep(400)
        setText(tpEdit, fmt(tp)); Thread.sleep(600)
        val gotLot = num(find("amount_edit")?.text)
        val gotSl = num(byId(find("sl"), "price_edit")?.text)
        val gotTp = num(byId(find("tp"), "price_edit")?.text)
        val ok = gotLot != null && abs(gotLot - lot) < 0.001 && gotSl != null && abs(gotSl - sl) < 0.02 && gotTp != null && abs(gotTp - tp) < 0.02
        val summary = "$side $sym ${fmt(lot)} lot @~${fmt(px)} · SL ${fmt(sl)} · TP ${fmt(tp)} · เสี่ยง ~$%.2f [${r.source}]".format(dist * lot * Store(ctx).contract)
        if (!ok) { back(); back(); return "❌ ใส่ค่าไม่ติด (lot=$gotLot SL=$gotSl TP=$gotTp) — ยกเลิก\n$summary" }

        if (dry) {
            snap(ctx, "5 กรอกครบ (ทดสอบ)")
            Thread.sleep(1500)
            back(); back()
            return "🧪 ทดสอบผ่าน (ไม่ได้กดส่งจริง)\n$summary"
        }

        // 6) send
        click(find(if (r.side == 1) "button_buy" else "button_sell") ?: run { back(); back(); return "❌ หาปุ่ม $side ไม่เจอ" })
        Thread.sleep(3000)
        ScreenService.instance?.let { Store(ctx).lastScan = it.dump() }
        countTrade(ctx)
        back()
        return "✅ ส่งคำสั่งแล้ว: $summary"
    }
}

/** Turns the screen on (and dismisses a non-secure lock screen) so MT5 can be operated. */
class WakeActivity : Activity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        if (Build.VERSION.SDK_INT >= 27) {
            setShowWhenLocked(true)
            setTurnScreenOn(true)
            getSystemService(android.app.KeyguardManager::class.java)?.requestDismissKeyguard(this, null)
        } else {
            @Suppress("DEPRECATION")
            window.addFlags(WindowManager.LayoutParams.FLAG_SHOW_WHEN_LOCKED or WindowManager.LayoutParams.FLAG_TURN_SCREEN_ON or WindowManager.LayoutParams.FLAG_DISMISS_KEYGUARD)
        }
        window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        Handler(Looper.getMainLooper()).postDelayed({ finish() }, 1000)
    }
}
