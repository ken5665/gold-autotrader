package com.goldbot

import kotlin.math.abs
import kotlin.math.exp
import kotlin.math.max
import kotlin.math.min
import kotlin.math.sqrt
import kotlin.math.tanh

/** A supply (top) or demand (bottom) zone found from a "base → impulse" pattern. */
data class SdZone(val top: Double, val bot: Double, val demand: Boolean, val start: Int, val touches: Int)

/** A swing point labelled by market structure: HH, HL, LH, LL. */
data class Swing(val idx: Int, val price: Double, val high: Boolean, val label: String)

/** Market map: zones, swings and the structure trend. */
data class MarketMap(val zones: List<SdZone>, val swings: List<Swing>, val structure: Int)

object Zones {
    /**
     * Demand = 1–3 small "base" candles followed by a strong bullish impulse; supply = the mirror.
     * A zone stays alive until a candle closes through it. Keeps the newest [keep] per side.
     */
    fun find(cs: List<Candle>, atr: DoubleArray, keep: Int = 3, impulseAtr: Double = 1.5): List<SdZone> {
        val live = ArrayList<SdZone>()
        for (i in 3 until cs.size) {
            val a = atr[i]
            if (a.isNaN() || a <= 0) continue
            // close-through kills a zone; a wick into it counts as a touch
            val it = live.iterator()
            val kept = ArrayList<SdZone>()
            while (it.hasNext()) {
                val z = it.next()
                val dead = if (z.demand) cs[i].c < z.bot else cs[i].c > z.top
                if (dead) continue
                val touched = if (z.demand) cs[i].l <= z.top else cs[i].h >= z.bot
                kept.add(if (touched && i > z.start + 1) z.copy(touches = z.touches + 1) else z)
            }
            live.clear(); live.addAll(kept)

            val body = cs[i].c - cs[i].o
            if (abs(body) < a * impulseAtr) continue
            // base: up to 3 small candles right before the impulse
            var b = i - 1
            var n = 0
            while (b >= 0 && n < 3 && abs(cs[b].c - cs[b].o) < a * 0.6) { b--; n++ }
            if (n == 0) continue
            val from = b + 1
            var hi = Double.NEGATIVE_INFINITY
            var lo = Double.POSITIVE_INFINITY
            for (k in from until i) { hi = max(hi, cs[k].h); lo = min(lo, cs[k].l) }
            if (hi - lo > a * 2.5) continue
            live.add(SdZone(hi, lo, body > 0, from, 0))
        }
        val d = live.filter { it.demand }.takeLast(keep)
        val s = live.filter { !it.demand }.takeLast(keep)
        return d + s
    }

    fun swings(cs: List<Candle>, len: Int = 5): Pair<List<Swing>, Int> {
        val out = ArrayList<Swing>()
        var lastH = Double.NaN
        var lastL = Double.NaN
        var structure = 0
        for (p in len until cs.size - len) {
            var isH = true
            var isL = true
            for (k in p - len..p + len) {
                if (k == p) continue
                if (cs[k].h > cs[p].h || (k < p && cs[k].h == cs[p].h)) isH = false
                if (cs[k].l < cs[p].l || (k < p && cs[k].l == cs[p].l)) isL = false
            }
            if (isH) {
                val lab = if (lastH.isNaN()) "H" else if (cs[p].h > lastH) "HH" else "LH"
                out.add(Swing(p, cs[p].h, true, lab)); lastH = cs[p].h
            }
            if (isL) {
                val lab = if (lastL.isNaN()) "L" else if (cs[p].l > lastL) "HL" else "LL"
                out.add(Swing(p, cs[p].l, false, lab)); lastL = cs[p].l
            }
        }
        val lastHigh = out.lastOrNull { it.high }?.label
        val lastLow = out.lastOrNull { !it.high }?.label
        structure = when {
            lastHigh == "HH" && lastLow == "HL" -> 1
            lastHigh == "LH" && lastLow == "LL" -> -1
            else -> 0
        }
        return out to structure
    }

    fun map(cs: List<Candle>, atr: DoubleArray): MarketMap {
        val (sw, st) = swings(cs)
        return MarketMap(find(cs, atr), sw, st)
    }
}

data class QuantResult(
    val score: Double,          // -1 (strong sell) .. +1 (strong buy)
    val probUp: Double,         // historical share of up moves after similar scores
    val similar: Int,           // how many past cases that probability is based on
    val expMoveAtr: Double,     // average forward move after similar scores, in ATR
    val features: List<Triple<String, Double, Double>>, // name, current value, weight (IC)
    val series: DoubleArray     // score for every bar (no look-ahead), used by the brain
)

/**
 * "Many small edges" ensemble, in the spirit of statistical-arbitrage shops:
 * every indicator becomes a feature in [-1, 1]; each feature is weighted by its *measured*
 * predictive power (rolling correlation with the next [H]-bar move, using only past data);
 * features without a statistically meaningful edge get weight 0. Contrarian vs trend-following
 * is not assumed — the sign of the weight is learned from the data.
 */
object Quant {
    const val H = 8
    const val W = 500
    val names = listOf("Trend EMA20/50", "MACD", "RSI", "Bollinger %B", "Supertrend", "Momentum 10",
        "โครงสร้าง HH/HL", "โซน Demand/Supply", "Stochastic", "Breakout 20")

    fun features(cs: List<Candle>, atr: DoubleArray): Array<DoubleArray> {
        val n = cs.size
        val cl = DoubleArray(n) { cs[it].c }
        val e20 = Ind.ema(cl, 20)
        val e50 = Ind.ema(cl, 50)
        val m12 = Ind.ema(cl, 12)
        val m26 = Ind.ema(cl, 26)
        val macd = DoubleArray(n) { m12[it] - m26[it] }
        val sig = Ind.ema(macd, 9)
        val rsi = Ind.rsi(cl, 14)
        val bm = Ind.sma(cl, 20)
        val sd = Ind.stdev(cl, 20)
        val hi = DoubleArray(n) { cs[it].h }
        val lo = DoubleArray(n) { cs[it].l }
        val f = Array(names.size) { DoubleArray(n) }

        // supertrend (ATR mult 3)
        val st = DoubleArray(n)
        var up = Double.NaN
        var dn = Double.NaN
        var dir = 1
        for (i in 0 until n) {
            val a = atr[i]
            if (a.isNaN()) continue
            val mid = (hi[i] + lo[i]) / 2
            val bu = mid - 3 * a
            val bd = mid + 3 * a
            up = if (up.isNaN() || cl[i - 1] < up) bu else max(bu, up)
            dn = if (dn.isNaN() || cl[i - 1] > dn) bd else min(bd, dn)
            dir = if (cl[i] > dn) 1 else if (cl[i] < up) -1 else dir
            st[i] = dir.toDouble()
        }
        // structure + zones evaluated progressively would be costly; use a rolling approximation
        val (swings, _) = Zones.swings(cs)
        val structAt = DoubleArray(n)
        run {
            var lastH = ""
            var lastL = ""
            var j = 0
            val sorted = swings.sortedBy { it.idx }
            for (i in 0 until n) {
                // a swing at p is only known 5 bars later
                while (j < sorted.size && sorted[j].idx + 5 <= i) {
                    if (sorted[j].high) lastH = sorted[j].label else lastL = sorted[j].label
                    j++
                }
                structAt[i] = if (lastH == "HH" && lastL == "HL") 1.0 else if (lastH == "LH" && lastL == "LL") -1.0 else 0.0
            }
        }
        // zone proximity using zones found on data up to each bar would be O(n²); use pivot-based
        // proxy: distance to the latest confirmed swing low (demand) vs swing high (supply)
        val zoneAt = DoubleArray(n)
        run {
            var lastLow = Double.NaN
            var lastHigh = Double.NaN
            var j = 0
            val sorted = swings.sortedBy { it.idx }
            for (i in 0 until n) {
                while (j < sorted.size && sorted[j].idx + 5 <= i) {
                    if (sorted[j].high) lastHigh = sorted[j].price else lastLow = sorted[j].price
                    j++
                }
                val a = atr[i]
                if (a.isNaN() || lastLow.isNaN() || lastHigh.isNaN()) continue
                zoneAt[i] = exp(-abs(cl[i] - lastLow) / a) - exp(-abs(lastHigh - cl[i]) / a)
            }
        }

        for (i in 0 until n) {
            val a = atr[i]
            if (a.isNaN() || a <= 0 || i < 21) continue
            f[0][i] = if (e50[i].isNaN()) 0.0 else tanh((e20[i] - e50[i]) / a)
            f[1][i] = if (sig[i].isNaN()) 0.0 else tanh((macd[i] - sig[i]) / (0.5 * a))
            f[2][i] = if (rsi[i].isNaN()) 0.0 else (rsi[i] - 50) / 50
            f[3][i] = if (sd[i].isNaN() || sd[i] == 0.0) 0.0 else ((cl[i] - bm[i]) / (2 * sd[i])).coerceIn(-1.0, 1.0)
            f[4][i] = st[i]
            f[5][i] = tanh((cl[i] - cl[i - 10]) / (2 * a))
            f[6][i] = structAt[i]
            f[7][i] = zoneAt[i]
            val hh = Ind.highest(hi, i, 14)
            val ll = Ind.lowest(lo, i, 14)
            f[8][i] = if (hh > ll) ((cl[i] - ll) / (hh - ll)) * 2 - 1 else 0.0
            val dh = Ind.highest(hi, i - 1, 20)
            val dl = Ind.lowest(lo, i - 1, 20)
            f[9][i] = if (cl[i] > dh) 1.0 else if (cl[i] < dl) -1.0 else 0.0
        }
        return f
    }

    fun run(cs: List<Candle>, atr: DoubleArray): QuantResult {
        val n = cs.size
        val K = names.size
        val f = features(cs, atr)
        val fwd = DoubleArray(n) { Double.NaN }
        for (j in 0 until n - H) if (!atr[j].isNaN() && atr[j] > 0) fwd[j] = (cs[j + H].c - cs[j].c) / atr[j]

        // rolling sums per feature over pairs (x[j], fwd[j]) with j in (i-H-W, i-H]
        val sx = DoubleArray(K); val sxx = DoubleArray(K); val sxy = DoubleArray(K)
        var sy = 0.0; var syy = 0.0; var cnt = 0
        val score = DoubleArray(n)
        val w = DoubleArray(K)
        for (i in 0 until n) {
            val add = i - H
            if (add >= 0 && !fwd[add].isNaN()) {
                val y = fwd[add]
                sy += y; syy += y * y; cnt++
                for (k in 0 until K) { val x = f[k][add]; sx[k] += x; sxx[k] += x * x; sxy[k] += x * y }
            }
            val rem = i - H - W
            if (rem >= 0 && !fwd[rem].isNaN()) {
                val y = fwd[rem]
                sy -= y; syy -= y * y; cnt--
                for (k in 0 until K) { val x = f[k][rem]; sx[k] -= x; sxx[k] -= x * x; sxy[k] -= x * y }
            }
            if (cnt < 60) continue
            var num = 0.0
            var den = 0.0
            for (k in 0 until K) {
                val vx = sxx[k] - sx[k] * sx[k] / cnt
                val vy = syy - sy * sy / cnt
                val cov = sxy[k] - sx[k] * sy / cnt
                val ic = if (vx > 1e-12 && vy > 1e-12) cov / sqrt(vx * vy) else 0.0
                // forward returns overlap by H bars, so only ~cnt/H samples are independent
                val nEff = cnt.toDouble() / H
                val t = ic * sqrt(max(1.0, nEff - 2)) / sqrt(max(1e-9, 1 - ic * ic))
                w[k] = if (abs(t) >= 2.0) ic else 0.0
                num += w[k] * f[k][i]
                den += abs(w[k])
            }
            score[i] = if (den > 0) (num / den).coerceIn(-1.0, 1.0) else 0.0
        }

        // calibrate: what happened after similar scores in the past (only bars with known outcome)
        val cur = score[n - 1]
        var ups = 0; var tot = 0; var mv = 0.0
        for (j in max(0, n - H - W) until n - H) {
            if (fwd[j].isNaN() || score[j] == 0.0) continue
            if (score[j] * cur > 0 && abs(score[j]) >= abs(cur) * 0.6) {
                tot++; mv += fwd[j]; if (fwd[j] > 0) ups++
            }
        }
        val prob = if (tot > 0) ups.toDouble() / tot else 0.5
        val feats = (0 until K).map { Triple(names[it], f[it][n - 1], w[it]) }
        return QuantResult(cur, prob, tot, if (tot > 0) mv / tot else 0.0, feats, score)
    }
}
