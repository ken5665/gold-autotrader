# Gold AutoTrader (Android)

แอป Android หาโซน Supply/Demand ของทองคำ (XAUUSD) และแจ้งเตือนจุดเข้า พร้อม SL / TP / lot
เตรียมต่อยอดเป็นระบบกดเทรดในแอป MT5 อัตโนมัติ

## ดาวน์โหลด
ไปที่ **Releases → latest → GoldAutoTrader.apk** แล้วติดตั้ง (อนุญาต "ติดตั้งแอปที่ไม่รู้จัก" ให้ Chrome)

## เวอร์ชัน 1
- เฝ้าราคาทองทุก 1 นาทีแม้ปิดจอ (foreground service)
- หาโซนจาก Pivot + กรองเทรนด์ EMA200, เข้าเมื่อราคาแตะโซนแล้วปิดยืนยัน
- แจ้งเตือนพร้อมเสียง: Buy/Sell, ราคาเข้า, SL, TP, lot ตามความเสี่ยง %
- สแกนหน้าจอ MT5 (Accessibility) เพื่อเตรียมเวอร์ชัน 2 — ยังไม่กดอะไรเอง

ราคามาจาก PAXG/USDT (Binance public data) ซึ่งตามราคาทองสปอต อาจต่างจากโบรกเล็กน้อย

## Build
GitHub Actions สร้าง APK อัตโนมัติทุกครั้งที่ push ไป `main`
