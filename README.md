# Gold AutoTrader (Android)

แอป Android เทรดทองคำ (XAUUSD / GOLD.wis) อัตโนมัติใน MT5 มือถือ วิเคราะห์เอง ตัดสินใจเอง และรายงานผ่าน Telegram
**สถานะ: ทดสอบบนบัญชี Demo — เงินจริงล็อกไว้จนกว่าจะเทรด Demo ครบ 40 ไม้และผลเฉลี่ยเป็นบวก**

## ดาวน์โหลด
Releases → latest → GoldAutoTrader.apk (GitHub Actions สร้างใหม่ทุกครั้งที่ push เข้า `main`)

## โครงสร้างโค้ด (`app/src/main/java/com/goldbot`)
| ไฟล์ | หน้าที่ |
|---|---|
| `Brain.kt` | สมองเทรด: 7 ท่า (TREND, RANGE, BREAKOUT, POI, NEWS, ZONE, SWEEP), ตัวคุมเทรนด์หลัก, สภาโหวต 8 เสียง, RSI4, จำลองย้อนหลังแบบแท่งต่อแท่ง |
| `Quant.kt` | สัญญาณเชิงสถิติ + โมเดล ML ที่ใช้ veto |
| `Plan.kt` | ตรรกะล้วน (ทดสอบได้บน JVM): เช็คลิสต์ก่อนเทรด, Liquidity map, ข่าว + 3 ฉากทัศน์, ดีมาน/ซัพพลาย, การกลับหน้าเทรด (CHoCH), Time Machine, Lab (walk-forward), Journal, Discipline |
| `AutoTrader.kt` | รับคำขอเทรด → เช็คลิสต์ → ส่งให้ผู้ใช้ตัดสิน (/take) หรือเปิดออเดอร์ใน MT5 ผ่าน Accessibility; คิวงานเดียว (single-thread) กันเปิดซ้ำ |
| `Mt5.kt` | อ่าน/สั่ง MT5 ผ่าน Accessibility: ยอดเงิน, ไม้ที่เปิด, ปิดไม้, เลื่อน SL (ส่วนปิดไม้/เลื่อน SL ยังไม่ได้ยืนยันกับไม้จริง) |
| `Manager.kt` | ดูแลไม้: break-even, trailing, ปิดก่อนข่าว, sync กับ MT5, โหมดคุมเข้ม (เตือนแล้วปิดไม้ที่ผู้ใช้เปิดเองผิดกฎ), watchdog |
| `SignalService.kt` | Foreground service วนทุก 60 วิ (10 วิช่วงข่าว) |
| `TgBot.kt` / `Telegram.kt` | คำสั่งและแจ้งเตือน Telegram |
| `NightLab.kt` / `Backtest.kt` / `NewsBot.kt` | ห้องวิจัย: กลางคืน 01:00 (3 ชม.), เสาร์–อาทิตย์ทั้งวัน; walk-forward นอกตัวอย่าง, ปรับได้สูงสุด 2 ค่า/สุดสัปดาห์, ย้อนกลับเองถ้า 14 วันแย่ลง |
| `ZoneWatch.kt` | แจ้งเตือนดีมาน/ซัพพลาย กลับตัว เบรกเอาท์ กลับหน้าเทรด M5–D1 |
| `Story.kt` / `StoryChart.kt` / `StoryWatch.kt` | อ่านกราฟ H1 เป็นภาษาคน: ไฟ 3 สี + รูป + สถิติอดีต + เฉลยใน 4 ชม. พร้อมคะแนนสะสม (`/story`, `/story_demo`, `/story_on`, `/story_off`) — ให้ข้อมูลอย่างเดียว ไม่สั่งเทรด |
| `ZonePlan.kt` / `ZoneCard.kt` | รูปตีกรอบดีมาน/ซัพพลาย H1 ราคาตรงโบรก + เงื่อนไขที่ต้องรอ (ส่งพร้อม `/zones`, `/price`, `/plan` และหลังแจ้งเตือนโซน) |
| `Help.kt` | คู่มือทุกคำสั่ง (`/help` และเมนูที่ขึ้นเมื่อพิมพ์ `/`) |
| `RealGold.kt` | ข้อมูล XAU/USD จริงจาก Twelve Data สำหรับห้องวิจัย (ทางเลือก) |
| `AiBrain.kt` | ถาม Claude API (ต้องใส่ key เอง) |

## ระบบป้องกันความเสี่ยง
- ทุกไม้ต้องมี SL; ล็อตคำนวณจากความเสี่ยง % ของยอดเงิน (เพิ่ม % ต้องรอ 24 ชม.)
- เบรก: −2%/วัน, −5%/สัปดาห์, −15% หยุดทั้งระบบ (กลับมาได้หลังพัก 12 ชม.)
- ไม่เทรดนอก 08:00–24:00 (เวลาไทย), 30 นาทีก่อน–หลังข่าวแรง, ตอน MT5 แจ้งตลาดปิด
- สเปรดกว้างผิดปกติ = ไม่เข้า

## ข้อจำกัดที่รู้อยู่
- ราคาวิเคราะห์มาจาก PAXG/USDT (Binance) ปรับด้วยส่วนต่างกับโบรกที่วัดได้ — ไม่ใช่ราคาโบรกโดยตรง
- MT5 มือถือวาดราคาเป็นภาพ อ่านเป็นตัวหนังสือไม่ได้; การกดหน้าจอขึ้นกับหน้าตา MT5 แต่ละเวอร์ชัน
- ยังไม่มีผลเทรดจริงที่พิสูจน์ว่ากลยุทธ์ทำกำไรได้

## ทดสอบ
ตรรกะล้วนมีชุดทดสอบ JVM 162 ข้อใน `tests/`:
```
kotlinc tests/TestCandle.kt tests/QuantTest.kt app/src/main/java/com/goldbot/{Quant,Brain,Plan,Story,ZonePlan,Help}.kt -include-runtime -d qt.jar && java -cp qt.jar com.goldbot.QuantTestKt
```
