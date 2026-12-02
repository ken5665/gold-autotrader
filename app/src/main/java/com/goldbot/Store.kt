package com.goldbot

import android.content.Context
import android.content.SharedPreferences
import org.json.JSONArray
import org.json.JSONObject
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

class Store(ctx: Context) {
    private val p: SharedPreferences = ctx.getSharedPreferences("goldbot", Context.MODE_PRIVATE)

    var running: Boolean
        get() = p.getBoolean("running", false)
        set(v) = p.edit().putBoolean("running", v).apply()

    var interval: String
        get() = p.getString("interval", "15m")!!
        set(v) = p.edit().putString("interval", v).apply()

    var balance: Double
        get() = p.getString("balance", "1000")!!.toDoubleOrNull() ?: 1000.0
        set(v) = p.edit().putString("balance", v.toString()).apply()

    var riskPct: Double
        get() = p.getString("risk", "1")!!.toDoubleOrNull() ?: 1.0
        set(v) = p.edit().putString("risk", v.toString()).apply()

    var rr: Double
        get() = p.getString("rr", "2")!!.toDoubleOrNull() ?: 2.0
        set(v) = p.edit().putString("rr", v.toString()).apply()

    var contractSize: Double
        get() = p.getString("contract", "100")!!.toDoubleOrNull() ?: 100.0
        set(v) = p.edit().putString("contract", v.toString()).apply()

    var useTrend: Boolean
        get() = p.getBoolean("trend", true)
        set(v) = p.edit().putBoolean("trend", v).apply()

    var lastSignalTime: Long
        get() = p.getLong("lastSig", 0)
        set(v) = p.edit().putLong("lastSig", v).apply()

    var status: String
        get() = p.getString("status", "ยังไม่เริ่ม")!!
        set(v) = p.edit().putString("status", v).apply()

    var lastScan: String
        get() = p.getString("scan", "")!!
        set(v) = p.edit().putString("scan", v).apply()

    fun settings() = Settings(rr = rr, useTrend = useTrend)

    fun addLog(text: String) {
        val arr = JSONArray(p.getString("log", "[]"))
        val o = JSONObject().put("t", System.currentTimeMillis()).put("m", text)
        val out = JSONArray().put(o)
        for (i in 0 until minOf(arr.length(), 49)) out.put(arr.get(i))
        p.edit().putString("log", out.toString()).apply()
    }

    fun logs(): List<String> {
        val arr = JSONArray(p.getString("log", "[]"))
        val f = SimpleDateFormat("dd/MM HH:mm", Locale.getDefault())
        return (0 until arr.length()).map {
            val o = arr.getJSONObject(it)
            f.format(Date(o.getLong("t"))) + "  " + o.getString("m")
        }
    }

    fun clearLog() = p.edit().putString("log", "[]").apply()
}
