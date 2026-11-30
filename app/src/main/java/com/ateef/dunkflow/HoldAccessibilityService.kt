package com.ateef.dunkflow

import android.accessibilityservice.AccessibilityService
import android.accessibilityservice.GestureDescription
import android.content.Intent
import android.graphics.Bitmap
import android.graphics.Path
import android.graphics.PointF
import android.os.Build
import android.view.Display
import android.view.accessibility.AccessibilityEvent

class HoldAccessibilityService : AccessibilityService() {

    companion object {
        @Volatile
        var instance: HoldAccessibilityService? = null
    }

    private var activeStroke: GestureDescription.StrokeDescription? = null

    @Volatile
    var isGestureBusy = false

    override fun onServiceConnected() {
        super.onServiceConnected()
        instance = this
    }

    override fun onAccessibilityEvent(event: AccessibilityEvent?) {}

    override fun onInterrupt() {
        activeStroke = null
        isGestureBusy = false
    }

    override fun onUnbind(intent: Intent?): Boolean {
        instance = null
        activeStroke = null
        isGestureBusy = false
        return super.onUnbind(intent)
    }

    override fun onDestroy() {
        instance = null
        activeStroke = null
        isGestureBusy = false
        super.onDestroy()
    }

    fun moveFingerTo(
        from: PointF,
        to: PointF,
        durationMs: Long,
        resetChain: Boolean = false,
        onStepDone: (Boolean) -> Unit
    ) {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.O) {
            onStepDone(false)
            return
        }
        val safeMs = durationMs.coerceIn(32L, 250L)
        val path = Path().apply {
            moveTo(from.x, from.y)
            lineTo(to.x, to.y)
        }
        try {
            val prev = if (resetChain) null else activeStroke
            val stroke = if (prev != null) {
                prev.continueStroke(path, 0L, safeMs, true)
            } else {
                GestureDescription.StrokeDescription(path, 0L, safeMs, true)
            }
            activeStroke = stroke
            isGestureBusy = true
            val gesture = GestureDescription.Builder().addStroke(stroke).build()
            val ok = dispatchGesture(gesture, object : GestureResultCallback() {
                override fun onCompleted(gestureDescription: GestureDescription?) {
                    isGestureBusy = false
                    onStepDone(true)
                }

                override fun onCancelled(gestureDescription: GestureDescription?) {
                    isGestureBusy = false
                    activeStroke = null
                    onStepDone(false)
                }
            }, null)
            if (!ok) {
                isGestureBusy = false
                activeStroke = null
                onStepDone(false)
            }
        } catch (_: Throwable) {
            isGestureBusy = false
            activeStroke = null
            onStepDone(false)
        }
    }

    fun liftFinger(at: PointF) {
        val prev = activeStroke
        activeStroke = null
        isGestureBusy = false
        if (prev != null && Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            try {
                val path = Path().apply {
                    moveTo(at.x, at.y)
                    lineTo(at.x + 1f, at.y)
                }
                val endStroke = prev.continueStroke(path, 0L, 20L, false)
                val gesture = GestureDescription.Builder().addStroke(endStroke).build()
                dispatchGesture(gesture, null, null)
            } catch (_: Throwable) {
            }
        }
    }

    fun captureScreenBitmap(onResult: (Bitmap?) -> Unit) {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.R) {
            onResult(null)
            return
        }
        try {
            takeScreenshot(
                Display.DEFAULT_DISPLAY,
                mainExecutor,
                object : TakeScreenshotCallback {
                    override fun onSuccess(screenshot: ScreenshotResult) {
                        var hwBmp: Bitmap? = null
                        try {
                            val hwBuffer = screenshot.hardwareBuffer
                            val colorSpace = screenshot.colorSpace
                            hwBmp = Bitmap.wrapHardwareBuffer(hwBuffer, colorSpace)
                            val softBmp = hwBmp?.copy(Bitmap.Config.ARGB_8888, false)
                            hwBmp?.recycle()
                            hwBuffer.close()
                            onResult(softBmp)
                        } catch (_: Throwable) {
                            try { hwBmp?.recycle() } catch (_: Throwable) {}
                            onResult(null)
                        }
                    }

                    override fun onFailure(errorCode: Int) {
                        onResult(null)
                    }
                }
            )
        } catch (_: Throwable) {
            onResult(null)
        }
    }
}
