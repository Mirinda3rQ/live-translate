# Handoff: SenseVoice (ในเครื่อง) → Groq Qwen แปลไทย → Gemini สำรอง

Branch: `feat/local-sensevoice-asr`

## ท่อทำงานตอนนี้

```
เสียงมือถือ → SpeechChunker (ตัดช่วง ~2 วิ)
  → ถอดเสียง: SenseVoice CJK int8 (sherpa-onnx, ในเครื่อง)   ← ถ้าใช้ไม่ได้ ถอยไป Groq Whisper
  → แปลไทย:   Groq Qwen 3.8 27B  (qwen/qwen3.8-27b)
  → สำรอง:    Gemini 3.8 Flash แปลจาก "ข้อความที่ถอดแล้ว" (ไม่ส่งเสียงซ้ำ)
```

ค่าเริ่มต้นใหม่ (เฉพาะเครื่องที่ยังไม่เคยตั้งค่า): provider = Groq, SenseVoice = เปิด, โมเดลแปล = Qwen
เครื่องที่เคยตั้งค่าแล้วค่าเดิมยังอยู่ ต้องเข้า Settings → แปลภาษา → เลือก **Qwen 3.8 27B** และเปิดสวิตช์ SenseVoice เอง

## สิ่งที่แก้ในรอบนี้

| ส่วน | เปลี่ยนอะไร |
|---|---|
| `app/build.gradle.kts`, `settings.gradle.kts` | เลิกใช้ JitPack (หาเวอร์ชันไม่เจอ ทำให้ CI #387/#388 ล้ม) ใช้ AAR ทางการ `sherpa-onnx-1.13.7.aar` จาก GitHub Releases ผ่าน task `downloadSherpaOnnxAar` พร้อมตรวจ SHA-256 · จำกัด ABI เป็น `arm64-v8a` (ปรับด้วย `-PABIS=arm64-v8a,armeabi-v7a`) |
| `audio/LocalAsr.kt` | โหลดโมเดลจาก Hugging Face แล้วสำรองที่ `hf-mirror.com` · โหลดอัตโนมัติเมื่อมี Wi-Fi/เน็ตไม่คิดตามปริมาณ (ไม่โหลดบนเน็ตมือถือ และไม่โหลดซ้ำถ้าผู้ใช้กดหยุด/ลบเอง) · ตรวจขนาดไฟล์ ≥ 200 MB (ไฟล์จริง 237 MB) |
| `AndroidManifest.xml` | เพิ่ม `ACCESS_NETWORK_STATE` (เช็คว่าเป็น Wi-Fi หรือไม่) |
| `data/*`, `live/GroqTranslationClient.kt` | default = Groq + SenseVoice เปิด + Qwen 3.8 27B |
| `service/SubtitleSessionService.kt` | เมื่อ Qwen ล้ม (429, 5xx, เครือข่าย, ปฏิเสธ, ตอบไม่ใช่ไทย) → Gemini แปลข้อความเดิมพร้อมบริบทบรรทัดก่อนหน้า · ติด 429 แล้วข้าม Groq ตามเวลา `retry-after` · แถบสถานะบอกว่าใช้ SenseVoice หรือยังถอยไป Whisper |
| `ui/settings/*` | Qwen เป็นตัวเลือกแรก (แนะนำ) · ข้อความอธิบายโมเดล ~230 MB |
| `test/.../GroqDefaultsTest.kt` | เทสต์ค่า default |

## ยังไม่ได้ทำ / ความเสี่ยง

1. **ยังไม่ได้คอมไพล์** (ไม่มี Android SDK ที่เขียน) ให้ใช้ CI เป็นด่านแรก และยังไม่เคยรันบนเครื่องจริง
2. ตรวจแล้วว่า AAR 1.13.7 มี `OfflineSenseVoiceModelConfig`/`OfflineRecognizer` ตรงกับที่โค้ดเรียก และไฟล์โมเดล `model.int8.onnx` + `tokens.txt` ตรงกับชื่อในโค้ด (เทียบจากไฟล์ tar.bz2 ของ release เดียวกัน) แต่ **URL บน Hugging Face เข้าไม่ถึงจากที่เขียน** จึงยังไม่ได้ลองโหลดจริง
3. SenseVoice ไม่รองรับเสียงภาษาไทย (ถ้าวิดีโอต้นทางเป็นไทย ปิดสวิตช์)
4. ยังต้องมี Groq key เพื่อเริ่มเซสชัน (Qwen อยู่บน Groq) และ Gemini key เพื่อเปิดตัวสำรอง
5. ถ้า `rtf` ใน diagnostics ≥ 0.7 ให้ลด `NUM_THREADS` หรือเพิ่มขนาดช่วงตัดใน `SpeechChunker`
6. `qwen/qwen3.8-27b` เป็นสถานะ Preview บน Groq (ตามเอกสาร) อาจถูกเปลี่ยน/ถอดได้

## วิธีทดสอบบนมือถือ

1. Actions → run ล่าสุดของ branch → โหลด artifact `LiveTranslate-debug` (แอป `.debug` อยู่คู่กับตัวเดิมได้)
2. Settings → ใส่ Groq key และ Gemini key → เลือก Qwen 3.8 27B
3. ต่อ Wi-Fi เปิดแอปค้างไว้ โมเดลจะโหลดเอง (หรือกดโหลดเองในส่วน SenseVoice)
4. เลือกภาษา JA ถ้าดูหนังญี่ปุ่น แล้วเริ่มซับ 2–3 นาที
5. Settings → About → คัดลอก diagnostics ดูบรรทัด:
   - `[local-asr] decode_ms=… pcm_ms=… rtf=…` (rtf < 0.3 ดีมาก)
   - `[hybrid] … via=groq-chat` = Qwen แปล · `via=gemini-text-backup` = Gemini สำรองทำงาน
   - `falling back to Groq Whisper` = SenseVoice ใช้ไม่ได้ในช่วงนั้น

## ย้อนกลับ

ปิดสวิตช์ SenseVoice = กลับไปใช้ Groq Whisper · เลือกโมเดลแปลอื่นได้ในหน้า Settings
