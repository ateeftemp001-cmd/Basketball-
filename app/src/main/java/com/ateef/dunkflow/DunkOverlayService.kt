package com.ateef.dunkflow

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.graphics.Color
import android.graphics.PixelFormat
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.graphics.drawable.Icon
import android.net.Uri
import android.os.Build
import android.os.IBinder
import android.provider.Settings
import android.view.Gravity
import android.view.View
import android.view.WindowManager
import android.widget.LinearLayout
import android.widget.TextView
import android.widget.Toast
import kotlinx.coroutines.flow.MutableStateFlow

/**
 * Foreground service that shows the compact, non-focusable SlashPad control bar:
 * [AUTO: ON/OFF] [SPD: FAST/NORM] [status] [X]
 */
class DunkOverlayService : Service(), HoldAccessibilityService.Listener {

    companion object {
        val isRunning = MutableStateFlow(false)
        private const val CHANNEL_ID = "slashpad_overlay"
        private const val NOTIF_ID = 4101
        private const val ACTION_STOP = "com.ateef.dunkflow.action.STOP_OVERLAY"

        /** Call from your launcher Activity. Sends the user to the overlay-permission screen if needed. */
        fun launch(ctx: Context) {
            if (!Settings.canDrawOverlays(ctx)) {
                ctx.startActivity(
                    Intent(Settings.ACTION_MANAGE_OVERLAY_PERMISSION, Uri.parse("package:" + ctx.packageName))
                        .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                )
                return
            }
            ctx.startForegroundService(Intent(ctx, DunkOverlayService::class.java))
        }
    }

    private var windowManager: WindowManager? = null
    private var bar: LinearLayout? = null
    private var autoBtn: TextView? = null
    private var spdBtn: TextView? = null
    private var statusTv: TextView? = null

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onCreate() {
        super.onCreate()
        createChannel()
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        startAsForeground()
        if (intent?.action == ACTION_STOP) {
            stopSelf()
            return START_NOT_STICKY
        }
        if (!Settings.canDrawOverlays(this)) {
            Toast.makeText(this, "Grant 'Display over other apps' to SlashPad", Toast.LENGTH_LONG).show()
            stopSelf()
            return START_NOT_STICKY
        }
        isRunning.value = true
        if (bar == null) buildBar()
        HoldAccessibilityService.listener = this
        syncUi()
        return START_NOT_STICKY
    }

    override fun onDestroy() {
        isRunning.value = false
        HoldAccessibilityService.instance?.setAuto(false)
        if (HoldAccessibilityService.listener === this) HoldAccessibilityService.listener = null
        bar?.let {
            try { windowManager?.removeView(it) } catch (_: Exception) { }
        }
        bar = null
        super.onDestroy()
    }

    // ---- Foreground notification (Android 14+: specialUse type) --------------------------------

    private fun createChannel() {
        val nm = getSystemService(NotificationManager::class.java)
        val ch = NotificationChannel(CHANNEL_ID, "SlashPad overlay", NotificationManager.IMPORTANCE_LOW)
        ch.description = "Keeps the SlashPad control bar running"
        nm.createNotificationChannel(ch)
    }

    private fun startAsForeground() {
        val stopIntent = Intent(this, DunkOverlayService::class.java).setAction(ACTION_STOP)
        val pi = PendingIntent.getService(
            this, 0, stopIntent,
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT
        )
        val action = Notification.Action.Builder(
            Icon.createWithResource(this, android.R.drawable.ic_menu_close_clear_cancel),
            "Stop",
            pi
        ).build()
        val notif = Notification.Builder(this, CHANNEL_ID)
            .setSmallIcon(android.R.drawable.ic_menu_edit)
            .setContentTitle("SlashPad is running")
            .setContentText("Floating auto-play bar is active")
            .setOngoing(true)
            .addAction(action)
            .build()
        if (Build.VERSION.SDK_INT >= 34) {
            startForeground(NOTIF_ID, notif, ServiceInfo.FOREGROUND_SERVICE_TYPE_SPECIAL_USE)
        } else {
            startForeground(NOTIF_ID, notif)
        }
    }

    // ---- Overlay UI ------------------------------------------------------------------------------

    private fun dp(v: Int): Int = (v * resources.displayMetrics.density + 0.5f).toInt()

    private fun makeChip(text: String, bg: Int): TextView {
        val tv = TextView(this)
        tv.text = text
        tv.setTextColor(Color.WHITE)
        tv.textSize = 12f
        tv.typeface = Typeface.DEFAULT_BOLD
        tv.gravity = Gravity.CENTER
        tv.setPadding(dp(10), dp(6), dp(10), dp(6))
        val gd = GradientDrawable()
        gd.cornerRadius = dp(14).toFloat()
        gd.setColor(bg)
        tv.background = gd
        return tv
    }

    private fun setChipColor(tv: TextView, color: Int) {
        (tv.background as? GradientDrawable)?.setColor(color)
    }

    private fun buildBar() {
        val wm = getSystemService(Context.WINDOW_SERVICE) as WindowManager
        windowManager = wm

        val row = LinearLayout(this)
        row.orientation = LinearLayout.HORIZONTAL
        row.gravity = Gravity.CENTER_VERTICAL
        row.setPadding(dp(6), dp(4), dp(6), dp(4))
        val bg = GradientDrawable()
        bg.cornerRadius = dp(20).toFloat()
        bg.setColor(Color.argb(210, 20, 20, 24))
        row.background = bg

        val auto = makeChip("AUTO: OFF", Color.parseColor("#555B66"))
        val spd = makeChip("SPD: FAST", Color.parseColor("#2F6FDB"))
        val status = TextView(this)
        status.text = "READY"
        status.setTextColor(Color.parseColor("#FFD54F"))
        status.textSize = 12f
        status.typeface = Typeface.DEFAULT_BOLD
        status.gravity = Gravity.CENTER
        status.minWidth = dp(56)
        status.setPadding(dp(8), 0, dp(8), 0)
        val close = makeChip("\u2715", Color.parseColor("#B3261E"))

        val lp = LinearLayout.LayoutParams(
            LinearLayout.LayoutParams.WRAP_CONTENT, LinearLayout.LayoutParams.WRAP_CONTENT
        )
        lp.setMargins(dp(3), 0, dp(3), 0)
        row.addView(auto, lp)
        row.addView(spd, lp)
        row.addView(status, lp)
        row.addView(close, lp)

        auto.setOnClickListener { onAutoClicked() }
        spd.setOnClickListener { onSpeedClicked() }
        close.setOnClickListener {
            HoldAccessibilityService.instance?.setAuto(false)
            stopSelf()
        }

        val params = WindowManager.LayoutParams(
            WindowManager.LayoutParams.WRAP_CONTENT,
            WindowManager.LayoutParams.WRAP_CONTENT,
            WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY,
            WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or
                WindowManager.LayoutParams.FLAG_NOT_TOUCH_MODAL or
                WindowManager.LayoutParams.FLAG_LAYOUT_NO_LIMITS,
            PixelFormat.TRANSLUCENT
        )
        params.gravity = Gravity.TOP or Gravity.CENTER_HORIZONTAL
        params.y = dp(24)

        wm.addView(row, params)
        bar = row
        autoBtn = auto
        spdBtn = spd
        statusTv = status
    }

    private fun onAutoClicked() {
        val svc = HoldAccessibilityService.instance
        if (svc == null) {
            Toast.makeText(this, "Enable the SlashPad accessibility service first", Toast.LENGTH_LONG).show()
            startActivity(Intent(Settings.ACTION_ACCESSIBILITY_SETTINGS).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
            return
        }
        if (svc.isAuto) {
            svc.setAuto(false)
            statusTv?.text = "READY"
        } else {
            svc.setAuto(true)
            statusTv?.text = GourdfallAutoBrain.STATUS_HUNT
        }
    }

    private fun onSpeedClicked() {
        val svc = HoldAccessibilityService.instance
        val newFast = !(svc?.fastMode ?: true)
        svc?.fastMode = newFast
        renderSpeed(newFast)
    }

    private fun renderSpeed(fast: Boolean) {
        spdBtn?.text = if (fast) "SPD: FAST" else "SPD: NORM"
        spdBtn?.let { setChipColor(it, if (fast) Color.parseColor("#2F6FDB") else Color.parseColor("#6B7280")) }
    }

    private fun renderAuto(on: Boolean) {
        autoBtn?.text = if (on) "AUTO: ON" else "AUTO: OFF"
        autoBtn?.let { setChipColor(it, if (on) Color.parseColor("#1E9E4A") else Color.parseColor("#555B66")) }
    }

    private fun syncUi() {
        val svc = HoldAccessibilityService.instance
        renderAuto(svc?.isAuto ?: false)
        renderSpeed(svc?.fastMode ?: true)
    }

    // ---- HoldAccessibilityService.Listener (called on the main thread) ---------------------------

    override fun onStatus(status: String) {
        statusTv?.text = status
    }

    override fun onAutoChanged(on: Boolean) {
        renderAuto(on)
        if (!on && statusTv?.text != "DONE") statusTv?.text = "READY"
    }
}
