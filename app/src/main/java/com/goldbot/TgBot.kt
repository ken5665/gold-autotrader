package com.goldbot

import android.content.Context
import org.json.JSONObject
import java.net.HttpURLConnection
import java.net.URL
import java.net.URLEncoder

/** Posts trade reports to the user's own Telegram group through a bot the user created with @BotFather. */
object TgBot {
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

    /** Fire-and-forget send. */
    fun send(ctx: Context, text: String) {
        if (!ready(ctx)) return
        val tok = token(ctx)
        val chat = chatId(ctx)
        Thread {
            try {
                call(tok, "sendMessage", "chat_id=" + enc(chat) + "&text=" + enc(text) + "&disable_web_page_preview=true")
            } catch (_: Exception) {}
        }.start()
    }

    fun sendNow(ctx: Context, text: String): String = try {
        val r = call(token(ctx), "sendMessage", "chat_id=" + enc(chatId(ctx)) + "&text=" + enc(text))
        if (r.optBoolean("ok")) "ส่งแล้ว ✅" else "ส่งไม่ได้: " + r.optString("description")
    } catch (e: Exception) {
        "ส่งไม่ได้: ${e.javaClass.simpleName}"
    }
}
