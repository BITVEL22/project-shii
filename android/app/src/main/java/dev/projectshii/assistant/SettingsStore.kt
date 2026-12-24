package dev.projectshii.assistant

import android.content.Context
import java.util.UUID

class SettingsStore(context: Context) {
    private val prefs = context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)

    var serverUrl: String
        get() = prefs.getString("server_url", DEFAULT_URL)?.trim().orEmpty().ifBlank { DEFAULT_URL }
        set(value) {
            prefs.edit().putString("server_url", value.trim().trimEnd('/')).apply()
        }

    var deviceToken: String
        get() = prefs.getString("device_token", "").orEmpty().trim()
        set(value) {
            prefs.edit().putString("device_token", value.trim()).apply()
        }

    val sessionId: String
        get() {
            val existing = prefs.getString("session_id", null)
            if (!existing.isNullOrBlank()) return existing
            val created = UUID.randomUUID().toString()
            prefs.edit().putString("session_id", created).apply()
            return created
        }

    val isPlaceholderUrl: Boolean
        get() = serverUrl.isBlank() || serverUrl.contains("shii.example.com", ignoreCase = true)

    val isConfigured: Boolean
        get() = deviceToken.isNotBlank() && !isPlaceholderUrl

    fun newSession() {
        prefs.edit().putString("session_id", UUID.randomUUID().toString()).apply()
    }

    var overlayOpacity: Float
        get() = prefs.getFloat("overlay_opacity", 0.92f).coerceIn(0.25f, 1f)
        set(value) {
            prefs.edit().putFloat("overlay_opacity", value.coerceIn(0.25f, 1f)).apply()
        }

    companion object {
        const val PREFS_NAME = "shii_settings"
        const val KEY_OVERLAY_OPACITY = "overlay_opacity"
        const val DEFAULT_URL = "https://shii.example.com"
        const val DEVICE_ID = "android-shii"
    }
}
