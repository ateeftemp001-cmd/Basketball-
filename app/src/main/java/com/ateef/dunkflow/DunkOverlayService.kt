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
import android.graphics.DashPathEffect
import android.graphics.Paint
import android.graphics.Path
import android.graphics.PixelFormat
import android.graphics.PointF
import android.graphics.Typeface
import android.os.Build
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.provider.Settings
import android.view.Gravity
import android.view.View
import android.view.WindowManager
import android.widget.Button
import android.widget.LinearLayout
import android.widget.TextView
import android.widget.Toast
import kotlinx.coroutines.flow.MutableStateFlow
import java.util.concurrent.Executors

class DunkOverlayService : Service() {

    companion object {
        val isRunning = MutableStateFlow(false)
    }

    private lateinit var wm: WindowManager
    private lateinit var hudCanvas: SolverCanvasView
    private lateinit var barView: LinearLayout
    private lateinit var guideBtn: Button
    private lateinit var statusText: TextView

    private val uiHandler = Handler(Looper.getMainLooper())
    private val worker = Executors.newSingleThreadExecutor()

    @Volatile private var isGuideOn = true
    @Volatile private var isDrawing = false
    @Volatile private var isScanning = false
    private var bombMargin = 105f
    private var dropOffset = 85f

    private var currentSolve: DunkSolver.SolveResult? = null

    private val guideLoop = object : Runnable {
        override fun run() {
            if (!isGuideOn) return
            if (isDrawing || isScanning) {
                uiHandler.postDelayed(this, 110L)
                return
            }
            val acc = HoldAccessibilityService.instance
            if (acc == null) {
                statusText.text = "ACC OFF"
                uiHandler.postDelayed(this, 600L)
                return
            }
            isScanning = true
            acc.captureScreenBitmap { bmp ->
                if (bmp == null || !isGuideOn) {
                    try { bmp?.recycle() } catch (_: Throwable) {}
                    isScanning = false
                    if (isGuideOn) uiHandler.postDelayed(this, 180L)
                    return@captureScreenBitmap
                }
                worker.execute {
                    val res = try {
                        DunkSolver.analyze(bmp, bombMargin, dropOffset)
                    } catch (_: Throwable) {
                        null
                    } finally {
                        try { bmp.recycle() } catch (_: Throwable) {}
                    }
                    uiHandler.post {
                        isScanning = false
                        if (!isGuideOn) return@post
                        currentSolve = res
                        hudCanvas.invalidate()
                        statusText.text = when {
                            res == null || !res.isGameplay -> "STANDBY"
                            res.isMovingHoop -> "MOVING!"
                            res.route.size >= 2 -> "AIM LOCK"
                            else -> "SCAN..."
                        }
                        if (isGuideOn) uiHandler.postDelayed(this, 130L)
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

        val overlayType = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY
        } else {
            @Suppress("DEPRECATION")
            WindowManager.LayoutParams.TYPE_PHONE
        }

        hudCanvas = SolverCanvasView(this)
        val canvasParams = WindowManager.LayoutParams(
            WindowManager.LayoutParams.MATCH_PARENT,
            WindowManager.LayoutParams.MATCH_PARENT,
            overlayType,
            WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or
                WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE or
                WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN or
                WindowManager.LayoutParams.FLAG_LAYOUT_NO_LIMITS,
            PixelFormat.TRANSLUCENT
        ).apply { gravity = Gravity.TOP or Gravity.START }
        wm.addView(hudCanvas, canvasParams)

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

        uiHandler.postDelayed(guideLoop, 250L)
    }

    private fun startAsForeground() {
        val channelId = "dunk_flow_aim_guide"
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            val ch = NotificationChannel(channelId, "Dunk Flow Aim Guide", NotificationManager.IMPORTANCE_LOW)
            (getSystemService(NOTIFICATION_SERVICE) as NotificationManager).createNotificationChannel(ch)
        }
        val builder = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            Notification.Builder(this, channelId)
        } else {
            @Suppress("DEPRECATION")
            Notification.Builder(this)
        }
        val notif = builder
            .setContentTitle("DunkFlow Aim-Line Guide Active")
            .setContentText("Trace glowing line or tap SHOOT 1x")
            .setSmallIcon(android.R.drawable.ic_menu_compass)
            .build()

        if (Build.VERSION.SDK_INT >= 34) {
            startForeground(202, notif, ServiceInfo.FOREGROUND_SERVICE_TYPE_SPECIAL_USE)
        } else {
            startForeground(202, notif)
        }
    }

    private fun triggerManualOneShot() {
        val acc = HoldAccessibilityService.instance
        if (acc == null) {
            Toast.makeText(this, "Settings > Accessibility > DunkFlowBot ON karo", Toast.LENGTH_LONG).show()
            try {
                startActivity(Intent(Settings.ACTION_ACCESSIBILITY_SETTINGS).apply {
                    addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                })
            } catch (_: Exception) {}
            return
        }
        val route = currentSolve?.route
        if (route == null || route.size < 2) {
            statusText.text = "NO LOCK"
            return
        }
        if (isDrawing) return
        isDrawing = true
        statusText.text = "SHOT!"
        uiHandler.postDelayed({
            val ok = acc.drawRampPath(route, durationMs = 175L) {
                uiHandler.postDelayed({
                    isDrawing = false
                    statusText.text = "AIM LOCK"
                }, 260L)
            }
            if (!ok) {
                isDrawing = false
                statusText.text = "RETRY"
            }
        }, 160L)
    }

    private fun toggleGuide() {
        isGuideOn = !isGuideOn
        if (isGuideOn) {
            guideBtn.text = "GUIDE: ON"
            guideBtn.setBackgroundColor(Color.parseColor("#00C853"))
            guideBtn.setTextColor(Color.BLACK)
            uiHandler.removeCallbacks(guideLoop)
            uiHandler.post(guideLoop)
        } else {
            uiHandler.removeCallbacks(guideLoop)
            currentSolve = null
            hudCanvas.invalidate()
            guideBtn.text = "GUIDE: OFF"
            guideBtn.setBackgroundColor(Color.parseColor("#334155"))
            guideBtn.setTextColor(Color.WHITE)
            statusText.text = "PAUSED"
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
                setPadding(11, 9, 11, 9)
                layoutParams = LinearLayout.LayoutParams(
                    LinearLayout.LayoutParams.WRAP_CONTENT,
                    LinearLayout.LayoutParams.WRAP_CONTENT
                ).apply { setMargins(2, 0, 2, 0) }
            }
        }

        guideBtn = makeBtn("GUIDE: ON", Color.parseColor("#00C853"), Color.BLACK)
        guideBtn.setOnClickListener { toggleGuide() }

        val shootBtn = makeBtn("SHOOT 1x", Color.parseColor("#0284C7"))
        shootBtn.setOnClickListener { triggerManualOneShot() }

        val gapBtn = makeBtn("GAP 85", Color.parseColor("#0D9488"))
        gapBtn.setOnClickListener {
            dropOffset = when (dropOffset.toInt()) {
                70 -> 85f
                85 -> 105f
                105 -> 125f
                else -> 70f
            }
            gapBtn.text = "GAP ${dropOffset.toInt()}"
            hudCanvas.invalidate()
        }

        val safeBtn = makeBtn("SAFE 105", Color.parseColor("#7C3AED"))
        safeBtn.setOnClickListener {
            bombMargin = when (bombMargin.toInt()) {
                85 -> 105f
                105 -> 130f
                else -> 85f
            }
            safeBtn.text = "SAFE ${bombMargin.toInt()}"
            hudCanvas.invalidate()
        }

        statusText = TextView(this).apply {
            text = "AIM LOCK"
            textSize = 9.5f
            setTypeface(null, Typeface.BOLD)
            setTextColor(Color.parseColor("#38BDF8"))
            setPadding(5, 0, 5, 0)
        }

        val closeBtn = makeBtn("✕", Color.parseColor("#DC2626"))
        closeBtn.setOnClickListener { stopSelf() }

        row.addView(guideBtn)
        row.addView(shootBtn)
        row.addView(gapBtn)
        row.addView(safeBtn)
        row.addView(statusText)
        row.addView(closeBtn)
        return row
    }

    override fun onDestroy() {
        isRunning.value = false
        isGuideOn = false
        uiHandler.removeCallbacks(guideLoop)
        worker.shutdownNow()
        super.onDestroy()
        listOf(hudCanvas, barView).forEach {
            try { wm.removeView(it) } catch (_: Exception) {}
        }
    }

    inner class SolverCanvasView(ctx: Context) : View(ctx) {
        private val ballPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = Color.parseColor("#FF9500")
            style = Paint.Style.STROKE
            strokeWidth = 4f
        }
        private val hoopPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = Color.parseColor("#00E676")
            style = Paint.Style.STROKE
            strokeWidth = 5f
        }
        private val trackPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = Color.argb(140, 0, 230, 118)
            style = Paint.Style.STROKE
            strokeWidth = 4f
            pathEffect = DashPathEffect(floatArrayOf(12f, 10f), 0f)
        }
        private val bombPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = Color.parseColor("#FF3B30")
            style = Paint.Style.STROKE
            strokeWidth = 3.5f
            pathEffect = DashPathEffect(floatArrayOf(10f, 8f), 0f)
        }
        private val routeGlowPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = Color.argb(95, 0, 229, 255)
            style = Paint.Style.STROKE
            strokeWidth = 18f
            strokeCap = Paint.Cap.ROUND
        }
        private val routePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = Color.parseColor("#00E5FF")
            style = Paint.Style.STROKE
            strokeWidth = 6f
            strokeCap = Paint.Cap.ROUND
            pathEffect = DashPathEffect(floatArrayOf(18f, 10f), 0f)
        }
        private val startDotPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = Color.parseColor("#00E5FF")
            style = Paint.Style.FILL
        }

        override fun onDraw(canvas: Canvas) {
            val res = currentSolve ?: return
            if (!res.isGameplay) return

            res.ball?.let { canvas.drawCircle(it.x, it.y, 24f, ballPaint) }

            res.hoop?.let { h ->
                canvas.drawCircle(h.x, h.y, 34f, hoopPaint)
                if (res.isMovingHoop && res.hoopTrackMaxX > res.hoopTrackMinX) {
                    canvas.drawLine(res.hoopTrackMinX, h.y, res.hoopTrackMaxX, h.y, trackPaint)
                }
            }

            for (b in res.bombs) {
                canvas.drawCircle(b.x, b.y, bombMargin, bombPaint)
            }

            if (res.route.size >= 2) {
                val p = Path().apply {
                    moveTo(res.route[0].x, res.route[0].y)
                    for (i in 1 until res.route.size) {
                        lineTo(res.route[i].x, res.route[i].y)
                    }
                }
                canvas.drawPath(p, routeGlowPaint)
                canvas.drawPath(p, routePaint)
                // Bright starting dot showing exact finger touch-down spot
                canvas.drawCircle(res.route[0].x, res.route[0].y, 13f, startDotPaint)
            }
        }
    }
}
