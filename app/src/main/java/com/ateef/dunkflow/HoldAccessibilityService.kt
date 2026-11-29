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

    override fun onServiceConnected() {
        super.onServiceConnected()
        instance = this
    }

    override fun onAccessibilityEvent(event: AccessibilityEvent?) {}

    override fun onInterrupt() {}

    override fun onUnbind(intent: Intent?): Boolean {
        instance = null
        return super.onUnbind(intent)
    }

    override fun onDestroy() {
        instance = null
        super.onDestroy()
    }

    fun drawRampPath(points: List<PointF>, durationMs: Long = 140L, onDone: (() -> Unit)? = null): Boolean {
        if (points.size < 2) return false
        val path = Path().apply {
            moveTo(points[0].x, points[0].y)
            if (points.size == 2) {
                lineTo(points[1].x, points[1].y)
            } else {
                for (i in 1 until points.size - 1) {
                    val xc = (points[i].x + points[i + 1].x) * 0.5f
                    val yc = (points[i].y + points[i + 1].y) * 0.5f
                    quadTo(points[i].x, points[i].y, xc, yc)
                }
                val last = points.last()
                lineTo(last.x, last.y)
            }
        }
        val safeMs = durationMs.coerceIn(90L, 600L)
        val stroke = GestureDescription.StrokeDescription(path, 0L, safeMs)
        val gesture = GestureDescription.Builder().addStroke(stroke).build()
        return dispatchGesture(gesture, object : GestureResultCallback() {
            override fun onCompleted(gestureDescription: GestureDescription?) {
                onDone?.invoke()
            }
            override fun onCancelled(gestureDescription: GestureDescription?) {
                onDone?.invoke()
            }
        }, null)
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
                        try {
                            val hwBuffer = screenshot.hardwareBuffer
                            val colorSpace = screenshot.colorSpace
                            val hwBmp = Bitmap.wrapHardwareBuffer(hwBuffer, colorSpace)
                            val softBmp = hwBmp?.copy(Bitmap.Config.ARGB_8888, false)
                            hwBmp?.recycle()
                            hwBuffer.close()
                            onResult(softBmp)
                        } catch (_: Exception) {
                            onResult(null)
                        }
                    }
                    override fun onFailure(errorCode: Int) {
                        onResult(null)
                    }
                }
            )
        } catch (_: Exception) {
            onResult(null)
        }
    }
}
