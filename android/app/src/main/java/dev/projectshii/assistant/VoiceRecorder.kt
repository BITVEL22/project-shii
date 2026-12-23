package dev.projectshii.assistant

import android.content.Context
import android.media.MediaRecorder
import android.os.Build
import java.io.File

class VoiceRecorder(private val context: Context) {
    private var recorder: MediaRecorder? = null
    private var outputFile: File? = null

    fun start(): File {
        if (recorder != null) throw IllegalStateException("Recorder already running")
        val file = File(context.cacheDir, "shii_voice_${System.currentTimeMillis()}.m4a")
        val engine = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            MediaRecorder(context)
        } else {
            @Suppress("DEPRECATION")
            MediaRecorder()
        }
        try {
            engine.setAudioSource(MediaRecorder.AudioSource.MIC)
            engine.setOutputFormat(MediaRecorder.OutputFormat.MPEG_4)
            engine.setAudioEncoder(MediaRecorder.AudioEncoder.AAC)
            engine.setAudioSamplingRate(44100)
            engine.setAudioEncodingBitRate(96000)
            engine.setOutputFile(file.absolutePath)
            engine.prepare()
            engine.start()
        } catch (error: Exception) {
            engine.release()
            file.delete()
            throw error
        }
        recorder = engine
        outputFile = file
        return file
    }

    fun stop(): File? {
        val engine = recorder ?: return null
        val file = outputFile
        recorder = null
        outputFile = null
        return try {
            engine.stop()
            if (file != null && file.exists() && file.length() > 0) file else null
        } catch (_: RuntimeException) {
            file?.delete()
            null
        } finally {
            engine.release()
        }
    }

    fun cancel() {
        val engine = recorder ?: return
        recorder = null
        outputFile?.delete()
        outputFile = null
        try {
            engine.stop()
        } catch (_: RuntimeException) {
        } finally {
            engine.release()
        }
    }
}
