package dev.projectshii.assistant

import android.accessibilityservice.AccessibilityService
import android.graphics.Bitmap
import android.hardware.HardwareBuffer
import android.os.Build
import android.view.Display
import android.view.accessibility.AccessibilityEvent

/**
 * Minimal AccessibilityService that only exposes screenshot capture for
 * Circle-to-Search / "what is on my screen" flows. Screen reads are triggered
 * explicitly by the user; no automatic UI-tree scraping is performed.
 */
class ShiiAccessibilityService : AccessibilityService() {
    override fun onServiceConnected() {
        super.onServiceConnected()
        instance = this
    }

    override fun onAccessibilityEvent(event: AccessibilityEvent?) = Unit

    override fun onInterrupt() = Unit

    override fun onDestroy() {
        if (instance === this) instance = null
        super.onDestroy()
    }

    fun captureScreen(callback: (Bitmap?) -> Unit) {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.R) {
            callback(null)
            return
        }
        try {
            takeScreenshot(
                Display.DEFAULT_DISPLAY,
                mainExecutor,
                object : TakeScreenshotCallback {
                    override fun onSuccess(result: ScreenshotResult) {
                        var buffer: HardwareBuffer? = null
                        try {
                            buffer = result.hardwareBuffer
                            val bitmap = Bitmap.wrapHardwareBuffer(buffer, result.colorSpace)
                                ?.copy(Bitmap.Config.ARGB_8888, false)
                            callback(bitmap)
                        } catch (_: Exception) {
                            callback(null)
                        } finally {
                            try {
                                buffer?.close()
                            } catch (_: Exception) {
                            }
                        }
                    }

                    override fun onFailure(errorCode: Int) {
                        callback(null)
                    }
                }
            )
        } catch (_: Exception) {
            callback(null)
        }
    }

    companion object {
        @Volatile
        var instance: ShiiAccessibilityService? = null
            private set
    }
}
