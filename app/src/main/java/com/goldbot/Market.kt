package com.goldbot

import org.json.JSONArray
import java.net.HttpURLConnection
import java.net.URL

data class Candle(val t: Long, val o: Double, val h: Double, val l: Double, val c: Double,
                  val v: Double = 0.0, val ct: Long = 0L)

/** Gold prices from Binance public market data (PAXG/USDT tracks spot gold). No API key needed. */
object Market {
    private val hosts = listOf("https://data-api.binance.vision", "https://api.binance.com")

    /** Closed candles only (the still-forming candle is dropped). */
    fun candles(interval: String, limit: Int = 1000): List<Candle> {
        var last: Exception? = null
        for (h in hosts) {
            try {
                val con = URL("$h/api/v3/klines?symbol=PAXGUSDT&interval=$interval&limit=$limit")
                    .openConnection() as HttpURLConnection
                con.connectTimeout = 10000
                con.readTimeout = 20000
                val body = con.inputStream.bufferedReader().use { it.readText() }
                val arr = JSONArray(body)
                val now = System.currentTimeMillis()
                val out = ArrayList<Candle>(arr.length())
                for (i in 0 until arr.length()) {
                    val k = arr.getJSONArray(i)
                    val ct = k.getLong(6) + 1
                    if (ct > now) continue
                    out.add(Candle(k.getLong(0), k.getString(1).toDouble(), k.getString(2).toDouble(),
                        k.getString(3).toDouble(), k.getString(4).toDouble(), k.getString(5).toDouble(), ct))
                }
                return out
            } catch (e: Exception) {
                last = e
            }
        }
        throw last ?: Exception("no data")
    }

    /** Higher timeframes used for the multi-TF trend filter. */
    fun higher(tf: String): Pair<String, String> = when (tf) {
        "1m", "3m" -> "5m" to "15m"
        "5m" -> "15m" to "1h"
        "15m" -> "1h" to "4h"
        "30m" -> "2h" to "4h"
        "1h" -> "4h" to "1d"
        "2h" -> "4h" to "1d"
        "4h" -> "1d" to "1w"
        else -> "1w" to "1w"
    }
}
