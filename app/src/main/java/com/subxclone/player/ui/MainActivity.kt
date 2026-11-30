package com.subxclone.player.ui

import android.net.Uri
import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.compose.setContent
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Button
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.viewinterop.AndroidView
import androidx.lifecycle.lifecycleScope
import androidx.media3.common.MediaItem
import androidx.media3.common.Player
import androidx.media3.exoplayer.ExoPlayer
import androidx.media3.ui.PlayerView
import com.subxclone.player.BuildConfig
import com.subxclone.player.asr.LookAheadSubtitleController
import com.subxclone.player.asr.Mp4PcmLookAheadExtractor
import com.subxclone.player.asr.SenseVoiceRecognizer
import com.subxclone.player.data.translation.HybridGroqTranslator
import com.subxclone.player.data.translation.MlKitOfflineTranslator
import kotlinx.coroutines.delay
import java.io.File

class MainActivity : ComponentActivity() {
    private lateinit var exoPlayer: ExoPlayer
    private lateinit var senseVoice: SenseVoiceRecognizer
    private lateinit var subtitleController: LookAheadSubtitleController
    private var currentVideoUri: Uri? = null

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)

        exoPlayer = ExoPlayer.Builder(this).build()
        val modelDir = File(filesDir, "sensevoice").apply { mkdirs() }
        senseVoice = SenseVoiceRecognizer(modelDir)

        val translator = HybridGroqTranslator(
            groqApiKey = BuildConfig.GROQ_API_KEY,
            fallbackApiKey = BuildConfig.FALLBACK_API_KEY,
            fallbackUncensoredModel = BuildConfig.FALLBACK_MODEL,
            offlineTranslator = MlKitOfflineTranslator()
        )
        subtitleController = LookAheadSubtitleController(
            scope = lifecycleScope,
            extractor = Mp4PcmLookAheadExtractor(applicationContext),
            recognizer = senseVoice,
            translator = translator,
            cacheDir = cacheDir
        )

        exoPlayer.addListener(object : Player.Listener {
            override fun onPositionDiscontinuity(
                oldPosition: Player.PositionInfo,
                newPosition: Player.PositionInfo,
                reason: Int
            ) {
                if (reason == Player.DISCONTINUITY_REASON_SEEK) {
                    currentVideoUri?.let { uri ->
                        subtitleController.startOrSeek(uri, newPosition.positionMs) {
                            exoPlayer.currentPosition
                        }
                    }
                }
            }
        })

        setContent {
            MaterialTheme {
                val cues by subtitleController.cues.collectAsState()
                var playbackPosMs by remember { mutableLongStateOf(0L) }

                LaunchedEffect(Unit) {
                    while (true) {
                        playbackPosMs = exoPlayer.currentPosition
                        delay(100L)
                    }
                }

                val picker = rememberLauncherForActivityResult(
                    contract = ActivityResultContracts.OpenDocument()
                ) { uri: Uri? ->
                    if (uri != null) {
                        currentVideoUri = uri
                        exoPlayer.setMediaItem(MediaItem.fromUri(uri))
                        exoPlayer.prepare()
                        exoPlayer.playWhenReady = true
                        subtitleController.startOrSeek(uri, 0L) { exoPlayer.currentPosition }
                    }
                }

                val activeCue = cues.firstOrNull { playbackPosMs in it.startMs..it.endMs }

                Box(modifier = Modifier.fillMaxSize().background(Color.Black)) {
                    AndroidView(
                        factory = { ctx -> PlayerView(ctx).apply { player = exoPlayer } },
                        modifier = Modifier.fillMaxSize()
                    )

                    Button(
                        onClick = { picker.launch(arrayOf("video/mp4", "video/*")) },
                        modifier = Modifier.align(Alignment.TopEnd).padding(16.dp)
                    ) {
                        Text("เลือกไฟล์ MP4")
                    }

                    if (activeCue != null) {
                        Column(
                            horizontalAlignment = Alignment.CenterHorizontally,
                            modifier = Modifier
                                .align(Alignment.BottomCenter)
                                .padding(bottom = 56.dp, start = 20.dp, end = 20.dp)
                                .background(Color(0xAA000000), RoundedCornerShape(8.dp))
                                .padding(horizontal = 14.dp, vertical = 8.dp)
                        ) {
                            Text(
                                text = activeCue.translatedText ?: activeCue.sourceText,
                                color = Color.Yellow,
                                fontSize = 18.sp,
                                textAlign = TextAlign.Center
                            )
                            Text(
                                text = activeCue.sourceText,
                                color = Color.White.copy(alpha = 0.78f),
                                fontSize = 13.sp,
                                textAlign = TextAlign.Center
                            )
                        }
                    }
                }
            }
        }
    }

    override fun onDestroy() {
        super.onDestroy()
        exoPlayer.release()
        senseVoice.release()
    }
}
