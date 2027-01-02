package com.goldbot

import android.content.Context
import org.json.JSONObject
import java.net.HttpURLConnection
import java.net.URL
import java.net.URLEncoder

/** Posts trade reports to the user's own Telegram group through a bot the user created with @BotFather. */
object TgBot {
    /** Slow jobs from chat (AI questions, simulations, backtests): one at a time, at most 3 waiting — no thread pile-up. */
    private val heavy = java.util.concurrent.ThreadPoolExecutor(1, 1, 30, java.util.concurrent.TimeUnit.SECONDS, java.util.concurrent.ArrayBlockingQueue(3))
    private fun heavy(ctx: Context, job: () -> Unit) {
        try { heavy.execute { try { job() } catch (_: Exception) {} } }
        catch (_: java.util.concurrent.RejectedExecutionException) { send(ctx, "⏳ บอทกำลังทำงานหนักอยู่หลายคำสั่ง — ลองใหม่อีกสักครู่") }
    }

    private fun prefs(ctx: Context) = ctx.getSharedPreferences("goldbot", Context.MODE_PRIVATE)

    fun token(ctx: Context) = prefs(ctx).getString("bot_token", "")!!.trim()
    fun chatId(ctx: Context) = prefs(ctx).getString("bot_chat", "")!!
    fun chatTitle(ctx: Context) = prefs(ctx).getString("bot_chat_title", "")!!
    fun setToken(ctx: Context, t: String) = prefs(ctx).edit().putString("bot_token", t.trim()).apply()
    fun ready(ctx: Context) = token(ctx).isNotEmpty() && chatId(ctx).isNotEmpty()

    private fun call(token: String, method: String, params: String = ""): JSONObject {
        val con = URL("https://api.telegram.org/bot$token/$method").openConnection() as HttpURLConnection
        con.connectTimeout = 10000
        con.readTimeout = 15000
        if (params.isNotEmpty()) {
            con.requestMethod = "POST"
            con.doOutput = true
            con.setRequestProperty("Content-Type", "application/x-www-form-urlencoded")
            con.outputStream.use { it.write(params.toByteArray()) }
        }
        val stream = if (con.responseCode in 200..299) con.inputStream else con.errorStream
        return JSONObject(stream.bufferedReader().use { it.readText() })
    }

    /** Finds the group the bot was added to. Returns a message for the user. */
    fun detectGroup(ctx: Context): String {
        val tok = token(ctx)
        if (tok.isEmpty()) return "ยังไม่ได้ใส่ Bot token"
        val me = call(tok, "getMe")
        if (!me.optBoolean("ok")) return "Token ไม่ถูกต้อง"
        val res = call(tok, "getUpdates", "allowed_updates=" + enc("[\"message\",\"my_chat_member\",\"channel_post\"]"))
        val arr = res.optJSONArray("result") ?: return "อ่านข้อมูลจาก Telegram ไม่ได้"
        for (i in arr.length() - 1 downTo 0) {
            val u = arr.getJSONObject(i)
            val chat = (u.optJSONObject("my_chat_member") ?: u.optJSONObject("message") ?: u.optJSONObject("channel_post"))
                ?.optJSONObject("chat") ?: continue
            val type = chat.optString("type")
            if (type == "group" || type == "supergroup" || type == "channel") {
                prefs(ctx).edit().putString("bot_chat", chat.get("id").toString())
                    .putString("bot_chat_title", chat.optString("title")).apply()
                return "เชื่อมกับกลุ่ม \"${chat.optString("title")}\" แล้ว"
            }
        }
        return "ยังไม่เจอกลุ่ม: เพิ่มบอทเข้ากลุ่ม แล้วพิมพ์ /start ในกลุ่ม 1 ครั้ง จากนั้นกดเชื่อมอีกครั้ง"
    }

    private fun enc(s: String) = URLEncoder.encode(s, "UTF-8")

    /**
     * Commands typed in the user's group: /stop /start /status /pnl /help.
     * Only messages from the linked group are obeyed.
     */
    fun pollStatus(ctx: Context): String {
        val p = prefs(ctx); val ok = p.getLong("poll_ok_at", 0); val err = p.getString("poll_err", "") ?: ""
        return "Telegram รับคำสั่ง: " + when {
            err.contains("Conflict", true) -> "⚠️ มีอีกโปรแกรมใช้บอทตัวนี้อยู่ (ถอนแอปซ้ำ/เครื่องอื่นที่ใส่ token เดียวกัน)"
            err.isNotEmpty() -> "⚠️ $err"
            ok == 0L -> "ยังไม่เริ่ม"
            else -> "✅ เช็คล่าสุด ${(System.currentTimeMillis() - ok) / 1000} วินาทีที่แล้ว"
        }
    }

    fun poll(ctx: Context) {
        if (!ready(ctx)) return
        val p = prefs(ctx)
        // the list Telegram shows after typing "/", registered again whenever it changes
        val menu = (token(ctx) + Help.menuJson()).hashCode()
        if (p.getInt("menu_set", 0) != menu && System.currentTimeMillis() - p.getLong("menu_try", 0) > 3600_000L) {
            p.edit().putLong("menu_try", System.currentTimeMillis()).apply()
            try { if (call(token(ctx), "setMyCommands", "commands=" + enc(Help.menuJson())).optBoolean("ok")) p.edit().putInt("menu_set", menu).apply() } catch (_: Exception) {}
        }
        val off = p.getLong("bot_offset", 0)
        val res = try { call(token(ctx), "getUpdates", "timeout=0&offset=${off}&allowed_updates=" + enc("[\"message\",\"callback_query\"]")) }
            catch (e: Exception) { p.edit().putString("poll_err", e.javaClass.simpleName).apply(); return }
        if (!res.optBoolean("ok", true)) { p.edit().putString("poll_err", res.optString("description")).apply(); return }
        p.edit().putLong("poll_ok_at", System.currentTimeMillis()).putString("poll_err", "").apply()
        val arr = res.optJSONArray("result") ?: return
        var next = off
        for (i in 0 until arr.length()) {
            val u = arr.getJSONObject(i)
            next = maxOf(next, u.getLong("update_id") + 1)
            u.optJSONObject("callback_query")?.let { q ->
                val data = q.optString("data")
                if (q.optJSONObject("message")?.optJSONObject("chat")?.get("id")?.toString() == chatId(ctx)) {
                    try { call(token(ctx), "answerCallbackQuery", "callback_query_id=" + enc(q.getString("id"))) } catch (_: Exception) {}
                    data.substringAfter(':').toIntOrNull()?.let { PlanDesk.answer(ctx, it, data.startsWith("ok:")) }
                }
            }
            val msg = u.optJSONObject("message") ?: continue
            if (msg.optJSONObject("chat")?.get("id")?.toString() != chatId(ctx)) continue
            val text = msg.optString("text").trim()
            val cmd = text.substringBefore('@').substringBefore(' ').lowercase()
            // expert brain: /ask, /ai, a reply to one of the bot's messages, or a message starting with "บอท"
            val replyToBot = msg.optJSONObject("reply_to_message")?.optJSONObject("from")?.optBoolean("is_bot") == true
            if (cmd == "/ask" || cmd == "/ai" || (replyToBot && !text.startsWith("/")) || text.startsWith("บอท")) {
                val q = if (cmd == "/ask" || cmd == "/ai") text.substringAfter(' ', "") else text.removePrefix("บอท").trim()
                val quoted = if (replyToBot) msg.optJSONObject("reply_to_message")?.optString("text")?.take(1500) ?: "" else ""
                heavy(ctx) {
                    try { call(token(ctx), "sendChatAction", "chat_id=" + enc(chatId(ctx)) + "&action=typing") } catch (_: Exception) {}
                    val full = if (quoted.isNotEmpty()) "$q\n\n(ผู้ใช้ตอบกลับข้อความนี้ของบอท: \"$quoted\")" else q
                    sendOk(ctx, AiBrain.ask(ctx, full))
                }
                continue
            }
            val arg = text.substringAfter(' ', "").trim()
            when (cmd) {
                "/ok", "/no" -> { PlanDesk.answer(ctx, arg.removePrefix("#").toIntOrNull() ?: -1, cmd == "/ok"); continue }
                "/plan_on" -> { PlanDesk.setOn(ctx, true); send(ctx, "🗺️ เปิดโหมดแผนแล้ว: ทุกออเดอร์ของบอทต้องกดยืนยัน (บัญชีเดโมเท่านั้น)"); continue }
                "/plan_off" -> { PlanDesk.setOn(ctx, false); send(ctx, "🗺️ ปิดโหมดแผนแล้ว — บอทกลับไปทำงานแบบเดิม (อาจเข้าเองโดยไม่ถาม ถ้าเปิดกดเทรดอัตโนมัติ)"); continue }
                "/plan" -> if (PlanDesk.on(ctx)) { heavy(ctx) { PlanDesk.show(ctx) }; continue }
                "/meet" -> { heavy(ctx) { MeetDesk.call(ctx) }; continue }
                "/meet_on" -> { MeetDesk.setOn(ctx, true); send(ctx, "🏛️ เปิดประชุมอัตโนมัติ: เมื่อมีแผนหรือการ์ดใหม่ และสรุปทุกคืน 23:30\n${Meeting.FOOT}"); continue }
                "/meet_off" -> { MeetDesk.setOn(ctx, false); send(ctx, "🏛️ ปิดประชุมอัตโนมัติแล้ว (ยังเก็บคะแนนบอทต่อ)\n${Meeting.FOOT}"); continue }
                "/levels" -> { heavy(ctx) { LevelWatch.show(ctx) }; continue }
                "/week" -> { heavy(ctx) { send(ctx, PlanDesk.week(ctx)) }; continue }
                "/newswindow" -> { val n = arg.split(Regex("\\s+")).mapNotNull { it.toIntOrNull() }; val s = Store(ctx)
                    if (n.size == 2) { s.newsBefore = n[0]; s.newsAfter = n[1] }
                    send(ctx, "📰 งดเข้าใหม่ก่อนข่าวแรง ${s.newsBefore} นาที · หลังข่าว ${s.newsAfter} นาที\nตั้งใหม่: /newswindow 45 30"); continue }
                "/positions", "/pos" -> { AutoTrader.runExclusive { send(ctx, Manager.syncNow(ctx) + "\n" + Manager.status(ctx)) }; send(ctx, "🔄 กำลังเปิด MT5 อ่านไม้และยอดเงินจริง…"); continue }
                "/closeall" -> { AutoTrader.runExclusive { send(ctx, Mt5.closeAll(ctx, setOf(1, -1), "สั่งปิดจาก Telegram")); Manager.syncNow(ctx) }; send(ctx, "🛑 กำลังปิดไม้ทองทั้งหมดใน MT5…"); continue }
                "/journal" -> { val j = Manager.journal(ctx); send(ctx, Journal.stats(Journal.week(j, System.currentTimeMillis()), "📒 7 วันล่าสุด") + "\n\n" + Journal.stats(j, "📚 ทั้งหมด") +
                    (if (j.size >= 5) "\n\n📐 ตัวชี้วัดครบชุด (ทั้งหมด):\n" + Metrics.of(j.sortedBy { it.t1 }.map { it.r }).text() else "") + "\n\n🧑‍🏫 " + Journal.coach(j)); continue }
                "/lab" -> { send(ctx, NightLab.lastReport(ctx).ifEmpty { "🌙 ห้องวิจัยกลางคืนยังไม่เคยรัน — จะเริ่มเองตี 1 ทุกคืน (พิมพ์ /lab_now เพื่อรันทันที ~5–30 นาที)" }); continue }
                "/realdata" -> { send(ctx, RealGold.status(ctx) + "\n(ใส่/ทดสอบ key ได้ในแอพเท่านั้น — ห้ามส่ง key ในกลุ่ม)"); continue }
                "/odds", "/tm" -> { val a = text.trim().split(Regex("\\s+")).drop(1); heavy(ctx) { send(ctx, TmCache.command(ctx, a)) }; continue }
                "/labhistory", "/lab_history" -> { send(ctx, NightLab.history(ctx)); continue }
                "/zones", "/zone" -> { send(ctx, ZoneWatch.text(ctx)); heavy(ctx) { card(ctx) }; continue }
                "/zones_on" -> { ZoneWatch.setOn(ctx, true); send(ctx, "🧱 เปิดแจ้งเตือนดีมาน/ซัพพลาย กลับตัว และเบรกเอาท์ (M5–D1) แล้ว"); continue }
                "/zones_off" -> { ZoneWatch.setOn(ctx, false); send(ctx, "🧱 ปิดแจ้งเตือนโซนแล้ว (/zones ยังดูโซนได้)"); continue }
                "/story" -> { heavy(ctx) { sendOk(ctx, try { StoryWatch.summary(ctx) } catch (e: Exception) { "โหลดประวัติราคาไม่ได้: ${e.javaClass.simpleName}" }) }; send(ctx, "📖 กำลังเปิดประวัติราคาทอง (ครั้งแรกอาจใช้ 1–2 นาที)…"); continue }
                "/story_demo" -> { heavy(ctx) { try { StoryWatch.demo(ctx) } catch (e: Exception) { sendOk(ctx, "ทำตัวอย่างไม่ได้: ${e.javaClass.simpleName}") } }; send(ctx, "📖 กำลังวาดตัวอย่าง…"); continue }
                "/story_on" -> { StoryWatch.setOn(ctx, true); send(ctx, "📖 เปิดอ่านกราฟเป็นภาษาคน + เฉลยย้อนหลังแล้ว"); continue }
                "/story_off" -> { StoryWatch.setOn(ctx, false); send(ctx, "📖 ปิดอ่านกราฟอัตโนมัติแล้ว (/story ยังดูสถิติได้)"); continue }
                "/lab_now" -> { if (NightLab.running) send(ctx, "🌙 ห้องวิจัยกำลังรันอยู่แล้ว") else { NightLab.start(ctx, 3600_000L); send(ctx, "🌙 เริ่มห้องวิจัยแล้ว (สูงสุด 1 ชม.) ผลจะส่งมาที่นี่") }; continue }
                "/sweeptest" -> { heavy(ctx) { sendOk(ctx, try { NightLab.sweepTest(ctx) } catch (e: Exception) { "ทดสอบไม่สำเร็จ: ${e.javaClass.simpleName}" }) }; send(ctx, "🧪 กำลังเทียบ Sweep เดิมกับ Sweep+MSS+FVG (อาจใช้หลายนาที)…"); continue }
                "/newsbt" -> { heavy(ctx) { sendOk(ctx, try { NewsBot.backtest(ctx) } catch (e: Exception) { "📰 Backtest เทรดข่าวไม่สำเร็จ: ${e.javaClass.simpleName}" }) }; send(ctx, "📰 กำลังโหลดราคาทองย้อนหลัง ~8 เดือน แล้วทดสอบท่าเทรดข่าว (1–3 นาที)…"); continue }
                "/newsbot" -> { send(ctx, "📰🤖 บอทเทรดข่าว: " + (if (NewsBot.on(ctx)) "เปิด" else "ปิด") + " · ท่าที่ผ่านเกณฑ์: " + NewsBot.passed(ctx).ifEmpty { setOf("ยังไม่มี") }.joinToString() + "\n\n" + NewsBot.lastReport(ctx) + "\n\nสั่ง /newsbt = ทดสอบใหม่ · /newsbot_off · /newsbot_on"); continue }
                "/newsbot_off" -> { NewsBot.setOn(ctx, false); send(ctx, "📰 ปิดบอทเทรดข่าวแล้ว"); continue }
                "/newsbot_on" -> { NewsBot.setOn(ctx, true); send(ctx, "📰 เปิดบอทเทรดข่าวแล้ว (เทรดเฉพาะท่าที่ผ่าน Backtest)"); continue }
                "/mt5" -> { AutoTrader.runExclusive { send(ctx, Mt5.diag(ctx)) }; send(ctx, "🧪 กำลังทดสอบอ่าน MT5 (ไม่กดซื้อขาย)…"); continue }
            }
            if (cmd == "/ai_reset") { AiBrain.clearHistory(ctx); send(ctx, "🧠 ล้างความจำบทสนทนาแล้ว"); continue }
            val reply = (if (cmd == "/calc") MoneyCalc.command(text.substringAfter(' ', ""), Store(ctx).contract)
                else if (cmd == "/price") price(ctx, text.substringAfter(' ', "").trim())
                else if (cmd == "/target") target(ctx, text.substringAfter(' ', "").trim())
                else if (cmd == "/take") AutoTrader.take(ctx, text.substringAfter(' ', "").trim().removePrefix("#").toIntOrNull() ?: -1)
                else handle(ctx, cmd)) ?: continue
            send(ctx, reply)
            if (cmd == "/price" || cmd == "/plan") heavy(ctx) { card(ctx) }      // every price answer comes with the boxes
        }
        if (next != off) p.edit().putLong("bot_offset", next).apply()
    }

    private fun card(ctx: Context) { if (try { !ZoneCard.send(ctx) } catch (_: Exception) { true }) sendOk(ctx, "🧱 วาดกรอบดีมาน/ซัพพลายไม่ได้ตอนนี้ (โหลดราคาไม่สำเร็จ) ลอง /zones อีกครั้ง") }

    private fun target(ctx: Context, arg: String): String {
        val st = Store(ctx)
        arg.replace("$", "").replace(",", "").toDoubleOrNull()?.let { st.dailyTarget = it }
        val t = st.targetUsd()
        return "🏁 เป้ากำไรต่อวัน: $%.2f%s\n%s\nวันนี้ทำได้ %+.2f".format(t, if (st.dailyTarget <= 0) " (อัตโนมัติ 1%)" else "",
            DailyBrief.targetAdvice(t, st.balance), AutoTrader.dayPnl(ctx)) +
            "\nตั้งใหม่: /target 20 · กลับเป็นอัตโนมัติ: /target 0"
    }

    private fun handle(ctx: Context, cmd: String): String? {
        val st = Store(ctx)
        return when (cmd) {
            "/stop" -> { AutoTrader.setEnabled(ctx, false); "⏹️ หยุดการกดเทรดอัตโนมัติแล้ว (ไม้ที่เปิดอยู่ยังมี SL/TP ตามเดิม)" }
            "/start" -> {
                AutoTrader.resumeAfterHalt(ctx)?.let { return it }
                val g = AutoTrader.gate(ctx)
                if (g != null) "🔒 ยังเปิดเงินจริงไม่ได้: $g"
                else { AutoTrader.setEnabled(ctx, true); "▶️ เปิดการกดเทรดอัตโนมัติแล้ว (ถ้าเคยโดนเบรกฉุกเฉิน จะเริ่มที่ครึ่งขนาด)\n" + TESTED_BOT }
            }
            "/status" -> "📊 สถานะ\n" + Manager.status(ctx) + "\n" + TESTED_BOT + "\n" + offsetText(ctx) + "\n" + RealGold.status(ctx) + "\n" + st.status + "\nกดเทรดอัตโนมัติ: " + (if (AutoTrader.enabled(ctx)) "เปิด" else "ปิด") +
                " · แหล่ง: " + AutoTrader.source(ctx) + "\nพอร์ต ~$" + "%.2f".format(st.balance) + "\n\n" + st.dash
            "/pnl" -> "💰 ผลงาน\n" + Forward.summary(ctx, "ULTRA").replace("ทดสอบเดินหน้า", "สมอง ULTRA") +
                "\n" + Forward.summary(ctx, "TG").replace("ทดสอบเดินหน้า", "สัญญาณกลุ่ม") + "\n\n" + TgEngine.stats(ctx)
            "/plan" -> "🗺️ แผนเทรดตอนนี้\n" + SignalService.planText(ctx)
            "/strict" -> Manager.strictStatus(ctx)
            "/strict_off" -> Manager.requestStrictOff(ctx)
            "/strict_on" -> { Manager.strictOn(ctx); "🛡️ เปิดโหมดคุมเข้มแล้ว (มีผลทันที)" }
            "/brief" -> SignalService.morningBrief(ctx, true)
            "/news" -> SignalService.newsText(ctx)
            "/help" -> Help.text()
            else -> null
        }
    }

    /** Fire-and-forget send. */
    /** Telegram rejects messages over 4096 characters: split long ones at line breaks. */
    fun chunks(text: String, max: Int = 3800): List<String> {
        if (text.length <= max) return listOf(text)
        val out = ArrayList<String>(); val sb = StringBuilder()
        for (line in text.split("\n")) {
            if (sb.length + line.length + 1 > max && sb.isNotEmpty()) { out.add(sb.toString()); sb.setLength(0) }
            sb.append(line.take(max)).append('\n')
        }
        if (sb.isNotEmpty()) out.add(sb.toString().trimEnd())
        return out
    }

    /** A message with inline buttons (label to callback data). Call from a background thread. */
    fun sendButtons(ctx: Context, text: String, vararg buttons: Pair<String, String>): Boolean {
        if (!ready(ctx)) return false
        val row = org.json.JSONArray()
        for ((label, data) in buttons) row.put(JSONObject().put("text", label).put("callback_data", data))
        val kb = JSONObject().put("inline_keyboard", org.json.JSONArray().put(row)).toString()
        return try {
            call(token(ctx), "sendMessage", "chat_id=" + enc(chatId(ctx)) + "&text=" + enc(text) + "&reply_markup=" + enc(kb)).optBoolean("ok")
        } catch (_: Exception) { false }
    }

    /** Send now and report whether Telegram accepted every part. Call from a background thread. */
    fun sendOk(ctx: Context, text: String): Boolean {
        if (!ready(ctx)) return false
        return chunks(text).all { part ->
            try { call(token(ctx), "sendMessage", "chat_id=" + enc(chatId(ctx)) + "&text=" + enc(part) + "&disable_web_page_preview=true").optBoolean("ok") }
            catch (_: Exception) { false }
        }
    }

    /** A picture with a caption (Telegram allows 1024 characters; longer text follows as its own message). Background thread only. */
    fun sendPhoto(ctx: Context, png: ByteArray, caption: String): Boolean {
        if (!ready(ctx)) return false
        return try {
            val b = "goldbot" + System.nanoTime()
            val con = URL("https://api.telegram.org/bot${token(ctx)}/sendPhoto").openConnection() as HttpURLConnection
            con.connectTimeout = 10_000; con.readTimeout = 30_000
            con.requestMethod = "POST"; con.doOutput = true
            con.setRequestProperty("Content-Type", "multipart/form-data; boundary=$b")
            con.outputStream.use { o ->
                fun field(k: String, v: String) = o.write("--$b\r\nContent-Disposition: form-data; name=\"$k\"\r\n\r\n$v\r\n".toByteArray())
                field("chat_id", chatId(ctx))
                if (caption.length <= 1024) field("caption", caption)
                o.write("--$b\r\nContent-Disposition: form-data; name=\"photo\"; filename=\"chart.png\"\r\nContent-Type: image/png\r\n\r\n".toByteArray())
                o.write(png); o.write("\r\n--$b--\r\n".toByteArray())
            }
            val ok = (if (con.responseCode in 200..299) con.inputStream else con.errorStream).bufferedReader().use { JSONObject(it.readText()) }.optBoolean("ok")
            ok && (caption.length <= 1024 || sendOk(ctx, caption))
        } catch (_: Exception) { false }
    }

    fun send(ctx: Context, text: String) {
        if (!ready(ctx)) return
        val tok = token(ctx)
        val chat = chatId(ctx)
        Thread {
            try {
                for (part in chunks(text)) call(tok, "sendMessage", "chat_id=" + enc(chat) + "&text=" + enc(part) + "&disable_web_page_preview=true")
            } catch (_: Exception) {}
        }.start()
    }

    fun sendNow(ctx: Context, text: String): String = try {
        val r = call(token(ctx), "sendMessage", "chat_id=" + enc(chatId(ctx)) + "&text=" + enc(text))
        if (r.optBoolean("ok")) "ส่งแล้ว ✅" else "ส่งไม่ได้: " + r.optString("description")
    } catch (e: Exception) {
        "ส่งไม่ได้: ${e.javaClass.simpleName}"
    }

    private const val TESTED_BOT = "⚠️ ทดสอบย้อนหลังทองจริง 2012–2022: กลยุทธ์พื้นฐานของบอทขาดทุนเฉลี่ย 0.14R (M15) / 0.06R (H1) ต่อไม้ — ใช้บัญชีเดโมเท่านั้น"

    private fun offsetText(ctx: Context): String = "ส่วนต่างราคาโบรก−ข้อมูลบอท: %+.2f".format(ctx.getSharedPreferences("goldbot", Context.MODE_PRIVATE).getFloat("broker_off", 0f))

    /** /price <price now on MT5>: align every price the bot shows with the broker's chart. */
    private fun price(ctx: Context, typed: String): String {
        if (typed.isEmpty()) return offsetText(ctx) + "\nวิธีปรับ: ดูราคาทองใน MT5 ตอนนี้ แล้วพิมพ์ /price 3650.50 (ใส่ราคาที่เห็น)"
        val feed = Market.price() ?: return "ดึงราคาไม่ได้ ลองใหม่อีกครั้ง"
        val off = PriceOffset.from(typed, feed) ?: return "ราคา \"$typed\" ต่างจากตลาด (~%.2f) มากเกินไป เช็คว่าพิมพ์ถูกไหม".format(feed)
        ctx.getSharedPreferences("goldbot", Context.MODE_PRIVATE).edit().putFloat("broker_off", off.toFloat()).apply()
        return "✅ ปรับราคาแล้ว: ส่วนต่าง %+.2f\nราคาที่บอทแจ้งหลังจากนี้จะเทียบกับ MT5".format(off)
    }
}
