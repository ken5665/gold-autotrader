package com.goldbot

import android.app.Activity
import android.content.Intent
import android.graphics.Color
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.os.PowerManager
import android.provider.Settings as SysSettings
import android.text.InputType
import android.view.Gravity
import android.view.View
import android.view.ViewGroup.LayoutParams.MATCH_PARENT
import android.view.ViewGroup.LayoutParams.WRAP_CONTENT
import android.widget.Button
import android.widget.EditText
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.Switch
import android.widget.TextView
import android.widget.Toast

class MainActivity : Activity() {

    private val BG = Color.parseColor("#0D1117")
    private val CARD = Color.parseColor("#161B22")
    private val TXT = Color.parseColor("#E6EDF3")
    private val MUT = Color.parseColor("#8B949E")
    private val UP = Color.parseColor("#2FBF8F")
    private val DN = Color.parseColor("#F0616D")
    private val ACC = Color.parseColor("#D6A541")

    private lateinit var st: Store
    private lateinit var statusTv: TextView
    private lateinit var runBtn: Button
    private lateinit var logTv: TextView
    private lateinit var scanTv: TextView
    private val ui = Handler(Looper.getMainLooper())
    private val dp get() = resources.displayMetrics.density

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        st = Store(this)
        SignalService.channels(this)
        window.statusBarColor = BG
        if (Build.VERSION.SDK_INT >= 33) requestPermissions(arrayOf("android.permission.POST_NOTIFICATIONS"), 1)

        val root = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(px(16), px(20), px(16), px(40))
            setBackgroundColor(BG)
        }
        root.addView(text("⚡ Gold AutoTrader", 22f, TXT, bold = true))
        root.addView(text("หาโซนทองคำอัตโนมัติ + แจ้งเตือนจุดเข้า (เวอร์ชัน 1)", 13f, MUT))

        // ---- status card
        val stCard = card()
        statusTv = text("", 14f, TXT)
        stCard.addView(statusTv)
        runBtn = button("") { toggleRun() }
        stCard.addView(runBtn)
        stCard.addView(button("เช็คตลาดตอนนี้") { checkNow() })
        root.addView(stCard)

        // ---- settings card
        val set = card()
        set.addView(text("ตั้งค่า", 16f, ACC, bold = true))
        val bal = field(set, "เงินในบัญชี (USD)", st.balance)
        val risk = field(set, "ความเสี่ยงต่อไม้ (%)", st.riskPct)
        val rr = field(set, "Risk : Reward", st.rr)
        val cs = field(set, "ขนาดสัญญา 1 lot (ออนซ์, ปกติ 100)", st.contractSize)
        set.addView(text("ไทม์เฟรม", 13f, MUT))
        val tfRow = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL }
        val tfButtons = mutableListOf<Button>()
        for (tf in listOf("5m", "15m", "30m", "1h", "4h")) {
            val b = Button(this)
            b.text = tf
            b.isAllCaps = false
            b.setOnClickListener {
                st.interval = tf
                tfButtons.forEach { x -> x.setTextColor(if (x.text == tf) ACC else TXT) }
            }
            b.setTextColor(if (st.interval == tf) ACC else TXT)
            tfButtons.add(b)
            tfRow.addView(b, LinearLayout.LayoutParams(0, WRAP_CONTENT, 1f))
        }
        set.addView(tfRow)
        val trend = Switch(this).apply {
            text = "กรองเทรนด์ด้วย EMA200"
            setTextColor(TXT)
            isChecked = st.useTrend
            setOnCheckedChangeListener { _, v -> st.useTrend = v }
        }
        set.addView(trend)
        set.addView(button("บันทึกค่า") {
            st.balance = bal.text.toString().toDoubleOrNull() ?: st.balance
            st.riskPct = risk.text.toString().toDoubleOrNull() ?: st.riskPct
            st.rr = rr.text.toString().toDoubleOrNull() ?: st.rr
            st.contractSize = cs.text.toString().toDoubleOrNull() ?: st.contractSize
            toast("บันทึกแล้ว")
        })
        root.addView(set)

        // ---- background card
        val bg = card()
        bg.addView(text("ให้ทำงานตอนปิดจอ", 16f, ACC, bold = true))
        bg.addView(text("กดปุ่มนี้แล้วเลือก \"อนุญาต / ไม่จำกัด\" เพื่อไม่ให้มือถือปิดบอทตอนหลับ แนะนำให้เสียบชาร์จไว้", 13f, MUT))
        bg.addView(button("ปิดการประหยัดแบตให้แอปนี้") { askBattery() })
        root.addView(bg)

        // ---- MT5 scan card
        val sc = card()
        sc.addView(text("เตรียมระบบกดเทรดใน MT5", 16f, ACC, bold = true))
        sc.addView(text("1) กด 'เปิดสิทธิ์' → เลือก Gold AutoTrader → เปิด\n" +
                "   (ถ้าเปิดไม่ได้: ตั้งค่า → แอป → Gold AutoTrader → ⋮ → อนุญาตการตั้งค่าที่ถูกจำกัด)\n" +
                "2) กด 'สแกน' แล้วสลับไปหน้า MT5 ที่ต้องการภายใน 8 วินาที\n" +
                "3) กลับมาที่แอปนี้ กด 'แชร์ผลสแกน' แล้วส่งให้ Claude\n" +
                "สแกน 3 หน้า: หน้ากราฟ XAUUSD, หน้าเปิดออเดอร์ใหม่, หน้ารายการเทรด", 13f, MUT))
        sc.addView(button("เปิดสิทธิ์ Accessibility") {
            startActivity(Intent(SysSettings.ACTION_ACCESSIBILITY_SETTINGS))
        })
        sc.addView(button("สแกนหน้าจอ MT5 (8 วินาที)") { scan() })
        scanTv = text("", 12f, MUT)
        sc.addView(scanTv)
        sc.addView(button("แชร์ผลสแกน") { shareScan() })
        sc.addView(button("เปิดแอป MT5") {
            val i = packageManager.getLaunchIntentForPackage("net.metaquotes.metatrader5")
            if (i != null) startActivity(i) else toast("ไม่พบแอป MT5")
        })
        root.addView(sc)

        // ---- log
        val lg = card()
        lg.addView(text("ประวัติสัญญาณ", 16f, ACC, bold = true))
        logTv = text("", 13f, TXT)
        lg.addView(logTv)
        lg.addView(button("ล้างประวัติ") { st.clearLog(); refresh() })
        root.addView(lg)

        root.addView(text("⚠️ เป็นเครื่องมือช่วยหาจุดเข้า ไม่รับประกันกำไร ราคาจากตลาด PAXG/USDT อาจต่างจากราคาในโบรกเล็กน้อย ให้ใช้ระยะ SL (\$) เป็นหลัก ทดสอบกับบัญชี Demo ก่อนเสมอ", 12f, MUT))

        setContentView(ScrollView(this).apply { setBackgroundColor(BG); addView(root) })
        refresh()
    }

    override fun onResume() {
        super.onResume()
        refresh()
        ui.postDelayed(object : Runnable {
            override fun run() { if (!isFinishing) { refresh(); ui.postDelayed(this, 5000) } }
        }, 5000)
    }

    override fun onPause() {
        super.onPause()
        ui.removeCallbacksAndMessages(null)
    }

    private fun refresh() {
        statusTv.text = (if (st.running) "🟢 บอทกำลังเฝ้าตลาด\n" else "⏸️ บอทหยุดอยู่\n") + st.status
        runBtn.text = if (st.running) "หยุดบอท" else "เริ่มบอท"
        runBtn.setTextColor(if (st.running) DN else UP)
        val logs = st.logs()
        logTv.text = if (logs.isEmpty()) "ยังไม่มีสัญญาณ" else logs.joinToString("\n\n")
        val s = st.lastScan
        val a11y = if (ScreenService.instance != null) "✅ เปิดสิทธิ์แล้ว" else "❌ ยังไม่เปิดสิทธิ์"
        scanTv.text = "$a11y · ผลสแกนล่าสุด: " + if (s.isEmpty()) "ยังไม่มี" else "${s.lines().size} บรรทัด"
    }

    private fun toggleRun() {
        if (st.running) SignalService.stop(this) else SignalService.start(this)
        refresh()
    }

    private fun checkNow() {
        statusTv.text = "กำลังเช็ค..."
        Thread {
            val r = try { SignalService.checkOnce(this, notifyNew = true) } catch (e: Exception) { "ผิดพลาด: ${e.message}" }
            ui.post { statusTv.text = r; refresh() }
        }.start()
    }

    private fun askBattery() {
        val pm = getSystemService(PowerManager::class.java)
        if (pm.isIgnoringBatteryOptimizations(packageName)) { toast("ตั้งค่าไว้แล้ว"); return }
        try {
            startActivity(Intent(SysSettings.ACTION_REQUEST_IGNORE_BATTERY_OPTIMIZATIONS, Uri.parse("package:$packageName")))
        } catch (e: Exception) {
            startActivity(Intent(SysSettings.ACTION_IGNORE_BATTERY_OPTIMIZATION_SETTINGS))
        }
    }

    private fun scan() {
        val ok = ScreenService.scheduleScan(8000) { result ->
            st.lastScan = result
            toast("สแกนเสร็จแล้ว กลับมาที่ Gold AutoTrader เพื่อแชร์ผล")
        }
        if (!ok) { toast("ยังไม่ได้เปิดสิทธิ์ Accessibility"); return }
        toast("สลับไปหน้า MT5 ภายใน 8 วินาที")
        val i = packageManager.getLaunchIntentForPackage("net.metaquotes.metatrader5")
        if (i != null) startActivity(i)
    }

    private fun shareScan() {
        val s = st.lastScan
        if (s.isEmpty()) { toast("ยังไม่มีผลสแกน"); return }
        val send = Intent(Intent.ACTION_SEND).apply {
            type = "text/plain"
            putExtra(Intent.EXTRA_TEXT, s.take(90_000))
        }
        startActivity(Intent.createChooser(send, "แชร์ผลสแกน"))
    }

    // ---------- tiny UI helpers
    private fun px(v: Int) = (v * dp).toInt()

    private fun text(s: String, size: Float, color: Int, bold: Boolean = false) = TextView(this).apply {
        text = s
        textSize = size
        setTextColor(color)
        if (bold) setTypeface(typeface, Typeface.BOLD)
        setPadding(0, px(4), 0, px(4))
    }

    private fun card() = LinearLayout(this).apply {
        orientation = LinearLayout.VERTICAL
        setPadding(px(14), px(12), px(14), px(12))
        background = GradientDrawable().apply { setColor(CARD); cornerRadius = 14 * dp }
        layoutParams = LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT).apply { topMargin = px(12) }
    }

    private fun button(label: String, onClick: () -> Unit) = Button(this).apply {
        text = label
        isAllCaps = false
        setOnClickListener { onClick() }
    }

    private fun field(parent: LinearLayout, label: String, value: Double): EditText {
        parent.addView(text(label, 13f, MUT))
        val e = EditText(this).apply {
            setText(if (value == Math.floor(value)) value.toLong().toString() else value.toString())
            setTextColor(TXT)
            inputType = InputType.TYPE_CLASS_NUMBER or InputType.TYPE_NUMBER_FLAG_DECIMAL
            gravity = Gravity.START
        }
        parent.addView(e)
        return e
    }

    private fun toast(s: String) = Toast.makeText(this, s, Toast.LENGTH_LONG).show()
}
