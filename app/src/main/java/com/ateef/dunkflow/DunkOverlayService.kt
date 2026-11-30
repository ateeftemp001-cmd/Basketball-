package com.ateef.dunkflow

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.PixelFormat
import android.graphics.PointF
import android.graphics.Typeface
import android.os.Build
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.provider.Settings
import android.view.Gravity
import android.view.MotionEvent
import android.view.View
import android.view.WindowManager
import android.widget.Button
import android.widget.LinearLayout
import android.widget.TextView
import android.widget.Toast
import kotlinx.coroutines.flow.MutableStateFlow
import java.util.concurrent.Executors
import kotlin.math.hypot
import kotlin.math.min

class DunkOverlayService : Service() {

    companion object {
        val isRunning = MutableStateFlow(false)
    }

    private lateinit var wm: WindowManager
    private lateinit var barView: LinearLayout
    private lateinit var padView: SteerPadView
    private lateinit var autoBtn: Button
    private lateinit var padBtn: Button
    private lateinit var statusText: TextView

    private val uiHandler = Handler(Looper.getMainLooper())
    private val worker = Executors.newSingleThreadExecutor()

    private var screenW = 1080f
    private var screenH = 2400f

    @Volatile private var isAutoMode = false
    @Volatile private var isScanning = false
    @Volatile private var isPausedForTap = false

    private var isPadVisible = true
    private var isThumbDown = false
    private var stepDurationMs = 50L
    private var wiggleWidth = 48f

    private var manualSteerX = 0f
    private var manualSteerY = 0f
    private var aiSteerX = 0f
    private var aiSteerY = 0f
    private var aiIsDodging = false

    private var anchorX = 540f
    private var anchorY = 1200f
    private var lastSentX = 540f
    private var lastSentY = 1200f
    private var wiggleSign = 1f
    private var chainSteps = 0

    private var modalStreak = 0
    private var lastAutoTapMs = 0L

    private val scanLoop = object : Runnable {
        override fun run() {
            if (!isAutoMode) return
            if (isScanning || isPausedForTap) {
                uiHandler.postDelayed(this, 110L)
                return
            }
            val acc = HoldAccessibilityService.instance
            if (acc == null) {
                setAutoMode(false)
                statusText.text = "ACC OFF"
                return
            }
            isScanning = true
            acc.captureScreenBitmap { bmp ->
                if (bmp == null || !isAutoMode) {
                    try { bmp?.recycle() } catch (_: Throwable) {}
                    isScanning = false
                    if (isAutoMode) uiHandler.postDelayed(this, 180L)
                    return@captureScreenBitmap
                }
                worker.execute {
                    val decision = try {
                        GourdfallAutoBrain.analyze(bmp, anchorX, anchorY)
                    } catch (_: Throwable) {
                        null
                    } finally {
                        try { bmp.recycle() } catch (_: Throwable) {}
                    }
                    uiHandler.post {
                        isScanning = false
                        if (!isAutoMode) return@post
                        if (decision != null) {
                            if (decision.isModalPopup) {
                                modalStreak++
                                aiSteerX = 0f
                                aiSteerY = 0f
                                aiIsDodging = false
                                val now = System.currentTimeMillis()
                                if (modalStreak >= 4 && now - lastAutoTapMs > 1600L) {
                                    lastAutoTapMs = now
                                    val tapY = if (modalStreak >= 14) screenH * 0.72f else screenH * 0.52f
                                    triggerAutoCardTap(screenW * 0.50f, tapY)
                                } else {
                                    statusText.text = "PICK..."
                                }
                            } else {
                                modalStreak = 0
                                aiSteerX = decision.steerX
                                aiSteerY = decision.steerY
                                aiIsDodging = decision.isDodging
                                if (!isThumbDown) {
                                    statusText.text = when {
                                        decision.isDodging -> "DODGE!"
                                        decision.targetFound -> "HUNT!"
                                        else -> "AUTO"
                                    }
                                }
                            }
                        }
                        if (isAutoMode) uiHandler.postDelayed(this, 130L)
                    }
                }
            }
        }
    }

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        return START_STICKY
    }

    override fun onCreate() {
        super.onCreate()
        isRunning.value = true
        startAsForeground()
        wm = getSystemService(WINDOW_SERVICE) as WindowManager

        val dm = resources.displayMetrics
        screenW = dm.widthPixels.toFloat()
        screenH = dm.heightPixels.toFloat()
        anchorX = screenW * 0.50f
        anchorY = screenH * 0.50f
        lastSentX = anchorX
        lastSentY = anchorY

        val overlayType = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY
        } else {
            @Suppress("DEPRECATION")
            WindowManager.LayoutParams.TYPE_PHONE
        }

        barView = buildControlBar()
        val barParams = WindowManager.LayoutParams(
            WindowManager.LayoutParams.WRAP_CONTENT,
            WindowManager.LayoutParams.WRAP_CONTENT,
            overlayType,
            WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or
                WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN,
            PixelFormat.TRANSLUCENT
        ).apply {
            gravity = Gravity.TOP or Gravity.CENTER_HORIZONTAL
            y = 55
        }
        wm.addView(barView, barParams)

        val padSizePx = (175 * dm.density).toInt()
        padView = SteerPadView(this)
        val padParams = WindowManager.LayoutParams(
            padSizePx,
            padSizePx,
            overlayType,
            WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or
                WindowManager.LayoutParams.FLAG_NOT_TOUCH_MODAL or
                WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN,
            PixelFormat.TRANSLUCENT
        ).apply {
            gravity = Gravity.BOTTOM or Gravity.CENTER_HORIZONTAL
            y = (32 * dm.density).toInt()
        }
        wm.addView(padView, padParams)
    }

    private fun startAsForeground() {
        val channelId = "slashpad_auto_channel"
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            val ch = NotificationChannel(channelId, "SlashPad Auto-Play", NotificationManager.IMPORTANCE_LOW)
            (getSystemService(NOTIFICATION_SERVICE) as NotificationManager).createNotificationChannel(ch)
        }
        val builder = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            Notification.Builder(this, channelId)
        } else {
            @Suppress("DEPRECATION")
            Notification.Builder(this)
        }
        val notif = builder
            .setContentTitle("SlashPad Active")
            .setContentText("Tap AUTO: ON for hands-free play or hold pad to steer")
            .setSmallIcon(android.R.drawable.ic_menu_compass)
            .build()

        if (Build.VERSION.SDK_INT >= 34) {
            startForeground(202, notif, ServiceInfo.FOREGROUND_SERVICE_TYPE_SPECIAL_USE)
        } else {
            startForeground(202, notif)
        }
    }

    private fun shouldWiggleNow(): Boolean {
        return !isPausedForTap && (isAutoMode || isThumbDown)
    }

    private fun startWiggleLoopIfIdle() {
        val acc = HoldAccessibilityService.instance
        if (acc == null) {
            isThumbDown = false
            setAutoMode(false)
            statusText.text = "ACC OFF"
            Toast.makeText(this, "Settings > Accessibility > SlashPad ON karo", Toast.LENGTH_LONG).show()
            try {
                startActivity(Intent(Settings.ACTION_ACCESSIBILITY_SETTINGS).apply {
                    addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                })
            } catch (_: Exception) {
            }
            return
        }
        if (!acc.isGestureBusy) {
            chainSteps = 0
            runWiggleStep()
        }
    }

    private fun runWiggleStep() {
        if (!shouldWiggleNow()) return
        val acc = HoldAccessibilityService.instance ?: return
        if (acc.isGestureBusy) {
            uiHandler.postDelayed({ runWiggleStep() }, 14L)
            return
        }

        val sx = if (isThumbDown) manualSteerX else aiSteerX
        val sy = if (isThumbDown) manualSteerY else aiSteerY
        val speedStep = if (!isThumbDown && aiIsDodging) 38f else 25f

        anchorX = (anchorX + sx * speedStep).coerceIn(screenW * 0.14f, screenW * 0.86f)
        anchorY = (anchorY + sy * speedStep).coerceIn(screenH * 0.22f, screenH * 0.68f)

        val mag = hypot(sx, sy)
        val perpX: Float
        val perpY: Float
        if (mag > 0.12f) {
            perpX = -sy / mag
            perpY = sx / mag
        } else {
            perpX = 1f
            perpY = 0f
        }

        val nextX = (anchorX + perpX * wiggleWidth * wiggleSign).coerceIn(40f, screenW - 40f)
        val nextY = (anchorY + perpY * wiggleWidth * wiggleSign).coerceIn(150f, screenH * 0.72f)
        wiggleSign = -wiggleSign

        val resetChain = chainSteps >= 42
        if (resetChain) chainSteps = 0 else chainSteps++

        val fromPt = PointF(lastSentX, lastSentY)
        val toPt = PointF(nextX, nextY)
        lastSentX = nextX
        lastSentY = nextY

        acc.stepContinuousWiggle(fromPt, toPt, stepDurationMs, resetChain) {
            if (shouldWiggleNow()) {
                uiHandler.post { runWiggleStep() }
            }
        }
    }

    private fun triggerAutoCardTap(tapX: Float, tapY: Float) {
        val acc = HoldAccessibilityService.instance ?: return
        isPausedForTap = true
        statusText.text = "CARD!"
        acc.stopContinuousWiggle(PointF(lastSentX, lastSentY))
        uiHandler.postDelayed({
            acc.tapAt(tapX, tapY) {
                uiHandler.postDelayed({
                    isPausedForTap = false
                    chainSteps = 0
                    if (shouldWiggleNow()) runWiggleStep()
                }, 180L)
            }
        }, 90L)
    }

    private fun setAutoMode(enable: Boolean) {
        if (enable) {
            if (HoldAccessibilityService.instance == null) {
                Toast.makeText(this, "Settings > Accessibility > SlashPad ON karo", Toast.LENGTH_LONG).show()
                try {
                    startActivity(Intent(Settings.ACTION_ACCESSIBILITY_SETTINGS).apply {
                        addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                    })
                } catch (_: Exception) {
                }
                return
            }
            isAutoMode = true
            isPausedForTap = false
            modalStreak = 0
            anchorX = screenW * 0.50f
            anchorY = screenH * 0.50f
            lastSentX = anchorX
            lastSentY = anchorY
            autoBtn.text = "AUTO: ON"
            autoBtn.setBackgroundColor(Color.parseColor("#00C853"))
            autoBtn.setTextColor(Color.BLACK)
            statusText.text = "AUTO"
            uiHandler.removeCallbacks(scanLoop)
            uiHandler.postDelayed(scanLoop, 180L)
            startWiggleLoopIfIdle()
        } else {
            isAutoMode = false
            isPausedForTap = false
            aiSteerX = 0f
            aiSteerY = 0f
            aiIsDodging = false
            uiHandler.removeCallbacks(scanLoop)
            autoBtn.text = "AUTO: OFF"
            autoBtn.setBackgroundColor(Color.parseColor("#334155"))
            autoBtn.setTextColor(Color.WHITE)
            if (!isThumbDown) {
                HoldAccessibilityService.instance?.stopContinuousWiggle(PointF(lastSentX, lastSentY))
                statusText.text = "READY"
            }
        }
    }

    private fun endManualThumb() {
        isThumbDown = false
        manualSteerX = 0f
        manualSteerY = 0f
        if (!isAutoMode) {
            HoldAccessibilityService.instance?.stopContinuousWiggle(PointF(lastSentX, lastSentY))
            statusText.text = "READY"
        } else {
            statusText.text = "AUTO"
        }
    }

    private fun buildControlBar(): LinearLayout {
        val row = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setBackgroundColor(Color.argb(235, 15, 23, 42))
            setPadding(8, 6, 8, 6)
        }

        fun makeBtn(label: String, bg: Int, fg: Int = Color.WHITE): Button {
            return Button(this).apply {
                text = label
                textSize = 9.5f
                setTypeface(null, Typeface.BOLD)
                setBackgroundColor(bg)
                setTextColor(fg)
                minWidth = 0; minimumWidth = 0
                minHeight = 0; minimumHeight = 0
                setPadding(10, 9, 10, 9)
                layoutParams = LinearLayout.LayoutParams(
                    LinearLayout.LayoutParams.WRAP_CONTENT,
                    LinearLayout.LayoutParams.WRAP_CONTENT
                ).apply { setMargins(2, 0, 2, 0) }
            }
        }

        autoBtn = makeBtn("AUTO: OFF", Color.parseColor("#334155"))
        autoBtn.setOnClickListener { setAutoMode(!isAutoMode) }

        padBtn = makeBtn("PAD: ON", Color.parseColor("#0284C7"))
        padBtn.setOnClickListener {
            isPadVisible = !isPadVisible
            if (isPadVisible) {
                padView.visibility = View.VISIBLE
                padBtn.text = "PAD: ON"
                padBtn.setBackgroundColor(Color.parseColor("#0284C7"))
            } else {
                endManualThumb()
                padView.visibility = View.GONE
                padBtn.text = "PAD: OFF"
                padBtn.setBackgroundColor(Color.parseColor("#475569"))
            }
        }

        val spdBtn = makeBtn("SPD: FAST", Color.parseColor("#F59E0B"), Color.BLACK)
        spdBtn.setOnClickListener {
            stepDurationMs = when (stepDurationMs) {
                75L -> 50L
                50L -> 36L
                else -> 75L
            }
            spdBtn.text = when (stepDurationMs) {
                75L -> "SPD: NORM"
                50L -> "SPD: FAST"
                else -> "SPD: MAX"
            }
        }

        val arcBtn = makeBtn("ARC: 48", Color.parseColor("#0D9488"))
        arcBtn.setOnClickListener {
            wiggleWidth = when (wiggleWidth.toInt()) {
                34 -> 48f
                48 -> 66f
                else -> 34f
            }
            arcBtn.text = "ARC: ${wiggleWidth.toInt()}"
        }

        statusText = TextView(this).apply {
            text = "READY"
            textSize = 9.5f
            setTypeface(null, Typeface.BOLD)
            setTextColor(Color.parseColor("#38BDF8"))
            setPadding(5, 0, 5, 0)
        }

        val closeBtn = makeBtn("✕", Color.parseColor("#DC2626"))
        closeBtn.setOnClickListener { stopSelf() }

        row.addView(autoBtn)
        row.addView(padBtn)
        row.addView(spdBtn)
        row.addView(arcBtn)
        row.addView(statusText)
        row.addView(closeBtn)
        return row
    }

    override fun onDestroy() {
        isRunning.value = false
        isAutoMode = false
        isThumbDown = false
        uiHandler.removeCallbacks(scanLoop)
        worker.shutdownNow()
        HoldAccessibilityService.instance?.stopContinuousWiggle(PointF(lastSentX, lastSentY))
        super.onDestroy()
        listOf(barView, padView).forEach {
            try { wm.removeView(it) } catch (_: Exception) {}
        }
    }

    inner class SteerPadView(ctx: Context) : View(ctx) {
        private val bgPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = Color.argb(115, 15, 23, 42)
            style = Paint.Style.FILL
        }
        private val ringPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = Color.argb(210, 0, 229, 255)
            style = Paint.Style.STROKE
            strokeWidth = 4.5f
        }
        private val crossPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = Color.argb(85, 255, 255, 255)
            style = Paint.Style.STROKE
            strokeWidth = 2f
        }
        private val knobPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = Color.argb(220, 0, 230, 118)
            style = Paint.Style.FILL
        }
        private val labelPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = Color.argb(190, 226, 232, 240)
            textSize = 24f
            textAlign = Paint.Align.CENTER
            typeface = Typeface.DEFAULT_BOLD
        }

        private var knobX = -1f
        private var knobY = -1f

        override fun onDraw(canvas: Canvas) {
            val cx = width * 0.5f
            val cy = height * 0.5f
            val r = min(cx, cy) - 8f

            if (knobX < 0f || !isThumbDown) {
                knobX = cx
                knobY = cy
            }

            canvas.drawCircle(cx, cy, r, bgPaint)
            canvas.drawCircle(cx, cy, r, ringPaint)
            canvas.drawLine(cx - r * 0.55f, cy, cx + r * 0.55f, cy, crossPaint)
            canvas.drawLine(cx, cy - r * 0.55f, cx, cy + r * 0.55f, crossPaint)

            if (!isThumbDown) {
                canvas.drawText("HOLD & STEER", cx, cy + r * 0.72f, labelPaint)
            }
            canvas.drawCircle(knobX, knobY, if (isThumbDown) 32f else 24f, knobPaint)
        }

        override fun onTouchEvent(event: MotionEvent): Boolean {
            val cx = width * 0.5f
            val cy = height * 0.5f
            val maxR = min(cx, cy) - 12f
            val dx = event.x - cx
            val dy = event.y - cy
            val dist = hypot(dx, dy)

            when (event.actionMasked) {
                MotionEvent.ACTION_DOWN -> {
                    if (dist > maxR + 10f) return false
                    isThumbDown = true
                    manualSteerX = 0f
                    manualSteerY = 0f
                    knobX = event.x
                    knobY = event.y
                    statusText.text = "MANUAL"
                    invalidate()
                    startWiggleLoopIfIdle()
                    return true
                }
                MotionEvent.ACTION_MOVE -> {
                    if (!isThumbDown) return false
                    if (dist > 10f) {
                        val clamped = min(dist, maxR) / maxR
                        manualSteerX = (dx / dist) * clamped
                        manualSteerY = (dy / dist) * clamped
                        knobX = cx + (dx / dist) * min(dist, maxR * 0.82f)
                        knobY = cy + (dy / dist) * min(dist, maxR * 0.82f)
                    } else {
                        manualSteerX = 0f
                        manualSteerY = 0f
                        knobX = cx
                        knobY = cy
                    }
                    invalidate()
                    return true
                }
                MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> {
                    knobX = cx
                    knobY = cy
                    endManualThumb()
                    invalidate()
                    return true
                }
            }
            return false
        }
    }
}
