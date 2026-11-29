# Handoff: ถอดเสียงในเครื่องด้วย SenseVoice

Branch: `feat/local-sensevoice-asr` (แตกจาก `fix/live-translate-setup-and-hide-glm` ไม่แตะ branch เดิม)

## สถานะ

- เขียนโค้ดเสร็จแล้ว แต่ **ยังไม่ได้คอมไพล์หรือทดสอบจริง** (เครื่องที่เขียนไม่มี Android SDK) ให้ใช้ CI เป็นด่านแรก
- ค่าเริ่มต้น **ปิด** อยู่ ไม่เปลี่ยนพฤติกรรมเดิมจนกว่าจะเปิดในหน้า Settings
- เป้าหมายของการทดสอบ: ดูว่าซับ **หน่วง/ช้า** กว่า Groq Whisper หรือไม่

## ทำอะไรไปบ้าง

แทนเฉพาะขั้น "ถอดเสียง" (Groq Whisper) ด้วย SenseVoice บนมือถือ ส่วนตัวตัดเสียง (`SpeechChunker`) และการแปลไทย (Gemini/Groq) ไม่ถูกแก้

| ไฟล์ | การเปลี่ยนแปลง |
|---|---|
| `audio/LocalAsr.kt` (ใหม่) | โหลดโมเดล (resume ได้), สร้าง recognizer, ถอดเสียง, เขียน log เวลา |
| `ui/settings/LocalAsrSettings.kt` (ใหม่) | ส่วน UI: สวิตช์, ปุ่มดาวน์โหลด/ลบโมเดล, เลือกภาษา |
| `live/GroqTranslationClient.kt` | `transcribePcm()` เรียก `LocalAsr.transcribeIfEnabled()` ก่อน ถ้าได้ null ใช้ Whisper ตามเดิม |
| `LiveTranslateApp.kt` | ติดตาม settings แล้วสั่ง `LocalAsr.configure()` |
| `data/UserSettings*.kt` | เพิ่ม `localAsrEnabled`, `localAsrLanguage` |
| `ui/settings/SettingsScreen.kt` | แทรกส่วนใหม่ใต้การ์ด "โมเดล" (เฉพาะ provider = Groq) และเพิ่มข้อมูลใน diagnostics |
| `settings.gradle.kts`, `app/build.gradle.kts` | เพิ่ม JitPack (จำกัดเฉพาะ `com.github.*`) และ `com.github.k2-fsa.sherpa-onnx:sherpa-onnx:v1.13.5` |
| `app/proguard-rules.pro` | keep คลาส sherpa-onnx |

## วิธีทดสอบบนมือถือ

1. ดู Actions → run ล่าสุดของ branch นี้ (workflow `CI` รันทุก push) → โหลด artifact `LiveTranslate-debug` แล้วติดตั้ง (แอปเป็นตัว `.debug` อยู่คู่กับตัวเดิมได้)
2. Settings → เลือก provider **Groq** → ใส่ Groq key ตามปกติ
3. เลื่อนไปส่วน **ถอดเสียงในเครื่อง (SenseVoice)** → กด **ดาวน์โหลดโมเดล** (~200 MB ใช้ Wi-Fi และเปิดหน้านี้ค้างไว้ ถ้าหลุดกดอีกครั้งจะโหลดต่อ)
4. เปิดสวิตช์ แล้วเลือกภาษา **JA** (ถ้าดูหนังญี่ปุ่น)
5. เริ่มซับกับวิดีโอ ดูประมาณ 2-3 นาที
6. Settings → About → **คัดลอก diagnostics** แล้ววางส่งให้ดู

## อ่านผลความหน่วง

ใน diagnostics จะมีบรรทัดแบบนี้ต่อทุกช่วงเสียง:

```
[local-asr] load_ms=0 decode_ms=210 pcm_ms=2400 rtf=0.09 src="..."
```

- `decode_ms` = เวลาถอดเสียงจริงของช่วงนั้น, `pcm_ms` = ความยาวเสียงของช่วงนั้น, `rtf` = decode_ms / pcm_ms
- เกณฑ์ดูคร่าวๆ: `rtf` < 0.3 ดีมาก · 0.3-0.7 พอใช้ · ≥ 1 ช้ากว่าเสียง ซับจะค่อยๆ สะสมล่าช้า (ตัวเลขตัวอย่างข้างบนเป็นตัวอย่างรูปแบบ ไม่ใช่ผลวัดจริง)
- `load_ms` สูงเฉพาะครั้งแรกถ้ายังไม่ได้โหลดโมเดลเข้าหน่วยความจำ (ปกติโหลดล่วงหน้าตอนเปิดสวิตช์/เปิดแอป)
- บรรทัด `[latency] stage=whisper ms=...` เดิมยังอยู่ แต่ตอนเปิดโหมดนี้ตัวเลขคือเวลาถอดเสียงในเครื่อง (ชื่อ stage ยังเรียก whisper) ใช้เทียบ เปิด/ปิด สวิตช์ได้ตรงๆ
- ถ้าเห็น `falling back to Groq Whisper` แปลว่า local ใช้ไม่ได้ในช่วงนั้น แอปสลับไป Whisper เอง (ซับไม่หาย) ให้ส่งบรรทัดนั้นมาดู

## ความเสี่ยงที่รู้อยู่แล้ว

1. **JitPack / เวอร์ชัน sherpa-onnx:** CI run #387 และ #388 ล้มเพราะหา `com.github.k2-fsa.sherpa-onnx:sherpa-onnx:v2.0.3` ไม่เจอ (ค้นใน Google, Maven Central และ JitPack แล้ว) จึงเปลี่ยนมาใช้ `v1.13.5` ซึ่งเป็นเวอร์ชันและพิกัดที่หน้า Android ของเอกสารทางการใช้ (ยังไม่ได้ยืนยันว่า CI ผ่านหลังแก้) ถ้ายังหาไม่เจอ ให้กด Re-run หลังรอ 2-5 นาที (JitPack อาจกำลัง build) ถ้ายังไม่ได้ ทางสำรองคือโหลดไฟล์ `.aar` จากหน้า releases ของ k2-fsa/sherpa-onnx ใส่ `app/libs/` แล้วใช้ `implementation(files(...))` หมายเหตุ: พิกัด `com.github.k2-fsa:sherpa-onnx:v2.0.1` ในเอกสาร Java/Kotlin (ตัวอย่างรันบน JDK เดสก์ท็อป) น่าจะไม่ใช่ AAR ของ Android ยังไม่ได้ทดสอบ จึงไม่ใช้แทน
2. **ลิงก์โมเดล:** โหลดจาก Hugging Face repo `csukuangfj/sherpa-onnx-sense-voice-zh-en-ja-ko-yue-int8-2025-09-09` ไฟล์ `model.int8.onnx` กับ `tokens.txt` (ค่าคงที่อยู่บนสุดของ `LocalAsr.kt`) ผมยังไม่ได้ลองโหลดจริงจากเครื่องนี้
3. **ขนาด APK:** native lib รวมหลาย ABI ทำให้ไฟล์ใหญ่ขึ้น ถ้าอยากลด ใส่ `ndk { abiFilters += "arm64-v8a" }` ใน `defaultConfig` (POCO X7 Pro เป็น arm64)
4. **ยังต้องมี Groq key** เพื่อเริ่มเซสชัน (ด่านตรวจคีย์เดิมใน `SubtitleSessionService`) แม้ถอดเสียงในเครื่องแล้ว ยังไม่ได้ปลดด่านนี้
5. **SenseVoice ไม่รองรับเสียงภาษาไทย** ถ้าต้นฉบับเป็นไทยให้ปิดสวิตช์
6. ดาวน์โหลดทำงานขณะแอปเปิดอยู่ ถ้าระบบฆ่าแอปกลางทางไฟล์ที่โหลดแล้วยังอยู่และกดต่อได้
7. จำนวน thread ตั้งไว้ 4 (`NUM_THREADS` ใน `LocalAsr.kt`) ถ้า `rtf` สูงลองปรับ

## จุดเชื่อมสำหรับคนมาต่อ

- Hook: `GroqTranslationClient.transcribePcm()` → `LocalAsr.transcribeIfEnabled(pcm)` (คืน `null` = ให้ Whisper ทำ, คืน `""` = ไม่มีเสียงพูด)
- การซิงก์ settings: `LiveTranslateApp.onCreate()` → `LocalAsr.configure(enabled, language)`
- UI: `LocalAsrSection` (แสดงเฉพาะ provider Groq เพราะเป็นเส้นทางเดียวที่ถอดเสียง)

## ย้อนกลับ

ปิดสวิตช์ในหน้า Settings = กลับไปใช้ Groq Whisper เหมือนเดิม หรือจะลบ branch นี้ทิ้งก็ได้ ไม่กระทบ branch อื่น

## ต่อยอดได้ (ยังไม่ได้ทำ)

- ปลดด่านบังคับ Groq key เมื่อใช้ local ASR + Gemini แปล
- ปรับขนาดช่วงตัด (`SpeechChunker.maxChunkBytes` ตอนนี้ 3 วินาที) ถ้าอยากให้ซับขึ้นเร็วขึ้น
- ลองโมเดลอื่นของ sherpa-onnx ถ้า SenseVoice แม่นไม่พอ
