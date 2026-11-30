package com.ateef.dunkflow

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.Service
import android.content.Intent
import android.content.pm.ServiceInfo
import android.graphics.Color
import android.graphics.PixelFormat
import android.graphics.PointF
import android.graphics.Typeface
import android.os.Build
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.provider.Settings
import android.view.Gravity
import android.view.WindowManager
import android.widget.Button
import android.widget.LinearLayout
import android.widget.TextView
import android.widget.Toast
import kotlinx.coroutines.flow.MutableStateFlow
import java.util.concurrent.Executors
import kotlin.math.hypot

class DunkOverlayService : Service() {

    companion object {
        val isRunning = MutableStateFlow(false)
    }

    private lateinit var wm: WindowManager
    private lateinit var barView: LinearLayout
    private lateinit var autoBtn: Button
    private lateinit var statusText: TextView

    private val uiHandler = Handler(Looper.getMainLooper())
    private val worker = Executors.newSingleThreadExecutor()

    private var screenW = 1080f
    private var screenH = 2400f

    // Natural bottom thumb position matching normal gameplay ("Drag anywhere, left and right")
    private var thumbOriginX = 540f
    private var thumbOriginY = 1860f

    @Volatile private var isAutoMode = false
    @Volatile private var isScanning = false

    private var steerX = 0f
    private var steerY = 0f
    private var shouldSwing = false
    private var isDodging = false

    private var lastFingerX = 540f
    private var lastFingerY = 1860f
    private var swingSign = 1f
    private var chainSteps = 0
    private var roundEndHits = 0
    private var fastMode = true

    private val scanLoop = object : Runnable {
        override fun run() {
            if (!isAutoMode) return
            if (isScanning) {
                uiHandler.postDelayed(this, 100L)
                return
            }
            val acc = HoldAccessibilityService.instance
            if (acc == null) {
                stopAutoPlay("ACC OFF")
                return
            }
            isScanning = true
            acc.captureScreenBitmap { bmp ->
                if (bmp == null || !isAutoMode) {
                    try { bmp?.recycle() } catch (_: Throwable) {}
                    isScanning = false
                    if (isAutoMode) uiHandler.postDelayed(this, 160L)
                    return@captureScreenBitmap
                }
                worker.execute {
                    val decision = try {
                        GourdfallAutoBrain.analyze(bmp)
                    } catch (_: Throwable) {
                        null
                    } finally {
                        try { bmp.recycle() } catch (_: Throwable) {}
                    }
                    uiHandler.post {
                        isScanning = false
                        if (!isAutoMode) return@post
                        if (decision != null) {
                            if (decision.isRoundComplete) {
                                roundEndHits++
                                // Stop immediately when Round Complete appears — NEVER tap Play Again
                                if (roundEndHits >= 2) {
                                    stopAutoPlay("DONE")
                                    return@post
                                }
                            } else {
                                roundEndHits = 0
                                steerX = decision.steerX
                                steerY = decision.steerY
                                shouldSwing = decision.shouldSwing
                                isDodging = decision.isDodging
                                statusText.text = decision.statusLabel
                            }
                        }
                        if (isAutoMode) uiHandler.postDelayed(this, 115L)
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
        thumbOriginX = screenW * 0.50f
        thumbOriginY = screenH * 0.78f
        lastFingerX = thumbOriginX
        lastFingerY = thumbOriginY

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
            .setContentTitle("SlashPad Ready")
            .setContentText("Start round and tap AUTO: ON to play automatically")
            .setSmallIcon(android.R.drawable.ic_menu_compass)
            .build()

        if (Build.VERSION.SDK_INT >= 34) {
            startForeground(202, notif, ServiceInfo.FOREGROUND_SERVICE_TYPE_SPECIAL_USE)
        } else {
            startForeground(202, notif)
        }
    }

    private fun runFingerStep() {
        if (!isAutoMode) return
        val acc = HoldAccessibilityService.instance ?: return
        if (acc.isGestureBusy) {
            uiHandler.postDelayed({ runFingerStep() }, 14L)
            return
        }

        // Smooth drag toward target when cruising; crisp "Turn to swing!" reversal when beside target
        val dragRadius = when {
            isDodging -> 135f
            shouldSwing -> 55f
            else -> 110f
        }
        val baseX = thumbOriginX + steerX * dragRadius
        val baseY = thumbOriginY + steerY * dragRadius

        val targetX: Float
        val targetY: Float
        val stepMs: Long

        if (shouldSwing && !isDodging) {
            val mag = hypot(steerX, steerY)
            val perpX = if (mag > 0.1f) -steerY / mag else 1f
            val perpY = if (mag > 0.1f) steerX / mag else 0f
            val snapWidth = 72f
            targetX = (baseX + perpX * snapWidth * swingSign).coerceIn(60f, screenW - 60f)
            targetY = (baseY + perpY * snapWidth * swingSign).coerceIn(screenH * 0.65f, screenH * 0.89f)
            swingSign = -swingSign
            stepMs = if (fastMode) 68L else 90L
        } else {
            // Smooth finger glide without artificial shaking so farmer runs at full speed
            targetX = baseX.coerceIn(60f, screenW - 60f)
            targetY = baseY.coerceIn(screenH * 0.65f, screenH * 0.89f)
            stepMs = if (fastMode) 75L else 95L
        }

        val resetChain = chainSteps >= 30
        val fromPt = if (resetChain) {
            chainSteps = 0
            PointF(thumbOriginX, thumbOriginY)
        } else {
            chainSteps++
            PointF(lastFingerX, lastFingerY)
        }
        val toPt = PointF(targetX, targetY)
        lastFingerX = targetX
        lastFingerY = targetY

        acc.moveFingerTo(fromPt, toPt, stepMs, resetChain) {
            if (isAutoMode) {
                uiHandler.post { runFingerStep() }
            }
        }
    }

    private fun startAutoPlay() {
        val acc = HoldAccessibilityService.instance
        if (acc == null) {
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
        roundEndHits = 0
        steerX = 0f
        steerY = 0f
        shouldSwing = false
        isDodging = false
        thumbOriginX = screenW * 0.50f
        thumbOriginY = screenH * 0.78f
        lastFingerX = thumbOriginX
        lastFingerY = thumbOriginY
        chainSteps = 0

        autoBtn.text = "AUTO: ON"
        autoBtn.setBackgroundColor(Color.parseColor("#00C853"))
        autoBtn.setTextColor(Color.BLACK)
        statusText.text = "PLAYING"

        uiHandler.removeCallbacks(scanLoop)
        uiHandler.postDelayed(scanLoop, 140L)
        if (!acc.isGestureBusy) {
            runFingerStep()
        }
    }

    private fun stopAutoPlay(label: String = "READY") {
        isAutoMode = false
        uiHandler.removeCallbacks(scanLoop)
        HoldAccessibilityService.instance?.liftFinger(PointF(lastFingerX, lastFingerY))
        autoBtn.text = "AUTO: OFF"
        autoBtn.setBackgroundColor(Color.parseColor("#334155"))
        autoBtn.setTextColor(Color.WHITE)
        statusText.text = label
    }

    private fun buildControlBar(): LinearLayout {
        val row = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setBackgroundColor(Color.argb(235, 15, 23, 42))
            setPadding(10, 6, 10, 6)
        }

        fun makeBtn(label: String, bg: Int, fg: Int = Color.WHITE): Button {
            return Button(this).apply {
                text = label
                textSize = 10f
                setTypeface(null, Typeface.BOLD)
                setBackgroundColor(bg)
                setTextColor(fg)
                minWidth = 0; minimumWidth = 0
                minHeight = 0; minimumHeight = 0
                setPadding(12, 9, 12, 9)
                layoutParams = LinearLayout.LayoutParams(
                    LinearLayout.LayoutParams.WRAP_CONTENT,
                    LinearLayout.LayoutParams.WRAP_CONTENT
                ).apply { setMargins(3, 0, 3, 0) }
            }
        }

        autoBtn = makeBtn("AUTO: OFF", Color.parseColor("#334155"))
        autoBtn.setOnClickListener {
            if (isAutoMode) stopAutoPlay("READY") else startAutoPlay()
        }

        val spdBtn = makeBtn("SPD: FAST", Color.parseColor("#F59E0B"), Color.BLACK)
        spdBtn.setOnClickListener {
            fastMode = !fastMode
            spdBtn.text = if (fastMode) "SPD: FAST" else "SPD: NORM"
            spdBtn.setBackgroundColor(if (fastMode) Color.parseColor("#F59E0B") else Color.parseColor("#475569"))
            spdBtn.setTextColor(if (fastMode) Color.BLACK else Color.WHITE)
        }

        statusText = TextView(this).apply {
            text = "READY"
            textSize = 10f
            setTypeface(null, Typeface.BOLD)
            setTextColor(Color.parseColor("#38BDF8"))
            setPadding(6, 0, 6, 0)
        }

        val closeBtn = makeBtn("✕", Color.parseColor("#DC2626"))
        closeBtn.setOnClickListener { stopSelf() }

        row.addView(autoBtn)
        row.addView(spdBtn)
        row.addView(statusText)
        row.addView(closeBtn)
        return row
    }

    override fun onDestroy() {
        isRunning.value = false
        isAutoMode = false
        uiHandler.removeCallbacks(scanLoop)
        worker.shutdownNow()
        HoldAccessibilityService.instance?.liftFinger(PointF(lastFingerX, lastFingerY))
        super.onDestroy()
        try { wm.removeView(barView) } catch (_: Exception) {}
    }
}
