# Project Handoff: SubXPlayerClone (SubX AI Player) — อัปเดต 2026-11-30

Repo: https://github.com/nut2rqqs/SubXPlayerClone · package `com.subxclone.player` · v2.0.0-Pro (versionCode 3)
Stack: Kotlin 2.1.0, AGP 8.7.3, Compose (BOM 2025.02.00), Media3 1.5.1, sherpa-onnx (SenseVoiceSmall INT8), Groq/OpenRouter + ML Kit, GitHub Actions

---

## 1. สถานะปัจจุบัน

| ส่วน | สถานะ |
|---|---|
| Player UI (Dashboard / Settings / Player, ซับ 2 ภาษา, export/import .srt) | ✅ มีโค้ดครบ |
| Look-ahead extractor (MediaExtractor+MediaCodec → 16kHz mono) | ✅ มี, ใช้ energy-VAD (ไม่ใช่ Silero) |
| ASR (sherpa-onnx SenseVoice) + ModelDownloadManager | ✅ มี |
| Translator 3 ชั้น (Groq → OpenRouter → ML Kit) | ✅ มี (ต้องตรวจชื่อโมเดล ดูข้อ 4) |
| Playlist / Folder / M3U | ❌ **ยังไม่มีในโค้ด** (มีแต่ใน CLAUDE.md) |
| CI/CD | ⚠️ มี 2 workflow ชนกัน และ URL AAR น่าจะผิด (ข้อ 5) |
| **Crash `Player is accessed on the wrong thread`** | 🔧 **แก้แล้วใน `crash-fix.patch`** ยังไม่ได้ build/ทดสอบบนเครื่อง |

---

## 2. Crash ที่เกิดบนเครื่อง (Xiaomi, 2026-11-30 09:31:10)

```
java.lang.IllegalStateException: Player is accessed on the wrong thread.
Current thread: 'DefaultDispatcher-worker-2'   Expected thread: 'main'
  at ExoPlayerImpl.verifyApplicationThread
  at ExoPlayerImpl.getCurrentPosition
  at MainActivity.SubXProApp$lambda$42$lambda$41
```
(ภาพที่ 1 คือ stack ต่อท้ายจาก `kotlinx.coroutines` — เป็น crash เดียวกัน ถูกโยนออกมาจาก coroutine บน `Dispatchers.Default`)

### สาเหตุ (ยืนยันจากโค้ด)
`MainActivity.kt` ส่ง lambda `{ exoPlayer.currentPosition }` เป็น `positionProvider` เข้า `SenseVoicePipeline.startOrSeek()` 2 จุด:
- ตอนเลือกวิดีโอ (`videoPicker`, ~บรรทัด 151)
- ใน `onPositionDiscontinuity` ตอน seek (~บรรทัด 88)

`SenseVoicePipeline` เรียก lambda นี้ใน `scope.launch(Dispatchers.Default)` → `Mp4PcmLookAheadExtractor` เรียกทุกรอบ loop เพื่อคุม look-ahead 45 วิ → Media3 ห้ามแตะ Player นอก main thread

### วิธีแก้ (อยู่ใน `crash-fix.patch`)
1. เพิ่ม `private val playbackPosMs = AtomicLong(0L)` ใน `MainActivity`
2. อัปเดตค่าบน **main thread เท่านั้น**: ใน `LaunchedEffect(screen)` (ทุก 80ms) และใน `onPositionDiscontinuity`
3. ส่ง `{ playbackPosMs.get() }` เข้า pipeline แทน `exoPlayer.currentPosition`

ใช้: `git apply crash-fix.patch` (รันที่ root ของ repo; ถ้า path ไม่ตรง ใช้ `patch -p1`)

### แก้บั๊กพ่วงมาในแพตช์เดียวกัน: cue id ชนกันหลัง seek
`SpeechSegment.index` เริ่มนับจาก 1 ใหม่ทุกครั้งที่ `startOrSeek` และ `upsertCue` ใช้ `id` เป็นคีย์ → หลัง seek ซับใหม่จะ **เขียนทับซับเก่าที่คนละช่วงเวลา** แก้โดยใช้ `id = startMs.toInt()` (ทั้งใน pipeline และตอน `loadFromSrt`)

### Guardrail ที่ควรเพิ่ม
- ใส่ `CoroutineExceptionHandler` ให้ `scope.launch` ใน pipeline เพื่อให้ error ใน ASR/translate แสดงเป็น status แทนที่จะทำแอปปิด
- (ทางเลือก) ตอน debug ใช้ `StrictMode`/lint เช็คการเรียก Player นอก main

---

## 3. ปัญหาอื่นที่พบ (เรียงตามความสำคัญ)

**สูง**
1. **API key ถูกฝังใน APK** — `BuildConfig.GROQ_API_KEY / FALLBACK_API_KEY` มาจาก GitHub Secrets แล้ว artifact APK ดาวน์โหลดได้ ใครแกะ APK ก็ได้ key → ถ้าเคย build ด้วย key จริง ควร **rotate key** และให้ผู้ใช้ใส่ key ในหน้า Settings เท่านั้น (ใช้ `EncryptedSharedPreferences`/Keystore แทน SharedPreferences ธรรมดา)
2. **ไฟล์ไม่ครบเทียบกับ CLAUDE.md** — ใน zip ไม่มี `PlaylistModels.kt`, `FolderPlaylistScanner.kt` และไม่มี dependency `androidx.documentfile` ใน `app/build.gradle.kts` (`SrtCacheManager` อยู่ใน `SubtitleCue.kt` ไม่ใช่ไฟล์แยก) ฟีเจอร์ Playlist/Folder/M3U จึงยังไม่ทำงาน
3. **Race บน recognizer** — `reloadModelIfAvailable()`/`release()` (main) เรียก `recognizer?.release()` ขณะ coroutine ฝั่ง Default กำลัง `decode` อยู่ → อาจ native crash ควรใช้ `Mutex` ครอบการ decode/reload/release และ cancel+`join()` job ก่อน release

**กลาง**
4. ชื่อโมเดล `qwen/qwen3.8-27b` บน Groq **ผมยืนยันไม่ได้** — ให้ตรวจจาก `GET https://api.groq.com/openai/v1/models` แล้วทำให้ชื่อโมเดลตั้งค่าได้ใน Settings (ตอนนี้ฮาร์ดโค้ด); ถ้าชื่อผิดจะได้ HTTP 4xx แล้วตกไป ML Kit ทุกประโยคแบบเงียบ ๆ (ควรแสดง error ใน status)
5. Stream http/https: ปุ่มเล่น URL ไม่เรียก pipeline และ extractor ใช้ `openFileDescriptor` (ใช้ได้เฉพาะ content/file URI) → ซับอัตโนมัติไม่รองรับ stream (ควรบอกผู้ใช้ชัดเจน หรือใช้ `MediaExtractor.setDataSource(url)`)
6. cache key `uri.toString().hashCode()` ชนกันได้ → ใช้ SHA-256 ของ URI (หรือ URI + ขนาดไฟล์)
7. `translateLine` ของ ML Kit สร้าง/ปิด client ใหม่ทุกประโยค → cache translator ต่อคู่ภาษา และดาวน์โหลดโมเดลภาษาล่วงหน้าตอนตั้งค่า
8. `posMs` ถูก set ทุก 80ms ทำให้ recompose ทั้ง `SubXProApp` — ย้ายไปอ่านในเฉพาะ subtitle overlay (`derivedStateOf`/แยก composable)
9. `onStop`/`onPause` ไม่หยุดวิดีโอ/pipeline เมื่อออกจากแอป (มีแต่ `onDestroy`) → เพิ่ม `exoPlayer.pause()` และ throttle extractor
10. `refusalMarkers` มี `"inappropriate"`, `"ขออภัย"` ซึ่งอาจตรงกับบทพูดจริง → ตรวจเฉพาะกรณีที่ผลลัพธ์ทั้งก้อนเป็นการปฏิเสธ หรือดู `finish_reason`
11. `ENERGY_THRESHOLD = 0.012` คงที่ → ไวต่อเสียงดนตรี/เสียงรบกวน; Silero VAD ตามที่เอกสารระบุยังไม่ถูกใช้จริง

---

## 4. CI/CD — ต้องแก้ก่อนจะ build ได้

1. **มี 2 workflow ชื่อเดียวกัน** (`main.yml`, `android-ci.yml`) ทั้งคู่ trigger ตอน push `main`
   - `main.yml` ตั้ง `working-directory: SubXPlayerClone_Repo` แต่ใน repo จริงโครงการอยู่ที่ root → **job นี้จะ fail**
   - แนะนำ: **ลบ `main.yml`** เก็บ `android-ci.yml` (มี auto-detect directory)
2. **เวอร์ชัน sherpa-onnx `2.0.3` น่าจะไม่มีจริง** — release ของ k2-fsa/sherpa-onnx ที่ผมค้นเจอเป็นชุด `v1.12.x` / `v1.13.x` และไฟล์ AAR ถูกอัปโหลดไว้ที่ Hugging Face `csukuangfj/sherpa-onnx-libs` โฟลเดอร์ `android/aar` (ล่าสุดที่เห็นคือ `sherpa-onnx-1.12.14.aar`) ไม่ได้อยู่ในไฟล์แนบของ GitHub release ตามที่ workflow ใช้ curl → `curl --fail` จะ 404
   - แนะนำ: ตั้ง `SHERPA_VERSION` เป็นเวอร์ชันที่มีจริง (ยืนยันรายชื่อไฟล์บน HF ก่อน) และเปลี่ยน URL เป็น `https://huggingface.co/csukuangfj/sherpa-onnx-libs/resolve/main/android/aar/sherpa-onnx-${SHERPA_VERSION}.aar`
   - ⚠️ API ของ `OfflineSenseVoiceModelConfig`/`OfflineRecognizerConfig` อาจต่างกันตามเวอร์ชัน ให้ build จริงแล้วแก้ compile error
3. ไม่มี Gradle wrapper — workflow พึ่ง `setup-gradle` + `gradle assembleDebug` ใช้ได้ แต่แนะนำสร้าง wrapper (`gradle wrapper --gradle-version 8.11.1`) แล้ว commit เพื่อให้ build ในเครื่อง/Android Studio ได้
4. ชื่อ artifact ต่างกันในสองไฟล์ (`subx-clone-debug-apk` vs `subx-clone-full-apk`) — เหลือชื่อเดียว
5. เพิ่ม: `concurrency` (ยกเลิก build ซ้ำ), `gradle/actions/setup-gradle` cache ใช้อยู่แล้ว, และขั้น `./gradlew lint` หรืออย่างน้อย `compileDebugKotlin` บน PR
6. ถ้าจะแจก APK: ทำ release signing (keystore เก็บใน Secrets) แทน debug APK และห้ามใส่ API key ตอน build (ดูข้อ 3.1)

---

## 5. แผนทำต่อ (ลำดับแนะนำ)

**Phase 0 — ทำให้ build ผ่านและไม่ crash (ทำก่อน)**
- [ ] `git apply crash-fix.patch`
- [ ] ลบ `main.yml`, แก้ URL/เวอร์ชัน AAR, push แล้วดูว่า Actions เขียว
- [ ] rotate API key เก่าถ้าเคยใส่ใน Secrets แล้วแจก APK
- [ ] ติดตั้ง APK → เปิดไฟล์ MP4 → seek ไปมา 10+ ครั้ง ต้องไม่ crash

**Phase 1 — เสถียรภาพ**
- [ ] Mutex + join ก่อน release recognizer (3.3), `CoroutineExceptionHandler`, pause เมื่อ `onStop`
- [ ] แสดง error ของ translator ใน status; ชื่อโมเดล/endpoint ตั้งค่าได้
- [ ] unit test: `SrtCacheManager` (round-trip), parser key, logic id หลัง seek

**Phase 2 — ฟีเจอร์ที่เอกสารสัญญาไว้**
- [ ] `FolderPlaylistScanner` + `PlaylistModels` (+ M3U parser) + dependency `androidx.documentfile`, Next/Previous, cancel pipeline เมื่อเปลี่ยนตอน
- [ ] Silero VAD จริง (แทน energy threshold), ปรับ chunk ให้ตรงประโยค
- [ ] Settings ด้วย DataStore (ขนาด/สีซับ, offset จำค่า)

**Phase 3 — ขัดเกลา**
- [ ] Hilt/ViewModel แยก state ออกจาก Activity (รองรับ rotation/process death)
- [ ] Foreground playback service + media notification
- [ ] Release signing + เก็บ APK ผ่าน GitHub Releases

---

## 6. กฎที่ต้องทำตามเสมอ (Contributor Rules)
1. **ห้ามเรียก method ของ `ExoPlayer`/`Player` นอก main thread** — ข้ามเธรดให้ส่งผ่าน `AtomicLong`/`StateFlow` เท่านั้น
2. ปล่อย `MediaCodec`, `MediaExtractor`, `OfflineRecognizer`, `ExoPlayer` ใน `finally`/`onDestroy` และก่อนปล่อย recognizer ต้องหยุด job ที่ใช้งานอยู่
3. ห้าม commit API key; อ่านจาก Settings ของผู้ใช้เท่านั้น
4. Cue id ต้องคงที่ข้ามการ seek (`startMs`)

## 7. ข้อจำกัดของการวิเคราะห์ครั้งนี้
ยังไม่ได้ build/รันจริง (ไม่มี Android SDK/เครือข่ายในสภาพแวดล้อมวิเคราะห์) แพตช์ผ่านการอ่านโค้ดเท่านั้น และ repo บน GitHub อาจใหม่กว่า zip ที่แนบมา
