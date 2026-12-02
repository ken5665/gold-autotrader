package com.goldbot

import org.json.JSONArray
import java.net.HttpURLConnection
import java.net.URL
import kotlin.math.abs
import kotlin.math.floor
import kotlin.math.max
import kotlin.math.min

data class Candle(val t: Long, val o: Double, val h: Double, val l: Double, val c: Double)

data class Zone(val top: Double, val bot: Double, val createdAt: Long)

data class Signal(
    val side: String, val time: Long, val entry: Double, val sl: Double, val tp: Double,
    val zoneTop: Double, val zoneBot: Double
) {
    val risk get() = abs(entry - sl)
}

data class Analysis(
    val price: Double, val lastClosedTime: Long,
    val demand: List<Zone>, val supply: List<Zone>,
    val signal: Signal?, val trendUp: Boolean?
)

data class Settings(
    val pivotLen: Int = 5, val maxZones: Int = 4, val atrLen: Int = 14,
    val minZoneAtr: Double = 0.2, val maxZoneAtr: Double = 1.5,
    val useTrend: Boolean = true, val emaLen: Int = 200,
    val slBufAtr: Double = 0.2, val rr: Double = 2.0,
    val allowBuy: Boolean = true, val allowSell: Boolean = true
)

/** Gold prices from Binance public market data (PAXG/USDT tracks spot gold). No API key needed. */
object Market {
    private val hosts = listOf("https://data-api.binance.vision", "https://api.binance.com")

    fun candles(interval: String, limit: Int = 600): List<Candle> {
        var last: Exception? = null
        for (h in hosts) {
            try {
                val url = URL("$h/api/v3/klines?symbol=PAXGUSDT&interval=$interval&limit=$limit")
                val con = url.openConnection() as HttpURLConnection
                con.connectTimeout = 10000
                con.readTimeout = 15000
                val body = con.inputStream.bufferedReader().use { it.readText() }
                val arr = JSONArray(body)
                val now = System.currentTimeMillis()
                val out = ArrayList<Candle>(arr.length())
                for (i in 0 until arr.length()) {
                    val k = arr.getJSONArray(i)
                    if (k.getLong(6) > now) continue // candle not closed yet
                    out.add(Candle(k.getLong(0), k.getString(1).toDouble(), k.getString(2).toDouble(),
                        k.getString(3).toDouble(), k.getString(4).toDouble()))
                }
                return out
            } catch (e: Exception) {
                last = e
            }
        }
        throw last ?: Exception("no data")
    }

    fun lastPrice(): Double {
        val c = URL("${hosts[0]}/api/v3/ticker/price?symbol=PAXGUSDT").readText()
        return org.json.JSONObject(c).getString("price").toDouble()
    }
}

/** Supply/Demand zone logic — same rules as the TradingView script. */
object ZoneEngine {

    private fun atr(cs: List<Candle>, len: Int): DoubleArray {
        val out = DoubleArray(cs.size) { Double.NaN }
        var prev = Double.NaN
        var sum = 0.0
        for (i in cs.indices) {
            val tr = if (i == 0) cs[i].h - cs[i].l else max(cs[i].h - cs[i].l,
                max(abs(cs[i].h - cs[i - 1].c), abs(cs[i].l - cs[i - 1].c)))
            if (i < len) {
                sum += tr
                if (i == len - 1) { prev = sum / len; out[i] = prev }
            } else {
                prev = (prev * (len - 1) + tr) / len
                out[i] = prev
            }
        }
        return out
    }

    private fun ema(cs: List<Candle>, len: Int): DoubleArray {
        val out = DoubleArray(cs.size) { Double.NaN }
        val k = 2.0 / (len + 1)
        var e = Double.NaN
        for (i in cs.indices) {
            e = if (i == 0) cs[i].c else cs[i].c * k + e * (1 - k)
            if (i >= len - 1) out[i] = e
        }
        return out
    }

    fun analyze(cs: List<Candle>, s: Settings): Analysis {
        val a = atr(cs, s.atrLen)
        val e = ema(cs, s.emaLen)
        val demand = ArrayList<Zone>()
        val supply = ArrayList<Zone>()
        var lastSignal: Signal? = null
        val n = cs.size
        val L = s.pivotLen

        for (j in cs.indices) {
            val c = cs[j]
            // ---- new zones from pivots confirmed on this bar
            val p = j - L
            if (p >= L && !a[j].isNaN()) {
                var isLow = true
                var isHigh = true
                for (k in p - L..p + L) {
                    if (k == p) continue
                    if (cs[k].l <= cs[p].l && (k > p || cs[k].l < cs[p].l)) isLow = false
                    if (cs[k].h >= cs[p].h && (k > p || cs[k].h > cs[p].h)) isHigh = false
                }
                if (isLow) {
                    val zb = cs[p].l
                    var zt = max(cs[p].o, cs[p].c)
                    zt = max(zt, zb + s.minZoneAtr * a[j])
                    zt = min(zt, zb + s.maxZoneAtr * a[j])
                    demand.add(Zone(zt, zb, cs[p].t))
                    if (demand.size > s.maxZones) demand.removeAt(0)
                }
                if (isHigh) {
                    val zt = cs[p].h
                    var zb = min(cs[p].o, cs[p].c)
                    zb = min(zb, zt - s.minZoneAtr * a[j])
                    zb = max(zb, zt - s.maxZoneAtr * a[j])
                    supply.add(Zone(zt, zb, cs[p].t))
                    if (supply.size > s.maxZones) supply.removeAt(0)
                }
            }
            if (a[j].isNaN()) continue

            var buy: Signal? = null
            var sell: Signal? = null
            val trendOkUp = !s.useTrend || (!e[j].isNaN() && c.c > e[j])
            val trendOkDn = !s.useTrend || (!e[j].isNaN() && c.c < e[j])

            var i = demand.size - 1
            while (i >= 0) {
                val z = demand[i]
                if (c.c < z.bot) {
                    demand.removeAt(i)
                } else if (buy == null && s.allowBuy && c.l <= z.top && c.c > z.top && c.c > c.o && trendOkUp) {
                    val sl = z.bot - s.slBufAtr * a[j]
                    buy = Signal("BUY", c.t, c.c, sl, c.c + (c.c - sl) * s.rr, z.top, z.bot)
                    demand.removeAt(i)
                }
                i--
            }
            i = supply.size - 1
            while (i >= 0) {
                val z = supply[i]
                if (c.c > z.top) {
                    supply.removeAt(i)
                } else if (sell == null && s.allowSell && c.h >= z.bot && c.c < z.bot && c.c < c.o && trendOkDn) {
                    val sl = z.top + s.slBufAtr * a[j]
                    sell = Signal("SELL", c.t, c.c, sl, c.c - (sl - c.c) * s.rr, z.top, z.bot)
                    supply.removeAt(i)
                }
                i--
            }
            if (j == n - 1) {
                lastSignal = if (buy != null && sell != null) null else (buy ?: sell)
            }
        }
        val last = cs.last()
        val trend = if (s.useTrend && !e[n - 1].isNaN()) last.c > e[n - 1] else null
        return Analysis(last.c, last.t, demand, supply, lastSignal, trend)
    }

    /** Lot so that hitting SL loses about riskMoney. contractSize = oz per 1 lot (usually 100). */
    fun lotFor(riskMoney: Double, slDistance: Double, contractSize: Double, step: Double = 0.01): Double {
        if (slDistance <= 0) return 0.0
        val lot = riskMoney / (slDistance * contractSize)
        return floor(lot / step) * step
    }
}
