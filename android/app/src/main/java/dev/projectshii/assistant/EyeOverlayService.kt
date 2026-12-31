package dev.projectshii.assistant

import android.Manifest
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.SharedPreferences
import android.content.pm.PackageManager
import android.content.pm.ServiceInfo
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.Path
import android.graphics.PixelFormat
import android.graphics.PorterDuff
import android.graphics.PorterDuffXfermode
import android.graphics.RectF
import android.graphics.Typeface
import android.os.Build
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.provider.Settings
import android.util.Log
import android.view.Gravity
import android.view.MotionEvent
import android.view.View
import android.view.ViewConfiguration
import android.view.WindowManager
import android.view.inputmethod.InputMethodManager
import android.widget.Toast
import androidx.core.app.NotificationCompat
import androidx.core.content.ContextCompat
import java.io.ByteArrayOutputStream
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch
import kotlin.math.hypot
import kotlin.math.max
import kotlin.math.min

class EyeOverlayService : Service() {
    private var eyeView: EyeView? = null
    private var eyeParams: WindowManager.LayoutParams? = null
    private var menuView: View? = null
    private var menuParams: WindowManager.LayoutParams? = null
    private var panelView: View? = null
    private var panelParams: WindowManager.LayoutParams? = null
    private var dismissView: View? = null
    private var dismissParams: WindowManager.LayoutParams? = null
    private var selectionView: ScreenSelectView? = null
    private var selectionParams: WindowManager.LayoutParams? = null
    private var windowManager: WindowManager? = null
    private var pendingImage: ByteArray? = null
    private var looking = false

    private lateinit var store: SettingsStore
    private lateinit var api: ShiiApi
    private lateinit var recorder: VoiceRecorder
    private lateinit var tts: TtsController

    private val overlayOwner = OverlayLifecycleOwner()
    private val ui = OverlayUiState()
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    private val mainHandler = Handler(Looper.getMainLooper())

    private var busy = false
    private var recording = false
    private var lastLanguage = "en"
    private var progress = -1
    private var menuBaseY = 0
    private var menuDragDistance = 0f

    private val actions = OverlayActions(
        // Compose click handlers post window changes instead of mutating the
        // window hierarchy inside the pointer-event callback. Removing a
        // ComposeView while its click is still being dispatched crashes on
        // some OEM window managers (XOS/Android 16).
        onVoice = { uiAction { closeMenu(); showPanel(startVoice = true) } },
        onSearchScreen = { uiAction { closeMenu(); startScreenSelection() } },
        // Middle X = turn the floating eye off (panels/menu closed, service stops).
        onCloseMenu = { uiAction { dismissEye() } },
        onKeyboard = { uiAction { closeMenu(); showPanel(requestKeyboard = true) } },
        onMenuDragBy = { dy -> dragMenuBy(dy) },
        onMenuDragEnd = { uiAction { endMenuDrag() } },
        onPanelClose = { uiAction { closePanel() } },
        onPanelSend = { sendFromPanel() },
        onPanelVoice = { toggleRecordingFromPanel() },
        onDraftChange = { ui.draft = it }
    )

    private fun uiAction(block: () -> Unit) {
        mainHandler.post {
            try {
                block()
            } catch (error: Throwable) {
                Log.e(TAG, "overlay action failed", error)
                Toast.makeText(this, "Shii overlay error: ${error.message}", Toast.LENGTH_LONG).show()
            }
        }
    }

    private val pendingRemovals = ArrayList<View>()

    private fun safeRemove(view: View?) {
        if (view == null) return
        pendingRemovals.remove(view)
        val wm = windowManager ?: return
        try {
            if (view.parent != null || view.isAttachedToWindow) {
                wm.removeView(view)
            }
        } catch (error: RuntimeException) {
            Log.w(TAG, "removeView failed", error)
        }
    }

    private fun detachSmoothly(view: View?, delayMs: Long) {
        if (view == null) return
        if (!pendingRemovals.contains(view)) pendingRemovals.add(view)
        try {
            view.visibility = View.GONE
        } catch (_: RuntimeException) {
        }
        if (delayMs > 0) {
            mainHandler.postDelayed({ safeRemove(view) }, delayMs)
        } else {
            mainHandler.post { safeRemove(view) }
        }
    }

    private val prefsListener = SharedPreferences.OnSharedPreferenceChangeListener { _, key ->
        if (key == SettingsStore.KEY_OVERLAY_OPACITY) {
            mainHandler.post {
                ui.opacity = store.overlayOpacity
                eyeView?.alpha = ui.opacity
            }
        }
    }

    override fun onCreate() {
        super.onCreate()
        isRunning = true
        store = SettingsStore(this)
        api = ShiiApi(store)
        recorder = VoiceRecorder(this)
        tts = TtsController(this, api, store)
        ui.opacity = store.overlayOpacity
        createChannel()
        windowManager = getSystemService(WindowManager::class.java)
        getSharedPreferences(SettingsStore.PREFS_NAME, MODE_PRIVATE)
            .registerOnSharedPreferenceChangeListener(prefsListener)
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        if (intent?.action == ACTION_STOP) {
            dismissEye()
            return START_NOT_STICKY
        }
        startForegroundCompat()
        if (Settings.canDrawOverlays(this) && eyeView == null) {
            showEye()
        }
        return START_NOT_STICKY
    }

    private fun startForegroundCompat() {
        val openApp = PendingIntent.getActivity(
            this,
            0,
            Intent(this, MainActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_SINGLE_TOP),
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )
        val stopOverlay = PendingIntent.getService(
            this,
            1,
            Intent(this, EyeOverlayService::class.java).setAction(ACTION_STOP),
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )
        val notification = NotificationCompat.Builder(this, CHANNEL_ID)
            .setSmallIcon(android.R.drawable.ic_menu_view)
            .setContentTitle(getString(R.string.app_name))
            .setContentText(getString(R.string.overlay_notification))
            .setContentIntent(openApp)
            .addAction(0, "Matikan", stopOverlay)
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
        val prefs = getSharedPreferences(PREFS_NAME, MODE_PRIVATE)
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
        eyeParams = params

        val view = EyeView(this).apply {
            anchorX = x
            anchorY = y
            this.progress = this@EyeOverlayService.progress
            alpha = ui.opacity
            onTap = { toggleMenu() }
            onLongPress = { openApp() }
            onMove = { nx, ny ->
                params.x = nx.coerceIn(0, maxX)
                params.y = ny.coerceIn(0, maxY)
                try {
                    wm.updateViewLayout(this, params)
                } catch (error: RuntimeException) {
                    Log.w(TAG, "eye move failed", error)
                }
            }
            onMoveEnd = {
                prefs.edit().putInt("eye_x", params.x).putInt("eye_y", params.y).apply()
            }
        }
        try {
            wm.addView(view, params)
            eyeView = view
        } catch (error: Exception) {
            Log.e(TAG, "showEye failed", error)
            eyeView = null
        }
    }

    private fun openApp() {
        startActivity(
            Intent(this, MainActivity::class.java)
                .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_SINGLE_TOP)
        )
    }

    private fun toggleMenu() {
        try {
            if (menuView != null) {
                closeMenu()
                return
            }
            // If the keyboard panel is open, a tap on the eye only closes that panel.
            // Creating a new ComposeView while the focused IME panel is being removed
            // can crash some OEM window managers (observed on XOS/Android 16).
            if (panelView != null) {
                closePanel()
                return
            }
            showMenu()
        } catch (error: Throwable) {
            Log.e(TAG, "toggleMenu failed", error)
            try {
                closeMenu()
                closePanel()
            } catch (_: Throwable) {
            }
            Toast.makeText(this, "Shii overlay error: ${error.message}", Toast.LENGTH_LONG).show()
        }
    }

    private fun showMenu() {
        if (menuView != null) return
        if (!Settings.canDrawOverlays(this)) return
        val wm = windowManager ?: return
        val eye = eyeParams ?: return
        val buttonSize = dp(52)
        val menuWidth = buttonSize + dp(12)
        val menuHeight = buttonSize * 4 + dp(8) * 3 + dp(12)
        val metrics = resources.displayMetrics
        val margin = dp(12)
        val gap = dp(8)

        val canOpenAbove = eye.y - menuHeight - gap >= dp(32)
        val menuX = eye.x.coerceIn(margin, (metrics.widthPixels - menuWidth - margin).coerceAtLeast(margin))
        val menuY = if (canOpenAbove) {
            (eye.y - menuHeight - gap).coerceAtLeast(dp(24))
        } else {
            (eye.y + dp(56) + gap).coerceAtMost((metrics.heightPixels - menuHeight - margin).coerceAtLeast(dp(24)))
        }
        menuBaseY = menuY
        menuDragDistance = 0f

        val params = WindowManager.LayoutParams(
            menuWidth,
            menuHeight,
            WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY,
            WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or
                WindowManager.LayoutParams.FLAG_LAYOUT_NO_LIMITS,
            PixelFormat.TRANSLUCENT
        ).apply {
            gravity = Gravity.TOP or Gravity.START
            x = menuX
            y = menuY
        }

        val view = createOverlayComposeView(this, overlayOwner) {
            FloatingMenu(
                ui = ui,
                actions = actions,
                slideFromBottom = !canOpenAbove
            )
        }
        try {
            wm.addView(view, params)
            menuView = view
            menuParams = params
            ui.menuOpen = true
        } catch (error: Exception) {
            Log.e(TAG, "menu addView failed", error)
            menuView = null
            menuParams = null
        }
    }

    private fun closeMenu() {
        val view = menuView
        menuView = null
        menuParams = null
        ui.menuOpen = false
        menuDragDistance = 0f
        setDismissArmed(false)
        detachSmoothly(view, 0L)
    }

    private fun dragMenuBy(dy: Float) {
        val params = menuParams ?: return
        val view = menuView ?: return
        val wm = windowManager ?: return
        params.y += dy.toInt()
        try {
            wm.updateViewLayout(view, params)
        } catch (error: RuntimeException) {
            Log.w(TAG, "menu drag failed", error)
            return
        }
        menuDragDistance += dy
        setDismissArmed(menuDragDistance > dp(48))
    }

    private fun endMenuDrag() {
        if (ui.dismissArmed) {
            dismissEye()
            return
        }
        menuDragDistance = 0f
        setDismissArmed(false)
        val params = menuParams ?: return
        val view = menuView ?: return
        params.y = menuBaseY
        try {
            windowManager?.updateViewLayout(view, params)
        } catch (error: RuntimeException) {
            Log.w(TAG, "menu snap failed", error)
        }
    }

    private fun setDismissArmed(armed: Boolean) {
        if (ui.dismissArmed == armed) return
        ui.dismissArmed = armed
        if (armed) showDismissTarget() else hideDismissTarget()
    }

    private fun showDismissTarget() {
        if (dismissView != null) return
        val wm = windowManager ?: return
        val size = dp(64)
        val params = WindowManager.LayoutParams(
            size,
            size,
            WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY,
            WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or
                WindowManager.LayoutParams.FLAG_LAYOUT_NO_LIMITS,
            PixelFormat.TRANSLUCENT
        ).apply {
            gravity = Gravity.BOTTOM or Gravity.CENTER_HORIZONTAL
            y = dp(88)
        }
        val view = createOverlayComposeView(this, overlayOwner) {
            DismissTarget(ui)
        }
        try {
            wm.addView(view, params)
            dismissView = view
            dismissParams = params
        } catch (error: Exception) {
            Log.e(TAG, "dismiss target failed", error)
            dismissView = null
            dismissParams = null
        }
    }

    private fun hideDismissTarget() {
        val view = dismissView
        dismissView = null
        dismissParams = null
        detachSmoothly(view, 0L)
    }

    private fun dismissEye() {
        closeMenu()
        closePanel()
        hideDismissTarget()
        cancelScreenSelection()
        val eye = eyeView
        eyeView = null
        eyeParams = null
        safeRemove(eye)
        Toast.makeText(this, "Mata Shii dimatikan", Toast.LENGTH_SHORT).show()
        try {
            stopForeground(STOP_FOREGROUND_REMOVE)
        } catch (_: RuntimeException) {
        }
        stopSelf()
    }

    private fun showPanel(requestKeyboard: Boolean = false, startVoice: Boolean = false) {
        if (panelView != null) {
            if (requestKeyboard) ui.keyboardTick++
            if (startVoice) toggleRecordingFromPanel()
            return
        }
        if (!Settings.canDrawOverlays(this)) return
        val wm = windowManager ?: return
        val width = minOf(resources.displayMetrics.widthPixels - dp(24), dp(460)).coerceAtLeast(dp(280))

        val params = WindowManager.LayoutParams(
            width,
            WindowManager.LayoutParams.WRAP_CONTENT,
            WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY,
            WindowManager.LayoutParams.FLAG_NOT_TOUCH_MODAL,
            PixelFormat.TRANSLUCENT
        ).apply {
            gravity = Gravity.TOP or Gravity.CENTER_HORIZONTAL
            y = dp(72)
            softInputMode = WindowManager.LayoutParams.SOFT_INPUT_ADJUST_PAN
        }

        val view = createOverlayComposeView(this, overlayOwner) {
            FloatingPanel(ui = ui, actions = actions)
        }.apply {
            isFocusableInTouchMode = true
        }
        ui.draft = ""
        ui.reply = ""
        ui.status = if (!store.isConfigured) "Atur Server URL dan token di aplikasi Shii dulu" else "Siap membantu"
        ui.panelOpen = true
        ui.opacity = store.overlayOpacity
        try {
            wm.addView(view, params)
            panelView = view
            panelParams = params
            if (requestKeyboard) ui.keyboardTick++
            if (startVoice) toggleRecordingFromPanel()
        } catch (error: Throwable) {
            Log.e(TAG, "showPanel failed", error)
            panelView = null
            panelParams = null
            ui.panelOpen = false
            Toast.makeText(this, "Shii panel error: ${error.message}", Toast.LENGTH_LONG).show()
        }
    }

    private fun closePanel() {
        val view = panelView
        panelView = null
        panelParams = null
        pendingImage = null
        ui.imageAttached = false
        setLooking(false)
        panelInputSettled()
        if (view != null) {
            try {
                view.clearFocus()
                hideKeyboard(view)
            } catch (error: RuntimeException) {
                Log.w(TAG, "panel close failed", error)
            }
            // Let the IME finish detaching before the window is removed;
            // removing a focused window and the IME in the same frame crashes
            // on some OEM window managers.
            detachSmoothly(view, 100L)
        }
        tts.stop()
    }

    private fun setLooking(value: Boolean) {
        looking = value
        eyeView?.let { eye ->
            eye.looking = value
            eye.invalidate()
        }
    }

    private fun startScreenSelection() {
        val svc = ShiiAccessibilityService.instance
        if (svc == null) {
            Toast.makeText(this, "Aktifkan Akses Layar Shii dulu di Pengaturan", Toast.LENGTH_LONG).show()
            try {
                startActivity(
                    Intent(Settings.ACTION_ACCESSIBILITY_SETTINGS)
                        .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                )
            } catch (_: RuntimeException) {
            }
            return
        }
        if (selectionView != null) return
        val wm = windowManager ?: return
        val view = ScreenSelectView(
            context = this,
            onSelected = { rect -> finishScreenSelection(rect) },
            onCancel = { cancelScreenSelection() }
        )
        val params = WindowManager.LayoutParams(
            WindowManager.LayoutParams.MATCH_PARENT,
            WindowManager.LayoutParams.MATCH_PARENT,
            WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY,
            WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN or
                WindowManager.LayoutParams.FLAG_LAYOUT_NO_LIMITS,
            PixelFormat.TRANSLUCENT
        ).apply {
            gravity = Gravity.TOP or Gravity.START
            x = 0
            y = 0
        }
        selectionView = view
        selectionParams = params
        try {
            wm.addView(view, params)
        } catch (error: RuntimeException) {
            selectionView = null
            selectionParams = null
            Toast.makeText(this, "Gagal menampilkan pemilih area", Toast.LENGTH_SHORT).show()
        }
    }

    private fun cancelScreenSelection() {
        val view = selectionView
        selectionView = null
        selectionParams = null
        safeRemove(view)
        setLooking(false)
    }

    private fun finishScreenSelection(rect: RectF) {
        val view = selectionView ?: return
        val viewWidth = view.width
        val viewHeight = view.height
        selectionView = null
        selectionParams = null
        detachSmoothly(view, 0L)
        val svc = ShiiAccessibilityService.instance
        if (svc == null) {
            Toast.makeText(this, "Akses layar tidak aktif", Toast.LENGTH_LONG).show()
            return
        }
        setLooking(true)
        mainHandler.postDelayed({
            svc.captureScreen { bitmap ->
                if (bitmap == null) {
                    setLooking(false)
                    Toast.makeText(
                        this,
                        "Gagal mengambil screenshot. Pastikan layar tidak terproteksi.",
                        Toast.LENGTH_LONG
                    ).show()
                    return@captureScreen
                }
                try {
                    val sx = bitmap.width.toFloat() / maxOf(1, viewWidth)
                    val sy = bitmap.height.toFloat() / maxOf(1, viewHeight)
                    val left = (rect.left * sx).toInt().coerceIn(0, bitmap.width - 1)
                    val top = (rect.top * sy).toInt().coerceIn(0, bitmap.height - 1)
                    val right = (rect.right * sx).toInt().coerceIn(left + 1, bitmap.width)
                    val bottom = (rect.bottom * sy).toInt().coerceIn(top + 1, bitmap.height)
                    val full = left <= 0 && top <= 0 && right >= bitmap.width && bottom >= bitmap.height
                    val chosen = if (full) bitmap else Bitmap.createBitmap(bitmap, left, top, right - left, bottom - top)
                    if (!full) bitmap.recycle()
                    val scaled = scaleForVision(chosen)
                    val out = ByteArrayOutputStream()
                    scaled.compress(Bitmap.CompressFormat.JPEG, 82, out)
                    pendingImage = out.toByteArray()
                    ui.imageAttached = true
                    setLooking(false)
                    closeMenu()
                    showPanel(requestKeyboard = true)
                    ui.status = "Area layar siap. Tanya apa saja tentang ini."
                } catch (error: Exception) {
                    Log.e(TAG, "screen crop failed", error)
                    setLooking(false)
                    Toast.makeText(this, "Gagal memproses screenshot", Toast.LENGTH_LONG).show()
                }
            }
        }, 140L)
    }

    private fun scaleForVision(source: Bitmap, maxDim: Int = 1400): Bitmap {
        val w = source.width
        val h = source.height
        val maxSide = maxOf(w, h)
        if (maxSide <= maxDim) return source
        val ratio = maxDim.toFloat() / maxSide
        val scaled = Bitmap.createScaledBitmap(
            source,
            (w * ratio).toInt().coerceAtLeast(1),
            (h * ratio).toInt().coerceAtLeast(1),
            true
        )
        if (scaled !== source) source.recycle()
        return scaled
    }

    private fun panelInputSettled() {
        ui.panelOpen = false
        ui.busy = false
        ui.recording = false
        busy = false
        recording = false
    }

    private fun hideKeyboard() {
        panelView?.let { hideKeyboard(it) }
    }

    private fun hideKeyboard(view: View) {
        try {
            val token = view.windowToken ?: return
            val imm = getSystemService(InputMethodManager::class.java)
            imm?.hideSoftInputFromWindow(token, 0)
        } catch (_: RuntimeException) {
        }
    }

    private fun setProgress(value: Int) {
        progress = value
        ui.progress = value
        eyeView?.let { view ->
            view.progress = value
            view.invalidate()
        }
    }

    private val resetProgressRunnable = Runnable { setProgress(-1) }

    private fun completeProgress() {
        setProgress(100)
        mainHandler.removeCallbacks(resetProgressRunnable)
        mainHandler.postDelayed(resetProgressRunnable, 1200L)
    }

    private fun sendFromPanel() {
        val text = ui.draft.trim()
        if (text.isBlank() || busy) return
        if (!store.isConfigured) {
            ui.status = "Atur Server URL dan token di aplikasi Shii dulu"
            return
        }
        ui.draft = ""
        ui.busy = true
        busy = true
        setProgress(20)
        ui.reply = ""
        ui.status = "Shii sedang berpikir..."
        val image = pendingImage
        if (image != null) {
            setLooking(true)
            eyeView?.progress = 55
            eyeView?.invalidate()
        }
        scope.launch {
            try {
                val answer = if (image != null) api.askVision(image, text) else api.chat(text, store.sessionId)
                ui.reply = answer
                ui.status = "Siap"
                completeProgress()
                tts.speak(answer, lastLanguage)
            } catch (error: Exception) {
                setProgress(99)
                ui.status = "Gagal: ${error.message}"
            } finally {
                setLooking(false)
                busy = false
                ui.busy = false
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
            ui.status = "Beri izin mikrofon di aplikasi Shii dulu"
            return
        }
        try {
            recorder.start()
            recording = true
            ui.recording = true
            setProgress(10)
            ui.status = "Mendengarkan..."
        } catch (error: Exception) {
            ui.status = "Gagal merekam: ${error.message}"
        }
    }

    private fun stopPanelRecording() {
        val file = recorder.stop()
        recording = false
        ui.recording = false
        if (file == null) {
            ui.status = "Rekaman terlalu pendek"
            return
        }
        busy = true
        ui.busy = true
        setProgress(35)
        ui.reply = ""
        ui.status = "Mentranskripsi suara..."
        scope.launch {
            try {
                val result = api.transcribe(file)
                if (result.text.isBlank()) {
                    ui.status = "Suara tidak terdengar"
                    return@launch
                }
                lastLanguage = result.language ?: "en"
                ui.draft = result.text
                ui.status = "Shii sedang berpikir..."
                setProgress(55)
                val image = pendingImage
                if (image != null) setLooking(true)
                val answer = if (image != null) api.askVision(image, result.text) else api.chat(result.text, store.sessionId)
                ui.reply = answer
                ui.status = "Siap"
                completeProgress()
                tts.speak(answer, lastLanguage)
            } catch (error: Exception) {
                setProgress(99)
                ui.status = "Gagal: ${error.message}"
            } finally {
                setLooking(false)
                busy = false
                ui.busy = false
            }
        }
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
        isRunning = false
        getSharedPreferences(SettingsStore.PREFS_NAME, MODE_PRIVATE)
            .unregisterOnSharedPreferenceChangeListener(prefsListener)
        scope.cancel()
        mainHandler.removeCallbacksAndMessages(null)
        safeRemove(menuView)
        safeRemove(panelView)
        safeRemove(dismissView)
        safeRemove(selectionView)
        safeRemove(eyeView)
        for (view in pendingRemovals.toList()) {
            safeRemove(view)
        }
        pendingRemovals.clear()
        menuView = null
        menuParams = null
        panelView = null
        panelParams = null
        dismissView = null
        dismissParams = null
        selectionView = null
        selectionParams = null
        eyeView = null
        eyeParams = null
        ui.menuOpen = false
        ui.panelOpen = false
        recorder.cancel()
        tts.shutdown()
        overlayOwner.destroy()
        super.onDestroy()
    }

    override fun onBind(intent: Intent?): IBinder? = null

    private fun dp(value: Int): Int = (value * resources.displayMetrics.density).toInt()

    companion object {
        private const val TAG = "ShiiOverlay"
        private const val CHANNEL_ID = "shii_overlay"
        private const val NOTIFICATION_ID = 1001
        private const val PREFS_NAME = "shii_overlay"
        private const val ACTION_STOP = "dev.projectshii.assistant.action.STOP_OVERLAY"

        /** Shared with MainActivity so the in-app button can toggle the eye. */
        @Volatile
        var isRunning: Boolean = false
    }
}

private class EyeView(context: Context) : View(context) {
    var onTap: (() -> Unit)? = null
    var onLongPress: (() -> Unit)? = null
    var onMove: ((Int, Int) -> Unit)? = null
    var onMoveEnd: (() -> Unit)? = null
    var onDragStart: (() -> Unit)? = null
    var anchorX: Int = 0
    var anchorY: Int = 0
    var progress: Int = -1
    var looking: Boolean = false

    private val touchSlop = ViewConfiguration.get(context).scaledTouchSlop
    private var downRawX = 0f
    private var downRawY = 0f
    private var startX = 0
    private var startY = 0
    private var moved = false
    private var downAt = 0L

    private val background = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.argb(190, 18, 26, 46)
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
    private val ringBackground = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.parseColor("#334155")
        style = Paint.Style.STROKE
        strokeCap = Paint.Cap.ROUND
    }
    private val ringProgress = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.parseColor("#6EE7F9")
        style = Paint.Style.STROKE
        strokeCap = Paint.Cap.ROUND
    }
    private val percentPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.parseColor("#6EE7F9")
        textAlign = Paint.Align.CENTER
        typeface = Typeface.DEFAULT_BOLD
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
                    onDragStart?.invoke()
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
                    if (duration >= 600L) onLongPress?.invoke() else {
                        performClick()
                        onTap?.invoke()
                    }
                } else {
                    onMoveEnd?.invoke()
                }
                return true
            }

            MotionEvent.ACTION_CANCEL -> {
                if (moved) onMoveEnd?.invoke()
                return true
            }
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

        if (progress in 0..100) {
            val stroke = radius * 0.13f
            ringBackground.strokeWidth = stroke
            ringProgress.strokeWidth = stroke
            val inset = stroke / 2f + radius * 0.08f
            val oval = RectF(cx - radius + inset, cy - radius + inset, cx + radius - inset, cy + radius - inset)
            canvas.drawArc(oval, -90f, 360f, false, ringBackground)
            canvas.drawArc(oval, -90f, 360f * (progress / 100f), false, ringProgress)
            percentPaint.textSize = radius * 0.46f
            val baseline = cy - (percentPaint.descent() + percentPaint.ascent()) / 2f
            canvas.drawText("$progress%", cx, baseline, percentPaint)
            return
        }

        if (!looking) {
            val stroke = radius * 0.11f
            eyelidPaint.strokeWidth = stroke
            val rx = radius * 0.50f
            val ry = radius * 0.30f
            val oval = RectF(cx - rx, cy - ry * 0.4f, cx + rx, cy + ry * 1.1f)
            canvas.drawArc(oval, 15f, 150f, false, eyelidPaint)
            return
        }

        val rx = radius * 0.56f
        val ry = radius * 0.34f
        canvas.drawOval(RectF(cx - rx, cy - ry, cx + rx, cy + ry), eyePaint)
        canvas.drawCircle(cx, cy, radius * 0.20f, pupilPaint)
        canvas.drawCircle(cx - radius * 0.07f, cy - radius * 0.08f, radius * 0.055f, glintPaint)
    }

    private val eyelidPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.parseColor("#6EE7F9")
        style = Paint.Style.STROKE
        strokeCap = Paint.Cap.ROUND
    }
}

/**
 * Full-screen overlay for Circle-to-Search. Draw freely (lasso / circle / box
 * like a paint app) with one finger, release to select the drawn region's
 * bounding box, tap to capture the whole screen, or tap "Batal" to cancel.
 */
private class ScreenSelectView(
    context: Context,
    private val onSelected: (RectF) -> Unit,
    private val onCancel: () -> Unit
) : View(context) {
    private val density = resources.displayMetrics.density
    private fun dp(value: Float): Float = value * density

    private val dimPaint = Paint().apply { color = Color.argb(135, 0, 0, 0) }
    private val clearPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        xfermode = PorterDuffXfermode(PorterDuff.Mode.CLEAR)
        style = Paint.Style.FILL
    }
    private val hintPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.WHITE
        textSize = dp(13f)
        textAlign = Paint.Align.CENTER
    }
    private val pillPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = Color.argb(180, 11, 16, 32) }
    private val buttonTextPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.WHITE
        textSize = dp(14f)
        textAlign = Paint.Align.CENTER
        typeface = Typeface.DEFAULT_BOLD
    }
    private val selectStroke = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.parseColor("#6EE7F9")
        style = Paint.Style.STROKE
        strokeWidth = dp(3f)
        strokeCap = Paint.Cap.ROUND
        strokeJoin = Paint.Join.ROUND
    }
    private val selectFill = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.argb(38, 110, 231, 249)
        style = Paint.Style.FILL
    }

    private val cancelRect = RectF()
    private val path = Path()
    private val bounds = RectF()
    private var lastX = 0f
    private var lastY = 0f
    private var trail = 0f
    private var dragging = false
    private var canceling = false

    override fun onSizeChanged(w: Int, h: Int, oldw: Int, oldh: Int) {
        super.onSizeChanged(w, h, oldw, oldh)
        cancelRect.set(dp(16f), dp(48f), dp(104f), dp(88f))
    }

    override fun onDraw(canvas: Canvas) {
        super.onDraw(canvas)
        val w = width.toFloat()
        val h = height.toFloat()
        val hasPath = dragging && !path.isEmpty

        // Dim everything, then punch out the freehand-drawn area so the
        // selected region is clearly visible while drawing (like "circle to
        // search" / a paint lasso).
        val layer = canvas.saveLayer(0f, 0f, w, h, null)
        canvas.drawRect(0f, 0f, w, h, dimPaint)
        if (hasPath) {
            canvas.drawPath(path, clearPaint)
        }
        canvas.restoreToCount(layer)
        if (hasPath) {
            canvas.drawPath(path, selectFill)
            canvas.drawPath(path, selectStroke)
        }

        val hint = "Gambar area bebas · lepas = pilih · ketuk = seluruh layar"
        val textWidth = hintPaint.measureText(hint)
        val top = dp(96f)
        canvas.drawRoundRect(
            RectF(w / 2f - textWidth / 2f - dp(14f), top, w / 2f + textWidth / 2f + dp(14f), top + dp(34f)),
            dp(17f),
            dp(17f),
            pillPaint
        )
        canvas.drawText(hint, w / 2f, top + dp(22f), hintPaint)

        canvas.drawRoundRect(cancelRect, dp(18f), dp(18f), pillPaint)
        canvas.drawText("Batal", cancelRect.centerX(), cancelRect.centerY() + dp(5f), buttonTextPaint)
    }

    override fun onTouchEvent(event: MotionEvent): Boolean {
        when (event.actionMasked) {
            MotionEvent.ACTION_DOWN -> {
                if (cancelRect.contains(event.x, event.y)) {
                    canceling = true
                    return true
                }
                path.reset()
                bounds.setEmpty()
                lastX = event.x
                lastY = event.y
                trail = 0f
                dragging = true
                path.moveTo(event.x, event.y)
                bounds.set(event.x, event.y, event.x, event.y)
                invalidate()
                return true
            }

            MotionEvent.ACTION_MOVE -> {
                if (canceling) return true
                if (dragging) {
                    val dx = event.x - lastX
                    val dy = event.y - lastY
                    val step = hypot(dx.toDouble(), dy.toDouble()).toFloat()
                    if (step >= 2f) {
                        // Midpoint smoothing keeps the hand-drawn stroke soft.
                        val midX = (lastX + event.x) / 2f
                        val midY = (lastY + event.y) / 2f
                        path.quadTo(lastX, lastY, midX, midY)
                        lastX = event.x
                        lastY = event.y
                        trail += step
                        bounds.union(event.x, event.y)
                        invalidate()
                    }
                }
                return true
            }

            MotionEvent.ACTION_UP -> {
                if (canceling) {
                    canceling = false
                    onCancel()
                    return true
                }
                if (!dragging) return true
                dragging = false
                if (trail < dp(24f)) {
                    // Simple tap = capture the whole screen.
                    path.reset()
                    onSelected(RectF(0f, 0f, width.toFloat(), height.toFloat()))
                    return true
                }
                val left = bounds.left.coerceIn(0f, width.toFloat())
                val top = bounds.top.coerceIn(0f, height.toFloat())
                val right = bounds.right.coerceIn(0f, width.toFloat())
                val bottom = bounds.bottom.coerceIn(0f, height.toFloat())
                if (right - left > dp(16f) && bottom - top > dp(16f)) {
                    onSelected(RectF(left, top, right, bottom))
                } else {
                    onCancel()
                }
                return true
            }

            MotionEvent.ACTION_CANCEL -> {
                dragging = false
                path.reset()
                onCancel()
                return true
            }
        }
        return super.onTouchEvent(event)
    }
}
