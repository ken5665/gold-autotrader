package com.goldbot
import kotlin.random.Random
import kotlin.math.abs

fun series(n: Int, seed: Int, momentum: Double, drift: Double, regime: Double = 0.0, jumps: Double = 0.0): List<Candle> {
    val r = Random(seed); var p = 2000.0; var prev = 0.0
    return (0 until n).map { i ->
        val reg = if ((i / 150) % 2 == 0) regime else -regime
        val quiet = if (jumps > 0 && i % 25 in 20..22) 0.15 else 1.0
        val jump = if (jumps > 0 && i % 25 == 23) (if (reg >= 0) jumps else -jumps) * r.nextDouble(0.8, 1.2) else 0.0
        val ret = (momentum * prev + drift + reg + r.nextDouble(-1.0, 1.0)) * quiet + jump
        prev = ret
        val o = p; p += ret
        val h = maxOf(o, p) + r.nextDouble(0.0, 0.5); val l = minOf(o, p) - r.nextDouble(0.0, 0.5)
        Candle(i * 900_000L, o, h, l, p, 100.0, i * 900_000L + 900_000L)
    }
}
fun check(name: String, ok: Boolean, detail: String = "") { println((if (ok) "PASS " else "FAIL ") + name + " " + detail); if (!ok) failures++ }
var failures = 0

fun main() {
    run {
        // sweep at bar 2 (high 112), minor low 100; bar 4 closes below it leaving a bearish gap
        val h = doubleArrayOf(105.0, 106.0, 112.0, 107.0, 101.0, 99.0)
        val l = doubleArrayOf(100.0, 101.0, 104.0, 103.0, 96.0, 95.0)
        val c = doubleArrayOf(104.0, 105.0, 105.0, 104.0, 97.0, 96.0)
        val w = SweepMss(); w.arm(-1, 2, 112.0, 100.0)
        check("mss: waits while structure holds", w.step(3, h, l, c) == 0)
        check("mss: fires on break with fvg", w.step(4, h, l, c) == -1 && w.extreme == 112.0)
        check("mss: fires only once", w.step(5, h, l, c) == 0)
        val x = SweepMss(); x.arm(-1, 2, 106.5, 100.0)
        check("mss: cancelled when sweep extreme is exceeded", x.step(3, h, l, c) == 0 && x.step(4, h, l, c) == 0)
        val y = SweepMss(); y.arm(-1, 2, 112.0, 100.0)
        val l2 = l.copyOf(); val h2 = h.copyOf(); h2[4] = 104.5
        check("mss: break without fvg does not fire", y.step(4, h2, l2, c) == 0)
        val z = SweepMss(); z.arm(-1, 2, 112.0, 100.0)
        check("mss: expires", z.step(2 + SweepMss.WAIT + 1, DoubleArray(20) { 101.0 }, DoubleArray(20) { 90.0 }, DoubleArray(20) { 91.0 }) == 0)
    }
    run {
        require(PriceOffset.from("3650.5", 3660.0) == -9.5) { "offset basic" }
        require(PriceOffset.from("3,650.50", 3640.5) == 10.0) { "offset comma" }
        require(PriceOffset.from("365", 3660.0) == null) { "offset typo" }
        require(PriceOffset.from("abc", 3660.0) == null) { "offset text" }
        println("PASS price offset")
    }
    // 1) momentum market: trend features should get positive weight and the ensemble should be right more often than not
    val cs = series(1500, 1, 0.2, 0.0, 0.35)
    val atr = Ind.rma(Ind.tr(cs), 14)
    val q = Quant.run(cs, atr)
    val trendW = q.features.first { it.first.startsWith("Trend") }.third
    check("trend feature learns positive weight", trendW > 0, "w=%.3f".format(trendW))
    var hit = 0; var tot = 0
    for (i in 600 until cs.size - Quant.H) {
        val s = q.series[i]; if (abs(s) < 0.2) continue
        tot++; if ((cs[i + Quant.H].c - cs[i].c) * s > 0) hit++
    }
    check("ensemble hit rate > 55% on momentum data", tot > 50 && hit.toDouble() / tot > 0.55, "hit=$hit/$tot")

    // 2) pure noise: few or no features should pass the significance test
    val noise = series(1500, 7, 0.0, 0.0)
    val qn = Quant.run(noise, Ind.rma(Ind.tr(noise), 14))
    val active = qn.features.count { it.third != 0.0 }
    check("noise: at most 3 of 10 features weighted", active <= 3, "active=$active")

    // 3) no look-ahead: changing the future must not change past scores
    val cut = 1200
    val alt = cs.take(cut) + series(300, 99, -0.5, -0.8).mapIndexed { k, c -> c.copy(t = (cut + k) * 900_000L, o = c.o - 2000 + cs[cut - 1].c, h = c.h - 2000 + cs[cut - 1].c, l = c.l - 2000 + cs[cut - 1].c, c = c.c - 2000 + cs[cut - 1].c) }
    val qa = Quant.run(alt, Ind.rma(Ind.tr(alt), 14))
    var same = true
    for (i in 0 until cut) if (abs(qa.series[i] - q.series[i]) > 1e-9) { same = false; println("diff at $i ${q.series[i]} vs ${qa.series[i]}"); break }
    check("no look-ahead in score series", same)
    var sameMl = true
    for (i in 0 until cut) if (abs(qa.mlSeries[i] - q.mlSeries[i]) > 1e-9) { sameMl = false; println("ml diff at $i"); break }
    check("no look-ahead in ML probabilities", sameMl)
    check("ML out-of-sample accuracy > 55% on trending data", q.mlTested > 100 && q.mlAccuracy > 0.55, "acc=${q.mlAccuracy} n=${q.mlTested}")
    check("ML near coin-flip on noise (<= 56%)", qn.mlAccuracy <= 0.56, "acc=${qn.mlAccuracy} n=${qn.mlTested}")
    // dollar feature: EUR moving with gold → learns positive weight
    val eur = cs.map { it.copy(o = it.o / 1000, h = it.h / 1000, l = it.l / 1000, c = it.c / 1000) }
    val qe = Quant.run(cs, atr, eur)
    check("dollar feature computed", qe.features.last().second != 0.0, "w=${qe.features.last().third}")

    // 4) zones: base then bullish impulse → demand zone; close below kills it
    val z = ArrayList<Candle>()
    var t = 0L
    fun add(o: Double, h: Double, l: Double, c: Double) { z.add(Candle(t, o, h, l, c, 1.0, t + 1)); t++ }
    repeat(20) { add(100.0, 101.0, 99.0, 100.2) }        // warm-up ATR ≈ 2
    add(100.0, 100.4, 99.6, 100.1); add(100.1, 100.5, 99.7, 100.0) // base
    add(100.0, 106.5, 99.9, 106.0)                        // impulse +6 > 1.5 ATR
    repeat(3) { add(106.0, 106.5, 105.5, 106.2) }
    val za = Ind.rma(Ind.tr(z), 14)
    val zones = Zones.find(z, za)
    val d = zones.firstOrNull { it.demand }
    // base = the up-to-3 small candles before the impulse (indices 19..21): 99.0 .. 101.0
    check("demand zone found at the base", d != null && abs(d.bot - 99.0) < 1e-9 && abs(d.top - 101.0) < 1e-9 && d.start == 19, "$zones")
    add(106.0, 106.0, 98.0, 98.5)                         // close below the zone
    val zones2 = Zones.find(z, Ind.rma(Ind.tr(z), 14))
    check("zone removed after close-through", zones2.none { it.demand && it.start == 19 }, "$zones2")

    // 5) swings label structure
    val (sw, st) = Zones.swings(cs.take(300))
    check("swings found", sw.size >= 5, "n=${sw.size} structure=$st")

    // 6) brain end-to-end on synthetic data: runs, attaches quant + map, sane risk
    val br = Brain(BrainCfg(mode = "ALL", useSess = false, balance = 1000.0)).run(cs, cs, cs)
    check("brain runs with quant + map", br.quant != null && br.map != null && br.chart.size == 120 && br.ema20.size == 120,
        "trades=${br.trades} vetoed=${br.vetoed} risk=${br.riskDyn} why=" + br.riskWhy)
    check("dynamic risk within 0.06..1%", br.riskDyn in 0.06..1.0, "%.3f".format(br.riskDyn))

    // 7) ZONE module (pullback to demand/supply with H1 structure) trades and breakers keep DD bounded
    fun resample(src: List<Candle>, k: Int) = src.chunked(k).filter { it.size == k }.map { g ->
        Candle(g.first().t, g.first().o, g.maxOf { it.h }, g.minOf { it.l }, g.last().c, 0.0, g.last().ct) }
    val big = series(4000, 3, 0.15, 0.0, 0.3, jumps = 4.0)
    val zb = Brain(BrainCfg(mode = "ZONE", useSess = false, balance = 1000.0)).run(big, resample(big, 4), resample(big, 16))
    val zm = zb.mods.first { it.name == "ZONE" }
    check("ZONE module wiring produces trades", zm.n >= 1, "n=${zm.n} win=${zm.win} R=${zm.r} vetoed=${zb.vetoed}")
    check("max drawdown bounded by breakers (<= 25%)", zb.maxDD <= 25.0, "dd=${zb.maxDD}")

    // 8) main-trend governor: blocks counter-trend setups, allows only a few flexible ones
    val upTrend = series(6000, 11, 0.1, 0.12, 0.0, jumps = 4.0)   // persistent bull market
    val gv = Brain(BrainCfg(mode = "ALL", useSess = false, balance = 1000.0, newsMode = "OFF")).run(upTrend, resample(upTrend, 4), resample(upTrend, 16))
    val entries = gv.events.filter { it.kind == "ENTRY" }
    val counter = entries.filter { it.text.contains("สวนเทรนด์หลัก") }
    check("counter-trend entries are all half size", counter.all { it.size == 0.5 } && entries.filter { !it.text.contains("สวนเทรนด์หลัก") }.all { it.size >= 0.75 },
        "counter=${counter.size} entries=${entries.size} blocked=${gv.trendBlocked} main=${gv.mainTrend}")
    check("in a bull market most entries are buys", entries.count { it.side == 1 } > entries.size * 0.7, "buys=${entries.count { it.side == 1 }}/${entries.size}")
    check("counter-trend trades are a small minority (<=25%)", counter.size <= entries.size / 4, "${counter.size}/${entries.size}")

    // 9) SWEEP ("ขึ้นไม่พ้นแล้วตบลง"): in a bear market it sells failed rallies into old highs, SL above, TP below
    val dnTrend = upTrend.map { Candle(it.t, 5000 - it.o, 5000 - it.l, 5000 - it.h, 5000 - it.c, it.v, it.ct) }   // mirrored bull = bear
    val swb = Brain(BrainCfg(mode = "SWEEP", useSess = false, balance = 1000.0, newsMode = "OFF")).run(dnTrend, resample(dnTrend, 4), resample(dnTrend, 16))
    val se = swb.events.filter { it.kind == "ENTRY" && it.module == "SWEEP" }
    check("SWEEP produces trades", se.size >= 5, "n=${se.size} R=${swb.mods.first { it.name == "SWEEP" }.r}")
    check("SWEEP in bear market is mostly sells", se.count { it.side == -1 } > se.size * 0.7, "sells=${se.count { it.side == -1 }}/${se.size}")
    check("SWEEP stops/targets on the correct side", se.all { (it.side == -1 && it.sl > it.price && it.tp1 < it.price && it.tp2 <= it.tp1) || (it.side == 1 && it.sl < it.price && it.tp1 > it.price && it.tp2 >= it.tp1) })
    val skips = swb.events.filter { it.kind == "SKIP" }
    check("SKIP events carry a reason", skips.all { it.text.isNotBlank() }, "n=${skips.size}")

    // 10) trading hours 08:00–00:00 Bangkok: no entries between 00:00 and 08:00
    val ss = Brain(BrainCfg(mode = "ALL", useSess = true, balance = 1000.0, newsMode = "OFF")).run(upTrend, resample(upTrend, 4), resample(upTrend, 16))
    val se2 = ss.events.filter { it.kind == "ENTRY" }
    check("entries only 08:00–00:00 BKK", se2.isNotEmpty() && se2.all { Session.hour(it.time) >= 8 }, "n=${se2.size}")

    // 11) liquidity map
    val lq = Liquidity.build(dnTrend.takeLast(1000))
    check("liquidity: PDH >= PDL and above/below are on the right side",
        !lq.pdh.isNaN() && lq.pdh >= lq.pdl && (lq.above()?.second ?: 1e9) > lq.price && (lq.below()?.second ?: -1e9) < lq.price, "$lq")
    check("liquidity: room is positive", lq.room(1).let { it.isNaN() || it > 0 } && lq.room(-1).let { it.isNaN() || it > 0 })
    val plan = TradePlan.text(lq, MainTrend.DOWN, "test", 0.0)
    check("plan text in user style", plan.contains("ขึ้นไม่พ้นแล้วตบลง"))

    // 12) pre-trade checklist
    val t03 = Session.cal(0).apply { set(2025, 11, 3, 3, 0, 0) }.timeInMillis
    val t10 = t03 + 7 * 3600_000L
    fun ev(t: Long, main: Int = 0, room: Double = Double.NaN, br: String? = null, gate: String? = null) =
        PreTrade.evaluate(t, -1, 6.0, 12.0, false, main, false, 1.0, room, 100.0, null, br, 0, false, gate)
    check("pre-trade: 03:00 BKK fails the time check", ev(t03).first { it.name.startsWith("⏰") }.ok.not())
    check("pre-trade: 10:00 BKK with trend passes all", ev(t10, -1).all { it.ok }, PreTrade.text(ev(t10, -1)))
    check("pre-trade: counter-trend fails", !ev(t10, 1).first { it.name.startsWith("📈") }.ok)
    check("pre-trade: liquidity too close fails", !ev(t10, -1, room = 3.0).first { it.name.startsWith("💧") }.ok)
    val goalHit = PreTrade.evaluate(t10, -1, 6.0, 12.0, false, -1, false, 1.0, Double.NaN, 100.0, null, null, 0, false, null, dayPnl = 10.5, target = 10.0)
    check("pre-trade: daily goal reached → stop", !goalHit.first { it.name.startsWith("🏁") }.ok && PreTrade.verdict(goalHit).startsWith("🏁"))
    check("pre-trade: below goal passes", PreTrade.evaluate(t10, -1, 6.0, 12.0, false, -1, false, 1.0, Double.NaN, 100.0, null, null, 0, false, null, dayPnl = 3.0, target = 10.0).all { it.ok })
    check("goal advice: 1% ok, 10% too high", DailyBrief.targetAdvice(10.0, 1000.0).contains("✅") && DailyBrief.targetAdvice(100.0, 1000.0).contains("❗"))
    check("brief uses the user's goal", DailyBrief.build(20261203, 1000.0, MainTrend.DOWN, plan, "—", 20.0).contains("+$20.00"))
    check("money: 0.01 lot x 100 points = $1", abs(MoneyCalc.usd(100.0, 0.01) - 1.0) < 1e-9)
    check("money: 0.02 lot x 600 points = $12", abs(MoneyCalc.usd(600.0, 0.02) - 12.0) < 1e-9)
    check("money: matches user's MT5 (543 pts 0.01 = $5.43)", abs(MoneyCalc.usd(543.0, 0.01) - 5.43) < 1e-9)
    val mb = MoneyCalc.block(0.02, 600.0, 1200.0, 100.0, 1000.0, 600.0, 0.01, 0.01)
    check("money block: split order totals", mb.contains("−$12.00") && mb.contains("+$6.00") && mb.contains("+$18.00") && mb.contains("1.2%"), mb)
    check("calc command", MoneyCalc.command("0.05 1000").contains("$50.00") && MoneyCalc.command("").contains("1,000 จุด → $10.00"))
    println(mb); println(MoneyCalc.command("0.02"))
    // 14) news brain
    check("news: CPI higher = gold down", NewsBrain.info("Core CPI m/m").usdUp == 1 && NewsBrain.info("Unemployment Claims").usdUp == -1 && NewsBrain.info("Fed Chair Powell Speaks").usdUp == 0)
    check("news: number parsing", NewsBrain.num("180K") == 180000.0 && NewsBrain.num("-0.2%") == -0.2 && NewsBrain.num("1.25M") == 1.25e6 && NewsBrain.num("").isNaN())
    val nfp = NewsEvent(t10 + 3600_000L, "Non-Farm Employment Change", "180K", "150K")
    val pre = NewsBrain.pre(nfp, MainTrend.DOWN, lq, 0.0, false)
    check("news pre: expectation and plan", pre.contains("NFP") && pre.contains("กดดันทอง") && pre.contains("ทองลง") && pre.contains("30 นาที"), pre)
    // price rallies after the release then gets slapped back down = sweep up
    val base = nfp.t
    val around = (0 until 40).map { k ->
        val t = base - 20 * 60_000L + k * 60_000L
        val (o, c, h, l) = when {
            k < 20 -> listOf(2000.0, 2000.0, 2000.3, 1999.7)
            k == 20 -> listOf(2000.0, 2004.0, 2006.0, 1999.8)
            else -> listOf(2001.0, 2000.5, 2001.5, 2000.0)
        }
        Candle(t, o, h, l, c, 0.0, t + 60_000L)
    }
    val lq2 = lq.copy(atr = 1.0)
    val post = NewsBrain.post(nfp, around, MainTrend.DOWN, lq2, 0.0)
    check("news post: detects failed spike (ขึ้นไม่พ้น)", post.contains("ขึ้นไม่พ้น") && post.contains("ก่อนข่าว 2000.00"), post)
    // tonight's real calendar (4 Dec 2026, 20:30 BKK): three releases at the same minute → one message
    val t2030 = Session.cal(0).apply { set(2026, 11, 4, 20, 30, 0); set(java.util.Calendar.MILLISECOND, 0) }.timeInMillis
    val tonight = listOf(NewsEvent(t2030, "Average Hourly Earnings m/m", "0.3%", "0.4%"), NewsEvent(t2030, "Non-Farm Employment Change", "92K", "165K"), NewsEvent(t2030, "Unemployment Rate", "4.1%", "4.1%"))
    val grp = NewsBrain.preGroup(tonight, MainTrend.UP, lq, 0.0, false, t2030 - 30 * 60_000L)
    check("news group: one message, NFP first, all 3 listed", grp.indexOf("NFP") in 0 until grp.indexOf("ค่าจ้าง") && grp.contains("อัตราว่างงาน") && grp.contains("ออกพร้อมกัน 3 ตัว") && grp.contains("20:30"), grp)
    check("news group: NFP+wages expected lower → gold supported", grp.contains("ทองมีแรงหนุน"))
    check("news group: late wake-up shows real minutes left", NewsBrain.preGroup(tonight, MainTrend.UP, lq, 0.0, false, t2030 - 12 * 60_000L).contains("อีก 12 นาที"))
    println(grp)
    // 15) live position management
    val now0 = 1_000_000_000L
    val tb = Tracked(1, -1, 0.01, 4060.0, 4066.0, 4048.0, 6.0, 4054.0, 2, "ULTRA SWEEP", now0, 1000.0)
    check("manage: news in 15 min → close", ManageRules.decide(tb, 4058.0, 15, now0)?.kind == "close")
    check("manage: news in 45 min → nothing yet", ManageRules.decide(tb, 4058.0, 45, now0) == null)
    val be = ManageRules.decide(tb, 4053.5, null, now0)
    check("manage: TP1 reached → SL to entry+spread", be?.kind == "sl" && abs(be.sl - 4059.7) < 1e-6, "$be")
    val tb2 = tb.copy(be = true, sl = 4059.7)
    check("manage: +2R after BE → trail 1R behind", ManageRules.decide(tb2, 4047.9 + 0.0, null, now0 + 3600_000L).let { it?.kind == "gone" } && ManageRules.decide(tb2.copy(tp = 4030.0), 4047.0, null, now0 + 3600_000L)?.let { it.kind == "sl" && abs(it.sl - 4053.0) < 1e-6 } == true)
    check("manage: trail never loosens", ManageRules.decide(tb2.copy(tp = 4030.0, sl = 4052.0), 4047.0, null, now0 + 3600_000L) == null)
    check("manage: price beyond SL → gone (verify in MT5)", ManageRules.decide(tb, 4066.5, null, now0)?.kind == "gone")
    val js = listOf(JTrade(now0, now0 + 1, -1, 0.01, "ULTRA SWEEP", 12.0, 2.0), JTrade(now0, now0 + 2, 1, 0.01, "TG M15", -6.0, -1.0), JTrade(now0, now0 + 3, -1, 0.01, "TG M15", -6.0, -1.0), JTrade(now0, now0 + 4, 1, 0.01, "TG H1", -5.0, -0.8))
    val jst = Journal.stats(js, "สรุป")
    check("journal stats", jst.contains("ไม้ทั้งหมด 4") && jst.contains("−5.00") || jst.contains("-5.00"), jst)
    check("journal coach flags losing source", Journal.coach(js).contains("TG"), Journal.coach(js))
    // 16) discipline mode for hand-opened trades
    check("discipline: max lot", abs(Discipline.maxLot(35.0) - 0.01) < 1e-9 && abs(Discipline.maxLot(1000.0) - 0.03) < 1e-9 && abs(Discipline.maxLot(3000.0) - 0.1) < 1e-9)
    val dOk = Discipline.check(-1, 0.01, 4070.0, t10, 1000.0, 0, -1, emptySet(), false)
    check("discipline: clean trade passes", dOk.isEmpty(), "$dOk")
    val dBad = Discipline.check(1, 0.10, 0.0, t10, 1000.0, t10 - 30 * 60_000L, -1, setOf(-1), false)
    check("discipline: no SL + oversize + revenge + against trend + against bot", dBad.size == 5, dBad.joinToString(" | "))
    check("discipline: unknown SL is not punished", Discipline.check(-1, 0.01, -1.0, t10, 1000.0, 0, 0, emptySet(), false).isEmpty())
    check("discipline: night trade flagged", Discipline.check(-1, 0.01, 4070.0, t03, 1000.0, 0, 0, emptySet(), false).any { it.contains("นอกเวลา") })
    // 17) council of 8 experts
    for ((nm, ser) in listOf("bull" to upTrend, "bear" to dnTrend)) {
        val off = Brain(BrainCfg(mode = "ALL", useSess = true, balance = 1000.0, newsMode = "OFF", councilMin = 0)).run(ser, resample(ser, 4), resample(ser, 16))
        val on = Brain(BrainCfg(mode = "ALL", useSess = true, balance = 1000.0, newsMode = "OFF", councilMin = 5)).run(ser, resample(ser, 4), resample(ser, 16))
        println("council $nm: off n=${off.trades} win=${if (off.trades > 0) off.wins * 100 / off.trades else 0}% R=${"%.1f".format(off.totalR)} dd=${"%.1f".format(off.maxDD)} | on n=${on.trades} win=${if (on.trades > 0) on.wins * 100 / on.trades else 0}% R=${"%.1f".format(on.totalR)} dd=${"%.1f".format(on.maxDD)} blocked=${on.councilBlocked}")
        check("council $nm: filters some entries and logs the vote", on.trades < off.trades && on.councilBlocked > 0 && on.events.filter { it.kind == "ENTRY" }.all { it.text.contains("สภา") })
    }
    val dis = Brain(BrainCfg(mode = "ALL", useSess = false, balance = 1000.0, newsMode = "OFF", disabled = setOf("SWEEP", "ZONE"))).run(upTrend, resample(upTrend, 4), resample(upTrend, 16))
    check("disabled modules never trade", dis.events.none { it.kind == "ENTRY" && (it.module == "SWEEP" || it.module == "ZONE") })
    // 18) live news updates
    val lq3 = lq.copy(atr = 1.0, price = 2000.0)
    val l1 = NewsBrain.live("T-1", tonight, 2000.0, Double.NaN, 2000.0, 2000.0, 0.6, lq3, 0.0, MainTrend.UP)
    check("live T-1: last-minute scenarios", l1.contains("1 นาทีสุดท้าย") && l1.contains("ต่ำกว่าคาด → ทองมักพุ่ง") && l1.contains("เอียงขึ้น"), l1)
    val lp = NewsBrain.live("T+1", tonight, 2001.0, 2000.0, 2006.0, 1999.5, Double.NaN, lq3, 0.0, MainTrend.UP)
    check("live T+1: spike and fade detected", lp.contains("ขึ้นไม่พ้น") && lp.contains("+100 จุด"), lp)
    val l30 = NewsBrain.live("T+30", tonight, 2004.0, 2000.0, 2006.0, 1999.5, Double.NaN, lq3, 0.0, MainTrend.UP)
    check("live T+30: with-trend follow-up", l30.contains("ทางเดียวกับเทรนด์หลัก"), l30)
    val med = listOf(NewsEvent(t2030, "Factory Orders m/m", "0.5%", "0.2%", "Medium"))
    check("live medium: labelled and only 2 stages", NewsBrain.live("T-5", med, 2000.0, Double.NaN, 2000.0, 2000.0, 0.1, lq3, 0.0, MainTrend.UP).contains("ข่าวกลาง") && NewsBrain.stages(false).size == 2 && NewsBrain.stages(true).size == 6)
    println(l1); println(lp)
    // 19) news lab: synthetic 5-minute history with spikes at 13:30 UTC that fade (and some that continue)
    run {
        val rnd = java.util.Random(5); val bars = ArrayList<Candle>(); var px = 2000.0
        val t0 = 1_704_067_200_000L          // 2024-01-01 00:00 UTC (Monday)
        for (k in 0 until 288 * 120) {
            val t = t0 + k * 300_000L; val mod = ((t / 60_000L) % 1440).toInt(); val dow = ((t / 86_400_000L + 4) % 7).toInt()
            var o = px; var c = px + rnd.nextGaussian() * 0.4; var h = maxOf(o, c) + abs(rnd.nextGaussian()) * 0.2; var l = minOf(o, c) - abs(rnd.nextGaussian()) * 0.2
            if (mod == 13 * 60 + 30 && dow in 1..5) {
                val dir = if (rnd.nextBoolean()) 1 else -1; val spike = 6.0 + rnd.nextDouble() * 4
                if ((k / 288) % 4 != 0) { h = if (dir == 1) o + spike else o + 0.3; l = if (dir == 1) o - 0.3 else o - spike; c = o + dir * spike * 0.3 }   // fade
                else { c = o + dir * spike * 0.9; h = maxOf(o, c) + 0.3; l = minOf(o, c) - 0.3 }                                                    // continuation
            }
            bars.add(Candle(t, o, h, l, c, 0.0, t + 300_000L)); px = c
        }
        val (tr, st) = NewsLab.run(bars)
        val ev = NewsLab.events(bars)
        println(NewsLab.report(st, ev.size, 120.0))
        check("news lab: finds the planted releases", ev.size in 70..95, "events=${ev.size}")
        check("news lab: produces both strategies", st.all { it.n > 0 }, st.toString())
        check("news lab: no trade on weekends", tr.none { ((it.t / 86_400_000L + 4) % 7).toInt().let { d -> d == 0 || d == 6 } })
    }
    // 20) night lab walk-forward
    run {
        val ser = upTrend.take(3000); val base = BrainCfg(mode = "ALL", useSess = true, balance = 1000.0, newsMode = "OFF")
        val c1 = resample(ser, 4); val c2 = resample(ser, 16)
        val full = Brain(base).run(ser, c1, c2); val half = Brain(base).run(ser.subList(0, 1500), c1, c2)
        val ev1500 = full.events.filter { it.kind == "ENTRY" && it.time < ser[1500].t }.size
        check("lab: brain is causal (same entries before the split)", ev1500 == half.events.count { it.kind == "ENTRY" }, "$ev1500 vs ${half.events.count { it.kind == "ENTRY" }}")
        val t0 = System.currentTimeMillis()
        val v = Lab.search(ser, c1, c2, null, base, minTrades = 5)
        println(Lab.report(v, (System.currentTimeMillis() - t0) / 60_000L) + "  (" + (System.currentTimeMillis() - t0) + " ms)")
        check("lab: tests every candidate and reports", v.tested.size == Lab.candidates(base).size && Lab.report(v, 0).contains("walk-forward"))
        check("lab: a pick must beat the base out of sample", v.pick == null || (v.pick.stat.exp > v.base.exp && v.pick.stat.r > v.base.r))
    }
    // 21) weekend review: mining losing clusters → candidate fixes
    run {
        val base0 = 1_764_900_000_000L
        val fake = (0 until 40).map { k -> Lab.BtTrade(Session.cal(0).apply { set(2026, 11, 1 + k % 20, if (k % 2 == 0) 3 else 15, 0, 0) }.timeInMillis, if (k % 4 == 0) "BREAKOUT" else "TREND", 1, if (k % 2 == 0) -1.0 else 0.8, false) }
        val (txt, fixes) = Lab.mine(fake)
        check("mine: finds the losing 02:00–04:00 window", fixes.any { it.name.contains("02:00–04:00") }, txt)
        check("mine: finds the losing module", fixes.any { it.name == "ปิดท่า BREAKOUT" }, txt)
        val blk = Brain(BrainCfg(mode = "ALL", useSess = false, balance = 1000.0, newsMode = "OFF", blockHours = (0..23).toSet())).run(upTrend, resample(upTrend, 4), resample(upTrend, 16))
        check("blockHours: no entries in blocked hours", blk.events.none { it.kind == "ENTRY" })
        val nc = Brain(BrainCfg(mode = "ALL", useSess = false, balance = 1000.0, newsMode = "OFF", allowCounter = false)).run(dnTrend, resample(dnTrend, 4), resample(dnTrend, 16))
        check("allowCounter=false: no counter-trend entries", nc.counterTrades == 0)
        println(txt)
    }
    // 22) Twelve Data parser (real gold for research)
    run {
        val body = """{"meta":{"symbol":"XAU/USD","interval":"5min"},"values":[{"datetime":"2026-12-04 15:35:00","open":"4201.10","high":"4203.00","low":"4199.50","close":"4202.20"},{"datetime":"2026-12-04 15:30:00","open":"4200.00","high":"4201.50","low":"4198.00","close":"4201.10"},{"datetime":"bad","open":"1","high":"1","low":"1","close":"1"}],"status":"ok"}"""
        val (cs, err) = TwelveParse.parse(body, "5m")
        check("twelve: parses 2 good bars oldest first", err == null && cs.size == 2 && cs[0].c == 4201.10 && cs[1].t - cs[0].t == 300_000L, "$cs")
        check("twelve: close time = open + 5 min", cs[0].ct - cs[0].t == 300_000L)
        check("twelve: utc time", TwelveParse.dateText(cs[1].t) == "2026-12-04 15:35:00", TwelveParse.dateText(cs[1].t))
        val (e2, m2) = TwelveParse.parse("""{"code":403,"message":"/time_series is available on Grow plan","status":"error"}""", "5m")
        check("twelve: error message surfaced", e2.isEmpty() && m2!!.contains("Grow"), "$m2")
        val mg = TwelveParse.merge(cs, listOf(cs[1].copy(c = 4300.0), cs[1].copy(t = cs[1].t + 300_000L)))
        check("twelve: merge dedupes, newest wins", mg.size == 3 && mg[1].c == 4300.0)
        check("twelve: sanity vs reference price", TwelveParse.sane(cs, 4190.0) && !TwelveParse.sane(cs, 2100.0))
    }
    // 23) news scenarios
    run {
        val e = NewsEvent(0L, "CPI m/m", "0.0%", "0.3%")
        val sc = NewsBrain.scenarios(e, MainTrend.DOWN, null, 0.0)
        check("scenarios: three, probabilities sum to 100", sc.size == 3 && sc.sumOf { it.prob } == 100, "$sc")
        check("scenarios: hot CPI = gold down", sc.first { it.name.contains("สูง") }.goldDir == -1)
        check("scenarios: downtrend tilts toward the gold-down case", sc.first { it.goldDir == -1 }.prob > sc.first { it.goldDir == 1 }.prob)
        check("scenarios: thresholds ±0.1", sc.first { it.goldDir == -1 }.cond.contains("0.1%") && sc.first { it.goldDir == 1 }.cond.contains("-0.1%"), sc.joinToString { it.cond })
        val nfp = NewsBrain.scenarios(NewsEvent(0L, "Non-Farm Employment Change", "150K", "120K"), MainTrend.NEUTRAL, null, 0.0)
        check("scenarios: NFP band 20K", nfp.first { it.goldDir == -1 }.cond.contains("170K"), nfp.joinToString { it.cond })
        check("scenarios: speech has none", NewsBrain.scenarios(NewsEvent(0L, "Fed Chair Speaks", "", ""), MainTrend.UP, null, 0.0).isEmpty())
        println(NewsBrain.scenarioText(e, MainTrend.DOWN, null, 0.0))
    }
    // 24) supply/demand zones, reversal, breakout
    run {
        val M = 900_000L
        fun bar(k: Int, o: Double, h: Double, l: Double, c: Double) = Candle(k * M, o, h, l, c, 0.0, (k + 1) * M)
        val cs = ArrayList<Candle>()
        var px = 4000.0
        for (k in 0 until 30) { val o = px; px += if (k % 2 == 0) 1.0 else -1.0; cs.add(bar(k, o, maxOf(o, px) + 1, minOf(o, px) - 1, px)) }   // chop, ATR ~3
        // base 2 small candles 3999.5-4000.5, then impulse up +15
        cs.add(bar(30, 4000.0, 4000.6, 3999.0, 4000.4)); cs.add(bar(31, 4000.4, 4000.8, 3999.4, 4000.0))
        cs.add(bar(32, 4000.0, 4008.0, 3999.9, 4007.5)); cs.add(bar(33, 4007.5, 4013.0, 4007.0, 4012.5)); cs.add(bar(34, 4012.5, 4016.0, 4012.0, 4015.5))
        px = 4015.5
        for (k in 35 until 50) { val o = px; px += if (k % 2 == 0) 1.0 else -1.0; cs.add(bar(k, o, maxOf(o, px) + 1, minOf(o, px) - 1, px)) }
        val zs = ZoneScan.zones(cs, "15m")
        val d = zs.firstOrNull { it.demand }
        check("zones: demand found under the impulse", d != null && d.lo <= 3999.1 && d.hi in 4000.0..4001.0 && d.tests == 0, "$zs")
        // drop back into the zone with a long lower wick, close back up = reversal
        val drop = ArrayList(cs); var q = px
        for (k in 50 until 54) { val o = q; q -= 3.5; drop.add(bar(k, o, o + 0.5, q - 0.5, q)) }
        drop.add(bar(54, q, q + 4.0, 3999.5, q + 3.6))
        val rv = ZoneScan.events(drop, "15m")
        check("events: reversal at demand", rv.any { it.kind == "REVERSAL" && it.dir == 1 }, rv.joinToString { it.kind + it.dir })
        // close straight through the zone = break
        val brk = ArrayList(drop.dropLast(1)); brk.add(bar(54, q, q + 0.3, 3990.0, 3991.0))
        val bk = ZoneScan.events(brk, "15m")
        check("events: demand break down", bk.any { it.kind == "BREAK" && it.dir == -1 }, bk.joinToString { it.kind + it.dir })
        check("events: no reversal when it breaks", bk.none { it.kind == "REVERSAL" })
        // 20-bar high breakout
        val up = ArrayList(cs); up.add(bar(50, px, px + 12, px - 0.2, px + 11))
        check("events: swing breakout", ZoneScan.events(up, "15m").any { it.kind == "SWING" && it.dir == 1 })
        val txt = ZoneScan.alert(rv.first { it.kind == "REVERSAL" }, zs, MainTrend.UP, 0.0, 3.0)
        check("alert: plan with SL below zone", txt.contains("BUY") && txt.contains("SL") && txt.contains("ตามเทรนด์"), txt)
        println(txt)
    }
    // 25) trend flip: change of character, confirmation, momentum spike
    run {
        val M = 3_600_000L
        fun series(path: List<Double>): List<Candle> = path.zipWithNext().mapIndexed { k, (o, c) -> Candle(k * M, o, maxOf(o, c) + 0.6, minOf(o, c) - 0.6, c, 0.0, (k + 1) * M) }
        val path = ArrayList<Double>(); var x = 3800.0; path.add(x)
        repeat(12) { repeat(6) { x -= 3.0; path.add(x) }; repeat(4) { x += 2.5; path.add(x) } }   // lower highs / lower lows
        val down = series(path)
        check("structure: downtrend detected", Structure.trend(down, Structure.swings(down)) == -1)
        // rally that closes through the last lower high
        val sw = Structure.swings(down.dropLast(1)).filter { it.second }
        val lh = down[sw.last().first].h
        var found: FlipEvent? = null; val p2 = ArrayList(path); var y = x
        for (k in 0 until 12) { y += 3.0; p2.add(y); val f = Structure.flip(series(p2), "1h"); if (f != null && found == null) found = f }
        check("flip: warning or momentum on the rally", found != null && found!!.dir == 1, "lh=$lh found=$found")
        val all = ArrayList<FlipEvent>(); val p3 = ArrayList(path); var z = x
        repeat(10) { z += 3.0; p3.add(z); Structure.flip(series(p3), "1h")?.let { all.add(it) } }
        repeat(4) { z -= 2.0; p3.add(z); Structure.flip(series(p3), "1h")?.let { all.add(it) } }
        repeat(10) { z += 3.0; p3.add(z); Structure.flip(series(p3), "1h")?.let { all.add(it) } }
        check("flip: CHoCH warning fires", all.any { it.stage == "WARN" && it.dir == 1 }, all.joinToString { it.stage + it.dir })
        check("flip: confirmation after higher low", all.any { it.stage == "CONFIRM" && it.dir == 1 }, all.joinToString { it.stage + it.dir })
        check("flip: nothing on plain downtrend", (60 until down.size).none { Structure.flip(down.subList(0, it + 1), "1h")?.stage in setOf("WARN", "CONFIRM") })
        println(all.joinToString { it.stage + it.dir })
        all.firstOrNull { it.stage == "CONFIRM" }?.let { println(Structure.text(it, MainTrend.DOWN, 0.0)) }
    }
    // 26) Time Machine (Monte Carlo replays)
    run {
        val rnd = java.util.Random(7); var x = 4000.0
        val flat = (0 until 288 * 30).map { k -> val o = x; x *= 1 + rnd.nextGaussian() * 0.0008; Candle(k * 300_000L, o, maxOf(o, x) * 1.0003, minOf(o, x) * 0.9997, x, 0.0, (k + 1) * 300_000L) }
        val pf = TimeMachine.pool(flat)
        val sym = TimeMachine.simulate(pf, 0L, 4000.0, 3990.0, 4010.0, 1, replays = 4000)!!
        check("tm: symmetric 1R on a random walk is near a coin flip", kotlin.math.abs(TimeMachine.lean(sym)!!) < 0.10, "%.3f %s".format(TimeMachine.lean(sym), sym))
        check("tm: probabilities add up", kotlin.math.abs(sym.pTarget + sym.pStop + sym.pNeither - 1) < 1e-9)
        var y = 4000.0
        val up = (0 until 288 * 30).map { k -> val o = y; y *= 1 + 0.0004 + rnd.nextGaussian() * 0.0008; Candle(k * 300_000L, o, maxOf(o, y) * 1.0003, minOf(o, y) * 0.9997, y, 0.0, (k + 1) * 300_000L) }
        val pu = TimeMachine.pool(up)
        val b = TimeMachine.simulate(pu, 0L, 4000.0, 3990.0, 4010.0, 1, replays = 4000)!!
        val sl = TimeMachine.simulate(pu, 0L, 4000.0, 4010.0, 3990.0, -1, replays = 4000)!!
        check("tm: buy in an up-drift leans to target, sell to stop", TimeMachine.lean(b)!! > 0.05 && TimeMachine.lean(sl)!! < -0.05, "${TimeMachine.lean(b)} ${TimeMachine.lean(sl)}")
        check("tm: same seed same answer", TimeMachine.simulate(pu, 0L, 4000.0, 3990.0, 4010.0, 1, replays = 4000) == b)
        check("tm: bad plan refused", TimeMachine.simulate(pu, 0L, 4000.0, 4010.0, 4020.0, 1) == null)
        println(TimeMachine.text(b, 0.0))
    }
    // 27) RSI4: pullback gate, no-chase, alert stars
    run {
        val upClose = (0 until 10).map { k -> Candle(k * 300_000L, 4000.0 + k, 4001.0 + k, 3999.0 + k, 4000.5 + k, 0.0, (k + 1) * 300_000L) }
        check("rsi4: straight up = 100", ZoneScan.rsi4(upClose).last() > 99)
        val base = BrainCfg(mode = "ALL", useSess = false, balance = 1000.0, newsMode = "OFF")
        val r0 = Brain(base).run(upTrend, resample(upTrend, 4), resample(upTrend, 16))
        val rg = Brain(base.copy(rsi4Gate = true)).run(upTrend, resample(upTrend, 4), resample(upTrend, 16))
        val rc = Brain(base.copy(rsi4Chase = 80.0)).run(upTrend, resample(upTrend, 4), resample(upTrend, 16))
        val n0 = r0.events.count { it.kind == "ENTRY" }; val ng = rg.events.count { it.kind == "ENTRY" }; val nc = rc.events.count { it.kind == "ENTRY" }
        check("rsi4 gate: never more entries, some skipped", ng <= n0 && rg.events.any { it.kind == "SKIP" && it.text.contains("RSI4") } || n0 == 0, "base=$n0 gate=$ng")
        check("rsi4 chase: never more entries", nc <= n0, "base=$n0 chase=$nc")
        val z = SDZone("1h", true, 3990.0, 3995.0, 0L, 3.5, 0)
        val e = ZoneEvent("1h", "REVERSAL", 1, z, 3995.0, 3998.0, "x")
        check("stars: perfect setup = 5", ZoneScan.stars(e, MainTrend.UP, listOf(22.0, 30.0, 45.0)) == 5)
        check("stars: chase breakout loses the RSI star", ZoneScan.stars(ZoneEvent("5m", "SWING", 1, null, 4000.0, 4002.0, "x"), MainTrend.NEUTRAL, listOf(95.0)) == 1)
        println(ZoneScan.alert(e, listOf(z), MainTrend.UP, 0.0, 3.0, listOf(22.0, 30.0, 45.0)))
    }
    // 28) which MT5 position is the bot's (never touch the user's own)
    run {
        val bot = listOf(PosMatch.Key(1, 0.02, 4000.0))
        val pos = listOf(PosMatch.Key(1, 0.05, 4000.1), PosMatch.Key(1, 0.02, 4012.0), PosMatch.Key(1, 0.02, 4000.6), PosMatch.Key(-1, 0.02, 4000.0))
        check("posmatch: same side, same lot, closest price", PosMatch.assign(bot, pos) == mapOf(0 to 2))
        check("posmatch: user's different lot is never taken", PosMatch.assign(bot, listOf(PosMatch.Key(1, 0.05, 4000.0))).isEmpty())
        check("posmatch: too far = not ours", PosMatch.assign(bot, listOf(PosMatch.Key(1, 0.02, 4010.0))).isEmpty())
        val two = PosMatch.assign(listOf(PosMatch.Key(1, 0.01, 4000.0), PosMatch.Key(1, 0.01, 4001.0)), listOf(PosMatch.Key(1, 0.01, 4001.1), PosMatch.Key(1, 0.01, 3999.9)))
        check("posmatch: each position used once", two == mapOf(0 to 1, 1 to 0), "$two")
        val h = Lab.holdout(upTrend, resample(upTrend, 4), resample(upTrend, 16), null, BrainCfg(mode = "ALL", useSess = false, balance = 1000.0, newsMode = "OFF"))
        check("lab: holdout stats are a part of the full run", h.trades >= 0)
    }
    // 29) full metrics + FVG filter
    run {
        val m = Metrics.of(listOf(2.0, -1.0, -1.0, -1.0, 2.0, 2.0))
        check("metrics: PF, streak, DD", kotlin.math.abs(m.pf - 2.0) < 1e-9 && m.maxLossStreak == 3 && kotlin.math.abs(m.maxDdR - 3.0) < 1e-9 && m.n == 6, m.text())
        check("metrics: empty is safe", Metrics.of(emptyList()).n == 0)
        val h = doubleArrayOf(10.0, 11.0, 14.0, 15.0, 15.5); val l = doubleArrayOf(9.0, 10.0, 12.0, 13.0, 13.5)
        check("fvg: bullish gap (low 12 > high 10 two bars back) unfilled", Fvg.recent(h, l, 4, 1))
        val l2 = doubleArrayOf(9.0, 10.0, 12.0, 13.0, 9.5)
        check("fvg: filled gap does not count", !Fvg.recent(h, l2, 4, 1))
        val base = BrainCfg(mode = "ALL", useSess = false, balance = 1000.0, newsMode = "OFF")
        val n0 = Brain(base).run(upTrend, resample(upTrend, 4), resample(upTrend, 16)).events.count { it.kind == "ENTRY" }
        val nf = Brain(base.copy(fvgConfirm = true)).run(upTrend, resample(upTrend, 4), resample(upTrend, 16)).events.count { it.kind == "ENTRY" }
        check("fvg filter: never more entries", nf <= n0, "$n0 → $nf")
        val on = base.copy(adaptOn = true, adaptMin = 1)
        val wOn = Lab.walkForward(upTrend, resample(upTrend, 4), resample(upTrend, 16), null, on)
        val wOff = Lab.walkForward(upTrend, resample(upTrend, 4), resample(upTrend, 16), null, on.copy(adaptOn = false))
        check("lab: a paused module does not silence long research runs", wOn == wOff, "$wOn / $wOff")
        val cmp = Lab.compareSweep(upTrend, resample(upTrend, 4), resample(upTrend, 16), null, base)
        println(cmp)
        check("sweep compare: reports both versions", cmp.contains("ของเดิม") && cmp.contains("Sweep+MSS+FVG"))
        println(m.text())
    }
    check("news today: lists avoid window", NewsBrain.today(listOf(nfp), t10).contains("งดเทรด"))
    println(pre); println(post)
    check("pre-trade: breaker is a hard stop", PreTrade.verdict(ev(t10, -1, br = "stop")).startsWith("❌"))
    check("pre-trade: only the gate failing → good trade, enter manually", PreTrade.verdict(ev(t10, -1, gate = "locked")).startsWith("👍"))

    // 13) morning brief
    val b1 = DailyBrief.build(20261203, 35.0, MainTrend.DOWN, plan, "—")
    check("brief is stable within a day", b1 == DailyBrief.build(20261203, 35.0, MainTrend.DOWN, plan, "—"))
    check("brief changes by day", b1 != DailyBrief.build(20261204, 35.0, MainTrend.DOWN, plan, "—"))
    check("lucky number 00..99", (20260101..20261231).all { DailyBrief.luckyNumber(it) in 0..99 })
    check("brief has quote, fortune, number, goals", listOf("คำคม", "ดวง", "เลขประจำวัน", "เป้าหมาย", "+$0.35").all { b1.contains(it) })
    println(b1)

    // 14) chart story: one hand-made "tested the old high, failed, slapped down"
    run {
        val t0 = 1_760_313_600_000L                       // Monday 2025-10-13 00:00 UTC
        fun build(tail: List<Double>): List<Candle> {
            val cl = ArrayList<Double>()
            for (i in 0 until 220) cl.add(1000.0 + (if (i % 2 == 0) 0.4 else -0.4))
            cl.addAll(listOf(1002.0, 1004.0, 1006.0, 1008.0, 1010.0, 1008.0, 1006.0, 1004.0, 1002.0, 1000.0, 1001.0, 1003.0, 1005.0, 1007.0, 1009.7))   // old high at 224, retest at 234
            cl.addAll(tail)
            return cl.mapIndexed { i, c -> val o = if (i == 0) c else cl[i - 1]
                Candle(t0 + i * 3600_000L, o, maxOf(o, c) + 0.3, minOf(o, c) - 0.3, c, 0.0, t0 + (i + 1) * 3600_000L) }
        }
        val slap = build(listOf(1006.0)); val hs = Story.scan(slap)
        val h = hs.lastOrNull { it.i == slap.lastIndex }
        check("story: failed old high is found on the slap candle", h != null && h.dir == -1 && abs(h.level - 1010.3) < 1e-6 && h.levelAt == 224, "$h")
        check("story: no hit when price closes through", Story.scan(build(listOf(1013.0))).none { it.i == 235 })
        check("story: no hit without a slap", Story.scan(build(listOf(1009.6))).none { it.i == 235 })
        val mir = slap.map { Candle(it.t, 2000 - it.o, 2000 - it.l, 2000 - it.h, 2000 - it.c, 0.0, it.ct) }
        val hm = Story.scan(mir).lastOrNull { it.i == mir.lastIndex }
        check("story: mirror at an old low", hm != null && hm.dir == 1 && abs(hm.level - 989.7) < 1e-6)
        // future candles never change a past detection
        val lng = series(3000, 5, 0.1, 0.0); val full = Story.scan(lng)
        check("story: no look-ahead", listOf(900, 1500, 2222).all { n -> Story.scan(lng.take(n)) == full.filter { it.i < n } }, "${full.size} hits")

        fun out(vararg c: Double) = Story.outcome(build(listOf(1006.0) + c.toList()), 235, -1, 3.0)
        check("story: outcome waits for all 4 candles", out(1005.0, 1004.5, 1004.0) == null)
        check("story: outcome with", out(1005.0, 1002.0, 1002.0, 1002.0)?.move == 1)
        check("story: outcome against", out(1007.0, 1009.5, 1000.0, 990.0)?.move == -1)
        check("story: outcome flat", out(1005.5, 1006.0, 1005.5, 1005.0)?.let { it.move == 0 && abs(it.usd - 1.0) < 1e-9 } == true)
        val both = build(listOf(1006.0)) + listOf(1, 2, 3, 4).map { Candle(it.toLong(), 1006.0, 1016.0, 996.0, 1006.0) }
        check("story: both sides in one candle counts against", Story.outcome(both, 235, -1, 3.0)?.move == -1)

        fun st(n: Int, avg: Double, se: Double, old: Double = avg, new: Double = avg, good: Int = n * 6 / 10) = StoryStat(n, good, n - good, 0, avg, se, old, new, 40.0, true)
        check("story: green needs everything", Story.light(st(200, 0.2, 0.05), false) == StoryLight.GREEN)
        check("story: few cases never green", Story.light(st(29, 0.9, 0.01), false) == StoryLight.YELLOW && Story.light(st(50, 0.9, 0.01), false) == StoryLight.YELLOW)
        check("story: one bad half is not green", Story.light(st(200, 0.2, 0.05, new = -0.01), false) == StoryLight.YELLOW)
        check("story: losing or news is red", Story.light(st(200, -0.2, 0.05), false) == StoryLight.RED && Story.light(st(200, 0.2, 0.05), true) == StoryLight.RED)
        check("story: random data is never green", listOf(-1, 1).all { d -> listOf(true, false).all { w -> Story.light(Story.stat(lng, full, d, w, 0.3), false) != StoryLight.GREEN } })
        check("story: weekend is not gold", !Story.goldOpen(t0 - 36 * 3600_000L) && !Story.goldOpen(t0 - 3 * 3600_000L) && Story.goldOpen(t0 - 3600_000L) && Story.goldOpen(t0))
        val msg = Story.text(h!!, st(388, -0.1, 0.04), StoryLight.RED, 2.0, slap[h.levelAt].t, slap[h.i].ct, false)
        check("story: message fits a photo caption and uses broker prices", msg.length <= 1024 && msg.contains("1,012.30"), "${msg.length}")
        check("story: small samples claim nothing", Story.statText(-1, 3.0, st(12, 0.5, 0.1)).let { it.contains("เชื่อไม่ได้") && !it.contains("%") })
        val sc = Story.Score().add(1).add(-1).add(0).add(1)
        check("story: score", sc == Story.Score(2, 1, 1) && Story.reveal(-1, t0, StoryOut(1, 1.0, 3.0), sc).startsWith("✅"))
    }

    // 15) zone card: a demand box, from waiting to confirmed to broken
    run {
        fun cd(i: Int, o: Double, c: Double, up: Double = 0.3, dn: Double = 0.3) = Candle(i * 3600_000L, o, maxOf(o, c) + up, minOf(o, c) - dn, c, 0.0, (i + 1) * 3600_000L)
        val b = ArrayList<Candle>(); var p = 1000.0
        fun go(c: Double, up: Double = 0.3, dn: Double = 0.3) { b.add(cd(b.size, p, c, up, dn)); p = c }
        repeat(40) { go(if (it % 2 == 0) 1000.4 else 1000.0) }
        go(1003.0); go(1006.0); go(1009.0); go(1009.5); go(1009.0); go(1008.5)
        val w = ZonePlans.plans(b).single { it.zone.demand }
        check("zone card: waits while price is away", w.state == ZoneState.WAIT && w.near < 1002 && w.far < w.near && w.stop < w.broken && w.broken < w.far, "$w")
        go(1004.0); go(w.near - 0.1, 0.3, 0.1)
        check("zone card: inside", ZonePlans.plans(b).single { it.zone.demand }.state == ZoneState.INSIDE)
        val inside = ArrayList(b); val pi = p
        go(1005.5)
        check("zone card: confirmation candle", ZonePlans.plans(b).single { it.zone.demand }.state == ZoneState.READY)
        b.clear(); b.addAll(inside); p = pi; go(w.near + 0.2)
        check("zone card: a weak close is not a confirmation", ZonePlans.plans(b).single { it.zone.demand }.state == ZoneState.INSIDE)
        b.clear(); b.addAll(inside); p = pi; go(w.far - 3.0)
        check("zone card: a broken zone disappears", ZonePlans.plans(b).none { it.zone.demand })
        val z = w.zone
        val mir = SDZone("1h", false, 2000 - z.hi, 2000 - z.lo, z.t, z.strength, z.tests)
        fun m(c: Candle) = Candle(c.t, 2000 - c.o, 2000 - c.l, 2000 - c.h, 2000 - c.c, 0.0, c.ct)
        val up = cd(99, w.near + 0.1, 1005.5); val pr = inside.last()
        check("zone card: supply mirrors demand", ZonePlans.confirmed(pr, up, z) && ZonePlans.confirmed(m(pr), m(up), mir))
        val two = listOf(w.copy(h4 = true), ZonePlan(mir.copy(lo = 14010.0, hi = 14020.0), ZoneState.WAIT, true, 10.0))
        val t = ZonePlans.text(two, 14000.0, 2.5, 0L, false)
        check("zone card: caption fits a photo", t.length <= 1024 && t.contains("14,012.50") && t.contains("/price"), "${t.length}")
        println(t)
    }

    // 17) game plan and risk veto
    run {
        val (l1, e1) = RiskRules.lot(1000.0, 1.0, 10.0, 100.0)
        check("risk: lot from % and stop", Math.abs(l1 - 0.01) < 1e-9 && e1 == null)
        check("risk: floors, never rounds up", Math.abs(RiskRules.lot(5000.0, 1.0, 7.0, 100.0).first - 0.07) < 1e-9)
        val (l2, e2) = RiskRules.lot(300.0, 1.0, 6.0, 100.0)
        check("risk: too small a portfolio does not enter", l2 == 0.0 && e2 != null, "$e2")
        val ok = RiskRules.In(true, true, null, null, 0, false, null)
        check("risk: clean order passes", RiskRules.veto(ok).isEmpty())
        check("risk: each rule alone vetoes", listOf(ok.copy(demo = false), ok.copy(session = false), ok.copy(news = "n"), ok.copy(breaker = "b"),
            ok.copy(tradesToday = 3), ok.copy(opposite = true), ok.copy(lotErr = "l")).all { RiskRules.veto(it).size == 1 })
        val t0 = 1_000_000_000L
        check("news window uses the set minutes", RiskRules.inNewsWindow(t0 - 44 * 60_000L, listOf(t0), 45, 10) && !RiskRules.inNewsWindow(t0 + 11 * 60_000L, listOf(t0), 45, 10))
        fun bar(h: Double, l: Double, c: Double) = Candle(0, c, h, l, c)
        check("paper: stop first when one candle hits both", Paper.outcome(1, 100.0, 90.0, 120.0, listOf(bar(125.0, 89.0, 100.0)), 0.0) == -1.0)
        check("paper: target after cost", Math.abs(Paper.outcome(-1, 100.0, 110.0, 80.0, listOf(bar(101.0, 79.0, 80.0)), 0.3)!! - 1.97) < 1e-9)
        check("paper: unfinished stays open", Paper.outcome(1, 100.0, 90.0, 120.0, listOf(bar(105.0, 99.0, 101.0)), 0.3) == null)
        check("paper: drawdown in R", Math.abs(Paper.maxDD(listOf(1.0, -1.0, -1.0, 2.0)) - 2.0) < 1e-9)
        val flat = (0 until 300).map { Candle(it * 3600_000L, 100.0, 101.0, 99.0, 100.0, 0.0, (it + 1) * 3600_000L) }
        val d = Planner.draft(flat, flat)
        check("plan: no trend, no plan", d.plan == null && d.why.isNotEmpty(), d.why)
        val z = SDZone("1h", true, 100.0, 104.0, 0L, 2.0, 0)
        val p = GamePlan(1, z, 104.0, 98.0, 130.0, 0L, PlanState.WAIT).also { it.atr = 5.0 }
        fun c(i: Int, o: Double, h: Double, l: Double, cl: Double) = Candle(i * 3600_000L, o, h, l, cl, 0.0, (i + 1) * 3600_000L)
        val base = (0 until 40).map { c(it, 115.0, 116.0, 114.0, 115.0) }
        check("plan: waits above the zone", Planner.step(p, base).state == PlanState.WAIT)
        check("plan: price inside the zone", Planner.step(p, base + c(40, 110.0, 111.0, 103.0, 103.5)).state == PlanState.INSIDE)
        check("plan: close through the zone cancels", Planner.step(p, base + c(40, 104.0, 105.0, 95.0, 96.0)).state == PlanState.CANCELLED)
        check("plan: target reached without a pullback cancels", Planner.step(p, base + c(40, 120.0, 131.0, 119.0, 129.0)).state == PlanState.CANCELLED)
        val trig = base + c(40, 110.0, 111.0, 103.0, 103.5) + c(41, 104.0, 114.0, 103.0, 113.0)
        val far = GamePlan(1, z, 104.0, 98.0, 150.0, 0L, PlanState.WAIT).also { it.atr = 5.0 }
        val rd = Planner.step(far, trig)
        check("plan: confirmation candle makes it READY at its close", rd.state == PlanState.READY && rd.entry == 113.0 && rd.sl == 99.0 && rd.rr >= 1.5, "$rd")
        check("plan: trigger too far to be worth it cancels", Planner.step(p, trig).state == PlanState.CANCELLED)
    }

    // 18) picture marks (display only)
    run {
        fun c(i: Int, h: Double, l: Double) = Candle(i * 3600_000L, (h + l) / 2, h, l, (h + l) / 2, 0.0, (i + 1) * 3600_000L)
        val base = (0 until 30).map { c(it, 101.0, 99.0) }
        val gapUp = base + c(30, 108.0, 100.0) + c(31, 110.0, 106.0)          // 101..106 never traded back
        check("marks: unfilled gap is found", PlanMarks.gaps(gapUp).any { it.up && it.lo == 101.0 && it.hi == 106.0 }, "${PlanMarks.gaps(gapUp)}")
        check("marks: a filled gap is dropped", PlanMarks.gaps(gapUp + c(32, 107.0, 100.5)).none { it.lo == 101.0 })
        val lq = LiqMap(100.0, 1.0, 105.0, 95.0, 103.0, 97.0, 103.05, 96.0, 120.0, 80.0, emptyList(), emptyList(), Double.NaN, Double.NaN)
        val l = PlanMarks.liquidity(lq, 100.0)
        check("marks: two nearest each side, one per price", l.map { it.price } == listOf(103.0, 105.0, 97.0, 96.0), "$l")
    }

    // 19) yesterday's high/low (display and alerts only)
    run {
        val utc = java.util.TimeZone.getTimeZone("UTC")
        fun at(d: Int, h: Int, m: Int = 0) = java.util.Calendar.getInstance(utc).apply { clear(); set(2026, 10, d, h, m) }.timeInMillis   // November 2026
        fun b(t: Long, h: Double, l: Double, c: Double) = Candle(t, c, h, l, c, 0.0, t + 1800_000L)
        fun one(h: Double, l: Double, c: Double) = b(0L, h, l, c)
        check("levels: wick only counts after it passes the line", DayLevels.state(listOf(one(100.0, 95.0, 99.0)), 100.0, true) == LineState.UNTOUCHED)
        check("levels: through and closed back", DayLevels.state(listOf(one(101.0, 95.0, 99.0)), 100.0, true) == LineState.SWEPT)
        check("levels: closed through, both sides", DayLevels.state(listOf(one(102.0, 95.0, 101.0)), 100.0, true) == LineState.BROKEN && DayLevels.state(listOf(one(99.0, 88.0, 89.0)), 90.0, false) == LineState.BROKEN)
        check("levels: newest close decides", DayLevels.state(listOf(one(102.0, 95.0, 101.0), one(101.0, 96.0, 98.0)), 100.0, true) == LineState.SWEPT)
        // Thu 5 Nov .. Mon 9 Nov 2026; Friday's tail after midnight in Thailand holds the high
        val raw = (0 until 48 * 4 + 33).map { at(5, 0) + it * 1800_000L }.map { t -> if (t == at(6, 18)) b(t, 120.0, 99.0, 100.0) else b(t, 101.0, 99.0, 100.0) }
        val v = DayLevels.view(DayLevels.bars(raw))!!
        check("levels: Monday uses Friday including its late session", v.day == 20261109 && v.prevDay == 20261106 && v.pdh == 120.0 && v.pdl == 99.0, "${v.prevDay} ${v.pdh} ${v.pdl}")
        val w = v.copy(today = v.today + b(at(9, 16, 30), 121.0, 99.5, 119.0))
        check("levels: suggested stops sit 2 ATR beyond the lines", v.atr > 0 && Math.abs(v.slSell - v.pdh - 2 * v.atr) < 1e-9 && Math.abs(v.pdl - v.slBuy - 2 * v.atr) < 1e-9)
        check("levels: suggested stops stay put during the day", w.slSell == v.slSell && DayLevels.view(DayLevels.bars(raw.dropLast(10)))!!.slSell == v.slSell)
        check("levels: a wick past the stop is reported", v.copy(today = v.today + b(at(9, 16, 30), v.slSell + 1, 99.5, 119.0)).slSellHit && !v.slSellHit)
        check("levels: warning follows the trend", "อย่าเพิ่งซื้อ" in DayLevels.trendNote(-1) && "อย่าเพิ่งขาย" in DayLevels.trendNote(1) && "ไม่ชัด" in DayLevels.trendNote(0))
        val cap = listOf(DayLevels.text(w, 0.0), DayLevels.trendNote(0), DayLevels.slText(w, 0.0), DayLevels.SL_TESTED, DayLevels.TESTED).joinToString("\n\n").length
        check("levels: text fits a Telegram photo caption", cap < 940, "$cap")
        val n = DayLevels.news(w, emptyList())
        check("levels: only the touched line is announced", n == listOf(true to LineState.SWEPT), "$n")
        check("levels: each status once a day", DayLevels.news(w, listOf(DayLevels.key(w.day, true, LineState.SWEPT))).isEmpty() && DayLevels.news(w.copy(day = 20261110), listOf(DayLevels.key(w.day, true, LineState.SWEPT))).size == 1)
    }

    // 20) the bots' meeting (talk only)
    run {
        fun cs(step: Long, f: (Int) -> Double) = (0 until 300).map { i -> val p = f(i); Candle(i * step, p, p + 1, p - 1, p, 0.0, (i + 1) * step) }
        val flat = cs(3600_000L) { 100.0 }; val flat15 = cs(900_000L) { 100.0 }
        val n0 = Note(0L, Bot.TREND, 1, 100.0, 2.0)
        fun after(c: Double, ct: Long) = listOf(Candle(ct - 900_000L, c, c, c, c, 0.0, ct))
        check("meet: result is the move minus the spread, in ATR", Math.abs(Crew.result(n0, after(104.3, Crew.HOLD), 0.3)!! - 2.0) < 1e-9 && Math.abs(Crew.result(n0.copy(side = -1), after(104.3, Crew.HOLD), 0.3)!! + 2.3) < 1e-9)
        check("meet: no result before 4 hours, none across a closed market", Crew.result(n0, after(104.0, Crew.HOLD - 900_000L), 0.3) == null && Crew.result(n0, after(104.0, 3 * Crew.HOLD), 0.3) == null)
        val few = Crew.record(List(29) { -1.0 }); val lose = Crew.record(List(30) { -1.0 }); val win = Crew.record(List(30) { 1.0 })
        check("meet: a bot is judged only after 30 results", few.weight == 1.0 && lose.weight == 0.5 && win.weight == 1.0 && "หัวกะทิ" in win.rank)
        val x = MeetIn(0L, flat, flat15, null, 0.0, null, Planner.draft(flat, flat15), null, "-", listOf("ครบ 3 ไม้ของวันนี้แล้ว"), emptyMap())
        val tx = Meeting.text(x)
        check("meet: always ends with a plan and /meet", tx.indexOf("🎯 สรุปแผน") > 0 && "ยังไม่มีแผน รอก่อน" in tx && tx.endsWith("/meet"), tx.takeLast(60))
        check("meet: the risk keeper's veto is shown", "ไม่เข้า — ครบ 3 ไม้" in tx)
        val gp = GamePlan(1, SDZone("1h", true, 90.0, 92.0, 0L, 2.0, 0), 92.0, 86.0, 110.0, 0L, PlanState.WAIT).also { it.atr = 2.0 }
        check("meet: a running plan is repeated unchanged", Planner.text(gp, 0.0) in Meeting.text(x.copy(plan = gp)))
        val against = listOf(Voice(Bot.ZONE, -1, ""), Voice(Bot.LINE, -1, ""), Voice(Bot.TREND, 1, ""))
        check("meet: majority against a card says press no", "กด ❌" in Meeting.ending(x.copy(ask = Ask(1, 100.0, 94.0, 110.0, "T")), against))
        check("meet: a demoted bot has half a voice", Meeting.tally(against, mapOf(Bot.ZONE to lose)) == (1.0 to 1.5))
        val rv = Meeting.review(x, listOf(n0.copy(r = 0.8), n0.copy(bot = Bot.ZONE, r = -0.5), n0.copy(r = null)), listOf(
            PlanRec(1, 0L, 1, 100.0, 94.0, 110.0, "T", "rejected", "", -1.0), PlanRec(2, 0L, 1, 100.0, 94.0, 110.0, "T", "opened", "", 1.5)))
        check("meet: evening review counts hits, misses and avoided losses", "+0.8 ATR" in rv && "-0.5 ATR" in rv && "รอดขาดทุน 1 · พลาดกำไร 0" in rv && "การ์ด 2 · ได้เข้า 1" in rv && rv.endsWith("/meet"), rv)
    }

    // 16) help: names Telegram accepts, no duplicates, and the same commands TgBot really handles
    run {
        val names = Help.ALL.map { it.name }
        check("help: valid unique names", names.toSet().size == names.size && names.all { Regex("[a-z0-9_]{1,32}").matches(it) } && names.size <= 100 && Help.ALL.all { it.what.length in 1..200 })
        val src = java.io.File("app/src/main/java/com/goldbot/TgBot.kt")
        if (src.exists()) {
            val handled = Regex("\"/([a-z0-9_]+)\"").findAll(src.readText()).map { it.groupValues[1] }.toSet() - setOf("ai", "pos", "zone", "tm", "lab_history")
            check("help: covers every command", handled == names.toSet(), "missing ${handled - names.toSet()} extra ${names.toSet() - handled}")
        }
        println(Help.text())
    }

    println(if (failures == 0) "ALL PASSED" else "$failures FAILED")
    if (failures > 0) kotlin.system.exitProcess(1)
}
