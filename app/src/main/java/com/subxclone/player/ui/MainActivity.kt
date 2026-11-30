package com.subxclone.player.ui

import android.content.pm.ActivityInfo
import android.net.Uri
import android.os.Bundle
import android.widget.Toast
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
import com.subxclone.player.data.translation.SubtitleWordExplainer
import com.subxclone.player.data.translation.WordBreakdownResult
import com.subxclone.player.domain.model.SrtCacheManager
import com.subxclone.player.domain.model.SubtitleCue
import com.subxclone.player.domain.model.SubtitleDisplayMode
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import java.io.File
import java.util.Locale
import java.util.concurrent.atomic.AtomicLong

private enum class AppScreen { DASHBOARD, SETTINGS, PLAYER }

class MainActivity : ComponentActivity() {
    private lateinit var exoPlayer: ExoPlayer
    private lateinit var pipeline: SenseVoicePipeline
    private lateinit var settingsStore: ApiKeySettingsStore
    private lateinit var modelDownloader: ModelDownloadManager
    private lateinit var wordExplainer: SubtitleWordExplainer
    private var currentUri: Uri? = null
    private var currentSrtFile: File? = null
    private var isLandscapeLocked = false

    // Thread-safety contract: ExoPlayer is touched ONLY on main. Background coroutines read this mirror.
    private val playbackPosMs = AtomicLong(0L)

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        enableEdgeToEdge()

        exoPlayer = ExoPlayer.Builder(this).build()
        settingsStore = ApiKeySettingsStore(this)
        wordExplainer = SubtitleWordExplainer(settingsStore)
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
                    if (uri.scheme == "http" || uri.scheme == "https") return
                    val srt = currentSrtFile ?: return
                    playbackPosMs.set(newPos.positionMs)
                    pipeline.startOrSeek(uri, newPos.positionMs, srt) { playbackPosMs.get() }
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
                SubXProApp()
            }
        }
    }

    private fun toggleOrientation() {
        isLandscapeLocked = !isLandscapeLocked
        requestedOrientation = if (isLandscapeLocked) {
            ActivityInfo.SCREEN_ORIENTATION_SENSOR_LANDSCAPE
        } else {
            ActivityInfo.SCREEN_ORIENTATION_UNSPECIFIED
        }
    }

    @Composable
    private fun SubXProApp() {
        var screen by remember { mutableStateOf(AppScreen.DASHBOARD) }
        var displayMode by remember { mutableStateOf(SubtitleDisplayMode.DUAL) }
        var fontSizeSp by remember { mutableIntStateOf(19) }
        var subtitleOffsetMs by remember { mutableLongStateOf(0L) }
        var keyCountRefreshTick by remember { mutableIntStateOf(0) }
        var streamUrlInput by remember { mutableStateOf("") }
        var externalImportedCues by remember { mutableStateOf<List<SubtitleCue>?>(null) }

        var inspectedCue by remember { mutableStateOf<SubtitleCue?>(null) }
        var inspectLoading by remember { mutableStateOf(false) }
        var inspectResult by remember { mutableStateOf<WordBreakdownResult?>(null) }

        val pipelineCues by pipeline.cues.collectAsState()
        val activeCueList = externalImportedCues ?: pipelineCues
        val pipelineStatus by pipeline.statusText.collectAsState()
        val dlState by modelDownloader.state.collectAsState()
        var posMs by remember { mutableLongStateOf(0L) }

        val groqKeyCount = remember(keyCountRefreshTick) { settingsStore.getParsedGroqKeys().size }
        val fallbackKeyCount = remember(keyCountRefreshTick) { settingsStore.getFallbackConfig().apiKeys.size }

        val videoPicker = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocument()) { uri ->
            if (uri != null) {
                externalImportedCues = null
                subtitleOffsetMs = 0L
                currentUri = uri
                val cacheDir = File(filesDir, "srt_cache").apply { mkdirs() }
                val srt = File(cacheDir, "sub_${uri.toString().hashCode().toUInt()}.srt")
                currentSrtFile = srt

                pipeline.resetForNewVideo()
                exoPlayer.setMediaItem(MediaItem.fromUri(uri))
                exoPlayer.prepare()
                exoPlayer.playWhenReady = true
                playbackPosMs.set(0L)
                pipeline.startOrSeek(uri, 0L, srt) { playbackPosMs.get() }
                screen = AppScreen.PLAYER
            }
        }

        val srtExportLauncher = rememberLauncherForActivityResult(
            ActivityResultContracts.CreateDocument("application/x-subrip")
        ) { targetUri ->
            if (targetUri != null && activeCueList.isNotEmpty()) {
                runCatching {
                    val tmp = File(cacheDir, "export_temp.srt")
                    SrtCacheManager.exportToSrt(activeCueList, tmp)
                    contentResolver.openOutputStream(targetUri)?.use { out ->
                        tmp.inputStream().use { it.copyTo(out) }
                    }
                    Toast.makeText(this@MainActivity, "บันทึกไฟล์ .srt สำเร็จ!", Toast.LENGTH_SHORT).show()
                }
            }
        }

        val srtImportLauncher = rememberLauncherForActivityResult(
            ActivityResultContracts.OpenDocument()
        ) { srtUri ->
            if (srtUri != null) {
                runCatching {
                    val tmp = File(cacheDir, "import_temp.srt")
                    contentResolver.openInputStream(srtUri)?.use { input ->
                        tmp.outputStream().use { input.copyTo(it) }
                    }
                    val loaded = SrtCacheManager.loadFromSrt(tmp)
                    if (loaded.isNotEmpty()) {
                        externalImportedCues = loaded
                        Toast.makeText(this@MainActivity, "นำเข้าซับ ${loaded.size} ประโยคแล้ว", Toast.LENGTH_SHORT).show()
                    }
                }
            }
        }

        LaunchedEffect(screen) {
            while (screen == AppScreen.PLAYER) {
                val p = exoPlayer.currentPosition   // main thread
                posMs = p
                playbackPosMs.set(p)
                delay(80L)
            }
        }

        BackHandler(enabled = screen != AppScreen.DASHBOARD) {
            if (screen == AppScreen.PLAYER) {
                exoPlayer.pause()
                if (isLandscapeLocked) toggleOrientation()
            }
            screen = AppScreen.DASHBOARD
        }

        when (screen) {
            AppScreen.DASHBOARD -> DashboardScreen(
                dlState = dlState,
                groqKeyCount = groqKeyCount,
                fallbackKeyCount = fallbackKeyCount,
                cachedSrtCount = File(filesDir, "srt_cache").listFiles()?.size ?: 0,
                streamUrlInput = streamUrlInput,
                onStreamUrlChange = { streamUrlInput = it },
                onPlayStreamUrl = {
                    val clean = streamUrlInput.trim()
                    if (clean.startsWith("http")) {
                        val uri = Uri.parse(clean)
                        currentUri = uri
                        externalImportedCues = null
                        pipeline.resetForNewVideo()
                        exoPlayer.setMediaItem(MediaItem.fromUri(uri))
                        exoPlayer.prepare()
                        exoPlayer.playWhenReady = true
                        screen = AppScreen.PLAYER
                    }
                },
                onDownloadModel = {
                    lifecycleScope.launch {
                        modelDownloader.downloadSenseVoiceModel {
                            pipeline.reloadModelIfAvailable()
                        }
                    }
                },
                onOpenSettings = { screen = AppScreen.SETTINGS },
                onPickVideo = { videoPicker.launch(arrayOf("video/*")) },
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

            AppScreen.PLAYER -> VideoPlayerProScreen(
                cues = activeCueList,
                posMs = posMs,
                subtitleOffsetMs = subtitleOffsetMs,
                statusText = if (externalImportedCues != null) "ซับนำเข้า (${activeCueList.size} ประโยค)" else pipelineStatus,
                displayMode = displayMode,
                fontSizeSp = fontSizeSp,
                onCycleMode = {
                    val modes = SubtitleDisplayMode.entries
                    displayMode = modes[(displayMode.ordinal + 1) % modes.size]
                },
                onFontSmaller = { fontSizeSp = (fontSizeSp - 2).coerceAtLeast(13) },
                onFontLarger = { fontSizeSp = (fontSizeSp + 2).coerceAtMost(30) },
                onOffsetMinus = { subtitleOffsetMs -= 500L },
                onOffsetPlus = { subtitleOffsetMs += 500L },
                onToggleRotate = { toggleOrientation() },
                onExportSrt = { srtExportLauncher.launch("subx_translated.srt") },
                onImportSrt = { srtImportLauncher.launch(arrayOf("*/*")) },
                onTapSubtitle = { cue ->
                    exoPlayer.pause()
                    inspectedCue = cue
                    inspectLoading = true
                    inspectResult = null
                    lifecycleScope.launch {
                        inspectResult = wordExplainer.explainCue(cue)
                        inspectLoading = false
                    }
                },
                onBackHome = {
                    exoPlayer.pause()
                    if (isLandscapeLocked) toggleOrientation()
                    screen = AppScreen.DASHBOARD
                }
            )
        }

        // หน้าต่างวิเคราะห์คำศัพท์รายคำสไตล์ SubX เมื่อแตะประโยคซับ
        inspectedCue?.let { cue ->
            AlertDialog(
                onDismissRequest = {
                    inspectedCue = null
                    exoPlayer.play()
                },
                title = { Text(cue.sourceText, fontWeight = FontWeight.Bold, fontSize = 18.sp) },
                text = {
                    Column(
                        modifier = Modifier.verticalScroll(rememberScrollState()),
                        verticalArrangement = Arrangement.spacedBy(8.dp)
                    ) {
                        if (inspectLoading) {
                            Text("กำลังแยกคำอ่านและศัพท์รายคำด้วย AI...", color = Color(0xFF38BDF8))
                        } else {
                            inspectResult?.let { res ->
                                if (res.reading.isNotBlank()) {
                                    Text("คำอ่าน: ${res.reading}", color = Color(0xFFFDE047), fontWeight = FontWeight.SemiBold)
                                }
                                Text("คำแปล: ${res.meaningThai}", color = Color.White)
                                if (res.vocabList.isNotEmpty()) {
                                    HorizontalDivider(color = Color(0xFF334155))
                                    Text("ศัพท์สำคัญในประโยค:", fontWeight = FontWeight.Bold, color = Color(0xFF94A3B8))
                                    res.vocabList.forEach { item ->
                                        Text("• $item", fontSize = 13.sp, color = Color(0xFFE2E8F0))
                                    }
                                }
                            }
                        }
                    }
                },
                confirmButton = {
                    Button(onClick = {
                        inspectedCue = null
                        exoPlayer.play()
                    }) {
                        Text("เล่นวิดีโอต่อ")
                    }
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
        streamUrlInput: String,
        onStreamUrlChange: (String) -> Unit,
        onPlayStreamUrl: () -> Unit,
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
            Text("SubX AI Player v2.0 Pro", color = Color.White, fontSize = 26.sp, fontWeight = FontWeight.Bold)
            Text(
                "ซับ AI เรียลไทม์ จีน•ญี่ปุ่น•เกาหลี → ไทย | แตะซับดูคำศัพท์ | ส่งออก .SRT | สลับหลายคีย์",
                color = Color(0xFF94A3B8),
                fontSize = 13.sp
            )

            // การ์ด 1: โมเดล SenseVoice INT8
            Surface(shape = RoundedCornerShape(16.dp), color = MaterialTheme.colorScheme.surface, modifier = Modifier.fillMaxWidth()) {
                Column(modifier = Modifier.padding(18.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
                    Row(horizontalArrangement = Arrangement.SpaceBetween, modifier = Modifier.fillMaxWidth()) {
                        Text("1. โมเดล SenseVoice CJK", color = Color.White, fontWeight = FontWeight.SemiBold, fontSize = 16.sp)
                        Text(
                            text = if (dlState.isInstalled) "✓ ติดตั้งแล้ว" else "ยังไม่ติดตั้ง",
                            color = if (dlState.isInstalled) Color(0xFF4ADE80) else Color(0xFFFBBF24),
                            fontWeight = FontWeight.Bold,
                            fontSize = 13.sp
                        )
                    }
                    if (dlState.isDownloading) {
                        Box(modifier = Modifier.fillMaxWidth().height(10.dp).clip(RoundedCornerShape(5.dp)).background(Color(0xFF334155))) {
                            Box(modifier = Modifier.fillMaxWidth((dlState.progressPercent / 100f).coerceIn(0.02f, 1f)).fillMaxHeight().background(Color(0xFF38BDF8)))
                        }
                        Text(
                            "กำลังดาวน์โหลด... ${dlState.progressPercent}% (${String.format(Locale.US, "%.1f", dlState.downloadedMb)} / ${String.format(Locale.US, "%.1f", dlState.totalMb)} MB)",
                            color = Color(0xFF38BDF8),
                            fontSize = 13.sp
                        )
                    } else if (!dlState.isInstalled) {
                        Button(onClick = onDownloadModel, modifier = Modifier.fillMaxWidth(), shape = RoundedCornerShape(12.dp)) {
                            Text("⬇ ดาวน์โหลดโมเดล SenseVoice CJK (~228 MB)", fontWeight = FontWeight.Bold)
                        }
                    } else {
                        Text("พร้อมถอดเสียง CJK ความเร็วสูงในเครื่องแบบไม่ต้องต่อเน็ต", color = Color(0xFFCBD5E1), fontSize = 13.sp)
                    }
                    dlState.errorMessage?.let { Text(it, color = Color(0xFFF87171), fontSize = 12.sp) }
                }
            }

            // การ์ด 2: Multi-Key Settings
            Surface(shape = RoundedCornerShape(16.dp), color = MaterialTheme.colorScheme.surface, modifier = Modifier.fillMaxWidth()) {
                Column(modifier = Modifier.padding(18.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
                    Row(horizontalArrangement = Arrangement.SpaceBetween, modifier = Modifier.fillMaxWidth()) {
                        Text("2. ระบบแปล Multi-Key & 18+", color = Color.White, fontWeight = FontWeight.SemiBold, fontSize = 16.sp)
                        Text(
                            text = if (groqKeyCount > 0) "Groq $groqKeyCount คีย์" else "โหมดออฟไลน์",
                            color = if (groqKeyCount > 0) Color(0xFF38BDF8) else Color(0xFFFBBF24),
                            fontWeight = FontWeight.Bold,
                            fontSize = 13.sp
                        )
                    }
                    Text(
                        "Groq Active: $groqKeyCount คีย์ (~${groqKeyCount * 30} ครั้ง/นาที) | สำรอง 18+: ${if (fallbackKeyCount > 0) "$fallbackKeyCount คีย์" else "ML Kit อัตโนมัติ"}",
                        color = Color(0xFFCBD5E1),
                        fontSize = 13.sp
                    )
                    OutlinedButton(onClick = onOpenSettings, modifier = Modifier.fillMaxWidth(), shape = RoundedCornerShape(12.dp)) {
                        Text("⚙ ตั้งค่า / เพิ่ม API Key หลายตัวในแอป")
                    }
                }
            }

            // การ์ด 3: เปิดไฟล์วิดีโอในเครื่อง หรือ ลิงก์สตรีม MP4/M3U8
            Surface(shape = RoundedCornerShape(16.dp), color = Color(0xFF1E293B), modifier = Modifier.fillMaxWidth()) {
                Column(modifier = Modifier.padding(20.dp), verticalArrangement = Arrangement.spacedBy(12.dp)) {
                    Text("3. เลือกวิดีโอในเครื่อง หรือ ลิงก์สตรีม", color = Color.White, fontWeight = FontWeight.Bold, fontSize = 18.sp)
                    Text("แคชไฟล์ซับสะสมในเครื่องแล้ว $cachedSrtCount เรื่อง (กดส่งออกไฟล์ .srt ได้ในหน้าเล่น)", color = Color(0xFF94A3B8), fontSize = 13.sp)
                    Button(
                        onClick = onPickVideo,
                        modifier = Modifier.fillMaxWidth().height(54.dp),
                        shape = RoundedCornerShape(14.dp)
                    ) {
                        Text("🎬 เลือกไฟล์วิดีโอ MP4 ในเครื่อง", fontSize = 16.sp, fontWeight = FontWeight.Bold)
                    }
                    if (onResumePlayer != null) {
                        OutlinedButton(onClick = onResumePlayer, modifier = Modifier.fillMaxWidth(), shape = RoundedCornerShape(12.dp)) {
                            Text("▶ กลับไปเล่นคลิปที่เปิดค้างไว้")
                        }
                    }
                    HorizontalDivider(color = Color(0xFF334155))
                    OutlinedTextField(
                        value = streamUrlInput,
                        onValueChange = onStreamUrlChange,
                        label = { Text("วางลิงก์วิดีโอตรง (.mp4 / .m3u8)") },
                        modifier = Modifier.fillMaxWidth(),
                        singleLine = true
                    )
                    if (streamUrlInput.isNotBlank()) {
                        OutlinedButton(onClick = onPlayStreamUrl, modifier = Modifier.fillMaxWidth(), shape = RoundedCornerShape(12.dp)) {
                            Text("🌐 เปิดสตรีมลิงก์วิดีโอ (นำเข้าซับ .srt เสริมได้)")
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
            Text("ตั้งค่า API Key (วางได้ไม่จำกัดคีย์)", color = Color.White, fontSize = 22.sp, fontWeight = FontWeight.Bold)
            Text("คั่นแต่ละคีย์ด้วยลูกน้ำ (,) หรือกดขึ้นบรรทัดใหม่ แอปจะสลับหมุนเวียนคีย์ให้อัตโนมัติ", color = Color(0xFF94A3B8), fontSize = 13.sp)

            OutlinedTextField(
                value = groqKeysText,
                onValueChange = { groqKeysText = it },
                label = { Text("Groq API Keys (gsk_...)") },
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
                label = { Text("ชื่อโมเดลสำรอง 18+") },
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
                OutlinedButton(onClick = onCancel, modifier = Modifier.weight(1f)) { Text("ยกเลิก") }
                Button(
                    onClick = {
                        store.saveSettings(groqKeysText, fbKeysText, fbModel, fbUrl)
                        onSaved()
                    },
                    modifier = Modifier.weight(1f)
                ) { Text("บันทึกคีย์", fontWeight = FontWeight.Bold) }
            }
        }
    }

    @Composable
    private fun VideoPlayerProScreen(
        cues: List<SubtitleCue>,
        posMs: Long,
        subtitleOffsetMs: Long,
        statusText: String,
        displayMode: SubtitleDisplayMode,
        fontSizeSp: Int,
        onCycleMode: () -> Unit,
        onFontSmaller: () -> Unit,
        onFontLarger: () -> Unit,
        onOffsetMinus: () -> Unit,
        onOffsetPlus: () -> Unit,
        onToggleRotate: () -> Unit,
        onExportSrt: () -> Unit,
        onImportSrt: () -> Unit,
        onTapSubtitle: (SubtitleCue) -> Unit,
        onBackHome: () -> Unit
    ) {
        val shiftedPos = posMs - subtitleOffsetMs
        val activeCue = cues.lastOrNull { shiftedPos in it.startMs..(it.endMs + 350L) }
        var showToolsRow by remember { mutableStateOf(true) }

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

            Column(
                modifier = Modifier
                    .align(Alignment.TopCenter)
                    .fillMaxWidth()
                    .statusBarsPadding()
                    .padding(horizontal = 10.dp, vertical = 6.dp),
                verticalArrangement = Arrangement.spacedBy(6.dp)
            ) {
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.SpaceBetween,
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    Row(horizontalArrangement = Arrangement.spacedBy(6.dp), verticalAlignment = Alignment.CenterVertically) {
                        SmallPillButton("◀ หน้าหลัก", onBackHome)
                        Text(
                            text = statusText,
                            color = Color(0xFF7DD3FC),
                            fontSize = 11.sp,
                            modifier = Modifier
                                .background(Color(0xB30F172A), RoundedCornerShape(8.dp))
                                .padding(horizontal = 8.dp, vertical = 5.dp)
                        )
                    }
                    Row(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                        SmallPillButton("หมุนจอ", onToggleRotate)
                        SmallPillButton(if (showToolsRow) "ซ่อนปุ่ม" else "เครื่องมือซับ") { showToolsRow = !showToolsRow }
                    }
                }

                if (showToolsRow) {
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.spacedBy(6.dp),
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        SmallPillButton(displayMode.label, onCycleMode)
                        SmallPillButton("A-", onFontSmaller)
                        SmallPillButton("A+", onFontLarger)
                        SmallPillButton("-0.5s", onOffsetMinus)
                        SmallPillButton("+0.5s", onOffsetPlus)
                        SmallPillButton("บันทึก .SRT", onExportSrt)
                        SmallPillButton("นำเข้า .SRT", onImportSrt)
                    }
                }
            }

            // กล่องแสดงซับไตเติล (แตะที่ประโยคซับเพื่อเปิดพจนานุกรม AI รายคำสไตล์ SubX!)
            if (displayMode != SubtitleDisplayMode.OFF && activeCue != null) {
                Column(
                    horizontalAlignment = Alignment.CenterHorizontally,
                    modifier = Modifier
                        .align(Alignment.BottomCenter)
                        .navigationBarsPadding()
                        .padding(bottom = 76.dp, start = 20.dp, end = 20.dp)
                        .clip(RoundedCornerShape(12.dp))
                        .background(Color(0xBF090D16))
                        .clickable { onTapSubtitle(activeCue) }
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
            fontSize = 11.sp,
            fontWeight = FontWeight.Medium,
            modifier = Modifier
                .clip(RoundedCornerShape(8.dp))
                .background(Color(0xCC1E293B))
                .clickable(onClick = onClick)
                .padding(horizontal = 9.dp, vertical = 5.dp)
        )
    }

    override fun onDestroy() {
        super.onDestroy()
        pipeline.release()
        exoPlayer.release()
    }
}
