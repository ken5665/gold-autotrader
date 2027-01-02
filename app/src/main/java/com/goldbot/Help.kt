package com.goldbot

/** Every Telegram command with what it does, in one place: used by /help and by the menu Telegram shows after typing "/". */
data class Cmd(val name: String, val what: String, val args: String = "")

object Help {
    val GROUPS: List<Pair<String, List<Cmd>>> = listOf(
        "📈 ดูตลาดและอ่านกราฟ" to listOf(
            Cmd("zones", "รูปตีกรอบดีมาน/ซัพพลาย พร้อมเงื่อนไขที่ต้องรอ"),
            Cmd("levels", "2 เส้นเมื่อวาน: จุดสูง/ต่ำ สถานะ และสถิติ"),
            Cmd("story", "สถิติรูปแบบกราฟในอดีต และคะแนนทายถูก/ผิดของบอท"),
            Cmd("story_demo", "ดูตัวอย่างการอ่านกราฟพร้อมรูป"),
            Cmd("plan", "Game Plan ตอนนี้ (หรือบอกว่ายังไม่มีแผน)"),
            Cmd("meet", "เรียกประชุมบอท จบด้วยแผน"),
            Cmd("week", "สรุปแผน 7 วัน: ได้เข้า/ไม่ได้เข้า, R, drawdown"),
            Cmd("news", "ข่าววันนี้ และวิเคราะห์ข่าวถัดไป"),
            Cmd("brief", "ข้อความเช้า: แผน คำคม ดวง เป้าหมาย"),
            Cmd("odds", "จำลอง 10,000 รอบว่าจะถึง TP หรือ SL ก่อน", "buy 3650 3640 3670")),
        "💼 พอร์ตและไม้เทรด" to listOf(
            Cmd("status", "สถานะบอท ตลาด และพอร์ต"),
            Cmd("positions", "เปิด MT5 อ่านไม้และยอดเงินจริง"),
            Cmd("pnl", "ผลงานรวมของบอท"),
            Cmd("journal", "สมุดเทรด 7 วัน/ทั้งหมด พร้อมคำแนะนำ"),
            Cmd("calc", "คิดเงินจากล็อตและจำนวนจุด", "0.02 500"),
            Cmd("target", "ดูหรือตั้งเป้ากำไรต่อวัน (ดอลลาร์)", "20")),
        "⚙️ สั่งบอทเทรด (มีผลกับออเดอร์)" to listOf(
            Cmd("meet_on", "เปิดประชุมอัตโนมัติ + สรุปทุกคืน"),
            Cmd("meet_off", "ปิดประชุมอัตโนมัติ"),
            Cmd("plan_on", "โหมดแผน: ทุกออเดอร์ต้องกดยืนยัน (เดโม)"),
            Cmd("plan_off", "ปิดโหมดแผน กลับไปแบบเดิม"),
            Cmd("ok", "กดเข้าออเดอร์จากการ์ด (แทนปุ่ม)", "เลขการ์ด"),
            Cmd("no", "ไม่เข้าออเดอร์จากการ์ด", "เลขการ์ด"),
            Cmd("newswindow", "ตั้งเวลางดเข้าก่อน/หลังข่าว (นาที)", "30 30"),
            Cmd("start", "เปิดให้บอทกดเทรดเอง"),
            Cmd("stop", "หยุดบอทกดเทรด (ไม้ที่เปิดอยู่ไม่ถูกปิด)"),
            Cmd("take", "เข้าออเดอร์ที่บอทส่งให้ตัดสินใจ ภายใน 15 นาที", "เลขออเดอร์"),
            Cmd("closeall", "⚠️ ปิดไม้ทองทั้งหมดใน MT5 ทันที"),
            Cmd("strict", "ดูโหมดคุมเข้ม (เตือน/ปิดไม้ที่เปิดเองผิดกฎ)"),
            Cmd("strict_on", "เปิดโหมดคุมเข้ม"),
            Cmd("strict_off", "ขอปิดโหมดคุมเข้ม (มีผลหลัง 24 ชม.)")),
        "🔔 เปิด/ปิดแจ้งเตือน" to listOf(
            Cmd("zones_on", "เปิดแจ้งเตือนโซน กลับตัว เบรกเอาท์"),
            Cmd("zones_off", "ปิดแจ้งเตือนโซน"),
            Cmd("story_on", "เปิดอ่านกราฟอัตโนมัติ + เฉลยใน 4 ชม."),
            Cmd("story_off", "ปิดอ่านกราฟอัตโนมัติ")),
        "📰 บอทเทรดข่าว" to listOf(
            Cmd("newsbot", "สถานะบอทเทรดข่าว และท่าที่ผ่านเกณฑ์"),
            Cmd("newsbot_on", "เปิดบอทเทรดข่าว (มีผลกับออเดอร์)"),
            Cmd("newsbot_off", "ปิดบอทเทรดข่าว"),
            Cmd("newsbt", "ทดสอบเทรดข่าวย้อนหลัง ~8 เดือน (1–3 นาที)")),
        "🧪 ห้องวิจัย" to listOf(
            Cmd("lab", "ผลห้องวิจัยล่าสุด"),
            Cmd("lab_now", "เริ่มห้องวิจัยทันที (สูงสุด 1 ชม.)"),
            Cmd("labhistory", "ประวัติการทดลองทั้งหมด"),
            Cmd("sweeptest", "เทียบท่า Sweep เดิมกับแบบใหม่"),
            Cmd("realdata", "ดูว่าใช้ข้อมูลราคาจากแหล่งไหน")),
        "🧠 คุยกับบอทและตั้งค่า" to listOf(
            Cmd("ask", "ถามผู้เชี่ยวชาญ AI (ต้องใส่ Claude key ในแอพ)", "คำถาม"),
            Cmd("ai_reset", "ล้างความจำบทสนทนา AI"),
            Cmd("price", "ปรับราคาบอทให้ตรง MT5 + รูปกรอบ", "ราคาที่เห็นใน MT5"),
            Cmd("mt5", "ทดสอบว่าบอทอ่าน MT5 ได้ไหม (ไม่กดซื้อขาย)"),
            Cmd("help", "คู่มือคำสั่งนี้"))
    )
    val ALL get() = GROUPS.flatMap { it.second }

    fun text(): String = "📘 คู่มือคำสั่ง\n(ตัวอย่างหลังคำสั่งคือสิ่งที่ต้องพิมพ์ต่อ)\n" + GROUPS.joinToString("\n") { (g, cs) ->
        "\n$g\n" + cs.joinToString("\n") { "/${it.name}${if (it.args.isEmpty()) "" else " ${it.args}"} — ${it.what}" }
    } + "\n\n👉 ใช้บ่อยสุด: /zones · /status · /news · /stop"

    /** Tapping a menu entry sends it at once, so commands that open or close trades are left out of the menu (typing them still works). */
    val NOT_IN_MENU = setOf("closeall", "start", "newsbot_on", "plan_off", "ok", "no")

    /** Telegram's setMyCommands payload. */
    fun menuJson(): String = ALL.filter { it.name !in NOT_IN_MENU }.joinToString(",", "[", "]") { c ->
        fun q(s: String) = "\"" + s.replace("\\", "\\\\").replace("\"", "\\\"") + "\""
        "{\"command\":${q(c.name)},\"description\":${q(c.what + if (c.args.isEmpty()) "" else " เช่น /${c.name} ${c.args}")}}"
    }
}
