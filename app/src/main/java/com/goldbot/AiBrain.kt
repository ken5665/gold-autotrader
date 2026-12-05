package com.goldbot

import android.content.Context
import org.json.JSONArray
import org.json.JSONObject
import java.net.HttpURLConnection
import java.net.URL
import java.util.Calendar
import kotlin.math.abs

/**
 * "สมองผู้เชี่ยวชาญ": answers free questions about gold with a Claude model.
 * Every question goes with a data pack built from the bot's own analysis (chart, structure,
 * liquidity, Quant/ML, news calendar, the user's account), and the model may run web searches
 * for the latest news, real release figures and gold stocks.
 * Without an API key the bot answers from its own analysis only.
 */
object AiBrain {
    val MODELS = listOf("claude-haiku-5-5" to "Haiku ประหยัด", "claude-sonnet-5-5" to "Sonnet แนะนำ", "claude-opus-5-5" to "Opus ฉลาดสุด")
    private const val DAILY_CAP = 40

    private fun prefs(ctx: Context) = ctx.getSharedPreferences("goldbot", Context.MODE_PRIVATE)
    fun key(ctx: Context) = prefs(ctx).getString("ai_key", "")!!.trim()
    fun setKey(ctx: Context, k: String) = prefs(ctx).edit().putString("ai_key", k.trim()).apply()
    fun model(ctx: Context) = prefs(ctx).getString("ai_model", "claude-sonnet-5-5")!!
    fun setModel(ctx: Context, m: String) = prefs(ctx).edit().putString("ai_model", m).apply()
    fun clearHistory(ctx: Context) = prefs(ctx).edit().putString("ai_hist", "[]").apply()

    private val SYSTEM = """
คุณคือ "สมองผู้เชี่ยวชาญ" ของแอป Gold AutoTrader — นักวิเคราะห์ทองคำและตลาดการเงินระดับโลก ประสบการณ์หลายสิบปี คิดแบบผู้จัดการความเสี่ยงมืออาชีพ
ผู้ใช้เทรด XAUUSD บนมือถือ (โบรก Wisdom, MT5) สไตล์ประจำตัว: "ขึ้นไม่พ้นแล้วตบลง" = ตามเทรนด์หลัก รอราคาขึ้นไปทดสอบ high เก่า/สภาพคล่อง ไส้ทะลุแล้วปิดกลับ แล้วเข้าตามเทรนด์ (กลับด้านกันในขาขึ้น) เทรดเฉพาะ 08:00–00:00 น. SL ขั้นต่ำ ~600 จุด

วิธีตอบ:
- ภาษาไทย เป็นกันเอง ชัดเจน สำหรับอ่านใน Telegram บนมือถือ: ข้อความล้วน ห้าม markdown (ห้าม **, #, ตาราง) ใช้อีโมจินำหัวข้อและขึ้นบรรทัดใหม่ได้ ยาวไม่เกินประมาณ 2,500 ตัวอักษร เว้นแต่ผู้ใช้ขอละเอียด
- ใช้ "ข้อมูลจากบอท" ที่แนบมาเป็นหลัก ราคาให้พูดเป็นราคาโบรก XAUUSD (ข้อมูลบอกค่าชดเชยไว้แล้ว)
- ใช้ web_search เมื่อต้องการข่าวล่าสุด ตัวเลขข่าวที่ออกจริง ความเห็นตลาด ปัจจัยมหภาค (ดอลลาร์ ผลตอบแทนพันธบัตรจริง เฟด ภูมิรัฐศาสตร์ ธนาคารกลางซื้อทอง ETF) หรือหุ้นเหมืองทอง/กองทุนทอง (เช่น GDX, NEM) อย่าเดาตัวเลขที่ค้นได้
- การวิเคราะห์ต้องมี: มุมมองหลัก + ความน่าจะเป็นโดยประมาณ, ระดับราคาสำคัญ, 2–3 สถานการณ์ (จุดยืนยัน, จุดที่มุมมองผิด, เป้าหมาย), แผนตามสไตล์ผู้ใช้, ขนาดไม้/ความเสี่ยงตามพอร์ต (ทอง 0.01 lot = 1 ดอลลาร์ต่อ 100 จุด)
- ถ้าข้อมูลขัดกัน (เช่น Quant ขึ้นแต่เทรนด์หลักลง) ให้บอกตรง ๆ และอธิบายว่าเชื่ออะไรมากกว่าเพราะอะไร
- ซื่อตรง: ไม่มีใครแม่น 100% ห้ามรับประกันกำไร บอกระดับความมั่นใจจริง ถ้าผู้ใช้จะทำสิ่งเสี่ยงเกินพอร์ต (ไม่มี SL, ล็อตใหญ่, เอาคืน) ให้ทักท้วงพร้อมตัวเลข
- จบด้วยบรรทัดสั้น ๆ ว่าเป็นการวิเคราะห์ ไม่ใช่คำแนะนำการลงทุน ผู้ใช้ตัดสินใจเอง (ครั้งเดียว ไม่ต้องยาว)
""".trimIndent()

    /** Ask: returns the answer text (or a readable error). Blocking — call off the main thread. */
    fun ask(ctx: Context, question: String): String {
        val q = question.trim().ifEmpty { "วิเคราะห์ทองตอนนี้ให้หน่อย มุมมองและแผนเทรด" }
        val pack = try { pack(ctx) } catch (e: Exception) { "(สร้างข้อมูลจากบอทไม่สำเร็จ: ${e.javaClass.simpleName})" }
        val k = key(ctx)
        if (k.isEmpty()) return "🧠 (โหมดสมองบอท — ยังไม่ได้ใส่ API key ของ Claude)\n\n" + localAnswer(ctx) +
            "\n\n💡 อยากคุยกับสมองผู้เชี่ยวชาญแบบถาม-ตอบได้ทุกเรื่อง ใส่ Claude API key ในแอป ⚙️ การ์ด \"🧠 สมองผู้เชี่ยวชาญ\""
        if (!underCap(ctx)) return "🧠 วันนี้ถามครบ $DAILY_CAP ครั้งแล้ว (กันค่าใช้จ่ายบานปลาย) พรุ่งนี้ถามต่อได้"
        val p = prefs(ctx)
        val hist = try { JSONArray(p.getString("ai_hist", "[]")) } catch (_: Exception) { JSONArray() }
        val msgs = JSONArray()
        for (i in 0 until hist.length()) msgs.put(hist.get(i))
        msgs.put(JSONObject().put("role", "user").put("content", "คำถาม: $q\n\n===== ข้อมูลจากบอท (ล่าสุด) =====\n$pack"))
        val answer = try { call(k, model(ctx), msgs) } catch (e: AiError) { return "🧠 " + e.message } catch (e: Exception) { return "🧠 เชื่อมต่อ AI ไม่ได้ (${e.javaClass.simpleName}) ลองใหม่อีกครั้ง" }
        // keep a short memory for follow-up questions (questions only, without the bulky data pack)
        val nh = JSONArray()
        val keep = (0 until hist.length()).map { hist.getJSONObject(it) }.takeLast(8)
        keep.forEach { nh.put(it) }
        nh.put(JSONObject().put("role", "user").put("content", q)); nh.put(JSONObject().put("role", "assistant").put("content", answer.take(3000)))
        p.edit().putString("ai_hist", nh.toString()).apply()
        return "🧠 " + answer
    }

    private fun underCap(ctx: Context): Boolean {
        val p = prefs(ctx); val d = Session.dayKey(System.currentTimeMillis())
        val n = if (p.getInt("ai_day", 0) == d) p.getInt("ai_n", 0) else 0
        if (n >= DAILY_CAP) return false
        p.edit().putInt("ai_day", d).putInt("ai_n", n + 1).apply(); return true
    }

    class AiError(msg: String) : Exception(msg)

    /** One-off question without chat memory (risk check, news figures). Returns null if there is no key or it failed. */
    fun quick(ctx: Context, system: String, prompt: String, maxTokens: Int = 600): String? {
        val k = key(ctx); if (k.isEmpty()) return null
        return try { call(k, model(ctx), JSONArray().put(JSONObject().put("role", "user").put("content", prompt)), system, maxTokens) } catch (_: Exception) { null }
    }

    /**
     * Risk manager's second opinion on a real-money entry. Returns (approved?, reason); approved = null when
     * the AI could not be asked (no key, error) — the bot then follows its own rules.
     */
    fun verdict(ctx: Context, plan: String): Pair<Boolean?, String> {
        val sys = "คุณคือผู้จัดการความเสี่ยงอาวุโสของกองทุนทองคำ ตรวจไม้ก่อนส่งคำสั่งจริง ให้อนุมัติเฉพาะไม้ที่มีเหตุผลรองรับและความเสี่ยงสมเหตุสมผล " +
            "ปฏิเสธถ้า: ข่าวแรงใกล้มาก, ราคาอยู่ติดแนวสภาพคล่องฝั่งตรงข้าม, สวนปัจจัยหลักชัดเจน, หรือมีเหตุการณ์ล่าสุด (ค้นเว็บได้) ที่ทำให้ไม้นี้อันตราย " +
            "ตอบภาษาไทย บรรทัดแรกต้องเป็นคำว่า อนุมัติ หรือ ไม่อนุมัติ เท่านั้น บรรทัดถัดไปเหตุผลสั้น ๆ ไม่เกิน 2 บรรทัด"
        val ans = quick(ctx, sys, "ไม้ที่จะเข้า:\n$plan\n\n===== ข้อมูลจากบอท =====\n" + try { pack(ctx) } catch (_: Exception) { "" }, 300) ?: return null to "AI ไม่ตอบ"
        val first = ans.trim().lines().firstOrNull()?.trim() ?: ""
        val why = ans.trim().lines().drop(1).joinToString(" ").trim().take(300)
        return when { first.startsWith("ไม่อนุมัติ") -> false to why; first.startsWith("อนุมัติ") -> true to why; else -> null to ans.take(200) }
    }

    private fun call(key: String, model: String, messages: JSONArray, system: String = SYSTEM, maxTokens: Int = 2000): String {
        var msgs = messages
        val out = StringBuilder()
        for (round in 0 until 3) {
            val body = JSONObject().put("model", model).put("max_tokens", maxTokens).put("system", system).put("messages", msgs)
                .put("tools", JSONArray().put(JSONObject().put("type", "web_search_20250305").put("name", "web_search").put("max_uses", 4)))
            val con = URL("https://api.anthropic.com/v1/messages").openConnection() as HttpURLConnection
            con.requestMethod = "POST"; con.doOutput = true; con.connectTimeout = 20000; con.readTimeout = 120000
            con.setRequestProperty("content-type", "application/json")
            con.setRequestProperty("x-api-key", key)
            con.setRequestProperty("anthropic-version", "2023-06-01")
            con.outputStream.use { it.write(body.toString().toByteArray()) }
            val code = con.responseCode
            val txt = (if (code in 200..299) con.inputStream else con.errorStream)?.bufferedReader()?.readText() ?: ""
            if (code !in 200..299) {
                val m = try { JSONObject(txt).getJSONObject("error").optString("message") } catch (_: Exception) { txt.take(200) }
                throw AiError(when {
                    code == 401 -> "API key ไม่ถูกต้อง — เช็ค key ในแอปอีกครั้ง"
                    code == 403 -> "key นี้ไม่มีสิทธิ์ใช้งาน ($m)"
                    code == 429 -> "ถามถี่เกินไป รอสักครู่แล้วลองใหม่"
                    code == 529 || code >= 500 -> "เซิร์ฟเวอร์ AI งานล้น ลองใหม่ในอีกสักครู่"
                    m.contains("credit", true) -> "เครดิต API หมด — เติมเครดิตที่ console ของ Anthropic"
                    m.contains("model", true) -> "ใช้โมเดลนี้ไม่ได้ ($m) — ลองเปลี่ยนโมเดลในแอป"
                    else -> "AI ตอบกลับผิดพลาด ($code): $m"
                })
            }
            val res = JSONObject(txt)
            val content = res.getJSONArray("content")
            for (i in 0 until content.length()) {
                val b = content.getJSONObject(i)
                if (b.optString("type") == "text") out.append(b.optString("text"))
            }
            if (res.optString("stop_reason") != "pause_turn") break
            // long web-search turn: send the partial turn back so the model can continue
            msgs = JSONArray(msgs.toString()).put(JSONObject().put("role", "assistant").put("content", content))
        }
        return out.toString().trim().ifEmpty { "ยังตอบไม่ได้ ลองถามใหม่อีกครั้ง" }
    }

    /** Built-in answer when there is no API key: the bot's own analysis, readable. */
    fun localAnswer(ctx: Context): String {
        val r = SignalService.lastBrain ?: return "ยังไม่มีข้อมูลตลาด กด \"เริ่มเฝ้าตลาด\" ในแอปก่อน"
        return "📈 วิเคราะห์จากสมองบอท\n" + SignalService.chartText(ctx, r) + "\n\n" + SignalService.planText(ctx) +
            "\n\n📰 ข่าว\n" + NewsBrain.today(News.events(ctx), System.currentTimeMillis())
    }

    // ------------------------------------------------------------------ data pack
    private fun c(cs: List<Candle>, n: Int, off: Double, fmtT: (Long) -> String) = cs.takeLast(n).joinToString("\n") {
        "${fmtT(it.t)} O%.1f H%.1f L%.1f C%.1f".format(it.o + off, it.h + off, it.l + off, it.c + off)
    }

    fun pack(ctx: Context): String {
        val now = System.currentTimeMillis()
        val p = prefs(ctx); val st = Store(ctx)
        val off = p.getFloat("broker_off", 0f).toDouble()
        val r = SignalService.lastBrain; val lq = SignalService.lastLiq
        fun px(v: Double) = "%.2f".format(v + off)
        val cal = Session.cal(now)
        val sb = StringBuilder()
        sb.append("เวลา (กรุงเทพ): %02d/%02d/%d %02d:%02d · ".format(cal.get(Calendar.DAY_OF_MONTH), cal.get(Calendar.MONTH) + 1, cal.get(Calendar.YEAR), cal.get(Calendar.HOUR_OF_DAY), cal.get(Calendar.MINUTE)))
        sb.append(if (Session.open(now)) "อยู่ในช่วงเทรดของผู้ใช้\n" else "นอกช่วงเทรดของผู้ใช้ (08:00–00:00)\n")
        sb.append("ราคาบอทมาจาก PAXG/USDT (ทองโทเคน) แปลงเป็นราคาโบรกโดยบวก %.2f%s\n".format(off, if (off == 0.0) " (ยังไม่ได้วัดค่าชดเชยจากโบรก ราคาอาจต่างจริงเล็กน้อย)" else ""))
        if (r != null) {
            fun arrow(v: Int) = when (v) { 1 -> "ขึ้น"; -1 -> "ลง"; else -> "ไม่ชัด" }
            val tf = st.interval; val (h1, h2) = Market.higher(tf)
            sb.append("\n[ภาพรวมจากสมองบอท]\nราคาล่าสุด ≈ ${px(r.price)}\nสภาพตลาด: ${r.regimeTxt}\n")
            sb.append("เทรนด์ $tf ${arrow(r.t1)} · $h1 ${arrow(r.t2)} · $h2 ${arrow(r.t3)}\n")
            sb.append("เทรนด์หลัก: ${r.mainTrend.th}${if (r.mainExhausted) " (ยืดเกินไป)" else ""} — ${r.mainWhy}\n")
            sb.append("ความมั่นใจบอท BUY %.0f / SELL %.0f · ท่าที่เปิดใช้: %s\n".format(r.confL, r.confS, r.active.joinToString()))
            r.quant?.let { q ->
                sb.append("Quant score %+.2f (−1 ขาย…+1 ซื้อ) · ในอดีตกรณีคล้ายกันขึ้น %.0f%% จาก %d ครั้ง · ML โอกาสขึ้น %.0f%% (แม่นย้อนหลัง %.0f%% จาก %d)\n".format(q.score, q.probUp * 100, q.similar, q.mlProb * 100, q.mlAccuracy * 100, q.mlTested))
                sb.append("ปัจจัยหลัก: " + q.features.sortedByDescending { abs(it.second * it.third) }.take(6).joinToString(" · ") { "%s %+.2f".format(it.first, it.second) } + "\n")
            }
            r.map?.let { m ->
                sb.append("โครงสร้าง: ${when (m.structure) { 1 -> "HH/HL ขาขึ้น"; -1 -> "LH/LL ขาลง"; else -> "ผสม" }} · สวิงล่าสุด: " + m.swings.takeLast(6).joinToString(" ") { "${it.label} ${px(it.price)}" } + "\n")
                sb.append("โซนที่ยังไม่ถูกทะลุ: " + m.zones.joinToString(" · ") { (if (it.demand) "ดีมานด์ " else "ซัพพลาย ") + "${px(it.bot)}–${px(it.top)} (แตะ ${it.touches})" }.ifEmpty { "—" } + "\n")
            }
            r.pos?.let { sb.append("บอทมีไม้จำลองเปิดอยู่: ${it}\n") }
        } else sb.append("\n(สมองบอทยังไม่ได้วิเคราะห์ — ผู้ใช้ยังไม่ได้เปิดเฝ้าตลาด)\n")
        if (lq != null) {
            sb.append("\n[สภาพคล่อง]\nATR(H1) ≈ %.1f ดอลลาร์\n".format(lq.atr))
            sb.append(lq.levels().sortedByDescending { it.second }.joinToString("\n") { "${it.first}: ${px(it.second)}" } + "\n")
        }
        val fD = java.text.SimpleDateFormat("dd/MM", java.util.Locale.US).apply { timeZone = java.util.TimeZone.getTimeZone("Asia/Bangkok") }
        val fH = java.text.SimpleDateFormat("dd/MM HH:mm", java.util.Locale.US).apply { timeZone = java.util.TimeZone.getTimeZone("Asia/Bangkok") }
        try { sb.append("\n[แท่ง D1 ล่าสุด]\n" + c(Market.candles("1d", 30), 20, off) { fD.format(java.util.Date(it)) } + "\n") } catch (_: Exception) {}
        try { sb.append("\n[แท่ง H4 ล่าสุด]\n" + c(Market.candles("4h", 60), 24, off) { fH.format(java.util.Date(it)) } + "\n") } catch (_: Exception) {}
        try { sb.append("\n[แท่ง H1 ล่าสุด]\n" + c(Market.candles("1h", 60), 24, off) { fH.format(java.util.Date(it)) } + "\n") } catch (_: Exception) {}
        try {
            val e = Market.eur("1d", 10)
            if (e != null && e.size >= 6) sb.append("\n[ดอลลาร์ ผ่าน EURUSD — EUR ขึ้น = ดอลลาร์อ่อน]\nล่าสุด %.4f · 1 วัน %+.2f%% · 5 วัน %+.2f%%\n".format(e.last().c, (e.last().c / e[e.size - 2].c - 1) * 100, (e.last().c / e[e.size - 6].c - 1) * 100))
        } catch (_: Exception) {}
        val ev = News.events(ctx).sortedBy { it.t }
        sb.append("\n[ปฏิทินข่าวแรง USD สัปดาห์นี้] (${News.status(ctx)})\n")
        sb.append(ev.joinToString("\n") { "${fH.format(java.util.Date(it.t))} ${it.title} · คาด ${it.forecast.ifBlank { "—" }} · ก่อน ${it.previous.ifBlank { "—" }}${if (it.t < now) " · ออกแล้ว (ตัวเลขจริงให้ค้นเว็บ)" else ""}" }.ifEmpty { "—" } + "\n")
        sb.append("\n[บัญชีผู้ใช้]\nพอร์ต $%.2f · กำไร/ขาดทุนวันนี้ %+.2f · เป้าวันละ $%.2f · ไม้วันนี้ %d/3 · บอทกดเทรดเอง: %s\n".format(
            st.balance, AutoTrader.dayPnl(ctx), st.targetUsd(), AutoTrader.tradesToday(ctx), if (AutoTrader.enabled(ctx)) "เปิด" else "ปิด"))
        sb.append(Forward.summary(ctx, "ULTRA") + "\n")
        st.backtest.takeIf { it.isNotBlank() }?.let { sb.append("Backtest ล่าสุด: " + it.lines().take(6).joinToString(" | ") + "\n") }
        return sb.toString()
    }
}
