package com.ateef.dunkflow

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.Service
import android.content.Context
import kotlinx.coroutines.flow.MutableStateFlow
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
import java.util.concurrent.Executors
import kotlin.math.abs

class DunkOverlayService : Service() {

    companion object {
        val isRunning = MutableStateFlow(false)
    }

    private lateinit var wm: WindowManager
    private lateinit var hudCanvas: SolverCanvasView
    private lateinit var barView: LinearLayout
    private lateinit var autoBtn: Button
    private lateinit var statusText: TextView

    private val uiHandler = Handler(Looper.getMainLooper())
    private val worker = Executors.newSingleThreadExecutor()

    @Volatile private var isAutoMode = false
    @Volatile private var isDrawing = false
    @Volatile private var isScanning = false
    private var bombMargin = 105f

    private var currentSolve: DunkSolver.SolveResult? = null
    private var lastBallX = -1f
    private var lastBallY = -1f
    private var stableHits = 0

    private val scanLoop = object : Runnable {
        override fun run() {
            if (!isAutoMode) return
            if (isDrawing || isScanning) {
                uiHandler.postDelayed(this, 90L)
                return
            }
            val acc = HoldAccessibilityService.instance
            if (acc == null) {
                setAutoMode(false)
                statusText.text = "ACC OFF"
                Toast.makeText(this@DunkOverlayService, "Accessibility > DunkFlowBot ON karo", Toast.LENGTH_LONG).show()
                return
            }
            isScanning = true
            acc.captureScreenBitmap { bmp ->
                if (bmp == null || !isAutoMode) {
                    bmp?.recycle()
                    isScanning = false
                    if (isAutoMode) uiHandler.postDelayed(this, 180L)
                    return@captureScreenBitmap
                }
                worker.execute {
                    val res = try {
                        DunkSolver.analyze(bmp, bombMargin)
                    } finally {
                        bmp.recycle()
                    }
                    uiHandler.post {
                        isScanning = false
                        if (!isAutoMode) return@post
                        currentSolve = res
                        hudCanvas.invalidate()

                        val ball = res.ball
                        when {
                            ball == null -> {
                                statusText.text = "NO BALL"
                                stableHits = 0
                            }
                            res.hoops.isEmpty() -> {
                                statusText.text = "NO HOOP"
                                stableHits = 0
                            }
                            res.route.size >= 2 -> {
                                if (abs(ball.x - lastBallX) <= 7f && abs(ball.y - lastBallY) <= 7f) {
                                    stableHits++
                                } else {
                                    lastBallX = ball.x
                                    lastBallY = ball.y
                                    stableHits = 1
                                }
                                statusText.text = "LOCK $stableHits/2"
                                if (stableHits >= 2) {
                                    stableHits = 0
                                    triggerDraw(res.route, fromAuto = true)
                                }
                            }
                        }
                        if (isAutoMode) uiHandler.postDelayed(this, 150L)
                    }
                }
            }
        }
    }

    override fun onBind(intent: Intent?): IBinder? = null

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
    }

    private fun startAsForeground() {
        val channelId = "dunk_flow_fast_channel"
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            val ch = NotificationChannel(channelId, "Dunk Flow Fast Solver", NotificationManager.IMPORTANCE_LOW)
            (getSystemService(NOTIFICATION_SERVICE) as NotificationManager).createNotificationChannel(ch)
        }
        val builder = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            Notification.Builder(this, channelId)
        } else {
            @Suppress("DEPRECATION")
            Notification.Builder(this)
        }
        val notif = builder
            .setContentTitle("DunkFlowBot Ready")
            .setContentText("Fast auto-solver active")
            .setSmallIcon(android.R.drawable.ic_menu_compass)
            .build()

        if (Build.VERSION.SDK_INT >= 34) {
            startForeground(202, notif, ServiceInfo.FOREGROUND_SERVICE_TYPE_SPECIAL_USE)
        } else {
            startForeground(202, notif)
        }
    }

    private fun triggerDraw(route: List<PointF>, fromAuto: Boolean) {
        val acc = HoldAccessibilityService.instance ?: return
        if (isDrawing || route.size < 2) return
        isDrawing = true
        statusText.text = "DRAW!"
        val ok = acc.drawRampPath(route, durationMs = 140L) {
            val cooldown = if (fromAuto) 1350L else 250L
            uiHandler.postDelayed({
                isDrawing = false
                if (!isAutoMode) statusText.text = "READY"
            }, cooldown)
        }
        if (!ok) {
            isDrawing = false
            statusText.text = "FAIL"
        }
    }

    private fun triggerSingleShot() {
        val acc = HoldAccessibilityService.instance
        if (acc == null) {
            Toast.makeText(this, "Pehle Settings > Accessibility > DunkFlowBot ON karo", Toast.LENGTH_LONG).show()
            try {
                startActivity(Intent(Settings.ACTION_ACCESSIBILITY_SETTINGS).apply {
                    addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                })
            } catch (_: Exception) {}
            return
        }
        acc.captureScreenBitmap { bmp ->
            if (bmp == null) {
                statusText.text = "CAP ERR"
                return@captureScreenBitmap
            }
            worker.execute {
                val res = try {
                    DunkSolver.analyze(bmp, bombMargin)
                } finally {
                    bmp.recycle()
                }
                uiHandler.post {
                    currentSolve = res
                    hudCanvas.invalidate()
                    if (res.route.size >= 2) {
                        triggerDraw(res.route, fromAuto = false)
                    } else {
                        statusText.text = if (res.ball == null) "NO BALL" else "NO HOOP"
                    }
                }
            }
        }
    }

    private fun setAutoMode(enable: Boolean) {
        if (enable) {
            if (HoldAccessibilityService.instance == null) {
                Toast.makeText(this, "Pehle Accessibility > DunkFlowBot ON karo", Toast.LENGTH_LONG).show()
                try {
                    startActivity(Intent(Settings.ACTION_ACCESSIBILITY_SETTINGS).apply {
                        addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                    })
                } catch (_: Exception) {}
                return
            }
            isAutoMode = true
            stableHits = 0
            lastBallX = -1f
            autoBtn.text = "AUTO: ON"
            autoBtn.setBackgroundColor(Color.parseColor("#00C853"))
            autoBtn.setTextColor(Color.BLACK)
            statusText.text = "SCAN..."
            uiHandler.removeCallbacks(scanLoop)
            uiHandler.post(scanLoop)
        } else {
            isAutoMode = false
            uiHandler.removeCallbacks(scanLoop)
            autoBtn.text = "AUTO: OFF"
            autoBtn.setBackgroundColor(Color.parseColor("#334155"))
            autoBtn.setTextColor(Color.WHITE)
            statusText.text = "READY"
        }
    }

    private fun buildControlBar(): LinearLayout {
        val row = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setBackgroundColor(Color.argb(230, 15, 23, 42))
            setPadding(10, 6, 10, 6)
        }

        fun makeBtn(label: String, bg: Int, fg: Int = Color.WHITE): Button {
            return Button(this).apply {
                text = label
                textSize = 10.5f
                setTypeface(null, Typeface.BOLD)
                setBackgroundColor(bg)
                setTextColor(fg)
                minWidth = 0; minimumWidth = 0
                minHeight = 0; minimumHeight = 0
                setPadding(14, 10, 14, 10)
                layoutParams = LinearLayout.LayoutParams(
                    LinearLayout.LayoutParams.WRAP_CONTENT,
                    LinearLayout.LayoutParams.WRAP_CONTENT
                ).apply { setMargins(4, 0, 4, 0) }
            }
        }

        autoBtn = makeBtn("AUTO: OFF", Color.parseColor("#334155"))
        autoBtn.setOnClickListener { setAutoMode(!isAutoMode) }

        val drawBtn = makeBtn("DRAW 1x", Color.parseColor("#0284C7"))
        drawBtn.setOnClickListener { triggerSingleShot() }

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
            text = "READY"
            textSize = 10f
            setTypeface(null, Typeface.BOLD)
            setTextColor(Color.parseColor("#38BDF8"))
            setPadding(8, 0, 8, 0)
        }

        val closeBtn = makeBtn("✕", Color.parseColor("#DC2626"))
        closeBtn.setOnClickListener { stopSelf() }

        row.addView(autoBtn)
        row.addView(drawBtn)
        row.addView(safeBtn)
        row.addView(statusText)
        row.addView(closeBtn)
        return row
    }

    override fun onDestroy() {
        isRunning.value = false
        isAutoMode = false
        uiHandler.removeCallbacks(scanLoop)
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
            strokeWidth = 4.5f
        }
        private val hoopPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = Color.parseColor("#00E676")
            style = Paint.Style.STROKE
            strokeWidth = 4.5f
        }
        private val bombPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = Color.parseColor("#FF3B30")
            style = Paint.Style.STROKE
            strokeWidth = 3f
            pathEffect = DashPathEffect(floatArrayOf(10f, 8f), 0f)
        }
        private val routePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = Color.parseColor("#00E5FF")
            style = Paint.Style.STROKE
            strokeWidth = 7f
            strokeCap = Paint.Cap.ROUND
        }

        override fun onDraw(canvas: Canvas) {
            val res = currentSolve ?: return
            res.ball?.let { canvas.drawCircle(it.x, it.y, 24f, ballPaint) }
            for (h in res.hoops) {
                canvas.drawCircle(h.x, h.y, 32f, hoopPaint)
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
                canvas.drawPath(p, routePaint)
            }
        }
    }
}
