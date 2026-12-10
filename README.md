# MusePhoneBridge v0.1.0 — ต้นแบบ

แอป Android ตัวเดียวบนมือถือเครื่องเดียว ไม่มี PC ใช้สั่งงานแอปอื่นบนมือถือแทนผู้ใช้
ผ่าน Accessibility Service + HTTP server พอร์ต 8080

## วิธีทำงาน (มือถือ 1 เครื่อง)
1. มือถือลงแอป Tailscale แล้วต่อเข้าเครือข่ายเดียวกับ Muse บน cloud
2. ติดตั้ง APK นี้บนมือถือ (โหลดจาก GitHub Actions artifact)
3. เปิดแอป MusePhoneBridge → กด 1. เปิด Accessibility settings → เปิดบริการ MusePhoneBridge
4. กด 2. Start bridge server
5. เอา Token ที่แอปแสดง + IP Tailscale ของมือถือ (ขึ้นต้น 100.x) ไปให้ Muse
6. Muse ส่งคำสั่งผ่าน Tailscale ไปที่ `http://<มือถือ 100.x>:8080/command`

ปิด Accessibility service เมื่อไหร่ก็หยุดทำงานทันที

## คำสั่งที่มีใน v0.1
- `launch` — เปิดแอปตาม package name เช่น `com.ainate.ai.video.generate` (GenV)
- `tap_text` — แตะปุ่มตามข้อความบนหน้าจอ
- `type_text` — พิมพ์ในช่องที่กำลังโฟกัสอยู่
- `tap_xy` / `swipe` — แตะ/ปัดตามพิกัดหน้าจอ
- `back` / `home`
- `ui` — อ่านข้อความที่เห็นบนหน้าจอตอนนี้ (ไม่มีภาพหน้าจอใน v0.1)

ทุกคำสั่งต้องส่ง header `X-Bridge-Token: <token ที่แอปแสดง>`

ตัวอย่าง:
```
POST http://100.x.x.x:8080/command
{"action":"launch","package":"com.ainate.ai.video.generate"}
```

## Build
Push ขึ้น GitHub (branch main) → GitHub Actions จะ build APK debug ให้
โหลดได้ที่ Actions → Artifacts → MusePhoneBridge-debug-apk
ไม่ต้อง build บนเครื่องแรมน้อย เพราะใช้แรมของ GitHub

## ข้อจำกัด v0.1
- ไม่มีภาพหน้าจอ (screenshot) — Muse เห็นแค่ข้อความบนหน้าจอ
- ไม่มี OTP / ล็อกอินอัตโนมัติ — สมัคร/ยืนยันตัวตนต้องให้ผู้ใช้กดเอง
- Token เป็นรหัสเดียวง่ายๆ สำหรับต้นแบบ อย่าเปิดพอร์ตออกอินเทอร์เน็ตสาธารณะ
  ใช้เฉพาะบน Tailscale ส่วนตัวเท่านั้น
- GenV มีโฆษณา/คิว อาจทำให้ขั้นตอนไม่แน่นอน ต้องเทสทีละแอป
