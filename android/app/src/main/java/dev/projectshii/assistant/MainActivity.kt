package dev.projectshii.assistant

import android.Manifest
import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.provider.Settings
import androidx.activity.ComponentActivity
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.statusBarsPadding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.darkColorScheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateListOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.core.content.ContextCompat
import kotlinx.coroutines.launch

private data class ChatMessage(val role: String, val text: String)

class MainActivity : ComponentActivity() {
    private lateinit var store: SettingsStore
    private lateinit var api: ShiiApi
    private lateinit var recorder: VoiceRecorder
    private lateinit var tts: TtsController
    private val overlayAllowed = mutableStateOf(false)

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        enableEdgeToEdge()
        store = SettingsStore(this)
        api = ShiiApi(store)
        recorder = VoiceRecorder(this)
        tts = TtsController(this)
        setContent {
            val canOverlay by overlayAllowed
            ShiiTheme {
                ShiiScreen(
                    store = store,
                    api = api,
                    recorder = recorder,
                    tts = tts,
                    overlayAllowed = canOverlay,
                    onRefreshOverlayPermission = { overlayAllowed.value = Settings.canDrawOverlays(this) }
                )
            }
        }
    }

    override fun onResume() {
        super.onResume()
        overlayAllowed.value = Settings.canDrawOverlays(this)
    }

    override fun onDestroy() {
        tts.shutdown()
        super.onDestroy()
    }
}

@Composable
private fun ShiiTheme(content: @Composable () -> Unit) {
    MaterialTheme(
        colorScheme = darkColorScheme(
            primary = Color(0xFF6EE7F9),
            onPrimary = Color(0xFF0B1020),
            background = Color(0xFF0B1020),
            surface = Color(0xFF121A2E),
            onBackground = Color(0xFFE5E7EB),
            onSurface = Color(0xFFE5E7EB)
        ),
        content = content
    )
}

@Composable
private fun ShiiScreen(
    store: SettingsStore,
    api: ShiiApi,
    recorder: VoiceRecorder,
    tts: TtsController,
    overlayAllowed: Boolean,
    onRefreshOverlayPermission: () -> Unit
) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()

    var serverUrl by remember { mutableStateOf(store.serverUrl) }
    var token by remember { mutableStateOf(store.deviceToken) }
    var showSettings by remember { mutableStateOf(store.deviceToken.isBlank()) }
    var input by remember { mutableStateOf("") }
    var busy by remember { mutableStateOf(false) }
    var recording by remember { mutableStateOf(false) }
    var overlayStarted by remember { mutableStateOf(false) }
    var status by remember {
        mutableStateOf(if (store.deviceToken.isBlank()) "Token belum diatur" else "Siap")
    }
    var lastLanguage by remember { mutableStateOf("en") }
    val messages = remember { mutableStateListOf<ChatMessage>() }

    fun beginRecording() {
        if (busy) return
        try {
            recorder.start()
            recording = true
            status = "Mendengarkan..."
        } catch (error: Exception) {
            status = "Gagal merekam: ${error.message}"
        }
    }

    fun askShii(text: String) {
        if (busy || text.isBlank()) return
        if (token.isBlank()) {
            status = "Atur token dulu"
            showSettings = true
            return
        }
        messages.add(ChatMessage("user", text.trim()))
        input = ""
        busy = true
        status = "Shii sedang berpikir..."
        scope.launch {
            try {
                val reply = api.chat(text.trim(), store.sessionId)
                messages.add(ChatMessage("assistant", reply))
                tts.speak(reply, lastLanguage)
                status = "Siap"
            } catch (error: Exception) {
                val message = "Gagal: ${error.message}"
                messages.add(ChatMessage("assistant", message))
                status = message
            } finally {
                busy = false
            }
        }
    }

    fun stopAndTranscribe() {
        val file = recorder.stop()
        recording = false
        if (file == null) {
            status = "Rekaman terlalu pendek"
            return
        }
        busy = true
        status = "Mentranskripsi suara..."
        scope.launch {
            try {
                val result = api.transcribe(file)
                if (result.text.isBlank()) {
                    status = "Suara tidak terdengar"
                    return@launch
                }
                lastLanguage = result.language ?: "en"
                messages.add(ChatMessage("user", result.text))
                status = "Shii sedang berpikir..."
                val reply = api.chat(result.text, store.sessionId)
                messages.add(ChatMessage("assistant", reply))
                tts.speak(reply, lastLanguage)
                status = "Siap"
            } catch (error: Exception) {
                val message = "Gagal: ${error.message}"
                messages.add(ChatMessage("assistant", message))
                status = message
            } finally {
                busy = false
            }
        }
    }

    val audioPermission = rememberLauncherForActivityResult(
        ActivityResultContracts.RequestPermission()
    ) { granted ->
        if (granted) beginRecording() else status = "Izin mikrofon ditolak"
    }

    fun toggleRecording() {
        if (busy) return
        if (recording) {
            stopAndTranscribe()
            return
        }
        val granted = ContextCompat.checkSelfPermission(context, Manifest.permission.RECORD_AUDIO) ==
            PackageManager.PERMISSION_GRANTED
        if (granted) beginRecording() else audioPermission.launch(Manifest.permission.RECORD_AUDIO)
    }

    fun openOverlay() {
        if (!overlayAllowed) {
            context.startActivity(
                Intent(
                    Settings.ACTION_MANAGE_OVERLAY_PERMISSION,
                    Uri.parse("package:${context.packageName}")
                )
            )
            return
        }
        ContextCompat.startForegroundService(context, Intent(context, EyeOverlayService::class.java))
        overlayStarted = true
        status = "Mata Shii aktif"
    }

    Surface(modifier = Modifier.fillMaxSize(), color = MaterialTheme.colorScheme.background) {
        Column(
            modifier = Modifier
                .fillMaxSize()
                .statusBarsPadding()
                .navigationBarsPadding()
                .imePadding()
        ) {
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(horizontal = 16.dp, vertical = 12.dp),
                verticalAlignment = Alignment.CenterVertically
            ) {
                Column(modifier = Modifier.weight(1f)) {
                    Text(
                        text = "Shii",
                        style = MaterialTheme.typography.headlineMedium,
                        fontWeight = FontWeight.Bold,
                        color = MaterialTheme.colorScheme.primary
                    )
                    Text(
                        text = "System Handling Interpretation Interface",
                        style = MaterialTheme.typography.labelSmall,
                        color = MaterialTheme.colorScheme.onBackground.copy(alpha = 0.65f)
                    )
                }
                TextButton(onClick = { showSettings = true }) {
                    Text("Pengaturan")
                }
            }

            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(horizontal = 16.dp),
                verticalAlignment = Alignment.CenterVertically
            ) {
                if (busy) {
                    CircularProgressIndicator(
                        modifier = Modifier.size(14.dp),
                        strokeWidth = 2.dp,
                        color = MaterialTheme.colorScheme.primary
                    )
                    Spacer(Modifier.width(8.dp))
                }
                Text(
                    text = status,
                    color = if (busy) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.onBackground.copy(alpha = 0.75f),
                    fontSize = 12.sp,
                    modifier = Modifier.weight(1f)
                )
                OutlinedButton(onClick = { openOverlay() }) {
                    Text(
                        if (overlayStarted) "Mata aktif"
                        else if (overlayAllowed) "Tampilkan Mata"
                        else "Izin Mata"
                    )
                }
            }

            LazyColumn(
                modifier = Modifier
                    .weight(1f)
                    .fillMaxWidth()
                    .padding(horizontal = 16.dp, vertical = 8.dp),
                verticalArrangement = Arrangement.spacedBy(8.dp)
            ) {
                if (messages.isEmpty()) {
                    item {
                        Text(
                            text = "Tekan “Bicara ke Shii” atau ketik pesan.",
                            color = MaterialTheme.colorScheme.onBackground.copy(alpha = 0.55f),
                            fontSize = 14.sp,
                            modifier = Modifier.padding(vertical = 24.dp)
                        )
                    }
                }
                items(messages) { message -> MessageBubble(message) }
            }

            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(horizontal = 12.dp),
                verticalAlignment = Alignment.Bottom
            ) {
                OutlinedTextField(
                    value = input,
                    onValueChange = { input = it },
                    modifier = Modifier.weight(1f),
                    placeholder = { Text("Tanya Shii...") },
                    maxLines = 4
                )
                Spacer(Modifier.width(8.dp))
                Button(onClick = { askShii(input) }, enabled = !busy && token.isNotBlank()) {
                    Text("Kirim")
                }
            }

            Spacer(Modifier.height(8.dp))
            OutlinedButton(
                onClick = { toggleRecording() },
                enabled = !busy,
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(horizontal = 12.dp)
            ) {
                Text(if (recording) "Berhenti & Kirim" else "Bicara ke Shii")
            }
            Spacer(Modifier.height(10.dp))
        }
    }

    if (showSettings) {
        AlertDialog(
            onDismissRequest = {
                if (token.isNotBlank()) showSettings = false
            },
            title = { Text("Pengaturan Shii") },
            text = {
                Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
                    OutlinedTextField(
                        value = serverUrl,
                        onValueChange = { serverUrl = it },
                        label = { Text("Server URL") },
                        singleLine = true,
                        modifier = Modifier.fillMaxWidth()
                    )
                    OutlinedTextField(
                        value = token,
                        onValueChange = { token = it },
                        label = { Text("Device token") },
                        singleLine = true,
                        visualTransformation = PasswordVisualTransformation(),
                        modifier = Modifier.fillMaxWidth()
                    )
                    Text(
                        "Token diambil dari SHII_DEVICE_TOKEN di server. Jangan dibagikan.",
                        fontSize = 11.sp,
                        color = MaterialTheme.colorScheme.onBackground.copy(alpha = 0.6f)
                    )
                }
            },
            confirmButton = {
                TextButton(onClick = {
                    store.serverUrl = serverUrl
                    store.deviceToken = token
                    serverUrl = store.serverUrl
                    token = store.deviceToken
                    showSettings = false
                    status = if (token.isBlank()) "Token belum diatur" else "Siap"
                }) {
                    Text("Simpan")
                }
            },
            dismissButton = {
                TextButton(onClick = {
                    if (token.isNotBlank()) showSettings = false
                }) {
                    Text("Tutup")
                }
            }
        )
    }
}

@Composable
private fun MessageBubble(message: ChatMessage) {
    val isUser = message.role == "user"
    Row(
        modifier = Modifier.fillMaxWidth(),
        horizontalArrangement = if (isUser) Arrangement.End else Arrangement.Start
    ) {
        Surface(
            color = if (isUser) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.surface,
            contentColor = if (isUser) MaterialTheme.colorScheme.onPrimary else MaterialTheme.colorScheme.onSurface,
            shape = RoundedCornerShape(16.dp)
        ) {
            Text(
                text = message.text,
                modifier = Modifier.padding(horizontal = 12.dp, vertical = 8.dp),
                fontSize = 14.sp
            )
        }
    }
}
