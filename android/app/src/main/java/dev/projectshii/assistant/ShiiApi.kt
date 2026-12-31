package dev.projectshii.assistant

import android.util.Base64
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

data class AgentProfile(
    val profile: String,
    val model: String?,
    val provider: String?,
    val hasKey: Boolean
)

data class ConfigInfo(
    val profile: String,
    val modelAlias: String?,
    val model: String?,
    val provider: String?,
    val profiles: List<AgentProfile>
)

class ShiiApi(private val store: SettingsStore) {
    private val client = OkHttpClient.Builder()
        .connectTimeout(15, TimeUnit.SECONDS)
        .readTimeout(180, TimeUnit.SECONDS)
        .writeTimeout(60, TimeUnit.SECONDS)
        .build()

    private fun url(path: String): String {
        val base = store.serverUrl.trimEnd('/')
        if (base.isBlank() || base.contains("shii.example.com", ignoreCase = true)) {
            throw IOException("Server URL belum diatur. Buka Pengaturan dan isi URL server.")
        }
        return base + path
    }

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

    suspend fun synthesize(text: String, language: String?): ByteArray = withContext(Dispatchers.IO) {
        val payload = JSONObject()
            .put("text", text)
            .put("language", language ?: "auto")
            .toString()
        val request = Request.Builder()
            .url(url("/tts"))
            .header("Authorization", authHeader())
            .post(payload.toRequestBody("application/json; charset=utf-8".toMediaType()))
            .build()
        client.newCall(request).execute().use { response ->
            if (!response.isSuccessful) {
                val raw = response.body?.string().orEmpty()
                throw IOException("HTTP ${response.code}: ${raw.take(300)}")
            }
            response.body?.bytes() ?: throw IOException("empty TTS response")
        }
    }

    suspend fun askVision(image: ByteArray, prompt: String): String = withContext(Dispatchers.IO) {
        val payload = JSONObject()
            .put("image_base64", Base64.encodeToString(image, Base64.NO_WRAP))
            .put("prompt", prompt)
            .put("mime_type", "image/jpeg")
            .toString()
        val request = Request.Builder()
            .url(url("/vision"))
            .header("Authorization", authHeader())
            .post(payload.toRequestBody("application/json; charset=utf-8".toMediaType()))
            .build()
        client.newCall(request).execute().use { response ->
            val raw = response.body?.string().orEmpty()
            if (!response.isSuccessful) throw IOException("HTTP ${response.code}: ${raw.take(300)}")
            val text = JSONObject(raw).optString("text", "").trim()
            text.ifBlank { "(Shii tidak mengembalikan jawaban)" }
        }
    }

    suspend fun getConfig(): ConfigInfo = withContext(Dispatchers.IO) {
        val request = Request.Builder()
            .url(url("/api/config"))
            .header("Authorization", authHeader())
            .get()
            .build()
        client.newCall(request).execute().use { response ->
            val raw = response.body?.string().orEmpty()
            if (!response.isSuccessful) throw IOException("HTTP ${response.code}: ${raw.take(300)}")
            parseConfig(JSONObject(raw))
        }
    }

    suspend fun switchAgent(profile: String): ConfigInfo = withContext(Dispatchers.IO) {
        val payload = JSONObject().put("profile", profile).toString()
        val request = Request.Builder()
            .url(url("/api/config/agent"))
            .header("Authorization", authHeader())
            .post(payload.toRequestBody("application/json; charset=utf-8".toMediaType()))
            .build()
        client.newCall(request).execute().use { response ->
            val raw = response.body?.string().orEmpty()
            if (!response.isSuccessful) throw IOException("HTTP ${response.code}: ${raw.take(300)}")
            parseConfig(JSONObject(raw))
        }
    }

    private fun parseConfig(json: JSONObject): ConfigInfo {
        val profiles = mutableListOf<AgentProfile>()
        val array = json.optJSONArray("profiles")
        if (array != null) {
            for (i in 0 until array.length()) {
                val item = array.optJSONObject(i) ?: continue
                profiles.add(
                    AgentProfile(
                        profile = item.optString("profile"),
                        model = item.optString("model").ifBlank { null },
                        provider = item.optString("provider_name").ifBlank { item.optString("provider") }.ifBlank { null },
                        hasKey = item.optBoolean("has_key", false)
                    )
                )
            }
        }
        return ConfigInfo(
            profile = json.optString("profile", "shii"),
            modelAlias = json.optString("model_alias").ifBlank { null },
            model = json.optString("model").ifBlank { null },
            provider = json.optString("provider").ifBlank { null },
            profiles = profiles
        )
    }
}
