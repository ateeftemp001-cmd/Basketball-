package com.ateef.dunkflow

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.DashPathEffect
import android.graphics.Paint
import android.graphics.Path
import android.graphics.PixelFormat
import android.graphics.PointF
import android.graphics.RectF
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.os.IBinder
import android.util.TypedValue
import android.view.Gravity
import android.view.MotionEvent
import android.view.View
import android.view.WindowManager
import android.widget.Button
import android.widget.LinearLayout
import android.widget.TextView
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

class DunkOverlayService : Service() {

    companion object {
        private const val CHANNEL_ID = "dunkflow_overlay_channel"
        private const val NOTIFICATION_ID = 4102
        private const val SCAN_INTERVAL_MS = 120L
        private const val DUNK_COOLDOWN_MS = 1900L
        private const val DRAW_DURATION_MS = 250L

        private val BOMB_MARGINS = intArrayOf(90, 108, 130)

        private val _isRunning = MutableStateFlow(false)
        val isRunning: StateFlow<Boolean> = _isRunning.asStateFlow()
    }

    private lateinit var windowManager: WindowManager
    private lateinit var hudView: HudOverlayView
    private lateinit var controlBarView: LinearLayout
    private lateinit var controlParams: WindowManager.LayoutParams

    private lateinit var autoButton: Button
    private lateinit var drawOnceButton: Button
    private lateinit var bombMarginButton: Button
    private lateinit var closeButton: Button

    private val serviceScope = CoroutineScope(SupervisorJob() + Dispatchers.Main)
    private var loopJob: Job? = null

    private val solver = DunkSolver()
    private val stabilityTracker = FrameStabilityTracker(requiredStableFrames = 2)

    private var autoMode = false
    private var bombMarginIndex = 1 // defaults to 108px
    private var isDrawingOrCooldown = false
    private var isCapturingFrame = false

    private val currentBombMarginPx: Float
        get() = BOMB_MARGINS[bombMarginIndex].toFloat()

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onCreate() {
        super.onCreate()
        _isRunning.value = true
        windowManager = getSystemService(Context.WINDOW_SERVICE) as WindowManager

        createNotificationChannel()
        startForeground(NOTIFICATION_ID, buildNotification())

        setupHudOverlay()
        setupFloatingControlBar()
        startScannerLoop()
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        return START_STICKY
    }

    override fun onDestroy() {
        _isRunning.value = false
        loopJob?.cancel()
        serviceScope.cancel()
        runCatching { windowManager.removeView(hudView) }
        runCatching { windowManager.removeView(controlBarView) }
        super.onDestroy()
    }

    private fun setupHudOverlay() {
        hudView = HudOverlayView(this)
        val params = WindowManager.LayoutParams(
            WindowManager.LayoutParams.MATCH_PARENT,
            WindowManager.LayoutParams.MATCH_PARENT,
            WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY,
            WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or
                WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE or
                WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN or
                WindowManager.LayoutParams.FLAG_LAYOUT_NO_LIMITS,
            PixelFormat.TRANSLUCENT
        )
        windowManager.addView(hudView, params)
    }

    private fun setupFloatingControlBar() {
        val density = resources.displayMetrics.density
        val padH = (10 * density).toInt()
        val padV = (6 * density).toInt()

        controlBarView = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(padH, padV, padH, padV)
            background = GradientDrawable().apply {
                setColor(Color.parseColor("#EA0F172A"))
                cornerRadius = 20f * density
                setStroke((1.5f * density).toInt(), Color.parseColor("#334155"))
            }
            elevation = 8f * density
        }

        val dragHandle = TextView(this).apply {
            text = "⠿"
            setTextColor(Color.parseColor("#94A3B8"))
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 15f)
            setPadding((4 * density).toInt(), 0, (6 * density).toInt(), 0)
        }

        autoButton = createBarButton(
            label = "🤖 AUTO: OFF",
            bgHex = "#1E293B",
            strokeHex = "#475569"
        ) {
            autoMode = !autoMode
            stabilityTracker.reset()
            solver.resetTracking()
            refreshControlLabels()
        }

        drawOnceButton = createBarButton(
            label = "✍️ DRAW 1x",
            bgHex = "#1D4ED8",
            strokeHex = "#3B82F6"
        ) {
            triggerManualSingleShot()
        }

        bombMarginButton = createBarButton(
            label = "💣 SAFE ${BOMB_MARGINS[bombMarginIndex]}",
            bgHex = "#7F1D1D",
            strokeHex = "#EF4444"
        ) {
            bombMarginIndex = (bombMarginIndex + 1) % BOMB_MARGINS.size
            refreshControlLabels()
            hudView.updateBombMargin(currentBombMarginPx)
        }

        closeButton = createBarButton(
            label = "✕",
            bgHex = "#334155",
            strokeHex = "#64748B"
        ) {
            stopSelf()
        }

        controlBarView.addView(dragHandle)
        controlBarView.addView(autoButton, barChildParams(density))
        controlBarView.addView(drawOnceButton, barChildParams(density))
        controlBarView.addView(bombMarginButton, barChildParams(density))
        controlBarView.addView(closeButton, barChildParams(density, rightMargin = false))

        controlParams = WindowManager.LayoutParams(
            WindowManager.LayoutParams.WRAP_CONTENT,
            WindowManager.LayoutParams.WRAP_CONTENT,
            WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY,
            WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or
                WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN,
            PixelFormat.TRANSLUCENT
        ).apply {
            gravity = Gravity.TOP or Gravity.CENTER_HORIZONTAL
            x = 0
            y = (36 * density).toInt()
        }

        enableDragOnHandle(dragHandle)
        windowManager.addView(controlBarView, controlParams)
    }

    private fun enableDragOnHandle(handle: View) {
        var startX = 0
        var startY = 0
        var touchStartX = 0f
        var touchStartY = 0f

        handle.setOnTouchListener { _, event ->
            when (event.actionMasked) {
                MotionEvent.ACTION_DOWN -> {
                    startX = controlParams.x
                    startY = controlParams.y
                    touchStartX = event.rawX
                    touchStartY = event.rawY
                    true
                }
                MotionEvent.ACTION_MOVE -> {
                    controlParams.x = startX + (event.rawX - touchStartX).toInt()
                    controlParams.y = (startY + (event.rawY - touchStartY).toInt()).coerceAtLeast(0)
                    windowManager.updateViewLayout(controlBarView, controlParams)
                    true
                }
                else -> false
            }
        }
    }

    private fun createBarButton(
        label: String,
        bgHex: String,
        strokeHex: String,
        onClick: () -> Unit
    ): Button {
        val density = resources.displayMetrics.density
        return Button(this).apply {
            text = label
            isAllCaps = false
            setTextColor(Color.WHITE)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 11.5f)
            typeface = Typeface.create(Typeface.DEFAULT, Typeface.BOLD)
            minHeight = (36 * density).toInt()
            minimumHeight = (36 * density).toInt()
            minWidth = 0
            minimumWidth = 0
            setPadding((10 * density).toInt(), (4 * density).toInt(), (10 * density).toInt(), (4 * density).toInt())
            background = GradientDrawable().apply {
                setColor(Color.parseColor(bgHex))
                cornerRadius = 12f * density
                setStroke((1f * density).toInt(), Color.parseColor(strokeHex))
            }
            setOnClickListener { onClick() }
        }
    }

    private fun barChildParams(density: Float, rightMargin: Boolean = true): LinearLayout.LayoutParams {
        return LinearLayout.LayoutParams(
            LinearLayout.LayoutParams.WRAP_CONTENT,
            LinearLayout.LayoutParams.WRAP_CONTENT
        ).apply {
            marginEnd = if (rightMargin) (6 * density).toInt() else 0
        }
    }

    private fun refreshControlLabels() {
        val density = resources.displayMetrics.density
        autoButton.text = if (autoMode) "🤖 AUTO: ON" else "🤖 AUTO: OFF"
        autoButton.background = GradientDrawable().apply {
            setColor(Color.parseColor(if (autoMode) "#15803D" else "#1E293B"))
            cornerRadius = 12f * density
            setStroke(
                (1f * density).toInt(),
                Color.parseColor(if (autoMode) "#22C55E" else "#475569")
            )
        }
        bombMarginButton.text = "💣 SAFE ${BOMB_MARGINS[bombMarginIndex]}"
    }

    private fun startScannerLoop() {
        loopJob?.cancel()
        loopJob = serviceScope.launch {
            while (isActive) {
                if (!isDrawingOrCooldown && !isCapturingFrame) {
                    scanSingleFrame(executeInAutoMode = autoMode)
                }
                delay(SCAN_INTERVAL_MS)
            }
        }
    }

    private fun triggerManualSingleShot() {
        if (isDrawingOrCooldown) return
        val accessibility = HoldAccessibilityService.instance ?: return
        isCapturingFrame = true
        accessibility.captureScreenBitmap { bitmap ->
            if (bitmap == null) {
                isCapturingFrame = false
                return@captureScreenBitmap
            }
            serviceScope.launch {
                val excluded = getControlBarScreenRect()
                val margin = currentBombMarginPx
                val result = withContext(Dispatchers.Default) {
                    try {
                        solver.analyzeAndPlan(bitmap, margin, excluded, System.currentTimeMillis())
                    } finally {
                        bitmap.recycle()
                    }
                }
                isCapturingFrame = false
                hudView.updateSolveResult(result, margin)

                if (result.rampPoints.size >= 2) {
                    executeRampGesture(accessibility, result.rampPoints)
                }
            }
        }
    }

    private fun scanSingleFrame(executeInAutoMode: Boolean) {
        val accessibility = HoldAccessibilityService.instance ?: return
        isCapturingFrame = true
        accessibility.captureScreenBitmap { bitmap ->
            if (bitmap == null) {
                isCapturingFrame = false
                return@captureScreenBitmap
            }
            serviceScope.launch {
                val excluded = getControlBarScreenRect()
                val margin = currentBombMarginPx
                val result = withContext(Dispatchers.Default) {
                    try {
                        solver.analyzeAndPlan(bitmap, margin, excluded, System.currentTimeMillis())
                    } finally {
                        bitmap.recycle()
                    }
                }
                isCapturingFrame = false
                hudView.updateSolveResult(result, margin)

                if (executeInAutoMode && !isDrawingOrCooldown) {
                    val isStable = stabilityTracker.recordFrame(result.ball, result.targetHoop)
                    if (isStable && result.rampPoints.size >= 2) {
                        executeRampGesture(accessibility, result.rampPoints)
                    }
                }
            }
        }
    }

    private fun executeRampGesture(
        accessibility: HoldAccessibilityService,
        points: List<PointF>
    ) {
        isDrawingOrCooldown = true
        stabilityTracker.reset()
        accessibility.drawRampPath(points, DRAW_DURATION_MS) {
            serviceScope.launch {
                delay(DUNK_COOLDOWN_MS)
                solver.resetTracking()
                stabilityTracker.reset()
                isDrawingOrCooldown = false
            }
        }
    }

    private fun getControlBarScreenRect(): RectF? {
        if (!controlBarView.isAttachedToWindow || controlBarView.width == 0) return null
        val loc = IntArray(2)
        controlBarView.getLocationOnScreen(loc)
        val pad = 12f
        return RectF(
            loc[0] - pad,
            loc[1] - pad,
            loc[0] + controlBarView.width + pad,
            loc[1] + controlBarView.height + pad
        )
    }

    private fun createNotificationChannel() {
        val manager = getSystemService(NotificationManager::class.java)
        val channel = NotificationChannel(
            CHANNEL_ID,
            "DunkFlowBot Overlay",
            NotificationManager.IMPORTANCE_LOW
        ).apply {
            description = "Keeps the DunkFlowBot visual solver HUD active over Dunk Flow."
        }
        manager.createNotificationChannel(channel)
    }

    private fun buildNotification(): Notification {
        val launchIntent = Intent(this, MainActivity::class.java).apply {
            flags = Intent.FLAG_ACTIVITY_SINGLE_TOP or Intent.FLAG_ACTIVITY_CLEAR_TOP
        }
        val pendingIntent = PendingIntent.getActivity(
            this,
            0,
            launchIntent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )

        return Notification.Builder(this, CHANNEL_ID)
            .setContentTitle("DunkFlowBot Active")
            .setContentText("Visual HUD & ramp solver running over Dunk Flow")
            .setSmallIcon(R.mipmap.ic_launcher)
            .setContentIntent(pendingIntent)
            .setOngoing(true)
            .build()
    }

    private class HudOverlayView(context: Context) : View(context) {

        private var latestResult: SolveResult? = null
        private var bombMarginPx: Float = 108f

        // Warm amber-orange ring so it stays visually orange while staying distinguishable from solid ball pixels
        private val ballPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            style = Paint.Style.STROKE
            strokeWidth = 6f
            color = Color.rgb(255, 178, 24)
        }

        private val hoopPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            style = Paint.Style.STROKE
            strokeWidth = 6f
            color = Color.rgb(0, 230, 118)
        }

        private val hoopCenterPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            style = Paint.Style.FILL
            color = Color.rgb(0, 230, 118)
        }

        private val leadVectorPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            style = Paint.Style.STROKE
            strokeWidth = 3f
            color = Color.argb(180, 0, 230, 118)
            pathEffect = DashPathEffect(floatArrayOf(10f, 8f), 0f)
        }

        private val bombSafetyPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            style = Paint.Style.STROKE
            strokeWidth = 4.5f
            color = Color.argb(220, 239, 68, 68)
            pathEffect = DashPathEffect(floatArrayOf(18f, 12f), 0f)
        }

        private val bombCorePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            style = Paint.Style.STROKE
            strokeWidth = 3f
            color = Color.argb(160, 248, 113, 113)
        }

        private val starPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            style = Paint.Style.STROKE
            strokeWidth = 4f
            color = Color.rgb(250, 204, 21)
        }

        private val rampPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            style = Paint.Style.STROKE
            strokeWidth = 10f
            strokeCap = Paint.Cap.ROUND
            strokeJoin = Paint.Join.ROUND
            color = Color.rgb(41, 121, 255)
        }

        private val rampEndpointPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            style = Paint.Style.FILL
            color = Color.rgb(147, 197, 253)
        }

        private val rampPath = Path()

        fun updateSolveResult(result: SolveResult, marginPx: Float) {
            latestResult = result
            bombMarginPx = marginPx
            invalidate()
        }

        fun updateBombMargin(marginPx: Float) {
            bombMarginPx = marginPx
            invalidate()
        }

        override fun onDraw(canvas: Canvas) {
            super.onDraw(canvas)
            val result = latestResult ?: return

            // Red dashed safety zones around bombs
            for (bomb in result.bombs) {
                canvas.drawCircle(bomb.x, bomb.y, bomb.radius, bombCorePaint)
                canvas.drawCircle(bomb.x, bomb.y, bombMarginPx, bombSafetyPaint)
            }

            // Bonus stars
            for (star in result.stars) {
                val r = if (star == result.routedStar) star.radius + 10f else star.radius + 4f
                canvas.drawCircle(star.x, star.y, r, starPaint)
            }

            // Orange circle on detected ball
            result.ball?.let { ball ->
                canvas.drawCircle(ball.x, ball.y, ball.radius + 12f, ballPaint)
            }

            // Green target circle on predicted hoop center (with lead vector if moving)
            val predicted = result.predictedHoop
            val rawHoop = result.targetHoop
            if (predicted != null) {
                if (rawHoop != null && kotlin.math.abs(predicted.x - rawHoop.x) > 4f) {
                    canvas.drawLine(rawHoop.x, rawHoop.y, predicted.x, predicted.y, leadVectorPaint)
                }
                val hoopRadius = rawHoop?.radius?.coerceIn(28f, 68f) ?: 42f
                canvas.drawCircle(predicted.x, predicted.y, hoopRadius, hoopPaint)
                canvas.drawCircle(predicted.x, predicted.y, 7f, hoopCenterPaint)
            }

            // Thick blue curve showing planned ramp
            val pts = result.rampPoints
            if (pts.size >= 2) {
                rampPath.reset()
                rampPath.moveTo(pts[0].x, pts[0].y)
                when (pts.size) {
                    2 -> rampPath.lineTo(pts[1].x, pts[1].y)
                    3 -> rampPath.quadTo(pts[1].x, pts[1].y, pts[2].x, pts[2].y)
                    else -> {
                        for (i in 1 until pts.size) {
                            rampPath.lineTo(pts[i].x, pts[i].y)
                        }
                    }
                }
                canvas.drawPath(rampPath, rampPaint)
                canvas.drawCircle(pts.first().x, pts.first().y, 8f, rampEndpointPaint)
                canvas.drawCircle(pts.last().x, pts.last().y, 8f, rampEndpointPaint)
            }
        }
    }
}
