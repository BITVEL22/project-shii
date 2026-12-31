package dev.projectshii.assistant

import android.Manifest
import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Bundle
import android.provider.Settings
import androidx.activity.ComponentActivity
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.ime
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.systemBars
import androidx.compose.foundation.layout.union
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.windowInsetsPadding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.text.input.TextFieldLineLimits
import androidx.compose.foundation.text.input.rememberTextFieldState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableStateListOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalUriHandler
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.unit.dp
import androidx.compose.ui.window.Dialog
import androidx.core.content.ContextCompat
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import top.yukonga.miuix.kmp.basic.Button
import top.yukonga.miuix.kmp.basic.ButtonDefaults
import top.yukonga.miuix.kmp.basic.Card
import top.yukonga.miuix.kmp.basic.CardDefaults
import top.yukonga.miuix.kmp.basic.Slider
import top.yukonga.miuix.kmp.basic.Text
import top.yukonga.miuix.kmp.basic.TextButton
import top.yukonga.miuix.kmp.basic.TextField
import top.yukonga.miuix.kmp.theme.MiuixTheme

private data class ChatMessage(val role: String, val text: String)

class MainActivity : ComponentActivity() {
    private lateinit var store: SettingsStore
    private lateinit var api: ShiiApi
    private lateinit var recorder: VoiceRecorder
    private lateinit var tts: TtsController
    private val overlayAllowed = mutableStateOf(false)
    private val overlayRunning = mutableStateOf(false)

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        enableEdgeToEdge()
        store = SettingsStore(this)
        api = ShiiApi(store)
        recorder = VoiceRecorder(this)
        tts = TtsController(this, api, store)
        setContent {
            val canOverlay by overlayAllowed
            val eyeRunning by overlayRunning
            ShiiTheme {
                ShiiScreen(
                    store = store,
                    api = api,
                    recorder = recorder,
                    tts = tts,
                    overlayAllowed = canOverlay,
                    overlayRunning = eyeRunning
                )
            }
        }
    }

    override fun onResume() {
        super.onResume()
        overlayAllowed.value = Settings.canDrawOverlays(this)
        overlayRunning.value = EyeOverlayService.isRunning
    }

    override fun onDestroy() {
        tts.shutdown()
        super.onDestroy()
    }
}

@Composable
private fun ShiiScreen(
    store: SettingsStore,
    api: ShiiApi,
    recorder: VoiceRecorder,
    tts: TtsController,
    overlayAllowed: Boolean,
    overlayRunning: Boolean
) {
    val context = LocalContext.current
    val uriHandler = LocalUriHandler.current
    val scope = rememberCoroutineScope()
    val versionName = remember {
        runCatching {
            context.packageManager.getPackageInfo(context.packageName, 0).versionName
        }.getOrNull() ?: "0.3.2"
    }

    var token by remember { mutableStateOf(store.deviceToken) }
    var serverInput by remember { mutableStateOf(if (store.isPlaceholderUrl) "" else store.serverUrl) }
    var tokenInput by remember { mutableStateOf(store.deviceToken) }
    var agentInput by remember { mutableStateOf("shii") }
    var agentInfo by remember { mutableStateOf("") }
    var overlayOpacity by remember { mutableFloatStateOf(store.overlayOpacity) }
    var showSettings by remember { mutableStateOf(!store.isConfigured) }
    var showAbout by remember { mutableStateOf(false) }
    var settingsError by remember { mutableStateOf("") }
    val inputState = rememberTextFieldState()
    var busy by remember { mutableStateOf(false) }
    var recording by remember { mutableStateOf(false) }
    var overlayStarted by remember { mutableStateOf(overlayRunning) }
    var accessibilityOn by remember { mutableStateOf(ShiiAccessibilityService.instance != null) }
    LaunchedEffect(overlayRunning) {
        overlayStarted = overlayRunning
    }
    LaunchedEffect(Unit) {
        while (true) {
            overlayStarted = EyeOverlayService.isRunning
            accessibilityOn = ShiiAccessibilityService.instance != null
            delay(700)
        }
    }
    var status by remember {
        mutableStateOf(if (!store.isConfigured) "Atur Server URL & token" else "Siap")
    }
    var lastLanguage by remember { mutableStateOf("en") }
    val messages = remember { mutableStateListOf<ChatMessage>() }

    LaunchedEffect(showSettings, token) {
        if (showSettings && token.isNotBlank() && !store.isPlaceholderUrl) {
            try {
                val cfg = api.getConfig()
                agentInput = cfg.profile
                agentInfo = "${cfg.provider ?: "-"} · ${cfg.model ?: "-"}"
            } catch (error: Exception) {
                agentInfo = "Gagal memuat info: ${error.message}"
            }
        }
    }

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

    fun sendTextToShii(text: String) {
        messages.add(ChatMessage("user", text))
        busy = true
        status = "Shii sedang berpikir..."
        scope.launch {
            try {
                val reply = api.chat(text, store.sessionId)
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

    fun askShii(text: String) {
        val clean = text.trim()
        if (busy || clean.isBlank()) return
        if (!store.isConfigured) {
            status = "Atur Server URL & token"
            showSettings = true
            return
        }
        inputState.edit {
            replace(0, length, "")
        }
        sendTextToShii(clean)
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

    fun toggleOverlay() {
        if (!store.isConfigured) {
            status = "Atur Server URL & token dulu"
            showSettings = true
            return
        }
        if (overlayStarted || EyeOverlayService.isRunning) {
            context.stopService(Intent(context, EyeOverlayService::class.java))
            overlayStarted = false
            status = "Mata Shii dimatikan"
            return
        }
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

    Box(
        modifier = Modifier
            .fillMaxSize()
            .background(MiuixTheme.colorScheme.background)
    ) {
        Column(
            modifier = Modifier
                .fillMaxSize()
                .windowInsetsPadding(WindowInsets.systemBars.union(WindowInsets.ime))
        ) {
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(horizontal = 20.dp, vertical = 12.dp),
                verticalAlignment = Alignment.CenterVertically
            ) {
                Column(modifier = Modifier.weight(1f)) {
                    Text(
                        text = "Shii",
                        style = MiuixTheme.textStyles.headline1,
                        color = MiuixTheme.colorScheme.primary
                    )
                    Text(
                        text = "System Handling Interpretation Interface",
                        style = MiuixTheme.textStyles.footnote2,
                        color = MiuixTheme.colorScheme.onBackgroundVariant
                    )
                }
                TextButton(text = "Pengaturan", onClick = { showSettings = true })
            }

            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(horizontal = 20.dp),
                verticalAlignment = Alignment.CenterVertically
            ) {
                Text(
                    text = status,
                    style = MiuixTheme.textStyles.body2,
                    color = if (busy) MiuixTheme.colorScheme.primary else MiuixTheme.colorScheme.onBackgroundVariant,
                    modifier = Modifier.weight(1f)
                )
                Button(
                    onClick = { toggleOverlay() },
                    colors = ButtonDefaults.buttonColors()
                ) {
                    Text(
                        if (overlayStarted) "Matikan Mata"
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
                            style = MiuixTheme.textStyles.body2,
                            color = MiuixTheme.colorScheme.onBackgroundVariant,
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
                verticalAlignment = Alignment.CenterVertically
            ) {
                TextField(
                    state = inputState,
                    modifier = Modifier.weight(1f),
                    label = "Tanya Shii...",
                    useLabelAsPlaceholder = true,
                    keyboardOptions = KeyboardOptions(imeAction = ImeAction.Send),
                    onKeyboardAction = { askShii(inputState.text.toString()) }
                )
                Spacer(Modifier.width(8.dp))
                Button(
                    onClick = { askShii(inputState.text.toString()) },
                    enabled = !busy && token.isNotBlank(),
                    modifier = Modifier.align(Alignment.CenterVertically),
                    colors = ButtonDefaults.buttonColorsPrimary()
                ) {
                    Text("Kirim")
                }
            }

            Spacer(Modifier.padding(top = 4.dp))
            Button(
                onClick = { toggleRecording() },
                enabled = !busy,
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(horizontal = 12.dp),
                colors = if (recording) ButtonDefaults.buttonColorsPrimary() else ButtonDefaults.buttonColors()
            ) {
                Text(if (recording) "Berhenti & Kirim" else "Bicara ke Shii")
            }
            Spacer(Modifier.padding(bottom = 10.dp))
        }
    }

    if (showSettings) {
        Dialog(
            onDismissRequest = {
                if (token.isNotBlank()) showSettings = false
            }
        ) {
            Card(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(16.dp),
                cornerRadius = 24.dp,
                insideMargin = PaddingValues(20.dp),
                colors = CardDefaults.defaultColors(color = MiuixTheme.colorScheme.surface)
            ) {
                Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
                    Text(
                        text = "Pengaturan Shii",
                        style = MiuixTheme.textStyles.title2,
                        color = MiuixTheme.colorScheme.onBackground
                    )
                    TextField(
                        value = serverInput,
                        onValueChange = { serverInput = it },
                        label = "Server URL",
                        singleLine = true
                    )
                    TextField(
                        value = tokenInput,
                        onValueChange = { tokenInput = it },
                        label = "Device token",
                        singleLine = true,
                        visualTransformation = PasswordVisualTransformation()
                    )
                    TextField(
                        value = agentInput,
                        onValueChange = { agentInput = it },
                        label = "Agent profile",
                        singleLine = true
                    )
                    Text(
                        text = if (agentInfo.isNotBlank()) "Provider / model: $agentInfo" else "Agent menentukan provider dan model Hermes. Contoh: shii, default, random-shi.",
                        style = MiuixTheme.textStyles.footnote2,
                        color = MiuixTheme.colorScheme.onBackgroundVariant
                    )
                    Text(
                        text = "Opacity floating UI: ${(overlayOpacity * 100).toInt()}%",
                        style = MiuixTheme.textStyles.footnote2,
                        color = MiuixTheme.colorScheme.onBackgroundVariant
                    )
                    Slider(
                        value = overlayOpacity,
                        onValueChange = {
                            overlayOpacity = it
                            store.overlayOpacity = it
                        },
                        valueRange = 0.25f..1f
                    )
                    Text(
                        text = "Akses layar: ${if (accessibilityOn) "Aktif" else "Belum aktif"} (dipakai untuk Cari di layar / screenshot)",
                        style = MiuixTheme.textStyles.footnote2,
                        color = MiuixTheme.colorScheme.onBackgroundVariant
                    )
                    TextButton(
                        text = if (accessibilityOn) "Pengaturan akses layar" else "Aktifkan Akses Layar",
                        onClick = {
                            context.startActivity(Intent(Settings.ACTION_ACCESSIBILITY_SETTINGS))
                        }
                    )
                    Text(
                        text = "Token diambil dari SHII_DEVICE_TOKEN di server. Jangan dibagikan.",
                        style = MiuixTheme.textStyles.footnote2,
                        color = MiuixTheme.colorScheme.onBackgroundVariant
                    )
                    if (settingsError.isNotBlank()) {
                        Text(
                            text = settingsError,
                            style = MiuixTheme.textStyles.footnote2,
                            color = MiuixTheme.colorScheme.error
                        )
                    }
                    TextButton(
                        text = "Tentang developer",
                        onClick = {
                            showSettings = false
                            showAbout = true
                        }
                    )
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.End
                    ) {
                        TextButton(
                            text = "Tutup",
                            onClick = {
                                if (token.isNotBlank()) showSettings = false
                            }
                        )
                        Spacer(Modifier.width(8.dp))
                        Button(
                            onClick = {
                                val newServer = serverInput.trim().trimEnd('/')
                                val newToken = tokenInput.trim()
                                val validUrl = (newServer.startsWith("http://") || newServer.startsWith("https://")) &&
                                    !newServer.contains("shii.example.com", ignoreCase = true)
                                if (!validUrl) {
                                    settingsError = "Server URL belum valid. Isi alamat server nyata, bukan shii.example.com."
                                } else if (newToken.isBlank()) {
                                    settingsError = "Device token wajib diisi."
                                } else {
                                    settingsError = ""
                                    store.serverUrl = newServer
                                    store.deviceToken = newToken
                                    token = store.deviceToken
                                    showSettings = false
                                    status = "Siap"
                                    if (agentInput.isNotBlank()) {
                                        scope.launch {
                                            try {
                                                val cfg = api.switchAgent(agentInput.trim())
                                                agentInput = cfg.profile
                                                agentInfo = "${cfg.provider ?: "-"} · ${cfg.model ?: "-"}"
                                                status = "Agent: ${cfg.profile} · ${cfg.provider ?: "-"}"
                                            } catch (error: Exception) {
                                                status = "Gagal ganti agent: ${error.message}"
                                            }
                                        }
                                    }
                                }
                            },
                            colors = ButtonDefaults.buttonColorsPrimary()
                        ) {
                            Text("Simpan")
                        }
                    }
                }
            }
        }
    }

    if (showAbout) {
        Dialog(onDismissRequest = { showAbout = false }) {
            Card(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(16.dp),
                cornerRadius = 24.dp,
                insideMargin = PaddingValues(20.dp),
                colors = CardDefaults.defaultColors(color = MiuixTheme.colorScheme.surface)
            ) {
                Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
                    Text(
                        text = "Tentang Shii",
                        style = MiuixTheme.textStyles.title2,
                        color = MiuixTheme.colorScheme.primary
                    )
                    Text(
                        text = "System Handling Interpretation Interface",
                        style = MiuixTheme.textStyles.body2,
                        color = MiuixTheme.colorScheme.onBackground
                    )
                    Text(
                        text = "Versi $versionName",
                        style = MiuixTheme.textStyles.footnote2,
                        color = MiuixTheme.colorScheme.onBackgroundVariant
                    )
                    Text(
                        text = "Dikembangkan oleh BITVEL22",
                        style = MiuixTheme.textStyles.body2,
                        color = MiuixTheme.colorScheme.onBackground
                    )
                    Text(
                        text = "github.com/BITVEL22 · github.com/BITVEL22/project-shii",
                        style = MiuixTheme.textStyles.footnote2,
                        color = MiuixTheme.colorScheme.onBackgroundVariant
                    )
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.End
                    ) {
                        TextButton(text = "Tutup", onClick = { showAbout = false })
                        Spacer(Modifier.width(8.dp))
                        Button(
                            onClick = { uriHandler.openUri("https://github.com/BITVEL22") },
                            colors = ButtonDefaults.buttonColorsPrimary()
                        ) {
                            Text("Buka GitHub")
                        }
                    }
                }
            }
        }
    }
}

@Composable
private fun MessageBubble(message: ChatMessage) {
    val isUser = message.role == "user"
    Row(
        modifier = Modifier.fillMaxWidth(),
        horizontalArrangement = if (isUser) Arrangement.End else Arrangement.Start
    ) {
        Card(
            cornerRadius = 16.dp,
            insideMargin = PaddingValues(horizontal = 12.dp, vertical = 8.dp),
            colors = CardDefaults.defaultColors(
                color = if (isUser) MiuixTheme.colorScheme.primary else MiuixTheme.colorScheme.surfaceVariant
            )
        ) {
            Text(
                text = message.text,
                style = MiuixTheme.textStyles.body2,
                color = if (isUser) MiuixTheme.colorScheme.onPrimary else MiuixTheme.colorScheme.onBackground
            )
        }
    }
}
