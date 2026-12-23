package dev.projectshii.assistant

import android.Manifest
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.content.pm.ServiceInfo
import android.content.res.ColorStateList
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.PixelFormat
import android.graphics.RectF
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.os.Build
import android.os.IBinder
import android.provider.Settings
import android.text.InputType
import android.util.Log
import android.view.Gravity
import android.view.KeyEvent
import android.view.MotionEvent
import android.view.View
import android.view.ViewConfiguration
import android.view.WindowManager
import android.view.inputmethod.EditorInfo
import android.view.inputmethod.InputMethodManager
import android.widget.Button
import android.widget.EditText
import android.widget.LinearLayout
import android.widget.TextView
import android.widget.Toast
import androidx.core.app.NotificationCompat
import androidx.core.content.ContextCompat
import com.google.android.material.button.MaterialButton
import com.google.android.material.card.MaterialCardView
import com.google.android.material.textfield.TextInputEditText
import com.google.android.material.textfield.TextInputLayout
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch
import kotlin.math.hypot

class EyeOverlayService : Service() {
    private var eyeView: EyeView? = null
    private var panelView: View? = null
    private var windowManager: WindowManager? = null

    private lateinit var store: SettingsStore
    private lateinit var api: ShiiApi
    private lateinit var recorder: VoiceRecorder
    private lateinit var tts: TtsController
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)

    private var panelInput: EditText? = null
    private var panelStatus: TextView? = null
    private var panelReply: TextView? = null
    private var panelSend: Button? = null
    private var panelVoice: Button? = null
    private var busy = false
    private var recording = false
    private var lastLanguage = "en"

    override fun onCreate() {
        super.onCreate()
        store = SettingsStore(this)
        api = ShiiApi(store)
        recorder = VoiceRecorder(this)
        tts = TtsController(this)
        createChannel()
        windowManager = getSystemService(WindowManager::class.java)
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        startForegroundCompat()
        if (Settings.canDrawOverlays(this) && eyeView == null) {
            showEye()
        }
        return START_STICKY
    }

    private fun startForegroundCompat() {
        val openApp = PendingIntent.getActivity(
            this,
            0,
            Intent(this, MainActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_SINGLE_TOP),
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )
        val notification = NotificationCompat.Builder(this, CHANNEL_ID)
            .setSmallIcon(android.R.drawable.ic_menu_view)
            .setContentTitle(getString(R.string.app_name))
            .setContentText(getString(R.string.overlay_notification))
            .setContentIntent(openApp)
            .setOngoing(true)
            .setSilent(true)
            .build()
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
            startForeground(
                NOTIFICATION_ID,
                notification,
                ServiceInfo.FOREGROUND_SERVICE_TYPE_SPECIAL_USE
            )
        } else {
            startForeground(NOTIFICATION_ID, notification)
        }
    }

    private fun showEye() {
        val wm = windowManager ?: return
        val size = dp(56)
        val metrics = resources.displayMetrics
        val prefs = getSharedPreferences("shii_overlay", MODE_PRIVATE)
        val maxX = (metrics.widthPixels - size).coerceAtLeast(0)
        val maxY = (metrics.heightPixels - size).coerceAtLeast(0)
        val defaultX = (metrics.widthPixels - size - dp(12)).coerceAtLeast(0)
        val x = prefs.getInt("eye_x", defaultX).coerceIn(0, maxX)
        val y = prefs.getInt("eye_y", dp(84)).coerceIn(0, maxY)

        val params = WindowManager.LayoutParams(
            size,
            size,
            WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY,
            WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or
                WindowManager.LayoutParams.FLAG_LAYOUT_NO_LIMITS,
            PixelFormat.TRANSLUCENT
        ).apply {
            gravity = Gravity.TOP or Gravity.START
            this.x = x
            this.y = y
        }

        val view = EyeView(this).apply {
            anchorX = x
            anchorY = y
            onTap = { togglePanel() }
            onLongPress = { openApp() }
            onMove = { nx, ny ->
                params.x = nx.coerceIn(0, maxX)
                params.y = ny.coerceIn(0, maxY)
                wm.updateViewLayout(this, params)
            }
            onMoveEnd = {
                prefs.edit().putInt("eye_x", params.x).putInt("eye_y", params.y).apply()
            }
        }
        try {
            wm.addView(view, params)
            eyeView = view
        } catch (_: Exception) {
            eyeView = null
        }
    }

    private fun openApp() {
        startActivity(
            Intent(this, MainActivity::class.java)
                .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_SINGLE_TOP)
        )
    }

    private fun togglePanel() {
        if (panelView != null) {
            closePanel()
            return
        }
        try {
            showPanel()
        } catch (error: Throwable) {
            Log.e(TAG, "showPanel failed", error)
            try {
                closePanel()
                showFallbackPanel()
            } catch (fallbackError: Throwable) {
                Log.e(TAG, "fallback panel failed", fallbackError)
                Toast.makeText(this, "Shii overlay error: ${fallbackError.message}", Toast.LENGTH_LONG).show()
            }
        }
    }

    private fun showPanel() {
        if (panelView != null) return
        if (!Settings.canDrawOverlays(this)) return
        val wm = windowManager ?: return
        val width = minOf(resources.displayMetrics.widthPixels - dp(24), dp(460)).coerceAtLeast(dp(280))

        val card = MaterialCardView(this).apply {
            radius = dp(24).toFloat()
            cardElevation = dp(8).toFloat()
            setCardBackgroundColor(Color.parseColor("#121A2E"))
            strokeColor = Color.parseColor("#334155")
            strokeWidth = dp(1)
            isFocusableInTouchMode = true
            setOnKeyListener { _, keyCode, event ->
                if (keyCode == KeyEvent.KEYCODE_BACK && event.action == KeyEvent.ACTION_UP) {
                    closePanel()
                    true
                } else {
                    false
                }
            }
        }
        val root = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(16), dp(12), dp(16), dp(12))
        }

        val header = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }
        val title = TextView(this).apply {
            text = "Shii"
            textSize = 22f
            setTextColor(Color.parseColor("#6EE7F9"))
            typeface = Typeface.DEFAULT_BOLD
        }
        header.addView(title, LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f))
        val close = MaterialButton(this).apply {
            text = "Tutup"
            textSize = 12f
            setTextColor(Color.parseColor("#CBD5E1"))
            backgroundTintList = ColorStateList.valueOf(Color.TRANSPARENT)
            insetTop = 0
            insetBottom = 0
            minHeight = 0
            minimumHeight = 0
            setPadding(dp(8), 0, dp(8), 0)
            setOnClickListener { closePanel() }
        }
        header.addView(close)
        root.addView(header)

        val subtitle = TextView(this).apply {
            text = "System Handling Interpretation Interface"
            textSize = 10f
            setTextColor(Color.parseColor("#94A3B8"))
        }
        root.addView(subtitle)

        val status = TextView(this).apply {
            text = if (store.deviceToken.isBlank()) "Atur token di aplikasi Shii dulu" else "Siap membantu"
            textSize = 12f
            setTextColor(Color.parseColor("#94A3B8"))
            setPadding(0, dp(8), 0, dp(6))
        }
        root.addView(status)

        val reply = TextView(this).apply {
            textSize = 14f
            setTextColor(Color.parseColor("#E5E7EB"))
            setPadding(0, 0, 0, dp(8))
        }
        root.addView(reply)

        val inputLayout = TextInputLayout(this).apply {
            hint = "Tanya Shii..."
            boxBackgroundMode = TextInputLayout.BOX_BACKGROUND_OUTLINE
            boxBackgroundColor = Color.parseColor("#0B1020")
            setBoxStrokeColorStateList(ColorStateList.valueOf(Color.parseColor("#6EE7F9")))
            setHintTextColor(ColorStateList.valueOf(Color.parseColor("#94A3B8")))
        }
        val input = TextInputEditText(inputLayout.context).apply {
            inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_FLAG_MULTI_LINE
            maxLines = 3
            setTextColor(Color.parseColor("#E5E7EB"))
            setHintTextColor(Color.parseColor("#94A3B8"))
            imeOptions = EditorInfo.IME_ACTION_SEND
            setOnEditorActionListener { _, actionId, _ ->
                if (actionId == EditorInfo.IME_ACTION_SEND) {
                    sendFromPanel()
                    true
                } else {
                    false
                }
            }
        }
        inputLayout.addView(input)
        root.addView(inputLayout)

        val buttons = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(0, dp(8), 0, 0)
        }
        val sendButton = MaterialButton(this).apply {
            text = "Kirim"
            setOnClickListener { sendFromPanel() }
        }
        val voiceButton = MaterialButton(this).apply {
            text = "Bicara"
            setOnClickListener { toggleRecordingFromPanel() }
        }
        buttons.addView(sendButton, LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f))
        buttons.addView(voiceButton, LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f))
        root.addView(buttons)
        card.addView(root)

        val params = WindowManager.LayoutParams(
            width,
            WindowManager.LayoutParams.WRAP_CONTENT,
            WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY,
            WindowManager.LayoutParams.FLAG_DIM_BEHIND,
            PixelFormat.TRANSLUCENT
        ).apply {
            gravity = Gravity.TOP or Gravity.CENTER_HORIZONTAL
            y = dp(96)
            dimAmount = 0.25f
            softInputMode = WindowManager.LayoutParams.SOFT_INPUT_ADJUST_PAN
        }
        try {
            wm.addView(card, params)
        } catch (_: Exception) {
            return
        }
        panelView = card
        panelInput = input
        panelStatus = status
        panelReply = reply
        panelSend = sendButton
        panelVoice = voiceButton
        updatePanelButtons()
        card.requestFocus()
    }

    private fun showFallbackPanel() {
        if (panelView != null) return
        if (!Settings.canDrawOverlays(this)) return
        val wm = windowManager ?: return
        val width = minOf(resources.displayMetrics.widthPixels - dp(24), dp(460)).coerceAtLeast(dp(280))

        val root = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(16), dp(12), dp(16), dp(12))
            background = GradientDrawable().apply {
                shape = GradientDrawable.RECTANGLE
                setColor(Color.parseColor("#121A2E"))
                cornerRadius = dp(24).toFloat()
                setStroke(dp(1), Color.parseColor("#334155"))
            }
            isFocusableInTouchMode = true
            setOnKeyListener { _, keyCode, event ->
                if (keyCode == KeyEvent.KEYCODE_BACK && event.action == KeyEvent.ACTION_UP) {
                    closePanel()
                    true
                } else {
                    false
                }
            }
        }

        val header = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }
        val title = TextView(this).apply {
            text = "Shii"
            textSize = 22f
            setTextColor(Color.parseColor("#6EE7F9"))
            typeface = Typeface.DEFAULT_BOLD
        }
        header.addView(title, LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f))
        val close = TextView(this).apply {
            text = "Tutup"
            textSize = 12f
            setTextColor(Color.parseColor("#CBD5E1"))
            setPadding(dp(12), dp(8), dp(4), dp(8))
            setOnClickListener { closePanel() }
        }
        header.addView(close)
        root.addView(header)

        val subtitle = TextView(this).apply {
            text = "System Handling Interpretation Interface"
            textSize = 10f
            setTextColor(Color.parseColor("#94A3B8"))
        }
        root.addView(subtitle)

        val status = TextView(this).apply {
            text = if (store.deviceToken.isBlank()) "Atur token di aplikasi Shii dulu" else "Siap membantu"
            textSize = 12f
            setTextColor(Color.parseColor("#94A3B8"))
            setPadding(0, dp(8), 0, dp(6))
        }
        root.addView(status)

        val reply = TextView(this).apply {
            textSize = 14f
            setTextColor(Color.parseColor("#E5E7EB"))
            setPadding(0, 0, 0, dp(8))
        }
        root.addView(reply)

        val input = EditText(this).apply {
            hint = "Tanya Shii..."
            inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_FLAG_MULTI_LINE
            maxLines = 3
            textSize = 14f
            setTextColor(Color.parseColor("#E5E7EB"))
            setHintTextColor(Color.parseColor("#94A3B8"))
            setPadding(dp(12), dp(10), dp(12), dp(10))
            background = GradientDrawable().apply {
                shape = GradientDrawable.RECTANGLE
                setColor(Color.parseColor("#0B1020"))
                cornerRadius = dp(14).toFloat()
                setStroke(dp(1), Color.parseColor("#6EE7F9"))
            }
            imeOptions = EditorInfo.IME_ACTION_SEND
            setOnEditorActionListener { _, actionId, _ ->
                if (actionId == EditorInfo.IME_ACTION_SEND) {
                    sendFromPanel()
                    true
                } else {
                    false
                }
            }
        }
        root.addView(input, LinearLayout.LayoutParams(
            LinearLayout.LayoutParams.MATCH_PARENT,
            LinearLayout.LayoutParams.WRAP_CONTENT
        ))

        val buttons = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(0, dp(8), 0, 0)
        }
        val sendButton = Button(this).apply {
            text = "Kirim"
            isAllCaps = false
            textSize = 14f
            setTextColor(Color.parseColor("#0B1020"))
            backgroundTintList = ColorStateList.valueOf(Color.parseColor("#6EE7F9"))
            setOnClickListener { sendFromPanel() }
        }
        val voiceButton = Button(this).apply {
            text = "Bicara"
            isAllCaps = false
            textSize = 14f
            setOnClickListener { toggleRecordingFromPanel() }
        }
        buttons.addView(sendButton, LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f))
        buttons.addView(voiceButton, LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f))
        root.addView(buttons)

        val params = WindowManager.LayoutParams(
            width,
            WindowManager.LayoutParams.WRAP_CONTENT,
            WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY,
            WindowManager.LayoutParams.FLAG_NOT_TOUCH_MODAL,
            PixelFormat.TRANSLUCENT
        ).apply {
            gravity = Gravity.TOP or Gravity.CENTER_HORIZONTAL
            y = dp(96)
            softInputMode = WindowManager.LayoutParams.SOFT_INPUT_ADJUST_PAN
        }
        wm.addView(root, params)
        panelView = root
        panelInput = input
        panelStatus = status
        panelReply = reply
        panelSend = sendButton
        panelVoice = voiceButton
        updatePanelButtons()
        root.requestFocus()
    }

    private fun closePanel() {
        panelInput?.let { input ->
            val imm = getSystemService(InputMethodManager::class.java)
            imm?.hideSoftInputFromWindow(input.windowToken, 0)
        }
        panelView?.let { view -> windowManager?.removeView(view) }
        panelView = null
        panelInput = null
        panelStatus = null
        panelReply = null
        panelSend = null
        panelVoice = null
        tts.stop()
    }

    private fun updatePanelStatus(text: String) {
        panelStatus?.text = text
    }

    private fun updatePanelButtons() {
        panelSend?.isEnabled = !busy
        panelVoice?.text = if (recording) "Berhenti" else "Bicara"
        panelVoice?.isEnabled = !busy
    }

    private fun sendFromPanel() {
        val text = panelInput?.text?.toString()?.trim().orEmpty()
        if (text.isBlank() || busy) return
        if (store.deviceToken.isBlank()) {
            updatePanelStatus("Atur token di aplikasi Shii dulu")
            return
        }
        panelInput?.setText("")
        hideKeyboard()
        busy = true
        panelReply?.text = ""
        updatePanelStatus("Shii sedang berpikir...")
        updatePanelButtons()
        scope.launch {
            try {
                val answer = api.chat(text, store.sessionId)
                panelReply?.text = answer
                updatePanelStatus("Siap")
                tts.speak(answer, lastLanguage)
            } catch (error: Exception) {
                updatePanelStatus("Gagal: ${error.message}")
            } finally {
                busy = false
                updatePanelButtons()
            }
        }
    }

    private fun toggleRecordingFromPanel() {
        if (busy) return
        if (recording) {
            stopPanelRecording()
            return
        }
        val granted = ContextCompat.checkSelfPermission(this, Manifest.permission.RECORD_AUDIO) ==
            PackageManager.PERMISSION_GRANTED
        if (!granted) {
            updatePanelStatus("Beri izin mikrofon di aplikasi Shii dulu")
            return
        }
        try {
            recorder.start()
            recording = true
            updatePanelStatus("Mendengarkan...")
            updatePanelButtons()
        } catch (error: Exception) {
            updatePanelStatus("Gagal merekam: ${error.message}")
        }
    }

    private fun stopPanelRecording() {
        val file = recorder.stop()
        recording = false
        updatePanelButtons()
        if (file == null) {
            updatePanelStatus("Rekaman terlalu pendek")
            return
        }
        busy = true
        panelReply?.text = ""
        updatePanelStatus("Mentranskripsi suara...")
        updatePanelButtons()
        scope.launch {
            try {
                val result = api.transcribe(file)
                if (result.text.isBlank()) {
                    updatePanelStatus("Suara tidak terdengar")
                    return@launch
                }
                lastLanguage = result.language ?: "en"
                panelInput?.setText(result.text)
                panelInput?.setSelection(result.text.length)
                updatePanelStatus("Shii sedang berpikir...")
                val answer = api.chat(result.text, store.sessionId)
                panelReply?.text = answer
                updatePanelStatus("Siap")
                tts.speak(answer, lastLanguage)
            } catch (error: Exception) {
                updatePanelStatus("Gagal: ${error.message}")
            } finally {
                busy = false
                updatePanelButtons()
            }
        }
    }

    private fun hideKeyboard() {
        val imm = getSystemService(InputMethodManager::class.java)
        imm?.hideSoftInputFromWindow(panelInput?.windowToken, 0)
    }

    private fun createChannel() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            val channel = NotificationChannel(
                CHANNEL_ID,
                getString(R.string.overlay_channel_name),
                NotificationManager.IMPORTANCE_LOW
            )
            val manager = getSystemService(NotificationManager::class.java)
            manager?.createNotificationChannel(channel)
        }
    }

    override fun onDestroy() {
        scope.cancel()
        closePanel()
        eyeView?.let { view -> windowManager?.removeView(view) }
        eyeView = null
        recorder.cancel()
        tts.shutdown()
        super.onDestroy()
    }

    override fun onBind(intent: Intent?): IBinder? = null

    private fun dp(value: Int): Int = (value * resources.displayMetrics.density).toInt()

    companion object {
        private const val TAG = "ShiiOverlay"
        private const val CHANNEL_ID = "shii_overlay"
        private const val NOTIFICATION_ID = 1001
    }
}

private class EyeView(context: Context) : View(context) {
    var onTap: (() -> Unit)? = null
    var onLongPress: (() -> Unit)? = null
    var onMove: ((Int, Int) -> Unit)? = null
    var onMoveEnd: (() -> Unit)? = null
    var anchorX: Int = 0
    var anchorY: Int = 0

    private val touchSlop = ViewConfiguration.get(context).scaledTouchSlop
    private var downRawX = 0f
    private var downRawY = 0f
    private var startX = 0
    private var startY = 0
    private var moved = false
    private var downAt = 0L

    private val background = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.argb(190, 11, 16, 32)
    }
    private val eyePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.parseColor("#6EE7F9")
    }
    private val pupilPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.parseColor("#0B1020")
    }
    private val glintPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.WHITE
    }

    init {
        isClickable = true
        isFocusable = true
    }

    override fun onTouchEvent(event: MotionEvent): Boolean {
        when (event.actionMasked) {
            MotionEvent.ACTION_DOWN -> {
                downRawX = event.rawX
                downRawY = event.rawY
                startX = anchorX
                startY = anchorY
                moved = false
                downAt = System.currentTimeMillis()
                return true
            }

            MotionEvent.ACTION_MOVE -> {
                val dx = event.rawX - downRawX
                val dy = event.rawY - downRawY
                if (!moved && hypot(dx.toDouble(), dy.toDouble()) > touchSlop) {
                    moved = true
                }
                if (moved) {
                    anchorX = (startX + dx).toInt()
                    anchorY = (startY + dy).toInt()
                    onMove?.invoke(anchorX, anchorY)
                }
                return true
            }

            MotionEvent.ACTION_UP -> {
                if (!moved) {
                    val duration = System.currentTimeMillis() - downAt
                    if (duration >= 600L) {
                        onLongPress?.invoke()
                    } else {
                        performClick()
                        onTap?.invoke()
                    }
                } else {
                    onMoveEnd?.invoke()
                }
                return true
            }

            MotionEvent.ACTION_CANCEL -> return true
        }
        return super.onTouchEvent(event)
    }

    override fun performClick(): Boolean {
        super.performClick()
        return true
    }

    override fun onDraw(canvas: Canvas) {
        super.onDraw(canvas)
        val cx = width / 2f
        val cy = height / 2f
        val radius = width / 2f
        canvas.drawCircle(cx, cy, radius * 0.92f, background)

        val rx = radius * 0.56f
        val ry = radius * 0.34f
        canvas.drawOval(RectF(cx - rx, cy - ry, cx + rx, cy + ry), eyePaint)
        canvas.drawCircle(cx, cy, radius * 0.20f, pupilPaint)
        canvas.drawCircle(cx - radius * 0.07f, cy - radius * 0.08f, radius * 0.055f, glintPaint)
    }
}
