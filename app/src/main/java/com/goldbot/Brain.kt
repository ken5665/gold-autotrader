package com.goldbot

import java.util.Calendar
import java.util.TimeZone
import kotlin.math.abs
import kotlin.math.floor
import kotlin.math.max
import kotlin.math.min
import kotlin.math.sqrt

/**
 * ULTRA brain — port of the "putti&skel ULTRA" TradingView script.
 * Stateless: every check replays the fetched history bar by bar, so positions,
 * statistics and the self-adapting strategy switches are always reproducible.
 */
data class BrainCfg(
    val mode: String = "Auto",          // Auto, ALL, TREND, RANGE, BREAKOUT, POI, NEWS
    val useCtx: Boolean = true, val minConf: Int = 55,
    val adaptOn: Boolean = true, val adaptN: Int = 12, val adaptMin: Int = 5,
    val useTf2: Boolean = true, val useTf3: Boolean = false,
    val trFast: Int = 20, val trSlow: Int = 50,
    val enFast: Int = 3, val enSlow: Int = 8,
    val useSess: Boolean = true, val sessStartH: Int = 8, val sessEndH: Int = 24,
    /** "สภาระดมสมอง": how many of the 8 independent experts must agree before an entry (0 = off) */
    val councilMin: Int = 5,
    /** modules switched off by the weekly real-data backtest */
    val disabled: Set<String> = emptySet(),
    /** found by the weekend review: Bangkok hours with no new entries, and whether counter-trend trades are allowed */
    val blockHours: Set<Int> = emptySet(), val allowCounter: Boolean = true,
    /** RSI(4): require a pullback (≤ 25 for buys / ≥ 75 for sells within 3 candles) and/or refuse chasing (0 = off, e.g. 90 → no buy above 90 / sell below 10) */
    val rsi4Gate: Boolean = false, val rsi4Chase: Double = 0.0,
    /** require an unfilled fair value gap in the trade's direction within the last 12 candles (displacement proof) */
    val fvgConfirm: Boolean = false,
    /** SWEEP entries wait for a market structure shift with a fair value gap after the sweep (ICT model 1) */
    val sweepMss: Boolean = false,
    val atrLen: Int = 14, val minSlAtr: Double = 0.8, val maxSlAtr: Double = 3.0,
    val tp1R: Double = 1.0, val tp2R: Double = 2.0, val tp1Pct: Int = 50, val moveBE: Boolean = true,
    val cost: Double = 0.3,
    val adxTrend: Double = 25.0, val adxRange: Double = 20.0,
    val bbLen: Int = 20, val bbMult: Double = 2.0, val sqzPct: Double = 20.0, val sqzLook: Int = 120,
    val poiStr: Double = 2.0, val maxPOI: Int = 3, val useVol: Boolean = true,
    val needChoch: Boolean = true, val chochWin: Int = 5, val pivLen: Int = 5,
    val newsMode: String = "AVOID",     // AVOID, TRADE, OFF
    val news: List<Long> = emptyList(), val newsBefore: Int = 30, val newsAfter: Int = 30,
    val closeB4: Boolean = true, val shockAtr: Double = 2.5, val shockPause: Int = 3,
    val balance: Double = 1000.0, val riskPct: Double = 1.0, val compound: Boolean = true,
    val contract: Double = 100.0, val maxDayR: Double = 3.0, val maxConsec: Int = 3, val coolBars: Int = 12,
    val costIncluded: Boolean = true,
    val quantOn: Boolean = true, val quantVeto: Double = 0.1
)

/** Main (higher-timeframe) trend state. */
enum class MainTrend(val th: String, val dir: Int) {
    STRONG_UP("ขาขึ้นแข็งแรง", 1), UP("ขาขึ้น", 1), NEUTRAL("ไม่มีทิศชัด", 0), DOWN("ขาลง", -1), STRONG_DOWN("ขาลงแข็งแรง", -1)
}

data class BrainEvent(val time: Long, val kind: String, val side: Int, val module: String,
                      val price: Double, val sl: Double, val tp1: Double, val tp2: Double,
                      val lot: Double, val r: Double, val text: String, val size: Double = 1.0)

data class OpenPos(val side: Int, val module: String, val entry: Double, val sl: Double,
                   val tp1: Double, val tp2: Double, val lot: Double, val hit1: Boolean, val time: Long)

data class ModStat(val name: String, var n: Int = 0, var win: Int = 0, var r: Double = 0.0, var paused: Boolean = false)

data class BrainResult(
    val price: Double, val lastTime: Long, val regime: String, val regimeTxt: String,
    val t1: Int, val t2: Int, val t3: Int, val confL: Double, val confS: Double,
    val active: List<String>, val paused: List<String>, val guard: String,
    val pos: OpenPos?, val equity: Double, val maxDD: Double, val dayR: Double,
    val trades: Int, val wins: Int, val totalR: Double, val mods: List<ModStat>,
    val events: List<BrainEvent>, val lastResult: String, val nextRiskUsd: Double,
    val regDir: Int = 0, val newsBlock: Boolean = false,
    val quant: QuantResult? = null, val map: MarketMap? = null,
    val chart: List<Candle> = emptyList(), val ema20: DoubleArray = DoubleArray(0), val ema50: DoubleArray = DoubleArray(0),
    val chartOffset: Int = 0, val riskDyn: Double = 1.0, val riskWhy: String = "", val vetoed: Int = 0,
    val grossWinR: Double = 0.0, val grossLossR: Double = 0.0, val halted: Boolean = false,
    val mainTrend: MainTrend = MainTrend.NEUTRAL, val mainExhausted: Boolean = false, val mainWhy: String = "",
    val trendBlocked: Int = 0, val counterTrades: Int = 0,
    val councilBlocked: Int = 0, val councilPass: Int = 0
)

object Ind {
    fun ema(src: DoubleArray, len: Int): DoubleArray {
        val out = DoubleArray(src.size) { Double.NaN }
        val k = 2.0 / (len + 1)
        var e = Double.NaN
        var cnt = 0
        var sum = 0.0
        for (i in src.indices) {
            val v = src[i]
            if (v.isNaN()) continue
            if (e.isNaN()) {
                sum += v; cnt++
                if (cnt == len) { e = sum / len; out[i] = e }
            } else {
                e = v * k + e * (1 - k); out[i] = e
            }
        }
        return out
    }

    fun rma(src: DoubleArray, len: Int): DoubleArray {
        val out = DoubleArray(src.size) { Double.NaN }
        var r = Double.NaN
        var cnt = 0
        var sum = 0.0
        for (i in src.indices) {
            val v = src[i]
            if (v.isNaN()) continue
            if (r.isNaN()) {
                sum += v; cnt++
                if (cnt == len) { r = sum / len; out[i] = r }
            } else {
                r = (r * (len - 1) + v) / len; out[i] = r
            }
        }
        return out
    }

    fun sma(src: DoubleArray, len: Int): DoubleArray {
        val out = DoubleArray(src.size) { Double.NaN }
        var sum = 0.0
        var cnt = 0
        for (i in src.indices) {
            if (src[i].isNaN()) { sum = 0.0; cnt = 0; continue }
            sum += src[i]; cnt++
            if (cnt > len) { sum -= src[i - len]; cnt = len }
            if (cnt == len) out[i] = sum / len
        }
        return out
    }

    fun stdev(src: DoubleArray, len: Int): DoubleArray {
        val m = sma(src, len)
        val out = DoubleArray(src.size) { Double.NaN }
        for (i in src.indices) {
            if (m[i].isNaN()) continue
            var s = 0.0
            for (k in i - len + 1..i) s += (src[k] - m[i]) * (src[k] - m[i])
            out[i] = sqrt(s / len)
        }
        return out
    }

    fun tr(cs: List<Candle>) = DoubleArray(cs.size) { i ->
        if (i == 0) cs[i].h - cs[i].l
        else max(cs[i].h - cs[i].l, max(abs(cs[i].h - cs[i - 1].c), abs(cs[i].l - cs[i - 1].c)))
    }

    fun rsi(close: DoubleArray, len: Int): DoubleArray {
        val up = DoubleArray(close.size) { if (it == 0) Double.NaN else max(close[it] - close[it - 1], 0.0) }
        val dn = DoubleArray(close.size) { if (it == 0) Double.NaN else max(close[it - 1] - close[it], 0.0) }
        val ru = rma(up, len)
        val rd = rma(dn, len)
        return DoubleArray(close.size) {
            if (ru[it].isNaN()) Double.NaN else if (rd[it] == 0.0) 100.0 else 100 - 100 / (1 + ru[it] / rd[it])
        }
    }

    /** returns Triple(diPlus, diMinus, adx) */
    fun dmi(cs: List<Candle>, len: Int): Triple<DoubleArray, DoubleArray, DoubleArray> {
        val n = cs.size
        val pdm = DoubleArray(n) { Double.NaN }
        val mdm = DoubleArray(n) { Double.NaN }
        for (i in 1 until n) {
            val up = cs[i].h - cs[i - 1].h
            val dn = cs[i - 1].l - cs[i].l
            pdm[i] = if (up > dn && up > 0) up else 0.0
            mdm[i] = if (dn > up && dn > 0) dn else 0.0
        }
        val trr = tr(cs).also { it[0] = Double.NaN }
        val tru = rma(trr, len)
        val p = rma(pdm, len)
        val m = rma(mdm, len)
        val plus = DoubleArray(n) { if (tru[it].isNaN() || tru[it] == 0.0) Double.NaN else 100 * p[it] / tru[it] }
        val minus = DoubleArray(n) { if (tru[it].isNaN() || tru[it] == 0.0) Double.NaN else 100 * m[it] / tru[it] }
        val dx = DoubleArray(n) {
            if (plus[it].isNaN()) Double.NaN else {
                val s = plus[it] + minus[it]
                abs(plus[it] - minus[it]) / (if (s == 0.0) 1.0 else s)
            }
        }
        val adx = rma(dx, len).map { if (it.isNaN()) it else it * 100 }.toDoubleArray()
        return Triple(plus, minus, adx)
    }

    /** % of the previous `len` values that are <= current value (TradingView ta.percentrank). */
    fun percentrank(src: DoubleArray, len: Int): DoubleArray {
        val out = DoubleArray(src.size) { Double.NaN }
        for (i in len until src.size) {
            if (src[i].isNaN()) continue
            var c = 0
            var ok = true
            for (k in i - len until i) {
                if (src[k].isNaN()) { ok = false; break }
                if (src[k] <= src[i]) c++
            }
            if (ok) out[i] = c * 100.0 / len
        }
        return out
    }

    fun highest(v: DoubleArray, i: Int, len: Int): Double {
        var m = Double.NEGATIVE_INFINITY
        for (k in max(0, i - len + 1)..i) m = max(m, v[k])
        return m
    }

    fun lowest(v: DoubleArray, i: Int, len: Int): Double {
        var m = Double.POSITIVE_INFINITY
        for (k in max(0, i - len + 1)..i) m = min(m, v[k])
        return m
    }
}

class Brain(private val c: BrainCfg) {

    private val names = listOf("TREND", "RANGE", "BREAKOUT", "POI", "NEWS", "ZONE", "SWEEP")

    /** H1 market structure known at time t (a swing is confirmed 5 H1 bars after it forms). */
    private class HtfStruct(cs: List<Candle>) {
        private val conf = ArrayList<Pair<Long, Swing>>()
        init {
            if (cs.size > 12) {
                val (sw, _) = Zones.swings(cs)
                for (s in sw) { val k = s.idx + 5; if (k < cs.size) conf.add(cs[k].ct to s) }
                conf.sortBy { it.first }
            }
        }
        private var j = 0
        private var lastH = ""
        private var lastL = ""
        fun at(t: Long): Int {
            while (j < conf.size && conf[j].first <= t) {
                val s = conf[j].second
                if (s.high) lastH = s.label else lastL = s.label
                j++
            }
            return if (lastH == "HH" && lastL == "HL") 1 else if (lastH == "LH" && lastL == "LL") -1 else 0
        }
    }

    private class Zone(val top: Double, val bot: Double, var used: Boolean = false)

    /** Trend of a higher TF using only HTF bars fully closed before `t`. */
    /**
     * Main trend from the higher timeframe (H4 for M15 charts): EMA50/200, swing structure and ADX.
     * Uses only HTF bars closed by time t. Also flags "exhaustion" (far from EMA50 or RSI extreme),
     * which is the only situation where a small counter-trend trade is allowed.
     */
    private class MainGov(cs: List<Candle>) {
        val ct = cs.map { it.ct }
        val cl = cs.map { it.c }.toDoubleArray()
        val e50 = Ind.ema(cl, 50)
        val e200 = Ind.ema(cl, 200)
        val atr = Ind.rma(Ind.tr(cs), 14)
        val rsi = Ind.rsi(cl, 14)
        val adx = if (cs.size > 30) Ind.dmi(cs, 14) else null
        val struct = IntArray(cs.size)
        init {
            if (cs.size > 12) {
                val (sw, _) = Zones.swings(cs)
                var lastH = ""; var lastL = ""; var j = 0
                val sorted = sw.sortedBy { it.idx }
                for (i in cs.indices) {
                    while (j < sorted.size && sorted[j].idx + 5 <= i) {
                        if (sorted[j].high) lastH = sorted[j].label else lastL = sorted[j].label; j++
                    }
                    struct[i] = if (lastH == "HH" && lastL == "HL") 1 else if (lastH == "LH" && lastL == "LL") -1 else 0
                }
            }
        }
        var j = -1
        fun at(t: Long): Triple<MainTrend, Boolean, String> {
            while (j + 1 < ct.size && ct[j + 1] <= t) j++
            if (j < 0 || e50[j].isNaN()) return Triple(MainTrend.NEUTRAL, false, "ข้อมูล HTF ยังไม่พอ")
            val slow = if (e200[j].isNaN()) e50[j] else e200[j]
            val st = struct[j]
            val strong = adx != null && !adx.third[j].isNaN() && adx.third[j] >= 25
            val up = cl[j] > slow && e50[j] >= slow
            val dn = cl[j] < slow && e50[j] <= slow
            val mt = when {
                up && st == 1 && strong -> MainTrend.STRONG_UP
                up && st >= 0 -> MainTrend.UP
                dn && st == -1 && strong -> MainTrend.STRONG_DOWN
                dn && st <= 0 -> MainTrend.DOWN
                else -> MainTrend.NEUTRAL
            }
            val a = atr[j]
            val stretched = !a.isNaN() && a > 0 && abs(cl[j] - e50[j]) > 3 * a
            val rsiX = !rsi[j].isNaN() && ((mt.dir == 1 && rsi[j] > 75) || (mt.dir == -1 && rsi[j] < 25))
            val why = "ราคา%sEMA200 · EMA50%sEMA200 · โครงสร้าง %s%s".format(
                if (cl[j] > slow) "เหนือ" else "ใต้", if (e50[j] >= slow) "เหนือ" else "ใต้",
                when (st) { 1 -> "HH/HL"; -1 -> "LH/LL"; else -> "ผสม" }, if (strong) " · ADX แรง" else "")
            return Triple(mt, stretched || rsiX, why)
        }
    }

    private class Htf(cs: List<Candle>, fast: Int, slow: Int) {
        val ct = cs.map { it.ct }
        val cl = cs.map { it.c }.toDoubleArray()
        val ef = Ind.ema(cl, fast)
        val es = Ind.ema(cl, slow)
        var j = -1
        fun at(t: Long): Int {
            while (j + 1 < ct.size && ct[j + 1] <= t) j++
            if (j < 0 || es[j].isNaN()) return 0
            return if (cl[j] > es[j] && ef[j] > es[j]) 1 else if (cl[j] < es[j] && ef[j] < es[j]) -1 else 0
        }
    }

    private fun bkk(t: Long): Calendar = Calendar.getInstance(TimeZone.getTimeZone("Asia/Bangkok")).apply { timeInMillis = t }

    private fun newsNear(t0: Long, t1: Long): Boolean {
        if (c.newsMode == "OFF") return false
        for (nt in c.news) if (t1 >= nt - c.newsBefore * 60_000L && t0 <= nt + c.newsAfter * 60_000L) return true
        return false
    }

    fun run(cs: List<Candle>, htf1: List<Candle>, htf2: List<Candle>, eur: List<Candle>? = null): BrainResult {
        val n = cs.size
        val o = DoubleArray(n) { cs[it].o }
        val h = DoubleArray(n) { cs[it].h }
        val l = DoubleArray(n) { cs[it].l }
        val cl = DoubleArray(n) { cs[it].c }
        val vol = DoubleArray(n) { cs[it].v }
        val atr = Ind.rma(Ind.tr(cs), c.atrLen)
        val rsi = Ind.rsi(cl, 14)
        val rsi4 = Ind.rsi(cl, 4)
        val (diP, diM, adx) = Ind.dmi(cs, 14)
        val volMA = Ind.sma(vol, 20)
        val eF = Ind.ema(cl, c.enFast)
        val eS = Ind.ema(cl, c.enSlow)
        val e21 = Ind.ema(cl, 21)
        val trF = Ind.ema(cl, c.trFast)
        val trS = Ind.ema(cl, c.trSlow)
        val bbM = Ind.sma(cl, c.bbLen)
        val sd = Ind.stdev(cl, c.bbLen)
        val bbU = DoubleArray(n) { bbM[it] + c.bbMult * sd[it] }
        val bbL = DoubleArray(n) { bbM[it] - c.bbMult * sd[it] }
        val bbw = DoubleArray(n) { (bbU[it] - bbL[it]) / bbM[it] }
        val rank = Ind.percentrank(bbw, c.sqzLook)
        val quant = Quant.run(cs, atr, eur)
        val dollar = Quant.dollarFeature(cs, eur)
        var councilBlocked = 0; var councilPass = 0
        val mlOk = quant.mlTested >= 50 && quant.mlAccuracy > 0.52
        var vetoed = 0
        var sumWinR = 0.0; var nWin = 0; var sumLossR = 0.0; var nLoss = 0; var lastConsec = 0
        val H1 = Htf(htf1, c.trFast, c.trSlow)
        val H2 = Htf(htf2, c.trFast, c.trSlow)
        val L = c.pivLen

        // state
        var lastPH = Double.NaN; var lastPL = Double.NaN
        var phUsed = false; var plUsed = false; var stTrend = 0
        val buyZ = ArrayList<Zone>(); val sellZ = ArrayList<Zone>()
        var armBuy = -1; var armSell = -1
        var lastShock = -1; var shH = 0.0; var shL = 0.0; var shDir = 0; var shBar = -1
        var lastSqz = -1

        var tDir = 0; var tMod = -1; var tEntry = 0.0; var tSL = 0.0; var tTP1 = 0.0; var tTP2 = 0.0
        var tRisk = 0.0; var tR1 = 0.0; var tR2 = 0.0; var tHit1 = false; var tBar = -1
        var tUsd = 0.0; var tLot = 0.0; var tTime = 0L

        var equity = c.balance; var peak = c.balance; var maxDD = 0.0
        var sN = 0; var sWin = 0; var sR = 0.0
        val mods = names.map { ModStat(it) }
        val perf = List(7) { ArrayList<Double>() }
        var dayR = 0.0; var dayKey = -1; var consec = 0; var coolUntil = -1
        val events = ArrayList<BrainEvent>()
        var lastResult = "—"
        var p = c.tp1Pct / 100.0
        // streaming supply/demand zones (same rules as Zones.find, no look-ahead)
        val sdz = ArrayList<SdZone>()
        val hs = HtfStruct(htf1)
        val gov = MainGov(htf2)
        var mainNow = MainTrend.NEUTRAL; var exhNow = false; var mainWhy = ""
        var trendBlocked = 0; var counterTrades = 0; var prevMain: MainTrend? = null
        // circuit breakers on equity: weekly −5%, total −15% from peak → halt, restart at half size
        var weekKey = -1; var weekStart = c.balance; var halted = false; var halfSize = false; var haltWeek = -1

        // previous/today BKK-day high & low for the SWEEP module (levels formed before the current bar)
        var dHi = Double.NaN; var dLo = Double.NaN; var pdh = Double.NaN; var pdl = Double.NaN; var liqDay = -1
        var sweptH = Double.NaN; var sweptL = Double.NaN
        val mssSell = SweepMss(); val mssBuy = SweepMss()
        var regKind = "trans"; var regDir = 0; var t1 = 0; var t2 = 0; var t3 = 0
        var confL = 50.0; var confS = 50.0
        var dayStop = false; var cooling = false; var newsBlock = false; var inSess = true

        fun perfOk(m: Int): Boolean {
            val rs = perf[m]
            return !c.adaptOn || rs.size < c.adaptMin || rs.sum() > 0
        }

        fun regimeOk(m: Int): Boolean = when (c.mode) {
            "Auto" -> when (m) {
                5 -> regKind == "trend" || regKind == "trans"
                6 -> regKind != "shock"
                0 -> regKind == "trend"
                1 -> regKind == "range"
                2 -> regKind == "squeeze" || regKind == "trans" || regKind == "trend"
                3 -> regKind != "shock"
                else -> regKind == "shock"
            }
            "ALL" -> true
            else -> names.indexOf(c.mode) == m
        }

        fun allowed(m: Int) = regimeOk(m) && perfOk(m) && names[m] !in c.disabled

        fun conf(side: Int): Double {
            var s = 50.0
            s += if (t1 == side) 5 else -5
            s += if (t2 == side) 8 else -8
            s += if (t3 == side) 7 else -7
            s += if (stTrend == side) 12.0 else if (stTrend == -side) -12.0 else 0.0
            s += if (regDir == side) 10.0 else if (regKind == "range") -10.0 else if (regKind == "shock") -12.0 else 0.0
            return max(0.0, min(100.0, s))
        }

        for (i in 0 until n) {
            val t = cs[i].t
            val a = atr[i]
            val cal = bkk(t)
            val dk = cal.get(Calendar.YEAR) * 10000 + cal.get(Calendar.MONTH) * 100 + cal.get(Calendar.DAY_OF_MONTH)
            if (dk != dayKey) { dayKey = dk; dayR = 0.0 }
            val wk = cal.get(Calendar.YEAR) * 100 + cal.get(Calendar.WEEK_OF_YEAR)
            if (wk != weekKey) {
                weekKey = wk; weekStart = equity
                if (halted && wk != haltWeek) { halted = false; halfSize = true }
            }
            if (dk != liqDay) { if (liqDay != -1) { pdh = dHi; pdl = dLo }; liqDay = dk; dHi = Double.NaN; dLo = Double.NaN }
            val todayHiPrev = dHi; val todayLoPrev = dLo
            dHi = if (dHi.isNaN()) h[i] else max(dHi, h[i]); dLo = if (dLo.isNaN()) l[i] else min(dLo, l[i])
            val h1Struct = hs.at(t)
            val hr = cal.get(Calendar.HOUR_OF_DAY)
            inSess = (!c.useSess || (hr >= c.sessStartH && hr < c.sessEndH)) && hr !in c.blockHours

            // trends (previous closed bar of each TF)
            t1 = if (i > 0 && !trS[i - 1].isNaN()) {
                if (cl[i - 1] > trS[i - 1] && trF[i - 1] > trS[i - 1]) 1
                else if (cl[i - 1] < trS[i - 1] && trF[i - 1] < trS[i - 1]) -1 else 0
            } else 0
            t2 = H1.at(t)
            t3 = H2.at(t)
            run {
                val (mt, ex, why) = gov.at(t)
                if (prevMain != null && mt != prevMain && (mt.dir != prevMain!!.dir))
                    events.add(BrainEvent(t, "TREND", mt.dir, "MAIN", cl[i], 0.0, 0.0, 0.0, 0.0, 0.0,
                        "เทรนด์หลักเปลี่ยน: ${prevMain!!.th} → ${mt.th}"))
                prevMain = mt; mainNow = mt; exhNow = ex; mainWhy = why
            }
            val trendUp = t1 == 1 && (!c.useTf2 || t2 == 1) && (!c.useTf3 || t3 == 1)
            val trendDn = t1 == -1 && (!c.useTf2 || t2 == -1) && (!c.useTf3 || t3 == -1)

            // shock
            val isShock = i > 0 && !atr[i - 1].isNaN() && (h[i] - l[i]) > atr[i - 1] * c.shockAtr
            if (isShock) { lastShock = i; shH = h[i]; shL = l[i]; shDir = if (cl[i] > o[i]) 1 else -1; shBar = i }
            val inShockPause = lastShock >= 0 && i > lastShock && i - lastShock <= c.shockPause
            val isSqz = !rank[i].isNaN() && rank[i] <= c.sqzPct
            if (isSqz) lastSqz = i

            regDir = if (!adx[i].isNaN() && adx[i] >= c.adxTrend) (if (diP[i] > diM[i]) 1 else -1) else 0
            regKind = when {
                c.newsMode != "OFF" && (inShockPause || isShock) -> "shock"
                !adx[i].isNaN() && adx[i] >= c.adxTrend -> "trend"
                isSqz -> "squeeze"
                !adx[i].isNaN() && adx[i] < c.adxRange -> "range"
                else -> "trans"
            }

            // structure
            if (i >= 2 * L) {
                val pi = i - L
                var isH = true; var isL = true
                for (k in pi - L..pi + L) {
                    if (k == pi) continue
                    if (if (k < pi) h[k] >= h[pi] else h[k] > h[pi]) isH = false
                    if (if (k < pi) l[k] <= l[pi] else l[k] < l[pi]) isL = false
                }
                if (isH) { lastPH = h[pi]; phUsed = false }
                if (isL) { lastPL = l[pi]; plUsed = false }
            }
            val brkUp = !lastPH.isNaN() && !phUsed && cl[i] > lastPH
            val brkDn = !lastPL.isNaN() && !plUsed && cl[i] < lastPL
            if (brkUp) { phUsed = true; stTrend = 1 }
            if (brkDn) { plUsed = true; stTrend = -1 }

            // POI zones
            var poiBuyHit = false; var poiSellHit = false
            run {
                var k = buyZ.size - 1
                while (k >= 0) {
                    val z = buyZ[k]
                    if (cl[i] < z.bot) buyZ.removeAt(k)
                    else if (!z.used && l[i] < z.bot && cl[i] > o[i]) { z.used = true; poiBuyHit = true }
                    k--
                }
                k = sellZ.size - 1
                while (k >= 0) {
                    val z = sellZ[k]
                    if (cl[i] > z.top) sellZ.removeAt(k)
                    else if (!z.used && h[i] > z.top && cl[i] < o[i]) { z.used = true; poiSellHit = true }
                    k--
                }
            }
            val volOk = !c.useVol || volMA[i].isNaN() || vol[i] > volMA[i]
            if (!a.isNaN() && i > 0 && !isShock) {
                if (cl[i] > o[i] && cl[i] - o[i] > a * c.poiStr && volOk) {
                    buyZ.add(Zone(max(o[i - 1], cl[i - 1]) + a * 0.2, min(o[i - 1], cl[i - 1]) - a * 0.3))
                    if (buyZ.size > c.maxPOI) buyZ.removeAt(0)
                }
                if (cl[i] < o[i] && o[i] - cl[i] > a * c.poiStr && volOk) {
                    sellZ.add(Zone(max(o[i - 1], cl[i - 1]) + a * 0.3, min(o[i - 1], cl[i - 1]) - a * 0.2))
                    if (sellZ.size > c.maxPOI) sellZ.removeAt(0)
                }
            }
            if (poiBuyHit) { armBuy = i; armSell = -1 }
            if (poiSellHit) { armSell = i; armBuy = -1 }
            var poiLong = false; var poiShort = false
            if (!c.needChoch) { poiLong = poiBuyHit; poiShort = poiSellHit } else {
                if (armBuy >= 0 && brkUp && i - armBuy <= c.chochWin) { poiLong = true; armBuy = -1 }
                if (armSell >= 0 && brkDn && i - armSell <= c.chochWin) { poiShort = true; armSell = -1 }
                if (armBuy >= 0 && i - armBuy > c.chochWin) armBuy = -1
                if (armSell >= 0 && i - armSell > c.chochWin) armSell = -1
            }

            var zoneL: SdZone? = null; var zoneS: SdZone? = null
            if (!a.isNaN()) {
                val keep = ArrayList<SdZone>()
                for (z in sdz) {
                    if (if (z.demand) cl[i] < z.bot else cl[i] > z.top) continue
                    val touched = if (z.demand) l[i] <= z.top else h[i] >= z.bot
                    if (touched && i > z.start + 3) {
                        // rejection: wick into the zone, close back outside it in the zone's direction
                        // rejection on the 1st or 2nd visit: bullish close in the upper half of a demand zone
                        // (or above it); mirror for supply
                        val mid = (z.top + z.bot) / 2
                        if (z.demand && cl[i] > mid && cl[i] > o[i] && z.touches <= 1) zoneL = z
                        if (!z.demand && cl[i] < mid && cl[i] < o[i] && z.touches <= 1) zoneS = z
                    }
                    keep.add(if (touched && i > z.start + 1) z.copy(touches = z.touches + 1) else z)
                }
                sdz.clear(); sdz.addAll(keep)
                val body = cl[i] - o[i]
                if (abs(body) >= a * 1.5) {
                    var b = i - 1; var nb = 0
                    while (b >= 0 && nb < 3 && abs(cl[b] - o[b]) < a * 0.6) { b--; nb++ }
                    if (nb > 0) {
                        var zh = Double.NEGATIVE_INFINITY; var zl = Double.POSITIVE_INFINITY
                        for (k in b + 1 until i) { zh = max(zh, h[k]); zl = min(zl, l[k]) }
                        if (zh - zl <= a * 2.5) { sdz.add(SdZone(zh, zl, body > 0, b + 1, 0)); if (sdz.size > 8) sdz.removeAt(0) }
                    }
                }
            }
            confL = conf(1); confS = conf(-1)
            if (a.isNaN()) continue

            // ---------------- manage open position
            dayStop = dayR <= -c.maxDayR
            cooling = coolUntil >= 0 && i < coolUntil
            val inNews = newsNear(t, cs[i].ct)
            newsBlock = c.newsMode != "OFF" && (inNews || inShockPause || isShock)

            if (tDir != 0 && i > tBar) {
                var exit = false; var exitR = 0.0; var txt = ""; var px = 0.0
                val slT = if (tDir == 1) l[i] <= tSL else h[i] >= tSL
                val t1T = if (tDir == 1) h[i] >= tTP1 else l[i] <= tTP1
                val t2T = if (tDir == 1) h[i] >= tTP2 else l[i] <= tTP2
                if (!tHit1) {
                    if (slT) { exit = true; exitR = -1.0; txt = "SL ❌"; px = tSL }
                    else if (t1T) {
                        tHit1 = true
                        if (t2T) { exit = true; exitR = p * tR1 + (1 - p) * tR2; txt = "TP2 ✅"; px = tTP2 }
                        else if (p >= 1.0) { exit = true; exitR = tR1; txt = "TP1 ✅"; px = tTP1 }
                        else {
                            if (c.moveBE) tSL = tEntry
                            events.add(BrainEvent(t, "TP1", tDir, names[tMod], tTP1, tSL, tTP1, tTP2, tLot, tR1,
                                "TP1 ✓ ปิด ${(p * 100).toInt()}% แล้วเลื่อน SL มาที่ทุน"))
                        }
                    }
                } else {
                    if (slT) { exit = true; exitR = p * tR1 + (1 - p) * ((tSL - tEntry) * tDir / tRisk); txt = if (c.moveBE) "TP1 → BE" else "TP1 → SL"; px = tSL }
                    else if (t2T) { exit = true; exitR = p * tR1 + (1 - p) * tR2; txt = "TP2 ✅"; px = tTP2 }
                }
                if (!exit && c.closeB4 && newsNear(cs[i].ct, cs[i].ct + (cs[i].ct - t))) {
                    val openR = (cl[i] - tEntry) * tDir / tRisk
                    exit = true; exitR = if (tHit1) p * tR1 + (1 - p) * openR else openR
                    txt = "ปิดก่อนข่าว 📰"; px = cl[i]
                }
                if (exit) {
                    val net = exitR - (if (c.costIncluded) c.cost / tRisk else 0.0)
                    val rs = perf[tMod]
                    rs.add(net); if (rs.size > c.adaptN) rs.removeAt(0)
                    dayR += net
                    consec = if (net < 0) consec + 1 else 0
                    lastConsec = consec
                    if (net > 0) { sumWinR += net; nWin++ } else { sumLossR += -net; nLoss++ }
                    if (consec >= c.maxConsec) { coolUntil = i + c.coolBars; consec = 0 }
                    equity += net * tUsd
                    peak = max(peak, equity)
                    maxDD = max(maxDD, (peak - equity) / peak * 100)
                    sN++; sR += net
                    val ms = mods[tMod]
                    ms.n++; ms.r += net
                    if (net > 0) { sWin++; ms.win++ }
                    lastResult = "${names[tMod]} $txt (%.2fR)".format(net)
                    events.add(BrainEvent(t, "EXIT", tDir, names[tMod], px, tSL, tTP1, tTP2, tLot, net,
                        (if (net >= 0) "$txt ได้ ~$%.2f (%.2fR)" else "$txt เสีย ~$%.2f (%.2fR)").format(kotlin.math.abs(net * tUsd), net)))
                    tDir = 0
                }
            }
            dayStop = dayR <= -c.maxDayR
            cooling = coolUntil >= 0 && i < coolUntil

            // circuit breakers
            if (!halted && (equity < weekStart * 0.95 || equity < peak * 0.85)) { halted = true; haltWeek = weekKey }
            if (halfSize && equity >= peak) halfSize = false

            // ---------------- look for a new trade
            if (tDir != 0 || !inSess || dayStop || cooling || halted) continue
            var cDir = 0; var cMod = -1; var cSL = 0.0; var cTP1 = Double.NaN; var cTP2 = Double.NaN
            fun clampSL(entry: Double, raw: Double, d: Int): Double {
                val dist = max(a * c.minSlAtr, min(a * c.maxSlAtr, abs(entry - raw)))
                return entry - d * dist
            }
            fun confOk(d: Int) = !c.useCtx || (if (d == 1) confL else confS) >= c.minConf
            val lo5 = Ind.lowest(l, i, 5); val hi5 = Ind.highest(h, i, 5)
            val lo8 = Ind.lowest(l, i, 8); val hi8 = Ind.highest(h, i, 8)
            val xUp = i > 0 && eF[i] > eS[i] && eF[i - 1] <= eS[i - 1]
            val xDn = i > 0 && eF[i] < eS[i] && eF[i - 1] >= eS[i - 1]
            val sqzRecent = !isSqz && lastSqz >= 0 && i - lastSqz <= 3
            val dcH = if (i >= 20) Ind.highest(h, i - 1, 20) else Double.NaN
            val dcL = if (i >= 20) Ind.lowest(l, i - 1, 20) else Double.NaN

            val newsL = c.newsMode == "TRADE" && shBar >= 0 && i - shBar in 1..2 && shDir == 1 && cl[i] > shH
            val newsS = c.newsMode == "TRADE" && shBar >= 0 && i - shBar in 1..2 && shDir == -1 && cl[i] < shL
            val trendL = xUp && trendUp && lo5 <= e21[i] && cl[i] > e21[i]
            val trendS = xDn && trendDn && hi5 >= e21[i] && cl[i] < e21[i]
            val rangeL = !bbL[i].isNaN() && l[i] <= bbL[i] && cl[i] > bbL[i] && cl[i] > o[i] && rsi[i] < 45
            val rangeS = !bbU[i].isNaN() && h[i] >= bbU[i] && cl[i] < bbU[i] && cl[i] < o[i] && rsi[i] > 55
            val brkL = sqzRecent && cl[i] > dcH && cl[i] > o[i] && volOk
            val brkS = sqzRecent && cl[i] < dcL && cl[i] < o[i] && volOk

            if ((newsL || newsS) && allowed(4) && !inNews) {
                cDir = if (newsL) 1 else -1; cMod = 4; cSL = clampSL(cl[i], (shH + shL) / 2, cDir); shBar = -1
            }
            // ---- SWEEP: the user's style "ขึ้นไม่พ้นแล้วตบลง" — with the main trend down, price runs up into an old
            // high (last swing high / previous-day high / today's earlier high), pokes at or through it and closes back
            // below with a bearish rejection candle → SELL; mirror "ลงไม่พ้นแล้วเด้งขึ้น" in an up trend → BUY
            if (c.sweepMss && cMod == -1 && !newsBlock && allowed(6)) {
                val s = mssSell.step(i, h, l, cl); val b = mssBuy.step(i, h, l, cl)
                val d = if (s != 0) s else b
                if (d != 0) {
                    cDir = d; cMod = 6
                    cSL = clampSL(cl[i], (if (d == 1) mssBuy else mssSell).extreme - d * a * 0.3, d)
                    val r0 = abs(cl[i] - cSL)
                    cTP1 = cl[i] + d * r0
                    val liq = if (d == 1) listOf(if (!phUsed) lastPH else Double.NaN, pdh).filter { !it.isNaN() && it - cl[i] >= r0 * 1.5 }.minOrNull()
                              else listOf(if (!plUsed) lastPL else Double.NaN, pdl).filter { !it.isNaN() && cl[i] - it >= r0 * 1.5 }.maxOrNull()
                    cTP2 = liq ?: (cl[i] + d * r0 * 2)
                }
            }
            if (cMod == -1 && !newsBlock && allowed(6)) {
                val range = h[i] - l[i]
                val upWick = h[i] - max(o[i], cl[i]); val dnWick = min(o[i], cl[i]) - l[i]
                val downBias = mainNow.dir == -1 || (mainNow.dir == 0 && h1Struct == -1 && t2 != 1)
                val upBias = mainNow.dir == 1 || (mainNow.dir == 0 && h1Struct == 1 && t2 != -1)
                val lo12 = Ind.lowest(l, i, 12); val hi12 = Ind.highest(h, i, 12)
                if (downBias && range > 0 && cl[i] < o[i] && upWick >= range * 0.35) {
                    val lv = listOf(if (!phUsed) lastPH else Double.NaN, pdh, todayHiPrev).filter {
                        !it.isNaN() && it != sweptH && h[i] >= it - a * 0.1 && h[i] <= it + a * 1.5 && cl[i] < it - a * 0.05 && lo12 <= it - a * 1.5
                    }.maxOrNull()
                    if (lv != null && c.sweepMss) {
                        sweptH = lv; mssSell.arm(-1, i, max(h[i], lv), Ind.lowest(l, i, 5))
                    } else if (lv != null) {
                        cDir = -1; cMod = 6; sweptH = lv
                        cSL = clampSL(cl[i], max(h[i], lv) + a * 0.3, -1)
                        val r0 = abs(cl[i] - cSL)
                        cTP1 = cl[i] - r0
                        val liq = listOf(if (!plUsed) lastPL else Double.NaN, pdl).filter { !it.isNaN() && cl[i] - it >= r0 * 1.5 }.maxOrNull()
                        cTP2 = liq ?: (cl[i] - r0 * 2)
                    }
                } else if (upBias && range > 0 && cl[i] > o[i] && dnWick >= range * 0.35) {
                    val lv = listOf(if (!plUsed) lastPL else Double.NaN, pdl, todayLoPrev).filter {
                        !it.isNaN() && it != sweptL && l[i] <= it + a * 0.1 && l[i] >= it - a * 1.5 && cl[i] > it + a * 0.05 && hi12 >= it + a * 1.5
                    }.minOrNull()
                    if (lv != null && c.sweepMss) {
                        sweptL = lv; mssBuy.arm(1, i, min(l[i], lv), Ind.highest(h, i, 5))
                    } else if (lv != null) {
                        cDir = 1; cMod = 6; sweptL = lv
                        cSL = clampSL(cl[i], min(l[i], lv) - a * 0.3, 1)
                        val r0 = abs(cl[i] - cSL)
                        cTP1 = cl[i] + r0
                        val liq = listOf(if (!phUsed) lastPH else Double.NaN, pdh).filter { !it.isNaN() && it - cl[i] >= r0 * 1.5 }.minOrNull()
                        cTP2 = liq ?: (cl[i] + r0 * 2)
                    }
                }
            }
            if (cMod == -1 && !newsBlock && allowed(3) && (poiLong || poiShort) && confOk(if (poiLong) 1 else -1)) {
                cDir = if (poiLong) 1 else -1; cMod = 3
                cSL = clampSL(cl[i], (if (cDir == 1) lo8 else hi8) - cDir * a * 0.2, cDir)
            }
            if (cMod == -1 && !newsBlock && allowed(2) && (brkL || brkS) && confOk(if (brkL) 1 else -1)) {
                cDir = if (brkL) 1 else -1; cMod = 2
                cSL = clampSL(cl[i], if (cDir == 1) min(l[i], bbM[i]) - a * 0.2 else max(h[i], bbM[i]) + a * 0.2, cDir)
            }
            if (cMod == -1 && !newsBlock && allowed(0) && (trendL || trendS) && confOk(if (trendL) 1 else -1)) {
                cDir = if (trendL) 1 else -1; cMod = 0
                cSL = clampSL(cl[i], (if (cDir == 1) lo5 else hi5) - cDir * a * 0.2, cDir)
            }
            val lonNy = hr >= 14 || hr < 1
            if (cMod == -1 && !newsBlock && allowed(5) && lonNy) {
                val zl = zoneL; val zs = zoneS
                if (zl != null && h1Struct >= 0 && t2 != -1) {
                    cDir = 1; cMod = 5; cSL = clampSL(cl[i], zl.bot - a * 0.3, 1)
                } else if (zs != null && h1Struct <= 0 && t2 != 1) {
                    cDir = -1; cMod = 5; cSL = clampSL(cl[i], zs.top + a * 0.3, -1)
                }
                if (cMod == 5) {
                    val r0 = abs(cl[i] - cSL)
                    cTP1 = cl[i] + cDir * r0 * 0.6
                    cTP2 = cl[i] + cDir * r0 * 2.0
                }
            }
            if (cMod == -1 && !newsBlock && allowed(1) && (rangeL || rangeS) && regDir == 0) {
                val d = if (rangeL) 1 else -1
                val sl = clampSL(cl[i], (if (d == 1) l[i] else h[i]) - d * a * 0.5, d)
                val risk = abs(cl[i] - sl)
                if ((bbM[i] - cl[i]) * d >= risk * 0.6) {
                    cDir = d; cMod = 1; cSL = sl; cTP1 = bbM[i]; cTP2 = if (d == 1) bbU[i] else bbL[i]
                }
            }
            // a pullback naturally has short-term momentum against it, so ZONE is only vetoed by a strong opposite score
            val candMod = cMod; val candDir = cDir; var skipWhy = ""
            val vetoAt = if (cMod == 5 || cMod == 6) 0.5 else c.quantVeto
            if (cMod != -1 && c.quantOn && quant.series[i] * cDir < -vetoAt) { cMod = -1; vetoed++; skipWhy = "Quant สวนทางแรง (%+.2f)".format(quant.series[i]) }
            // machine-learning veto (only once the model has proven itself out of sample)
            if (cMod != -1 && c.quantOn && mlOk && cMod != 5 && cMod != 6) {
                val pSide = if (cDir == 1) quant.mlSeries[i] else 1 - quant.mlSeries[i]
                if (pSide < 0.35) { cMod = -1; vetoed++; skipWhy = "ML ให้โอกาสฝั่งนี้แค่ %.0f%%".format(pSide * 100) }
            }
            // ---- main-trend governor: trade with the main trend, flex only when it is weak or exhausted
            var size = 1.0
            if (cMod != -1) {
                val withTrend = mainNow.dir == 0 || mainNow.dir == cDir
                val counterOk = when {
                    withTrend -> true
                    !c.allowCounter -> false
                    // strong trend: counter-trend only if exhausted, from a reversal-type setup, small size
                    mainNow == MainTrend.STRONG_UP || mainNow == MainTrend.STRONG_DOWN ->
                        exhNow && (cMod == 1 || cMod == 3)
                    // normal trend: counter-trend when exhausted, or H1 structure already turned
                    else -> exhNow || h1Struct == cDir
                }
                if (!counterOk) { cMod = -1; trendBlocked++; skipWhy = "สวนเทรนด์หลัก (${mainNow.th}) ที่ยังไม่หมดแรง" }
                else if (!withTrend) {
                    size = 0.5; counterTrades++
                    // counter-trend: quick target, no runner
                    val r0 = abs(cl[i] - cSL)
                    cTP1 = cl[i] + cDir * r0 * 1.0; cTP2 = cTP1
                }
                else if (mainNow.dir == 0) size = 0.75
            }
            // ---- RSI4: enter on the pullback, never chase the spike
            if (cMod != -1 && (c.rsi4Gate || c.rsi4Chase > 0)) {
                val r4 = rsi4[i]
                val w = (maxOf(0, i - 2)..i).map { rsi4[it] }.filter { !it.isNaN() }
                if (c.rsi4Chase > 0 && !r4.isNaN() && ((cDir == 1 && r4 > c.rsi4Chase) || (cDir == -1 && r4 < 100 - c.rsi4Chase))) {
                    cMod = -1; skipWhy = "RSI4 %.0f — ไล่ราคา".format(r4)
                } else if (c.rsi4Gate && w.isNotEmpty() && !((cDir == 1 && w.min() <= 25) || (cDir == -1 && w.max() >= 75))) {
                    cMod = -1; skipWhy = "RSI4 ยังไม่ย่อ/เด้งพอ (%.0f)".format(r4)
                }
            }
            if (cMod != -1 && c.fvgConfirm && !Fvg.recent(h, l, i, cDir)) { cMod = -1; skipWhy = "ไม่มี FVG ยืนยันแรงฝั่งนี้" }
            // ---- สภาระดมสมอง: 8 independent experts vote; the entry needs c.councilMin of them
            var councilTxt = ""
            if (cMod != -1 && c.councilMin > 0) {
                val risk0 = abs(cl[i] - cSL)
                val pSide = if (cDir == 1) quant.mlSeries[i] else 1 - quant.mlSeries[i]
                val target = if (cDir == 1) listOf(if (!phUsed) lastPH else Double.NaN, pdh).filter { !it.isNaN() && it > cl[i] }.minOrNull()
                             else listOf(if (!plUsed) lastPL else Double.NaN, pdl).filter { !it.isNaN() && it < cl[i] }.maxOrNull()
                val votes = listOf(
                    "เทรนด์หลัก" to (mainNow.dir == cDir || (mainNow.dir == 0 && t2 == cDir)),
                    "โครงสร้าง H1" to (h1Struct == cDir),
                    "Quant" to (quant.series[i] * cDir > 0.05),
                    "ML" to (if (mlOk) pSide >= 0.55 else t1 == cDir),
                    "ดอลลาร์" to (dollar[i] == 0.0 || dollar[i] * cDir > 0),
                    "ที่ว่างถึงแนว" to (target == null || abs(target - cl[i]) >= risk0),
                    "แรงยังไม่สุดทาง" to !((cDir == 1 && rsi[i] > 72) || (cDir == -1 && rsi[i] < 28)),
                    "ช่วงลอนดอน/NY" to (hr >= 14 || hr < 1)
                )
                val score = votes.count { it.second }
                councilTxt = "สภา $score/8: " + votes.joinToString(" ") { (if (it.second) "✅" else "❌") + it.first }
                if (score < c.councilMin) { cMod = -1; councilBlocked++; skipWhy = "สภาระดมสมองโหวตแค่ $score/8 — " + votes.filter { !it.second }.joinToString(", ") { it.first } + " ไม่เห็นด้วย" }
                else councilPass++
            }
            if (cMod == -1 && candMod != -1) {
                val r0 = abs(cl[i] - cSL)
                val s1 = if (cTP1.isNaN()) cl[i] + candDir * r0 * c.tp1R else cTP1
                val s2 = if (cTP2.isNaN()) cl[i] + candDir * r0 * c.tp2R else cTP2
                events.add(BrainEvent(t, "SKIP", candDir, names[candMod], cl[i], cSL, s1, s2, 0.0, 0.0, skipWhy, 0.5))
            }
            if (cMod != -1) {
                val risk = abs(cl[i] - cSL)
                tDir = cDir; tMod = cMod; tEntry = cl[i]; tSL = cSL; tRisk = risk
                tTP1 = if (cTP1.isNaN()) cl[i] + cDir * risk * c.tp1R else cTP1
                tTP2 = if (cTP2.isNaN()) cl[i] + cDir * risk * c.tp2R else cTP2
                tR1 = abs(tTP1 - cl[i]) / risk; tR2 = abs(tTP2 - cl[i]) / risk
                tHit1 = false; tBar = i; tTime = t
                p = if (cMod == 5) 0.70 else c.tp1Pct / 100.0
                tUsd = (if (c.compound) equity else c.balance) * c.riskPct / 100 * (if (halfSize) 0.5 else 1.0) * size
                tLot = floor(tUsd / (risk * c.contract) / 0.01) * 0.01
                events.add(BrainEvent(t, "ENTRY", cDir, names[cMod], cl[i], tSL, tTP1, tTP2, tLot, 0.0,
                    "%s %s @%.2f SL %.2f TP1 %.2f TP2 %.2f lot %.2f".format(
                        if (cDir == 1) "BUY" else "SELL", names[cMod], cl[i], tSL, tTP1, tTP2, tLot) +
                        (if (mainNow.dir != 0 && mainNow.dir != cDir) " · สวนเทรนด์หลัก (ครึ่งขนาด)" else " · เทรนด์หลัก: ${mainNow.th}") +
                        (if (councilTxt.isNotEmpty()) "\n$councilTxt" else ""),
                    size))
            }
        }

        val regTxt = when (regKind) {
            "shock" -> "ช็อก/ข่าว ⚡"
            "trend" -> if (regDir == 1) "Trend ขาขึ้น 📈" else "Trend ขาลง 📉"
            "squeeze" -> "บีบตัว รอระเบิด 🧨"
            "range" -> "ออกข้าง 〰️"
            else -> "กำลังเปลี่ยนเฟส ⚖️"
        }
        mods.forEachIndexed { k, m -> m.paused = !perfOk(k) }
        val active = (0..6).filter { allowed(it) && (it != 4 || c.newsMode == "TRADE") }.map { names[it] }
        val guard = when {
            halted -> "🛑 เบรกฉุกเฉิน: ขาดทุนเกิน 5%/สัปดาห์ หรือ 15% จากจุดสูงสุด — พักถึงสัปดาห์หน้า"
            dayStop -> "🛑 หยุดวันนี้ (ขาดทุนถึงลิมิต)"
            cooling -> "😮‍💨 พักหลังแพ้ติดกัน"
            newsBlock -> "📰 ช่วงข่าว/ช็อก"
            !inSess -> "นอกเวลาเทรด"
            else -> "✅ พร้อมเทรด"
        }
        val pos = if (tDir != 0) OpenPos(tDir, names[tMod], tEntry, tSL, tTP1, tTP2, tLot, tHit1, tTime) else null
        // money management: half-Kelly from the measured win rate and payoff, capped by the user's risk,
        // then cut in half during a drawdown > 5% or after 2 losses in a row
        val nT = nWin + nLoss
        var riskDyn = c.riskPct
        val why = StringBuilder()
        if (nT >= 20 && nWin > 0 && nLoss > 0) {
            val wr = nWin.toDouble() / nT
            val payoff = (sumWinR / nWin) / (sumLossR / nLoss)
            val kelly = wr - (1 - wr) / payoff
            val half = max(0.0, kelly / 2) * 100
            riskDyn = min(c.riskPct, max(0.25, half))
            why.append("Kelly %.1f%% (ชนะ %.0f%%, ได้/เสีย %.2f) → ครึ่ง Kelly %.2f%%".format(kelly * 100, wr * 100, payoff, half))
            if (kelly <= 0) { riskDyn = 0.25; why.append(" · ระบบยังไม่มีเปรียบ ใช้ขั้นต่ำ") }
        } else why.append("ข้อมูลยังน้อย (${nT} ไม้) ใช้ ${c.riskPct}%")
        val dd = if (peak > 0) (peak - equity) / peak * 100 else 0.0
        if (dd > 5) { riskDyn /= 2; why.append(" · DD %.1f%% ลดครึ่ง".format(dd)) }
        if (lastConsec >= 2) { riskDyn /= 2; why.append(" · แพ้ติด $lastConsec ลดครึ่ง") }
        val from = max(0, n - 120)
        val e20 = Ind.ema(cl, 20)
        val e50 = Ind.ema(cl, 50)
        return BrainResult(cl.last(), cs.last().t, regKind, regTxt, t1, t2, t3, confL, confS,
            active, mods.filter { it.paused }.map { it.name }, guard, pos, equity, maxDD, dayR,
            sN, sWin, sR, mods, events, lastResult,
            (if (c.compound) equity else c.balance) * c.riskPct / 100, regDir, newsBlock,
            quant, Zones.map(cs, atr), cs.subList(from, n), e20.copyOfRange(from, n), e50.copyOfRange(from, n),
            from, riskDyn, why.toString(), vetoed, sumWinR, sumLossR, halted,
            mainNow, exhNow, mainWhy, trendBlocked, counterTrades, councilBlocked, councilPass)
    }
}
