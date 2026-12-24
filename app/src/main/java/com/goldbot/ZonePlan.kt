package com.goldbot

import kotlin.math.abs

/** What the last closed H1 candle says about a zone. */
enum class ZoneState(val icon: String, val th: String) {
    WAIT("⏳", "ราคายังมาไม่ถึงกรอบ"), INSIDE("👀", "ราคาอยู่ในกรอบ — รอแท่งยืนยัน"), READY("✅", "แท่งยืนยันมาแล้ว")
}

data class ZonePlan(val zone: SDZone, val state: ZoneState, val h4: Boolean, val atr: Double) {
    val dir get() = if (zone.demand) 1 else -1
    /** edge that price meets first / edge that must hold */
    val near get() = if (zone.demand) zone.hi else zone.lo
    val far get() = if (zone.demand) zone.lo else zone.hi
    val broken get() = far - dir * 0.1 * atr          // same kill line as ZoneScan.zones
    val stop get() = far - dir * 0.2 * atr
}

/**
 * Pure logic for the zone card: the nearest living H1 demand and supply, and the condition that has to be met first.
 *
 * The rule comes from a test on 10 years of real H1 gold (2012-05 … 2022-03, spread included, stop behind the zone, 24 h):
 *  entering as soon as price touches the zone lost in the older 60 % AND the newer 40 % of the data (−0.14R / −0.15R at 1R,
 *  3,661 touches); waiting for the confirmation candle below came out near zero (+0.01R / −0.05R, 1,380 cases).
 *  Fresh zones, strong impulses and H4 overlap did NOT improve the result in both halves, so they are shown, never required.
 */
object ZonePlans {
    const val TESTED = "ทดสอบราคาทองจริงปี 2012–2022: แตะกรอบแล้วเข้าเลย ขาดทุนเฉลี่ย 0.14R ต่อไม้ · รอแท่งยืนยัน เกือบเสมอตัว (ช่วยลดเสีย แต่ยังไม่ใช่กำไร)"
    private const val REACH = 12.0                    // zones further than 12 ATR are not today's business

    /** Confirmation: price was in the zone on this or the previous candle, and this candle closes back out, beyond the previous candle. */
    fun confirmed(p: Candle, b: Candle, z: SDZone): Boolean =
        if (z.demand) minOf(b.l, p.l) <= z.hi && b.c > z.hi && b.c > b.o && b.c > p.h
        else maxOf(b.h, p.h) >= z.lo && b.c < z.lo && b.c < b.o && b.c < p.l

    fun plans(cs: List<Candle>, h4: List<SDZone> = emptyList()): List<ZonePlan> {
        if (cs.size < 40) return emptyList()
        val a = ZoneScan.atr(cs); val b = cs.last(); val p = cs[cs.size - 2]
        fun plan(z: SDZone): ZonePlan {
            val st = when { confirmed(p, b, z) -> ZoneState.READY; b.l <= z.hi && b.h >= z.lo -> ZoneState.INSIDE; else -> ZoneState.WAIT }
            return ZonePlan(z, st, h4.any { it.demand == z.demand && it.lo <= z.hi && z.lo <= it.hi }, a)
        }
        val zs = ZoneScan.zones(cs, "1h").filter { if (it.demand) it.lo <= b.c && b.c - it.hi <= REACH * a else it.hi >= b.c && it.lo - b.c <= REACH * a }
        return listOfNotNull(zs.filter { !it.demand }.minByOrNull { it.lo }, zs.filter { it.demand }.maxByOrNull { it.hi }).map { plan(it) }
    }

    fun name(z: SDZone) = if (z.demand) "ดีมาน (โซนคนซื้อ)" else "ซัพพลาย (โซนคนขาย)"

    fun block(p: ZonePlan, price: Double, off: Double): String {
        fun px(v: Double) = Story.px(v + off)
        val z = p.zone; val up = z.demand
        val gap = if (up) price - z.hi else z.lo - price
        val sb = StringBuilder("${if (up) "🟢" else "🔴"} ${name(z)}\nกรอบ ${px(z.lo)} – ${px(z.hi)}${if (gap > 0) " · ห่าง %.1f ดอลลาร์".format(gap) else ""}${if (p.h4) " · ซ้อนโซน H4" else ""}\n")
        sb.append("${p.state.icon} ${p.state.th}\n")
        val side = if (up) "เขียว" else "แดง"; val beyond = if (up) "เหนือ" else "ใต้"; val ext = if (up) "ไฮ" else "โลว์"
        sb.append(when (p.state) {
            ZoneState.WAIT -> "รอ: ① ราคา${if (up) "ลง" else "ขึ้น"}มาแตะ ${px(p.near)}  ② H1 ปิด$side กลับมา$beyond ${px(p.near)} และเลย${ext}แท่งก่อน\n"
            ZoneState.INSIDE -> "รอ: H1 ปิด$side กลับมา$beyond ${px(p.near)} และเลย${ext}แท่งก่อน\n"
            ZoneState.READY -> "ครบเงื่อนไขกราฟแล้ว เช็กข่าวและเทรนด์ก่อนเสมอ · จุดตัดขาดทุนหลังกรอบ ${px(p.stop)}\n"
        })
        return sb.append("❌ กรอบเสียเมื่อ: H1 ปิด${if (up) "ใต้" else "เหนือ"} ${px(p.broken)}").toString()
    }

    /** Caption of the zone picture (kept under Telegram's 1024 characters). */
    fun text(ps: List<ZonePlan>, price: Double, off: Double, closeT: Long, aligned: Boolean): String {
        val sb = StringBuilder("🧱 ทอง H1 · ${Story.clock(closeT)} น. · ราคา ${Story.px(price + off)}\n")
        if (ps.isEmpty()) sb.append("\nไม่มีกรอบที่ยังใช้ได้ใกล้ราคา — ยังไม่มีจุดให้รอ\n")
        for (p in ps) sb.append("\n").append(block(p, price, off)).append("\n")
        sb.append("\n📚 $TESTED")
        if (!aligned) sb.append("\n⚠️ ราคายังไม่ได้ปรับให้ตรง MT5 — ดูราคาใน MT5 แล้วพิมพ์ /price ตามด้วยราคานั้น")
        return sb.toString()
    }

    fun ready(p: ZonePlan, price: Double, off: Double) = "✅ ครบเงื่อนไขที่รอ\n" + block(p, price, off) + "\n"
}
