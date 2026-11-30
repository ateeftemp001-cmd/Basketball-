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
import kotlin.math.hypot
import kotlin.math.min

class DunkOverlayService : Service() {

    companion object {
        val isRunning = MutableStateFlow(false)
    }

    private lateinit var wm: WindowManager
    private lateinit var barView: LinearLayout
    private lateinit var padView: SteerPadView
    private lateinit var padBtn: Button
    private lateinit var statusText: TextView

    private val uiHandler = Handler(Looper.getMainLooper())

    private var screenW = 1080f
    private var screenH = 2400f

    private var isPadVisible = true
    private var isThumbDown = false
    private var stepDurationMs = 55L
    private var wiggleWidth = 48f

    private var steerNormX = 0f
    private var steerNormY = 0f

    private var anchorX = 540f
    private var anchorY = 1350f
    private var lastSentX = 540f
    private var lastSentY = 1350f
    private var wiggleSign = 1f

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

        val padSizePx = (185 * dm.density).toInt()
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
            y = (36 * dm.density).toInt()
        }
        wm.addView(padView, padParams)
    }

    private fun startAsForeground() {
        val channelId = "gourdfall_wiggle_channel"
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            val ch = NotificationChannel(channelId, "Auto-Wiggle Steering Pad", NotificationManager.IMPORTANCE_LOW)
            (getSystemService(NOTIFICATION_SERVICE) as NotificationManager).createNotificationChannel(ch)
        }
        val builder = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            Notification.Builder(this, channelId)
        } else {
            @Suppress("DEPRECATION")
            Notification.Builder(this)
        }
        val notif = builder
            .setContentTitle("Auto-Wiggle Pad Ready")
            .setContentText("Hold & steer inside bottom pad for rapid slashes")
            .setSmallIcon(android.R.drawable.ic_menu_compass)
            .build()

        if (Build.VERSION.SDK_INT >= 34) {
            startForeground(202, notif, ServiceInfo.FOREGROUND_SERVICE_TYPE_SPECIAL_USE)
        } else {
            startForeground(202, notif)
        }
    }

    private fun beginWiggleSteering() {
        val acc = HoldAccessibilityService.instance
        if (acc == null) {
            isThumbDown = false
            statusText.text = "ACC OFF"
            Toast.makeText(this, "Settings > Accessibility > DunkFlowBot ON karo", Toast.LENGTH_LONG).show()
            try {
                startActivity(Intent(Settings.ACTION_ACCESSIBILITY_SETTINGS).apply {
                    addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                })
            } catch (_: Exception) {
            }
            return
        }

        anchorX = screenW * 0.50f
        anchorY = screenH * 0.56f
        lastSentX = anchorX
        lastSentY = anchorY
        wiggleSign = 1f
        statusText.text = "SLASH!"
        runWiggleStep()
    }

    private fun runWiggleStep() {
        if (!isThumbDown) return
        val acc = HoldAccessibilityService.instance ?: return
        if (acc.isGestureBusy) {
            uiHandler.postDelayed({ runWiggleStep() }, 15L)
            return
        }

        val movePerStep = 25f
        anchorX = (anchorX + steerNormX * movePerStep).coerceIn(screenW * 0.14f, screenW * 0.86f)
        anchorY = (anchorY + steerNormY * movePerStep).coerceIn(screenH * 0.22f, screenH * 0.70f)

        val mag = hypot(steerNormX, steerNormY)
        val perpX: Float
        val perpY: Float
        if (mag > 0.12f) {
            perpX = -steerNormY / mag
            perpY = steerNormX / mag
        } else {
            perpX = 1f
            perpY = 0f
        }

        val nextX = (anchorX + perpX * wiggleWidth * wiggleSign).coerceIn(40f, screenW - 40f)
        val nextY = (anchorY + perpY * wiggleWidth * wiggleSign).coerceIn(150f, screenH * 0.74f)
        wiggleSign = -wiggleSign

        val fromPt = PointF(lastSentX, lastSentY)
        val toPt = PointF(nextX, nextY)
        lastSentX = nextX
        lastSentY = nextY

        acc.stepContinuousWiggle(fromPt, toPt, stepDurationMs) {
            if (isThumbDown) {
                uiHandler.post { runWiggleStep() }
            }
        }
    }

    private fun endWiggleSteering() {
        isThumbDown = false
        steerNormX = 0f
        steerNormY = 0f
        HoldAccessibilityService.instance?.stopContinuousWiggle(PointF(lastSentX, lastSentY))
        statusText.text = "READY"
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

        padBtn = makeBtn("PAD: ON", Color.parseColor("#00C853"), Color.BLACK)
        padBtn.setOnClickListener {
            isPadVisible = !isPadVisible
            if (isPadVisible) {
                padView.visibility = View.VISIBLE
                padBtn.text = "PAD: ON"
                padBtn.setBackgroundColor(Color.parseColor("#00C853"))
                padBtn.setTextColor(Color.BLACK)
            } else {
                endWiggleSteering()
                padView.visibility = View.GONE
                padBtn.text = "PAD: OFF"
                padBtn.setBackgroundColor(Color.parseColor("#334155"))
                padBtn.setTextColor(Color.WHITE)
            }
        }

        val spdBtn = makeBtn("SPD: FAST", Color.parseColor("#F59E0B"), Color.BLACK)
        spdBtn.setOnClickListener {
            stepDurationMs = when (stepDurationMs) {
                80L -> 55L
                55L -> 40L
                else -> 80L
            }
            spdBtn.text = when (stepDurationMs) {
                80L -> "SPD: NORM"
                55L -> "SPD: FAST"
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

        row.addView(padBtn)
        row.addView(spdBtn)
        row.addView(arcBtn)
        row.addView(statusText)
        row.addView(closeBtn)
        return row
    }

    override fun onDestroy() {
        isRunning.value = false
        endWiggleSteering()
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
            textSize = 26f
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
            canvas.drawCircle(knobX, knobY, if (isThumbDown) 34f else 26f, knobPaint)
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
                    steerNormX = 0f
                    steerNormY = 0f
                    knobX = event.x
                    knobY = event.y
                    invalidate()
                    beginWiggleSteering()
                    return true
                }
                MotionEvent.ACTION_MOVE -> {
                    if (!isThumbDown) return false
                    if (dist > 10f) {
                        val clamped = min(dist, maxR) / maxR
                        steerNormX = (dx / dist) * clamped
                        steerNormY = (dy / dist) * clamped
                        knobX = cx + (dx / dist) * min(dist, maxR * 0.82f)
                        knobY = cy + (dy / dist) * min(dist, maxR * 0.82f)
                    } else {
                        steerNormX = 0f
                        steerNormY = 0f
                        knobX = cx
                        knobY = cy
                    }
                    invalidate()
                    return true
                }
                MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> {
                    knobX = cx
                    knobY = cy
                    endWiggleSteering()
                    invalidate()
                    return true
                }
            }
            return false
        }
    }
}
