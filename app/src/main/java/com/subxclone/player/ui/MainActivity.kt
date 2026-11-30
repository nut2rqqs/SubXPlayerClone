package com.subxclone.player.ui

import android.net.Uri
import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.compose.BackHandler
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.viewinterop.AndroidView
import androidx.lifecycle.lifecycleScope
import androidx.media3.common.MediaItem
import androidx.media3.common.Player
import androidx.media3.exoplayer.ExoPlayer
import androidx.media3.ui.PlayerView
import com.subxclone.player.asr.SenseVoicePipeline
import com.subxclone.player.data.model.ModelDownloadManager
import com.subxclone.player.data.settings.ApiKeySettingsStore
import com.subxclone.player.data.translation.HybridGroqTranslator
import com.subxclone.player.data.translation.MlKitOfflineTranslator
import com.subxclone.player.domain.model.SubtitleCue
import com.subxclone.player.domain.model.SubtitleDisplayMode
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import java.io.File

private enum class AppScreen { DASHBOARD, SETTINGS, PLAYER }

class MainActivity : ComponentActivity() {
    private lateinit var exoPlayer: ExoPlayer
    private lateinit var pipeline: SenseVoicePipeline
    private lateinit var settingsStore: ApiKeySettingsStore
    private lateinit var modelDownloader: ModelDownloadManager
    private var currentUri: Uri? = null
    private var currentSrtFile: File? = null

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        enableEdgeToEdge()

        exoPlayer = ExoPlayer.Builder(this).build()
        settingsStore = ApiKeySettingsStore(this)
        val modelDir = File(filesDir, "sensevoice").apply { mkdirs() }
        modelDownloader = ModelDownloadManager(modelDir)

        val translator = HybridGroqTranslator(
            settingsStore = settingsStore,
            offlineTranslator = MlKitOfflineTranslator()
        )
        pipeline = SenseVoicePipeline(this, modelDir, translator, lifecycleScope)

        exoPlayer.addListener(object : Player.Listener {
            override fun onPositionDiscontinuity(
                oldPos: Player.PositionInfo,
                newPos: Player.PositionInfo,
                reason: Int
            ) {
                if (reason == Player.DISCONTINUITY_REASON_SEEK) {
                    val uri = currentUri ?: return
                    val srt = currentSrtFile ?: return
                    pipeline.startOrSeek(uri, newPos.positionMs, srt) { exoPlayer.currentPosition }
                }
            }
        })

        setContent {
            val darkColors = darkColorScheme(
                primary = Color(0xFF38BDF8),
                secondary = Color(0xFF818CF8),
                background = Color(0xFF0B0F19),
                surface = Color(0xFF151C2C)
            )
            MaterialTheme(colorScheme = darkColors) {
                SubXMainApp()
            }
        }
    }

    @Composable
    private fun SubXMainApp() {
        var screen by remember { mutableStateOf(AppScreen.DASHBOARD) }
        var displayMode by remember { mutableStateOf(SubtitleDisplayMode.DUAL) }
        var fontSizeSp by remember { mutableIntStateOf(19) }
        var keyCountRefreshTick by remember { mutableIntStateOf(0) }

        val cues by pipeline.cues.collectAsState()
        val pipelineStatus by pipeline.statusText.collectAsState()
        val dlState by modelDownloader.state.collectAsState()
        var posMs by remember { mutableLongStateOf(0L) }

        val groqKeyCount = remember(keyCountRefreshTick) { settingsStore.getParsedGroqKeys().size }
        val fallbackKeyCount = remember(keyCountRefreshTick) { settingsStore.getFallbackConfig().apiKeys.size }

        val picker = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocument()) { uri ->
            if (uri != null) {
                currentUri = uri
                val cacheDir = File(filesDir, "srt_cache").apply { mkdirs() }
                val srt = File(cacheDir, "sub_${uri.toString().hashCode().toUInt()}.srt")
                currentSrtFile = srt

                pipeline.resetForNewVideo()
                exoPlayer.setMediaItem(MediaItem.fromUri(uri))
                exoPlayer.prepare()
                exoPlayer.playWhenReady = true
                pipeline.startOrSeek(uri, 0L, srt) { exoPlayer.currentPosition }
                screen = AppScreen.PLAYER
            }
        }

        LaunchedEffect(screen) {
            while (screen == AppScreen.PLAYER) {
                posMs = exoPlayer.currentPosition
                delay(80L)
            }
        }

        BackHandler(enabled = screen != AppScreen.DASHBOARD) {
            if (screen == AppScreen.PLAYER) exoPlayer.pause()
            screen = AppScreen.DASHBOARD
        }

        when (screen) {
            AppScreen.DASHBOARD -> DashboardScreen(
                dlState = dlState,
                groqKeyCount = groqKeyCount,
                fallbackKeyCount = fallbackKeyCount,
                cachedSrtCount = File(filesDir, "srt_cache").listFiles()?.size ?: 0,
                onDownloadModel = {
                    lifecycleScope.launch {
                        modelDownloader.downloadSenseVoiceModel {
                            pipeline.reloadModelIfAvailable()
                        }
                    }
                },
                onOpenSettings = { screen = AppScreen.SETTINGS },
                onPickVideo = { picker.launch(arrayOf("video/*")) },
                onResumePlayer = if (currentUri != null) ({ screen = AppScreen.PLAYER }) else null
            )

            AppScreen.SETTINGS -> ApiKeySettingsScreen(
                store = settingsStore,
                onSaved = {
                    keyCountRefreshTick++
                    screen = AppScreen.DASHBOARD
                },
                onCancel = { screen = AppScreen.DASHBOARD }
            )

            AppScreen.PLAYER -> VideoPlayerScreen(
                cues = cues,
                posMs = posMs,
                statusText = pipelineStatus,
                displayMode = displayMode,
                fontSizeSp = fontSizeSp,
                onCycleMode = {
                    val modes = SubtitleDisplayMode.entries
                    displayMode = modes[(displayMode.ordinal + 1) % modes.size]
                },
                onFontSmaller = { fontSizeSp = (fontSizeSp - 2).coerceAtLeast(13) },
                onFontLarger = { fontSizeSp = (fontSizeSp + 2).coerceAtMost(30) },
                onPickAnother = { picker.launch(arrayOf("video/*")) },
                onBackHome = {
                    exoPlayer.pause()
                    screen = AppScreen.DASHBOARD
                }
            )
        }
    }

    @Composable
    private fun DashboardScreen(
        dlState: com.subxclone.player.data.model.ModelDownloadState,
        groqKeyCount: Int,
        fallbackKeyCount: Int,
        cachedSrtCount: Int,
        onDownloadModel: () -> Unit,
        onOpenSettings: () -> Unit,
        onPickVideo: () -> Unit,
        onResumePlayer: (() -> Unit)?
    ) {
        Column(
            modifier = Modifier
                .fillMaxSize()
                .background(MaterialTheme.colorScheme.background)
                .systemBarsPadding()
                .verticalScroll(rememberScrollState())
                .padding(20.dp),
            verticalArrangement = Arrangement.spacedBy(16.dp)
        ) {
            Text(
                text = "SubX AI Video Player",
                color = Color.White,
                fontSize = 26.sp,
                fontWeight = FontWeight.Bold
            )
            Text(
                text = "แปลซับวิดีโอ จีน • ญี่ปุ่น • เกาหลี → ไทย แบบเรียลไทม์ (รองรับ 18+)",
                color = Color(0xFF94A3B8),
                fontSize = 14.sp
            )

            // การ์ดที่ 1: สถานะโมเดล SenseVoice INT8
            Surface(
                shape = RoundedCornerShape(16.dp),
                color = MaterialTheme.colorScheme.surface,
                modifier = Modifier.fillMaxWidth()
            ) {
                Column(modifier = Modifier.padding(18.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
                    Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.SpaceBetween, modifier = Modifier.fillMaxWidth()) {
                        Text("1. โมเดลถอดเสียง SenseVoice CJK", color = Color.White, fontWeight = FontWeight.SemiBold, fontSize = 16.sp)
                        Text(
                            text = if (dlState.isInstalled) "✓ ติดตั้งแล้ว" else "ยังไม่ติดตั้ง",
                            color = if (dlState.isInstalled) Color(0xFF4ADE80) else Color(0xFFFBBF24),
                            fontWeight = FontWeight.Bold,
                            fontSize = 13.sp
                        )
                    }
                    Text(
                        text = if (dlState.isInstalled)
                            "โมเดล INT8 พร้อมถอดเสียงในเครื่องแบบความเร็วสูงโดยไม่ต้องใช้อินเทอร์เน็ต"
                        else
                            "ต้องดาวน์โหลดโมเดลขนาด ~228 MB ครั้งเดียวเพื่อให้ AI ถอดเสียงพูดจากไฟล์ MP4 ได้",
                        color = Color(0xFFCBD5E1),
                        fontSize = 13.sp
                    )

                    if (dlState.isDownloading) {
                        Box(
                            modifier = Modifier
                                .fillMaxWidth()
                                .height(10.dp)
                                .clip(RoundedCornerShape(5.dp))
                                .background(Color(0xFF334155))
                        ) {
                            Box(
                                modifier = Modifier
                                    .fillMaxWidth((dlState.progressPercent / 100f).coerceIn(0.02f, 1f))
                                    .fillMaxHeight()
                                    .background(Color(0xFF38BDF8))
                            )
                        }
                        Text(
                            text = "กำลังดาวน์โหลด... ${dlState.progressPercent}% (${String.format("%.1f", dlState.downloadedMb)} / ${String.format("%.1f", dlState.totalMb)} MB)",
                            color = Color(0xFF38BDF8),
                            fontSize = 13.sp
                        )
                    } else if (!dlState.isInstalled) {
                        Button(
                            onClick = onDownloadModel,
                            modifier = Modifier.fillMaxWidth(),
                            shape = RoundedCornerShape(12.dp)
                        ) {
                            Text("⬇ ดาวน์โหลดโมเดล SenseVoice CJK อัตโนมัติ", fontWeight = FontWeight.Bold)
                        }
                    }

                    dlState.errorMessage?.let { err ->
                        Text(err, color = Color(0xFFF87171), fontSize = 12.sp)
                    }
                }
            }

            // การ์ดที่ 2: สถานะ API Key (Multi-Key Rotation)
            Surface(
                shape = RoundedCornerShape(16.dp),
                color = MaterialTheme.colorScheme.surface,
                modifier = Modifier.fillMaxWidth()
            ) {
                Column(modifier = Modifier.padding(18.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
                    Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.SpaceBetween, modifier = Modifier.fillMaxWidth()) {
                        Text("2. ระบบแปลภาษา & Multi-Key", color = Color.White, fontWeight = FontWeight.SemiBold, fontSize = 16.sp)
                        Text(
                            text = if (groqKeyCount > 0) "Groq $groqKeyCount คีย์" else "โหมดออฟไลน์",
                            color = if (groqKeyCount > 0) Color(0xFF38BDF8) else Color(0xFFFBBF24),
                            fontWeight = FontWeight.Bold,
                            fontSize = 13.sp
                        )
                    }
                    Text(
                        text = "คีย์หลัก Groq (Qwen3.8): $groqKeyCount คีย์ (โควตา ~${groqKeyCount * 30} ครั้ง/นาที)\n" +
                            "คีย์สำรอง 18+ Uncensored: ${if (fallbackKeyCount > 0) "$fallbackKeyCount คีย์" else "ใช้ ML Kit ในเครื่องอัตโนมัติ"}",
                        color = Color(0xFFCBD5E1),
                        fontSize = 13.sp
                    )
                    OutlinedButton(
                        onClick = onOpenSettings,
                        modifier = Modifier.fillMaxWidth(),
                        shape = RoundedCornerShape(12.dp)
                    ) {
                        Text("⚙ ตั้งค่า / เพิ่ม API Key หลายตัวในแอป")
                    }
                }
            }

            // การ์ดที่ 3: เริ่มเปิดไฟล์วิดีโอ MP4
            Surface(
                shape = RoundedCornerShape(16.dp),
                color = Color(0xFF1E293B),
                modifier = Modifier.fillMaxWidth()
            ) {
                Column(modifier = Modifier.padding(20.dp), verticalArrangement = Arrangement.spacedBy(12.dp)) {
                    Text("3. เปิดเล่นวิดีโอ MP4 พร้อมซับไทย", color = Color.White, fontWeight = FontWeight.Bold, fontSize = 18.sp)
                    Text(
                        text = "ระบบจะสกัดเสียงล่วงหน้า 45 วินาทีและบันทึกซับ .srt เก็บไว้ในเครื่องอัตโนมัติ (แคชสะสมแล้ว $cachedSrtCount เรื่อง)",
                        color = Color(0xFF94A3B8),
                        fontSize = 13.sp
                    )
                    Button(
                        onClick = onPickVideo,
                        modifier = Modifier.fillMaxWidth().height(54.dp),
                        shape = RoundedCornerShape(14.dp)
                    ) {
                        Text("🎬 เลือกไฟล์วิดีโอ MP4 ในเครื่อง", fontSize = 16.sp, fontWeight = FontWeight.Bold)
                    }
                    if (onResumePlayer != null) {
                        OutlinedButton(
                            onClick = onResumePlayer,
                            modifier = Modifier.fillMaxWidth(),
                            shape = RoundedCornerShape(12.dp)
                        ) {
                            Text("▶ กลับไปเล่นคลิปที่เปิดค้างไว้")
                        }
                    }
                }
            }
        }
    }

    @Composable
    private fun ApiKeySettingsScreen(
        store: ApiKeySettingsStore,
        onSaved: () -> Unit,
        onCancel: () -> Unit
    ) {
        var groqKeysText by remember { mutableStateOf(store.getRawGroqKeysText()) }
        var fbKeysText by remember { mutableStateOf(store.getRawFallbackKeysText()) }
        var fbModel by remember { mutableStateOf(store.getFallbackModel()) }
        var fbUrl by remember { mutableStateOf(store.getFallbackEndpoint()) }

        Column(
            modifier = Modifier
                .fillMaxSize()
                .background(MaterialTheme.colorScheme.background)
                .systemBarsPadding()
                .verticalScroll(rememberScrollState())
                .padding(20.dp),
            verticalArrangement = Arrangement.spacedBy(14.dp)
        ) {
            Text("ตั้งค่า API Key (รองรับหลายคีย์)", color = Color.White, fontSize = 22.sp, fontWeight = FontWeight.Bold)
            Text(
                "วางกี่คีย์ก็ได้โดยคั่นด้วยลูกน้ำ (,) หรือกดขึ้นบรรทัดใหม่ ระบบจะหมุนเวียนคีย์อัตโนมัติเพื่อทบโควตาฟรีและสลับหนีทันทีเมื่อติดลิมิต",
                color = Color(0xFF94A3B8),
                fontSize = 13.sp
            )

            OutlinedTextField(
                value = groqKeysText,
                onValueChange = { groqKeysText = it },
                label = { Text("Groq API Keys (gsk_... วางหลายคีย์ได้)") },
                modifier = Modifier.fillMaxWidth().heightIn(min = 110.dp),
                maxLines = 6
            )

            OutlinedTextField(
                value = fbKeysText,
                onValueChange = { fbKeysText = it },
                label = { Text("OpenRouter / 18+ Fallback Keys (ไม่บังคับ)") },
                modifier = Modifier.fillMaxWidth().heightIn(min = 90.dp),
                maxLines = 4
            )

            OutlinedTextField(
                value = fbModel,
                onValueChange = { fbModel = it },
                label = { Text("ชื่อโมเดลสำรอง 18+ (เช่น qwen/qwen-2.5-72b-instruct)") },
                modifier = Modifier.fillMaxWidth(),
                singleLine = true
            )

            OutlinedTextField(
                value = fbUrl,
                onValueChange = { fbUrl = it },
                label = { Text("Fallback Endpoint URL") },
                modifier = Modifier.fillMaxWidth(),
                singleLine = true
            )

            Row(horizontalArrangement = Arrangement.spacedBy(12.dp), modifier = Modifier.fillMaxWidth()) {
                OutlinedButton(onClick = onCancel, modifier = Modifier.weight(1f)) {
                    Text("ยกเลิก")
                }
                Button(
                    onClick = {
                        store.saveSettings(groqKeysText, fbKeysText, fbModel, fbUrl)
                        onSaved()
                    },
                    modifier = Modifier.weight(1f)
                ) {
                    Text("บันทึกคีย์", fontWeight = FontWeight.Bold)
                }
            }
        }
    }

    @Composable
    private fun VideoPlayerScreen(
        cues: List<SubtitleCue>,
        posMs: Long,
        statusText: String,
        displayMode: SubtitleDisplayMode,
        fontSizeSp: Int,
        onCycleMode: () -> Unit,
        onFontSmaller: () -> Unit,
        onFontLarger: () -> Unit,
        onPickAnother: () -> Unit,
        onBackHome: () -> Unit
    ) {
        val activeCue = cues.lastOrNull { posMs in it.startMs..(it.endMs + 350L) }

        Box(modifier = Modifier.fillMaxSize().background(Color.Black)) {
            AndroidView(
                factory = { ctx ->
                    PlayerView(ctx).apply {
                        player = exoPlayer
                        subtitleView?.visibility = android.view.View.GONE
                    }
                },
                modifier = Modifier.fillMaxSize()
            )

            // แถบควบคุมด้านบน (เว้นระยะกล้องหน้าและแถบแบตเตอรี่อัตโนมัติ)
            Row(
                modifier = Modifier
                    .align(Alignment.TopCenter)
                    .fillMaxWidth()
                    .statusBarsPadding()
                    .padding(horizontal = 12.dp, vertical = 8.dp),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.SpaceBetween
            ) {
                Row(horizontalArrangement = Arrangement.spacedBy(8.dp), verticalAlignment = Alignment.CenterVertically) {
                    SmallPillButton("◀ หน้าหลัก", onBackHome)
                    Text(
                        text = statusText,
                        color = Color(0xFF7DD3FC),
                        fontSize = 12.sp,
                        modifier = Modifier
                            .background(Color(0xB30F172A), RoundedCornerShape(8.dp))
                            .padding(horizontal = 10.dp, vertical = 6.dp)
                    )
                }

                Row(horizontalArrangement = Arrangement.spacedBy(6.dp), verticalAlignment = Alignment.CenterVertically) {
                    SmallPillButton(displayMode.label, onCycleMode)
                    SmallPillButton("A-", onFontSmaller)
                    SmallPillButton("A+", onFontLarger)
                    SmallPillButton("เปลี่ยนคลิป", onPickAnother)
                }
            }

            // กล่องแสดงซับไตเติล AI ด้านล่าง
            if (displayMode != SubtitleDisplayMode.OFF && activeCue != null) {
                Column(
                    horizontalAlignment = Alignment.CenterHorizontally,
                    modifier = Modifier
                        .align(Alignment.BottomCenter)
                        .navigationBarsPadding()
                        .padding(bottom = 76.dp, start = 20.dp, end = 20.dp)
                        .background(Color(0xBF090D16), RoundedCornerShape(12.dp))
                        .padding(horizontal = 16.dp, vertical = 10.dp)
                ) {
                    if (displayMode == SubtitleDisplayMode.DUAL || displayMode == SubtitleDisplayMode.THAI_ONLY) {
                        Text(
                            text = activeCue.translatedText ?: "กำลังแปลซับ...",
                            color = Color(0xFFFDE047),
                            fontSize = fontSizeSp.sp,
                            fontWeight = FontWeight.Bold,
                            textAlign = TextAlign.Center
                        )
                    }
                    if (displayMode == SubtitleDisplayMode.DUAL || displayMode == SubtitleDisplayMode.SOURCE_ONLY) {
                        Text(
                            text = activeCue.sourceText,
                            color = Color(0xFFE2E8F0),
                            fontSize = (fontSizeSp - 4).coerceAtLeast(12).sp,
                            textAlign = TextAlign.Center
                        )
                    }
                }
            }
        }
    }

    @Composable
    private fun SmallPillButton(label: String, onClick: () -> Unit) {
        Text(
            text = label,
            color = Color.White,
            fontSize = 12.sp,
            fontWeight = FontWeight.Medium,
            modifier = Modifier
                .clip(RoundedCornerShape(8.dp))
                .background(Color(0xCC1E293B))
                .clickable(onClick = onClick)
                .padding(horizontal = 10.dp, vertical = 6.dp)
        )
    }

    override fun onDestroy() {
        super.onDestroy()
        pipeline.release()
        exoPlayer.release()
    }
}
