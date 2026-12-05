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
    private lateinit var dashTv: TextView
    private lateinit var reportTv: TextView
    private lateinit var tgTv: TextView
    private lateinit var chart: ChartView
    private lateinit var botTv: TextView
    private lateinit var autoTv: TextView
    private lateinit var autoSw: Switch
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
        root.addView(text("สมอง ULTRA: อ่านสภาพตลาด เลือกท่าเอง บริหารเงิน รับมือข่าว (v2)", 13f, MUT))

        // ---- money card (the only setting the user needs)
        val money = card()
        money.addView(text("💰 เงินในพอร์ต (USD)", 16f, ACC, bold = true))
        val bal = EditText(this).apply {
            setText(if (st.balance == Math.floor(st.balance)) st.balance.toLong().toString() else st.balance.toString())
            setTextColor(TXT); textSize = 22f
            inputType = InputType.TYPE_CLASS_NUMBER or InputType.TYPE_NUMBER_FLAG_DECIMAL
        }
        money.addView(bal)
        money.addView(text("🏁 เป้ากำไรต่อวัน (USD) — เว้นว่าง = อัตโนมัติ 1% ของพอร์ต", 14f, ACC, bold = true))
        val goal = EditText(this).apply {
            if (st.dailyTarget > 0) setText(st.dailyTarget.toString())
            hint = "เช่น 10"; setTextColor(TXT); setHintTextColor(MUT); textSize = 18f
            inputType = InputType.TYPE_CLASS_NUMBER or InputType.TYPE_NUMBER_FLAG_DECIMAL
        }
        money.addView(goal)
        val goalTv = text(DailyBrief.targetAdvice(st.targetUsd(), st.balance), 12f, MUT)
        money.addView(goalTv)
        money.addView(text("ที่เหลือแอปคิดให้เอง: เสี่ยงไม้ละ 1% · หยุดเมื่อขาดทุน 2% ต่อวัน หรือเมื่อถึงเป้ากำไร · ไม่เพิ่มล็อตเพื่อไล่เป้า", 12f, MUT))
        money.addView(button("บันทึก") {
            st.balance = bal.text.toString().toDoubleOrNull() ?: st.balance
            st.dailyTarget = goal.text.toString().toDoubleOrNull() ?: 0.0
            goalTv.text = DailyBrief.targetAdvice(st.targetUsd(), st.balance)
            toast("บันทึกเงินในพอร์ตและเป้าแล้ว")
            checkNow()
        })
        root.addView(money)

        // ---- money brain: points → USD for a lot
        val calc = card()
        calc.addView(text("🧮 สมองคิดเงิน: TP/SL กี่จุด ได้/เสียเท่าไหร่", 16f, ACC, bold = true))
        fun numBox(h: String, v: String) = EditText(this).apply {
            hint = h; setText(v); setTextColor(TXT); setHintTextColor(MUT); textSize = 18f
            inputType = InputType.TYPE_CLASS_NUMBER or InputType.TYPE_NUMBER_FLAG_DECIMAL
        }
        val cLot = numBox("Lot เช่น 0.01", "0.01")
        val cPts = numBox("จำนวนจุด เช่น 600", "")
        val cOut = text(MoneyCalc.ladder(0.01, st.contract), 14f, TXT)
        calc.addView(text("Lot", 12f, MUT)); calc.addView(cLot)
        calc.addView(text("จุด (เว้นว่าง = ดูตาราง)", 12f, MUT)); calc.addView(cPts)
        calc.addView(button("คำนวณ") {
            cOut.text = MoneyCalc.command(cLot.text.toString() + " " + cPts.text.toString(), st.contract)
        })
        calc.addView(cOut)
        root.addView(calc)

        // ---- report to the user's Telegram group
        val rep = card()
        rep.addView(text("📣 รายงานเข้ากลุ่ม Telegram ของฉัน", 16f, ACC, bold = true))
        rep.addView(text("1) ใน Telegram คุยกับ @BotFather → /newbot → ตั้งชื่อ → คัดลอก token มาวางด้านล่าง\n" +
                "2) เพิ่มบอทนั้นเข้ากลุ่มของคุณ แล้วพิมพ์ /start ในกลุ่ม 1 ครั้ง\n" +
                "3) กด 'เชื่อมกลุ่ม' แล้วกด 'ส่งข้อความทดสอบ'", 13f, MUT))
        val tok = EditText(this).apply {
            setText(TgBot.token(this@MainActivity)); setTextColor(TXT); hint = "Bot token"
            inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_VISIBLE_PASSWORD
        }
        rep.addView(tok)
        botTv = text("", 13f, TXT)
        rep.addView(botTv)
        rep.addView(button("เชื่อมกลุ่ม") {
            TgBot.setToken(this, tok.text.toString())
            botTv.text = "กำลังเชื่อม..."
            Thread { val r = TgBot.detectGroup(this); ui.post { botTv.text = r; refresh() } }.start()
        })
        rep.addView(button("ส่งข้อความทดสอบ") {
            Thread {
                val r = TgBot.sendNow(this, "✅ Gold AutoTrader เชื่อมกับกลุ่มนี้แล้ว\nจะรายงานทุกครั้งที่เข้าไม้ / TP1 / ปิดไม้ / ข้ามสัญญาณ")
                ui.post { toast(r) }
            }.start()
        })
        root.addView(rep)

        // ---- expert brain: free questions answered by Claude with the bot's data + live web search
        val ai = card()
        ai.addView(text("🧠 สมองผู้เชี่ยวชาญ (คุยได้ทุกเรื่องเกี่ยวกับทอง)", 16f, ACC, bold = true))
        ai.addView(text("ถามในกลุ่ม Telegram: /ask คำถาม · หรือกดตอบกลับ (Reply) ข้อความของบอท · หรือพิมพ์ในช่องด้านล่าง\n" +
                "ต้องมี Claude API key (สมัครที่ console.anthropic.com → API Keys) ถ้าไม่ใส่ บอทจะตอบจากสมองตัวเองแทน", 12f, MUT))
        val aiKey = EditText(this).apply {
            setText(AiBrain.key(this@MainActivity)); setTextColor(TXT); hint = "Claude API key (sk-ant-...)"
            inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_PASSWORD
        }
        ai.addView(aiKey)
        ai.addView(choices(AiBrain.MODELS, AiBrain.model(this)) { AiBrain.setModel(this, it) })
        val aiQ = EditText(this).apply { setTextColor(TXT); hint = "ถามอะไรก็ได้ เช่น คืนนี้ทองจะไปทางไหน"; setHintTextColor(MUT) }
        ai.addView(aiQ)
        val aiOut = text("", 13f, TXT)
        ai.addView(button("ถามสมองผู้เชี่ยวชาญ") {
            AiBrain.setKey(this, aiKey.text.toString())
            aiOut.text = "🧠 กำลังวิเคราะห์ (อาจใช้ 10–40 วินาที ถ้าต้องค้นข่าว)…"
            val q = aiQ.text.toString()
            Thread { val a = AiBrain.ask(applicationContext, q); runOnUiThread { aiOut.text = a } }.start()
        })
        ai.addView(button("ล้างความจำบทสนทนา") { AiBrain.clearHistory(this); toast("ล้างแล้ว") })
        ai.addView(aiOut)
        root.addView(ai)

        // ---- real gold data for research (optional, free key)
        val rg = card()
        rg.addView(text("📊 ข้อมูลทองจริงสำหรับห้องวิจัย", 16f, ACC, bold = true))
        rg.addView(text("ไม่ใส่ก็ได้: บอทใช้ PAXG จาก Binance แทนทอง\nใส่ key ฟรีจาก twelvedata.com (สมัครเอง ไม่ต้องใช้บัตร) → แบ็คเทสต์/ห้องวิจัยใช้ราคา XAU/USD จริง\nเก็บ key ไว้ในเครื่องเท่านั้น ห้ามส่งในกลุ่ม", 12f, MUT))
        val tdKey = EditText(this).apply {
            setText(RealGold.key(this@MainActivity)); setTextColor(TXT); hint = "Twelve Data API key"
            inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_PASSWORD
        }
        rg.addView(tdKey)
        val tdOut = text(RealGold.status(this), 13f, TXT)
        rg.addView(button("บันทึก + ทดสอบ") {
            RealGold.setKey(this, tdKey.text.toString())
            tdOut.text = "กำลังทดสอบ…"
            tdKey.setText(RealGold.key(this))
            Thread { val r = RealGold.test(applicationContext); runOnUiThread { tdOut.text = r + "\n" + RealGold.status(this) } }.start()
        })
        rg.addView(tdOut)
        root.addView(rg)

        // ---- auto trade in MT5
        val at = card()
        at.addView(text("🤖 เทรดอัตโนมัติใน MT5", 16f, ACC, bold = true))
        at.addView(text("ต้องมี: สิทธิ์ Accessibility · MT5 ล็อกอินไว้และเปิดกราฟ XAUUSD ค้างไว้ · เปิด One Click Trading · ถ้าจะให้เทรดตอนหลับ ให้เสียบชาร์จ และตั้งล็อกหน้าจอเป็น 'ไม่มี'", 12f, MUT))
        autoSw = Switch(this).apply {
            text = "เปิดให้บอทกดเทรดจริง"
            setTextColor(TXT)
            isChecked = AutoTrader.enabled(this@MainActivity)
            setOnCheckedChangeListener { b, v ->
                val g = if (v) AutoTrader.gate(this@MainActivity) else null
                if (g != null) {
                    b.isChecked = false
                    toast("🔒 $g")
                } else {
                    AutoTrader.setEnabled(this@MainActivity, v)
                    toast(if (v) "บอทจะกดเทรดใน MT5 เมื่อมีสัญญาณ" else "ปิดการกดเทรดแล้ว")
                }
            }
        }
        at.addView(autoSw)
        at.addView(Switch(this).apply {
            text = "บัญชีใน MT5 ตอนนี้เป็นบัญชี Demo (ปลดล็อกให้ทดสอบได้)"
            setTextColor(TXT)
            isChecked = AutoTrader.isDemo(this@MainActivity)
            setOnCheckedChangeListener { _, v -> AutoTrader.setDemo(this@MainActivity, v) }
        })
        at.addView(text("🔒 เงินจริงจะปลดล็อกเมื่อทดสอบเดินหน้าครบ 40 ไม้ และผลเฉลี่ยเป็นบวก · เบรกฉุกเฉิน: −2%/วัน, −5%/สัปดาห์, −15% หยุดทั้งระบบ · คำสั่งในกลุ่ม: /status /pnl /stop /start", 12f, MUT))
        at.addView(text("เทรดตามสัญญาณจาก", 13f, MUT))
        at.addView(choices(listOf("TG" to "กลุ่ม Telegram", "ULTRA" to "สมอง ULTRA", "BOTH" to "ทั้งคู่"), AutoTrader.source(this)) { AutoTrader.setSource(this, it) })
        at.addView(button("🧪 ทดสอบกดเทรด (กรอกให้ดู ไม่ส่งจริง)") {
            toast("กำลังทดสอบ… อย่าแตะจอ 15 วินาที")
            Thread {
                try {
                    val px = Market.candles("1m", 5).last().c
                    AutoTrader.request(this, TradeReq(1, px, px - 2, px + 4, "ทดสอบ", true), dryRun = true)
                } catch (e: Exception) { ui.post { toast("ดึงราคาไม่ได้") } }
            }.start()
        })
        at.addView(button("🧪 ทดสอบอ่าน MT5: ยอดเงิน · ไม้ที่เปิด · สเปรด (ไม่ซื้อขาย)") {
            toast("กำลังอ่าน MT5… อย่าแตะจอ 20 วินาที")
            AutoTrader.runExclusive { val res = Mt5.diag(applicationContext); runOnUiThread { toast(res.take(300)); AutoTrader.logExternal(applicationContext, res) } }
        })
        at.addView(button("แชร์ผลหน้าจอหลังทดสอบ (ส่งให้ Claude)") { shareScan() })
        autoTv = text("", 12f, TXT)
        at.addView(autoTv)
        root.addView(at)

        // ---- chart: candles, EMA, supply/demand zones, swing structure
        val ch = card()
        ch.addView(text("📈 กราฟทอง + โซน Demand/Supply + จุดเทรนด์", 15f, ACC, bold = true))
        chart = ChartView(this)
        ch.addView(chart)
        root.addView(ch)

        // ---- backtest
        val bt = card()
        bt.addView(text("🧪 Backtest + Stress test", 15f, ACC, bold = true))
        bt.addView(text("จำลองสมองทั้งหมดย้อนหลังบนไทม์เฟรมที่เลือก แล้วทดสอบซ้ำด้วยค่าใช้จ่าย 2 เท่า", 12f, MUT))
        val btTv = text(st.backtest.ifEmpty { "ยังไม่เคยรัน" }, 13f, TXT).apply { typeface = Typeface.MONOSPACE }
        val btRow = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL }
        for (bars in listOf(3000, 6000, 10000)) {
            val b = Button(this)
            b.text = "$bars แท่ง"; b.isAllCaps = false; b.textSize = 12f
            b.setOnClickListener {
                btTv.text = "กำลังเริ่ม…"
                Thread {
                    val res = try { Backtest.run(this, bars) { msg -> ui.post { btTv.text = msg } } }
                              catch (e: Exception) { "ผิดพลาด: ${e.javaClass.simpleName} ${e.message ?: ""}" }
                    ui.post { btTv.text = res }
                }.start()
            }
            btRow.addView(b, LinearLayout.LayoutParams(0, WRAP_CONTENT, 1f))
        }
        bt.addView(btRow)
        bt.addView(btTv)
        val nbTv = text(NewsBot.lastReport(this), 12f, TXT)
        bt.addView(button("📰 Backtest บอทเทรดข่าว (~8 เดือน)") {
            nbTv.text = "📰 กำลังโหลดราคา 5 นาทีย้อนหลัง ~8 เดือน แล้วทดสอบ (1–3 นาที)…"
            Thread { val r = try { NewsBot.backtest(applicationContext) } catch (e: Exception) { "ไม่สำเร็จ: ${e.javaClass.simpleName}" }; runOnUiThread { nbTv.text = r } }.start()
        })
        bt.addView(nbTv)
        root.addView(bt)

        // ---- status / brain card
        val stCard = card()
        statusTv = text("", 14f, TXT)
        stCard.addView(statusTv)
        dashTv = text("", 13f, TXT)
        stCard.addView(dashTv)
        runBtn = button("") { toggleRun() }
        stCard.addView(runBtn)
        stCard.addView(button("เช็คตลาดตอนนี้") { checkNow() })
        root.addView(stCard)

        // ---- report card
        val rp = card()
        rp.addView(text("ผลย้อนหลัง (จำลองจากกราฟ ~1000 แท่ง หักต้นทุนแล้ว)", 15f, ACC, bold = true))
        reportTv = text("", 13f, TXT).apply { typeface = Typeface.MONOSPACE }
        rp.addView(reportTv)
        root.addView(rp)

        // ---- settings card
        val set = card()
        set.visibility = View.GONE
        set.addView(text("ตั้งค่าขั้นสูง (ไม่ต้องแตะก็ได้)", 16f, ACC, bold = true))
        set.addView(text("ท่าเทรด", 13f, MUT))
        set.addView(choices(listOf("Auto" to "Auto", "ALL" to "ทุกท่า", "TREND" to "Trend", "RANGE" to "Range",
            "BREAKOUT" to "Breakout", "POI" to "POI", "NEWS" to "News", "ZONE" to "Zone ย่อ", "SWEEP" to "ขึ้นไม่พ้นตบลง"), st.mode) { st.mode = it })
        set.addView(text("Auto = อ่านสภาพตลาดแล้วเลือกท่าเอง · ทุกท่า = เข้าบ่อยขึ้น เสี่ยงขึ้น", 12f, MUT))
        set.addView(text("ไทม์เฟรม", 13f, MUT))
        set.addView(choices(listOf("1m", "5m", "15m", "30m", "1h", "4h").map { it to it }, st.interval) { st.interval = it })
        set.addView(text("รับมือข่าว", 13f, MUT))
        set.addView(choices(listOf("AVOID" to "หลบข่าว", "TRADE" to "เทรดตามแรงข่าว", "OFF" to "ไม่สนข่าว"), st.newsMode) { st.newsMode = it })
        set.addView(text("ตารางข่าวแรง (เวลาไทย) บรรทัดละ 1 ข่าว เช่น 2026-12-05 20:30", 13f, MUT))
        val news = EditText(this).apply {
            setText(st.newsList)
            setTextColor(TXT)
            minLines = 2
            inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_FLAG_MULTI_LINE
        }
        set.addView(news)
        val risk = field(set, "ความเสี่ยงต่อไม้ (%)", st.riskPct)
        val tp1 = field(set, "TP1 (× ความเสี่ยง)", st.tp1R)
        val tp2 = field(set, "TP2 (× ความเสี่ยง)", st.tp2R)
        val dayR = field(set, "หยุดวันนั้นเมื่อขาดทุนถึง (R)", st.maxDayR)
        val cost = field(set, "Spread + ค่าใช้จ่ายต่อไม้ (ดอลลาร์ต่อออนซ์)", st.cost)
        val cs = field(set, "ขนาดสัญญา 1 lot (ออนซ์, ปกติ 100)", st.contract)
        set.addView(button("บันทึกค่า") {
            st.riskPct = risk.text.toString().toDoubleOrNull() ?: st.riskPct
            st.riskPendingText().takeIf { it.isNotEmpty() }?.let { toast(it) }
            st.tp1R = tp1.text.toString().toDoubleOrNull() ?: st.tp1R
            st.tp2R = tp2.text.toString().toDoubleOrNull() ?: st.tp2R
            st.maxDayR = dayR.text.toString().toDoubleOrNull() ?: st.maxDayR
            st.cost = cost.text.toString().toDoubleOrNull() ?: st.cost
            st.contract = cs.text.toString().toDoubleOrNull() ?: st.contract
            st.newsList = news.text.toString()
            toast("บันทึกแล้ว · ข่าว ${st.newsTimes().size} รายการ")
            checkNow()
        })
        val advBtn = button("⚙️ ตั้งค่าขั้นสูง (ไม่ต้องแตะก็ได้)") {}
        advBtn.setOnClickListener { set.visibility = if (set.visibility == View.GONE) View.VISIBLE else View.GONE }
        root.addView(advBtn)
        root.addView(set)

        // ---- Telegram card
        val tg = card()
        tg.addView(text("สัญญาณจาก Telegram", 16f, ACC, bold = true))
        tg.addView(text("แอปอ่านแจ้งเตือนของ Telegram (ห้ามปิดเสียงกลุ่ม) แล้วแยก Buy/Sell, เข้า, SL, TP1, TP2 พร้อมติดตาม TP1 / TP2 / SL / เสมอตัว", 13f, MUT))
        tg.addView(choices(listOf("ALL" to "ตามทันที", "AGREE" to "ตามเมื่อ ULTRA เห็นด้วย", "OFF" to "ปิด"), st.tgMode) { st.tgMode = it })
        tg.addView(text("ทั้ง 2 โหมดเก็บสถิติไว้เทียบกันเสมอ โหมดที่เลือก = แจ้งเตือนให้เข้าเทรด", 12f, MUT))
        tg.addView(text("ชื่อกลุ่ม/คำที่ต้องมีในข้อความ", 13f, MUT))
        val kw = EditText(this).apply { setText(st.tgKeyword); setTextColor(TXT) }
        tg.addView(kw)
        tg.addView(button("บันทึกชื่อกลุ่ม") { st.tgKeyword = kw.text.toString(); toast("บันทึกแล้ว") })
        tg.addView(button("เปิดสิทธิ์อ่านการแจ้งเตือน") {
            startActivity(Intent("android.settings.ACTION_NOTIFICATION_LISTENER_SETTINGS"))
        })
        tg.addView(text("ทดสอบ: วางข้อความสัญญาณจากกลุ่มแล้วกดทดสอบ", 13f, MUT))
        val test = EditText(this).apply {
            setTextColor(TXT); minLines = 3
            inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_FLAG_MULTI_LINE
        }
        tg.addView(test)
        tg.addView(button("ทดสอบอ่านข้อความ") {
            val m = TgParser.parse(test.text.toString())
            if (m == null) { toast("อ่านไม่ออก — ส่งข้อความนี้ให้ Claude"); return@button }
            toast("อ่านได้: ${m.kind} ${m.tf} " + if (m.kind == "ENTRY") "${if (m.side == 1) "BUY" else "SELL"} ${m.entry} SL ${m.sl} TP1 ${m.tp1} TP2 ${m.tp2}" else "${m.price}")
            val txt = test.text.toString()
            Thread { TgEngine.handle(this, txt); ui.post { refresh() } }.start()
        })
        tgTv = text("", 13f, TXT)
        tg.addView(tgTv)
        tg.addView(button("ล้างสถิติ Telegram") { TgEngine.clear(this); refresh() })
        root.addView(tg)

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
        lg.addView(text("ประวัติ (เข้า / TP1 / ปิดไม้)", 16f, ACC, bold = true))
        logTv = text("", 13f, TXT)
        lg.addView(logTv)
        lg.addView(button("ล้างประวัติ") { st.clearLog(); refresh() })
        root.addView(lg)

        root.addView(text("⚠️ เป็นเครื่องมือช่วยหาจุดเข้า ไม่รับประกันกำไร ผลย้อนหลังไม่รับประกันอนาคต ราคาจาก PAXG/USDT อาจต่างจากโบรกเล็กน้อย ให้ใช้ระยะ SL (\$) เป็นหลัก ทดสอบกับบัญชี Demo ก่อนเสมอ", 12f, MUT))

        setContentView(ScrollView(this).apply { setBackgroundColor(BG); addView(root) })
        refresh()
    }

    override fun onResume() {
        super.onResume()
        // the bot was meant to run but its loop is dead (app update / Android killed it): start it again
        if (st.running && !SignalService.alive(this)) { SignalService.start(this); toast("เริ่มบอทใหม่อัตโนมัติ (ระบบเพิ่งปิดบอทไป)") }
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
        statusTv.text = (when {
            st.running && SignalService.alive(this) -> "🟢 บอทกำลังเฝ้าตลาด\n"
            st.running -> "🔴 บอทหยุดไป (ระบบปิดแอป) — กำลังเริ่มใหม่…\n"
            else -> "⏸️ บอทหยุดอยู่\n"
        }) + st.status + "\n" + TgBot.pollStatus(this)
        runBtn.text = if (st.running) "หยุดบอท" else "เริ่มบอท"
        runBtn.setTextColor(if (st.running) DN else UP)
        dashTv.text = st.dash
        SignalService.lastBrain?.let { if (chart.data !== it) chart.data = it }
        reportTv.text = if (st.report.isEmpty()) "กด 'เช็คตลาดตอนนี้'" else st.report
        botTv.text = if (TgBot.ready(this)) "✅ เชื่อมกับกลุ่ม \"${TgBot.chatTitle(this)}\" แล้ว" else "❌ ยังไม่ได้เชื่อมกลุ่ม"
        autoSw.isChecked = AutoTrader.enabled(this)
        autoTv.text = (if (ScreenService.instance != null) "✅ Accessibility เปิดแล้ว\n" else "❌ ยังไม่เปิด Accessibility (ดูการ์ดด้านล่าง)\n") +
            (AutoTrader.gate(this)?.let { "🔒 $it\n" } ?: "🔓 ปลดล็อกแล้ว\n") +
            Forward.summary(this, AutoTrader.source(this)) + "\n" +
            AutoTrader.lastLog(this).lines().take(6).joinToString("\n")
        val listenerOn = (android.provider.Settings.Secure.getString(contentResolver, "enabled_notification_listeners") ?: "").contains(packageName)
        tgTv.text = (if (listenerOn) "✅ อ่านแจ้งเตือนได้แล้ว\n" else "❌ ยังไม่เปิดสิทธิ์อ่านแจ้งเตือน\n") + TgEngine.stats(this)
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

    private fun choices(opts: List<Pair<String, String>>, current: String, onPick: (String) -> Unit): View {
        val wrap = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        val btns = mutableListOf<Pair<String, Button>>()
        opts.chunked(4).forEach { row ->
            val r = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL }
            row.forEach { (key, label) ->
                val b = Button(this)
                b.text = label
                b.isAllCaps = false
                b.textSize = 12f
                b.setTextColor(if (key == current) ACC else TXT)
                b.setOnClickListener {
                    onPick(key)
                    btns.forEach { (k, x) -> x.setTextColor(if (k == key) ACC else TXT) }
                }
                btns.add(key to b)
                r.addView(b, LinearLayout.LayoutParams(0, WRAP_CONTENT, 1f))
            }
            repeat(4 - row.size) { r.addView(View(this), LinearLayout.LayoutParams(0, WRAP_CONTENT, 1f)) }
            wrap.addView(r)
        }
        return wrap
    }

    private fun toast(s: String) = Toast.makeText(this, s, Toast.LENGTH_LONG).show()
}
