package dev.projectshii.assistant

import android.content.Context
import android.media.MediaPlayer
import android.speech.tts.TextToSpeech
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch
import java.io.File
import java.util.Locale

class TtsController(
    context: Context,
    private val api: ShiiApi,
    private val store: SettingsStore
) {
    private val appContext = context.applicationContext
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    private var engine: TextToSpeech? = null
    private var ready = false
    private var player: MediaPlayer? = null

    init {
        engine = TextToSpeech(appContext) { status ->
            ready = status == TextToSpeech.SUCCESS
        }
    }

    fun speak(text: String, language: String?) {
        if (text.isBlank()) return
        stop()
        scope.launch {
            val usedServer = try {
                if (store.deviceToken.isBlank()) {
                    false
                } else {
                    val audio = api.synthesize(text, language)
                    playWav(audio)
                    true
                }
            } catch (_: Exception) {
                false
            }
            if (!usedServer) speakLocal(text, language)
        }
    }

    private fun playWav(bytes: ByteArray) {
        val file = File(appContext.cacheDir, "shii_reply.wav")
        file.writeBytes(bytes)
        player?.release()
        player = MediaPlayer().apply {
            setDataSource(file.absolutePath)
            setOnCompletionListener { mp ->
                mp.release()
                if (player === mp) player = null
            }
            setOnErrorListener { mp, _, _ ->
                mp.release()
                if (player === mp) player = null
                true
            }
            prepare()
            start()
        }
    }

    private fun speakLocal(text: String, language: String?) {
        val tts = engine ?: return
        if (!ready) return
        val locale = if (language?.startsWith("id", ignoreCase = true) == true) {
            Locale("id", "ID")
        } else {
            Locale.US
        }
        tts.language = locale
        tts.speak(text, TextToSpeech.QUEUE_FLUSH, null, "shii-reply")
    }

    fun stop() {
        engine?.stop()
        player?.let { mp ->
            try {
                if (mp.isPlaying) mp.stop()
            } catch (_: Exception) {
            }
            mp.release()
        }
        player = null
    }

    fun shutdown() {
        stop()
        engine?.shutdown()
        engine = null
        ready = false
        scope.cancel()
    }
}
