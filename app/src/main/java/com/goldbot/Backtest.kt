package com.goldbot

import android.content.Context

/** Runs the brain over a long history, then again with doubled costs (stress test), and gives a verdict. */
object Backtest {
    private fun ms(tf: String): Long = when (tf) {
        "1m" -> 60_000L; "5m" -> 300_000L; "15m" -> 900_000L; "30m" -> 1_800_000L
        "1h" -> 3_600_000L; "4h" -> 14_400_000L; else -> 86_400_000L
    }

    fun run(ctx: Context, bars: Int, progress: (String) -> Unit): String {
        val st = Store(ctx)
        val tf = st.interval
        val (h1, h2) = Market.higher(tf)
        progress("กำลังโหลดราคาย้อนหลัง $bars แท่ง ($tf)…")
        val d = RealGold.load(ctx, tf, bars); val cs = d.cs; val c1 = d.c1; val c2 = d.c2; val eur = d.eur
        if (cs.size < 600) return "ข้อมูลไม่พอ (${cs.size} แท่ง)"
        val span = cs.last().t - cs.first().t
        progress("กำลังจำลองการเทรด…")
        val base = st.cfg().copy(news = emptyList(), compound = false, disabled = emptySet(), adaptOn = false)   // judge every module over the whole history
        val r = Brain(base).run(cs, c1, c2, eur)
        progress("Stress test (ค่าใช้จ่าย ×2)…")
        val r2 = Brain(base.copy(cost = base.cost * 2)).run(cs, c1, c2, eur)

        val days = span / 86_400_000.0
        fun block(title: String, b: BrainResult): String {
            val wr = if (b.trades > 0) b.wins * 100.0 / b.trades else 0.0
            val pf = if (b.grossLossR > 0) b.grossWinR / b.grossLossR else 0.0
            val exp = if (b.trades > 0) b.totalR / b.trades else 0.0
            return "$title\n%d ไม้ · Win %.0f%% · Profit factor %.2f · เฉลี่ย %+.2fR/ไม้ · รวม %+.1fR · DD สูงสุด %.1f%%"
                .format(b.trades, wr, pf, exp, b.totalR, b.maxDD)
        }
        val sb = StringBuilder()
        sb.append("ช่วงเวลา %.0f วัน · %d แท่ง %s · ข้อมูล: %s\n\n".format(days, cs.size, tf, d.source))
        sb.append(block("ปกติ:", r)).append("\n\n")
        sb.append(block("Stress (ค่าใช้จ่าย ×2):", r2)).append("\n\nแยกท่า:")
        for (m in r.mods) if (m.n > 0)
            sb.append("\n%-9s %3d ไม้ · Win %.0f%% · %+.1fR".format(m.name, m.n, m.win * 100.0 / m.n, m.r))
        sb.append("\n\n📐 ตัวชี้วัดครบชุด (ปกติ):\n").append(Metrics.of(Lab.trades(r).map { it.r }).text())
        sb.append("\n\nQuant/ML: ความแม่นยำนอกตัวอย่าง %.0f%% จาก %d ครั้ง".format(r.quant?.mlAccuracy?.times(100) ?: 0.0, r.quant?.mlTested ?: 0))

        val exp2 = if (r2.trades > 0) r2.totalR / r2.trades else 0.0
        val verdict = when {
            r.trades < 30 -> "⚠️ ไม้ยังน้อยเกินไป (<30) สรุปไม่ได้ — เพิ่มจำนวนแท่ง หรือรอข้อมูลเดินหน้า"
            exp2 <= 0 -> "❌ ยังไม่ผ่าน: พอคิดค่าใช้จ่าย ×2 แล้วขาดทุน — ยังไม่ควรใช้เงินจริง"
            r.maxDD > 15 -> "⚠️ กำไรแต่ DD เกิน 15% — ลดความเสี่ยงก่อนใช้จริง"
            else -> "✅ ผ่านเกณฑ์ย้อนหลัง — ขั้นต่อไปคือทดสอบเดินหน้า (Demo) ให้ครบ 40 ไม้"
        }
        sb.append("\n\n").append(verdict)
        // self-pruning: modules that lose under doubled costs are switched off until a later test clears them
        val off = Prune.decide(r2.mods.map { Prune.Mod(it.name, it.n, it.r) })
        val before = st.disabled
        st.disabled = off
        sb.append("\n\n✂️ ท่าที่ปิดอัตโนมัติ (ขาดทุนใน stress test ≥15 ไม้): " + (if (off.isEmpty()) "ไม่มี" else off.joinToString()))
        (before - off).takeIf { it.isNotEmpty() }?.let { sb.append("\n♻️ เปิดกลับมา: " + it.joinToString()) }
        sb.append("\n\n(ผลย้อนหลังไม่รับประกันอนาคต ราคา PAXG อาจต่างจากโบรกเล็กน้อย)")
        st.backtest = sb.toString()
        return sb.toString()
    }
}
