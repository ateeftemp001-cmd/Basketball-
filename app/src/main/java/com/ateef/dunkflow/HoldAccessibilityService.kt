package com.ateef.dunkflow

import android.accessibilityservice.AccessibilityService
import android.accessibilityservice.GestureDescription
import android.content.Intent
import android.graphics.Bitmap
import android.graphics.Path
import android.graphics.PointF
import android.view.Display
import android.view.accessibility.AccessibilityEvent

class HoldAccessibilityService : AccessibilityService() {

    companion object {
        @Volatile
        var instance: HoldAccessibilityService? = null
            private set
    }

    override fun onServiceConnected() {
        super.onServiceConnected()
        instance = this
    }

    override fun onAccessibilityEvent(event: AccessibilityEvent?) {
        // Screen analysis is driven on demand by DunkOverlayService via takeScreenshot.
    }

    override fun onInterrupt() {
        // No persistent state to clean up on interrupt.
    }

    override fun onUnbind(intent: Intent?): Boolean {
        if (instance === this) {
            instance = null
        }
        return super.onUnbind(intent)
    }

    override fun onDestroy() {
        if (instance === this) {
            instance = null
        }
        super.onDestroy()
    }

    /**
     * Captures the current screen without a MediaProjection consent popup (API 30+)
     * and converts the HardwareBuffer into a readable ARGB_8888 software Bitmap.
     */
    fun captureScreenBitmap(onResult: (Bitmap?) -> Unit) {
        takeScreenshot(
            Display.DEFAULT_DISPLAY,
            mainExecutor,
            object : TakeScreenshotCallback {
                override fun onSuccess(screenshot: ScreenshotResult) {
                    val hardwareBuffer = screenshot.hardwareBuffer
                    var wrapped: Bitmap? = null
                    val readableBitmap = try {
                        wrapped = Bitmap.wrapHardwareBuffer(hardwareBuffer, screenshot.colorSpace)
                        wrapped?.copy(Bitmap.Config.ARGB_8888, false)
                    } catch (_: Throwable) {
                        null
                    } finally {
                        wrapped?.recycle()
                        hardwareBuffer.close()
                    }
                    onResult(readableBitmap)
                }

                override fun onFailure(errorCode: Int) {
                    onResult(null)
                }
            }
        )
    }

    /**
     * Smoothly draws the planned ramp using GestureDescription so Dunk Flow freezes
     * the basketball during touch-down and releases it cleanly when the stroke ends.
     */
    fun drawRampPath(
        points: List<PointF>,
        durationMs: Long = 250L,
        onDone: (() -> Unit)? = null
    ) {
        if (points.size < 2) {
            onDone?.invoke()
            return
        }

        val path = Path().apply {
            moveTo(points[0].x, points[0].y)
            when (points.size) {
                2 -> lineTo(points[1].x, points[1].y)
                3 -> quadTo(points[1].x, points[1].y, points[2].x, points[2].y)
                else -> {
                    for (i in 1 until points.size) {
                        lineTo(points[i].x, points[i].y)
                    }
                }
            }
        }

        val clampedDuration = durationMs.coerceAtLeast(60L)
        val stroke = GestureDescription.StrokeDescription(path, 0L, clampedDuration)
        val gesture = GestureDescription.Builder()
            .addStroke(stroke)
            .build()

        val dispatched = dispatchGesture(
            gesture,
            object : GestureResultCallback() {
                override fun onCompleted(gestureDescription: GestureDescription?) {
                    onDone?.invoke()
                }

                override fun onCancelled(gestureDescription: GestureDescription?) {
                    onDone?.invoke()
                }
            },
            null
        )

        if (!dispatched) {
            onDone?.invoke()
        }
    }
}
