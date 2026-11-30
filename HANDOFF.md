# Project Handoff: SubXPlayerClone (AI CJK Look-Ahead Subtitle Player)

## 1. ภาพรวมโปรเจกต์ (Project Overview)
แอปพลิเคชัน Android Video Player (Kotlin + Jetpack Compose + Media3 ExoPlayer) สำหรับเล่นไฟล์วิดีโอ `MP4` ในเครื่อง พร้อมระบบถอดเสียงกลุ่มภาษา CJK (จีน ญี่ปุ่น เกาหลี) แบบ On-Device ความเร็วสูงด้วย **SenseVoiceSmall (INT8)** และแปลเป็นภาษาไทยล่วงหน้า (Look-Ahead Subtitle) โดยรองรับเนื้อหา 18+ แบบซับไม่แหว่ง

## 2. สถาปัตยกรรมหลัก (Core Architecture)
1. **Audio Look-Ahead Demuxer (`Mp4PcmLookAheadExtractor.kt`)**
   - ใช้ `MediaExtractor` + `MediaCodec` ดึงเฉพาะแทร็กเสียงจากไฟล์ MP4 แยกจากตัวเล่นวิดีโอหลัก
   - ถอดรหัสเสียงล่วงหน้านำจุดที่ผู้ชมกำลังดูอยู่ 45 วินาที (Look-Ahead Window) ความเร็วระดับ 20x–40x
   - รวมช่องสัญญาณเสียง (Stereo/Multi-channel Downmix เป็น Mono) และแปลง Sample Rate (เช่น 44.1kHz / 48kHz) ลงเป็น **16kHz Mono Float PCM** สำหรับป้อนเข้าโมเดล AI
   - รองรับ **Seek-Aware Reset**: เมื่อผู้ใช้ลากแถบเวลา (Seek) ระบบจะกระโดดไปดึงเสียงจุดใหม่ทันที
2. **On-Device VAD & CJK ASR (`SenseVoicePipeline.kt`)**
   - รันผ่าน `sherpa-onnx` Pre-built AAR (`arm64-v8a` เท่านั้น เพื่อลดขนาด APK กว่า 60%)
   - ใช้ **Silero VAD** ตัดเฉพาะช่วงที่มีเสียงพูด/เสียงอุทาน และส่งเข้า **SenseVoiceSmall INT8** ถอดเป็นข้อความ CJK แบบไม่มีเซ็นเซอร์
3. **3-Tier 18+ Translation Engine (`HybridGroqTranslator.kt`)**
   - **Tier 1 (Primary):** ยิงแปลเป็นชุด (Batch JSON) ไปยัง Groq API โมเดล `qwen/qwen3.8-27b` โดยตั้งค่า `"reasoning_effort": "none"` เพื่อให้ตอบกลับเร็วระดับ ~450+ tokens/sec
   - **Tier 2 (18+ Uncensored Cloud Fallback):** ตรวจจับบรรทัดที่ติด Safety Filter (Refusal) แล้วคัดเฉพาะบรรทัดที่แหว่งส่งไปยัง OpenRouter API (โมเดลตระกูล Qwen/Mistral Uncensored)
   - **Tier 3 (Offline Zero-Refusal Fallback):** ใช้ **Google ML Kit Translation** บนเครื่องเป็นด่านสุดท้ายเมื่อออฟไลน์หรือ API ขัดข้อง
4. **Dual-Subtitle UI & `.srt` Cache (`MainActivity.kt`)**
   - วาดซับ 2 ภาษา (CJK + ไทย) ด้วย Jetpack Compose ทับบน `PlayerView` และเซฟแคชเป็นไฟล์ `.srt` ไว้เปิดดูซ้ำทันทีโดยไม่ต้องแปลใหม่

---

## 3. สถานะไฟล์ในโปรเจกต์ (Completed Artifacts)
ไฟล์ทั้งหมดถูกแพ็กรวมไว้ในสคริปต์สร้างโครงสร้างอัตโนมัติ `setup_project_files.py` (และแยกไฟล์ `Mp4PcmLookAheadExtractor.kt` ไว้อ่านอ้างอิงในโฟลเดอร์เดียวกัน):
- `settings.gradle.kts` & `build.gradle.kts` (Root)
- `.gitignore`
- `.github/workflows/android-ci.yml` (ใช้ `gradle/actions/setup-gradle@v4` พร้อม Gradle 8.11.1 ไม่ต้องพึ่งไฟล์ไบนารี `gradle-wrapper.jar` และโหลด `sherpa-onnx-2.0.3.aar` อัตโนมัติ)
- `app/build.gradle.kts`
- `app/src/main/AndroidManifest.xml`
- `app/src/main/java/com/subxclone/player/domain/model/SubtitleCue.kt`
- `app/src/main/java/com/subxclone/player/asr/Mp4PcmLookAheadExtractor.kt`
- `app/src/main/java/com/subxclone/player/asr/SenseVoicePipeline.kt`
- `app/src/main/java/com/subxclone/player/data/translation/HybridGroqTranslator.kt`
- `app/src/main/java/com/subxclone/player/data/translation/MlKitOfflineTranslator.kt`
- `app/src/main/java/com/subxclone/player/ui/MainActivity.kt`

---

## 4. วิธีนำโปรเจกต์ขึ้น GitHub และรัน CI/CD สร้างไฟล์ APK
1. ดาวน์โหลดไฟล์ `setup_project_files.py` และ `HANDOFF.md` จากโฟลเดอร์ Google Drive นี้ลงในเครื่อง (PC / Mac / Linux / Termux บน Android)
2. รันคำสั่งเพื่อแตกโครงสร้างโฟลเดอร์โปรเจกต์ทั้งหมดอัตโนมัติ:
   ```bash
   python3 setup_project_files.py
   cd SubXPlayerClone_Repo
   ```
3. สร้าง Repository ใหม่บน GitHub แล้ว Push โค้ดขึ้นไป:
   ```bash
   git init
   git branch -M main
   git add .
   git commit -m "Initial commit: SubX clone MP4 AI CJK look-ahead subtitle player"
   git remote add origin https://github.com/<ชื่อผู้ใช้ของคุณ>/<ชื่อ-repo>.git
   git push -u origin main
   ```
4. เข้าไปที่หน้า GitHub Repository -> **Settings** -> **Secrets and variables** -> **Actions** -> **New repository secret** แล้วเพิ่มค่าดังนี้:
   - `GROQ_API_KEY` : ใส่ API Key ของ Groq
   - `FALLBACK_API_KEY` : (ตัวเลือกแนะนำสำหรับ 18+) ใส่ API Key ของ OpenRouter
   - `FALLBACK_MODEL` : (ตัวเลือกแนะนำสำหรับ 18+) ชื่อโมเดล Uncensored บน OpenRouter
5. ไปที่แท็บ **Actions** บน GitHub กดรัน Workflow **Android CI Build** เมื่อบิลด์เสร็จสามารถดาวน์โหลดไฟล์ `subx-clone-debug-apk` ไปติดตั้งลงมือถือ Android ได้ทันที

---

## 5. งานต่อยอดในระยะถัดไป (Next Steps / Backlog)
- เพิ่มหน้าดาวน์โหลดโมเดล `sherpa-onnx-sense-voice-zh-en-ja-ko-yue-int8` และ `silero_vad.onnx` พร้อมแถบ Progress Bar ภายในแอปเมื่อเปิดใช้งานครั้งแรก
- เพิ่มหน้า Settings ในแอปสำหรับเปลี่ยน API Key และปรับขนาด/สีฟอนต์ซับไตเติลผ่าน `DataStore`
