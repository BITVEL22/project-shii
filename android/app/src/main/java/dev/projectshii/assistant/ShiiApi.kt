package dev.projectshii.assistant

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.MultipartBody
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.asRequestBody
import okhttp3.RequestBody.Companion.toRequestBody
import org.json.JSONObject
import java.io.File
import java.io.IOException
import java.util.concurrent.TimeUnit

data class SttResult(val text: String, val language: String?)

class ShiiApi(private val store: SettingsStore) {
    private val client = OkHttpClient.Builder()
        .connectTimeout(15, TimeUnit.SECONDS)
        .readTimeout(180, TimeUnit.SECONDS)
        .writeTimeout(60, TimeUnit.SECONDS)
        .build()

    private fun url(path: String): String = store.serverUrl.trimEnd('/') + path

    private fun authHeader(): String = "Bearer ${store.deviceToken}"

    suspend fun health(): String = withContext(Dispatchers.IO) {
        val request = Request.Builder()
            .url(url("/health"))
            .header("Authorization", authHeader())
            .get()
            .build()
        client.newCall(request).execute().use { response ->
            val body = response.body?.string().orEmpty()
            if (!response.isSuccessful) throw IOException("HTTP ${response.code}: ${body.take(200)}")
            body
        }
    }

    suspend fun transcribe(file: File, language: String = "auto"): SttResult = withContext(Dispatchers.IO) {
        val body = MultipartBody.Builder()
            .setType(MultipartBody.FORM)
            .addFormDataPart("language", language)
            .addFormDataPart(
                "audio",
                file.name,
                file.asRequestBody("audio/mp4".toMediaType())
            )
            .build()
        val request = Request.Builder()
            .url(url("/stt"))
            .header("Authorization", authHeader())
            .post(body)
            .build()
        client.newCall(request).execute().use { response ->
            val raw = response.body?.string().orEmpty()
            if (!response.isSuccessful) throw IOException("HTTP ${response.code}: ${raw.take(300)}")
            val json = JSONObject(raw)
            SttResult(
                text = json.optString("text", "").trim(),
                language = json.optString("language", "").ifBlank { null }
            )
        }
    }

    suspend fun chat(text: String, sessionId: String): String = withContext(Dispatchers.IO) {
        val payload = JSONObject()
            .put("text", text)
            .put("session_id", sessionId)
            .put("device_id", SettingsStore.DEVICE_ID)
            .put("stream", false)
            .toString()
        val request = Request.Builder()
            .url(url("/api/chat"))
            .header("Authorization", authHeader())
            .header("X-Shii-Device-Id", SettingsStore.DEVICE_ID)
            .post(payload.toRequestBody("application/json; charset=utf-8".toMediaType()))
            .build()
        client.newCall(request).execute().use { response ->
            val raw = response.body?.string().orEmpty()
            if (!response.isSuccessful) throw IOException("HTTP ${response.code}: ${raw.take(300)}")
            val json = JSONObject(raw)
            val content = json.optJSONArray("choices")
                ?.optJSONObject(0)
                ?.optJSONObject("message")
                ?.optString("content", "")
                ?.trim()
                .orEmpty()
            content.ifBlank { "(Shii tidak mengembalikan jawaban)" }
        }
    }
}
