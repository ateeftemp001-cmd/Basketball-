package com.ateef.dunkflow

import android.accessibilityservice.AccessibilityService
import android.accessibilityservice.GestureDescription
import android.accessibilityservice.GestureDescription.StrokeDescription
import android.graphics.Bitmap
import android.graphics.Path
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.view.Display
import android.view.accessibility.AccessibilityEvent
import java.util.concurrent.ExecutorService
import java.util.concurrent.Executors
import kotlin.math.cos
import kotlin.math.min
import kotlin.math.sin

/**
 * Captures frames with takeScreenshot() (API 30+) and drives one continuous "whip-turn" touch
 * using willContinue strokes + continueStroke() (API 26+).
 */
class HoldAccessibilityService : AccessibilityService() {

    interface Listener {
        fun onStatus(status: String)
        fun onAutoChanged(on: Boolean)
    }

    companion object {
        @Volatile var instance: HoldAccessibilityService? = null
        @Volatile var listener: Listener? = null

        private const val MAX_CHAIN_STEPS = 28       // reset the stroke chain so Android never cancels it
        private const val ANCHOR_X_FRAC = 0.50f
        private const val ANCHOR_Y_FRAC = 0.78f
        private const val RADIUS_FRAC = 0.13f        // finger swing radius relative to screen width
    }

    private val main = Handler(Looper.getMainLooper())
    private var shotExecutor: ExecutorService? = null
    private val brain = GourdfallAutoBrain()

    @Volatile private var auto = false
    val isAuto: Boolean get() = auto

    var fastMode: Boolean
        get() = brain.fast
        set(value) { brain.fast = value }

    // ---- Screen capture state ----
    private var scanning = false
    @Volatile private var screenW = 1080
    @Volatile private var screenH = 2400
    private val scanRunnable = Runnable { requestScan() }

    // ---- Gesture state (main thread only) ----
    private var lastStroke: StrokeDescription? = null
    private var stepsInChain = 0
    private var inFlight = false
    private var liftRequested = false
    private var curX = 0f
    private var curY = 0f
    private val aimPoint = FloatArray(2)

    private val gestureCallback = object : AccessibilityService.GestureResultCallback() {
        override fun onCompleted(gestureDescription: GestureDescription?) {
            inFlight = false
            if (liftRequested || !auto) {
                if (lastStroke != null) sendLiftNow() else liftRequested = false
            } else {
                pumpGesture()
            }
        }

        override fun onCancelled(gestureDescription: GestureDescription?) {
            inFlight = false
            lastStroke = null
            stepsInChain = 0
            liftRequested = false
            if (auto) main.postDelayed({ pumpGesture() }, 40L)
        }
    }

    override fun onServiceConnected() {
        super.onServiceConnected()
        instance = this
        shotExecutor = Executors.newSingleThreadExecutor()
        val dm = resources.displayMetrics
        screenW = dm.widthPixels
        screenH = dm.heightPixels
    }

    override fun onAccessibilityEvent(event: AccessibilityEvent?) { /* not used */ }

    override fun onInterrupt() {
        setAuto(false)
    }

    override fun onUnbind(intent: android.content.Intent?): Boolean {
        setAuto(false)
        instance = null
        return super.onUnbind(intent)
    }

    override fun onDestroy() {
        auto = false
        main.removeCallbacksAndMessages(null)
        shotExecutor?.shutdownNow()
        shotExecutor = null
        instance = null
        super.onDestroy()
    }

    // =============================================================================================
    // Public control
    // =============================================================================================

    fun setAuto(on: Boolean) {
        if (on == auto) return
        auto = on
        if (on) {
            brain.reset()
            liftRequested = false
            main.removeCallbacks(scanRunnable)
            requestScan()
            pumpGesture()
        } else {
            main.removeCallbacks(scanRunnable)
            liftFinger()
        }
        listener?.onAutoChanged(on)
    }

    /** Ends the continuing stroke chain cleanly (willContinue = false). */
    fun liftFinger() {
        liftRequested = true
        if (inFlight) return          // the completion callback will send the lift
        if (lastStroke != null) sendLiftNow() else liftRequested = false
    }

    // =============================================================================================
    // Gesture driver
    // =============================================================================================

    private fun sendLiftNow() {
        val s = lastStroke
        liftRequested = false
        if (s == null) return
        val path = Path()
        path.moveTo(curX, curY)
        path.lineTo(curX + 1f, curY)
        lastStroke = null
        stepsInChain = 0
        val stroke = try {
            s.continueStroke(path, 0L, 10L, false)
        } catch (e: Exception) {
            return
        }
        val ok = dispatchGesture(GestureDescription.Builder().addStroke(stroke).build(), gestureCallback, null)
        inFlight = ok
    }

    private fun pumpGesture() {
        if (!auto || inFlight) return

        val w = screenW.toFloat()
        val h = screenH.toFloat()
        val anchorX = w * ANCHOR_X_FRAC
        val anchorY = h * ANCHOR_Y_FRAC
        val radius = w * RADIUS_FRAC

        val a = brain.nextAimAngle()
        var tx = anchorX + radius * cos(a)
        var ty = anchorY + radius * sin(a)
        tx = tx.coerceIn(2f, w - 2f)
        ty = ty.coerceIn(2f, h - 2f)
        aimPoint[0] = tx
        aimPoint[1] = ty

        val prev = lastStroke
        val startX = if (prev == null) anchorX else curX
        val startY = if (prev == null) anchorY else curY
        val ddx = tx - startX
        val ddy = ty - startY
        if (ddx * ddx + ddy * ddy < 4f) ty = (ty + 3f).coerceAtMost(h - 2f)

        val path = Path()
        path.moveTo(startX, startY)
        path.lineTo(tx, ty)

        stepsInChain++
        val willContinue = stepsInChain < MAX_CHAIN_STEPS
        val duration = brain.stepMs

        val stroke = try {
            if (prev == null) StrokeDescription(path, 0L, duration, willContinue)
            else prev.continueStroke(path, 0L, duration, willContinue)
        } catch (e: Exception) {
            lastStroke = null
            stepsInChain = 0
            main.postDelayed({ pumpGesture() }, 60L)
            return
        }

        val ok = dispatchGesture(GestureDescription.Builder().addStroke(stroke).build(), gestureCallback, null)
        if (!ok) {
            lastStroke = null
            stepsInChain = 0
            main.postDelayed({ pumpGesture() }, 60L)
            return
        }
        inFlight = true
        curX = tx
        curY = ty
        if (willContinue) {
            lastStroke = stroke
        } else {
            lastStroke = null
            stepsInChain = 0
        }
    }

    // =============================================================================================
    // Screen scanning
    // =============================================================================================

    private fun requestScan() {
        if (!auto || scanning) return
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.R) {
            listener?.onStatus("API30+")
            return
        }
        val exec = shotExecutor ?: return
        scanning = true
        val t0 = SystemClock.uptimeMillis()
        try {
            takeScreenshot(
                Display.DEFAULT_DISPLAY,
                exec,
                object : AccessibilityService.TakeScreenshotCallback {
                    override fun onSuccess(screenshot: AccessibilityService.ScreenshotResult) {
                        var complete = false
                        try {
                            complete = processShot(screenshot)
                        } catch (t: Throwable) {
                            complete = false
                        }
                        main.post {
                            scanning = false
                            afterScan(complete, t0)
                        }
                    }

                    override fun onFailure(errorCode: Int) {
                        main.post {
                            scanning = false
                            if (auto) main.postDelayed(scanRunnable, 250L)
                        }
                    }
                }
            )
        } catch (t: Throwable) {
            scanning = false
            if (auto) main.postDelayed(scanRunnable, 400L)
        }
    }

    private fun processShot(result: AccessibilityService.ScreenshotResult): Boolean {
        val hb = result.hardwareBuffer
        var hw: Bitmap? = null
        var soft: Bitmap? = null
        var scaled: Bitmap? = null
        try {
            hw = Bitmap.wrapHardwareBuffer(hb, result.colorSpace) ?: return false
            soft = hw.copy(Bitmap.Config.ARGB_8888, false) ?: return false
            val w = soft.width
            val h = soft.height
            if (w <= 0 || h <= 0) return false
            screenW = w
            screenH = h
            val gw = GourdfallAutoBrain.GRID_W
            val gh = Math.round(gw * h / w.toFloat()).coerceAtLeast(1)
            scaled = Bitmap.createScaledBitmap(soft, gw, gh, false)
            val buf = brain.ensureBuffer(gw * gh)
            scaled.getPixels(buf, 0, gw, 0, 0, gw, gh)
            return brain.analyze(buf, gw, gh)
        } finally {
            if (scaled != null && scaled !== soft) scaled.recycle()
            soft?.recycle()
            hw?.recycle()
            hb.close()
        }
    }

    private fun afterScan(roundComplete: Boolean, startedAt: Long) {
        if (!auto) return
        if (roundComplete) {
            setAuto(false)
            listener?.onStatus("DONE")
            return
        }
        listener?.onStatus(brain.status)
        val elapsed = SystemClock.uptimeMillis() - startedAt
        val delay = (brain.scanIntervalMs - elapsed).coerceAtLeast(0L)
        main.postDelayed(scanRunnable, min(delay, 400L))
    }
}
