package com.ateef.dunkflow

import android.Manifest
import android.accessibilityservice.AccessibilityServiceInfo
import android.app.Activity
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.graphics.Color
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.graphics.drawable.RippleDrawable
import android.content.res.ColorStateList
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.provider.Settings
import android.util.TypedValue
import android.view.Gravity
import android.view.View
import android.view.accessibility.AccessibilityManager
import android.widget.Button
import android.widget.FrameLayout
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import android.widget.Toast
import android.view.WindowInsets
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch

class MainActivity : Activity() {

    companion object {
        private const val REQ_POST_NOTIFICATIONS = 1001
    }

    private lateinit var overlayStatusBadge: TextView
    private lateinit var accessibilityStatusBadge: TextView
    private lateinit var serviceStatusBadge: TextView
    private lateinit var startOverlayButton: Button
    private lateinit var stopOverlayButton: Button

    private val uiScope = CoroutineScope(Dispatchers.Main)
    private var serviceStateJob: Job? = null

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)

        window.statusBarColor = Color.parseColor("#0B1120")
        window.navigationBarColor = Color.parseColor("#0B1120")

        val rootFrame = FrameLayout(this).apply {
            setBackgroundColor(Color.parseColor("#0B1120"))
        }

        val scrollView = ScrollView(this).apply {
            isFillViewport = true
        }

        val density = resources.displayMetrics.density
        val contentColumn = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            val pad = (20 * density).toInt()
            setPadding(pad, pad, pad, pad)
            layoutParams = FrameLayout.LayoutParams(
                FrameLayout.LayoutParams.MATCH_PARENT,
                FrameLayout.LayoutParams.WRAP_CONTENT
            ).apply {
                gravity = Gravity.CENTER_HORIZONTAL
            }
        }

        contentColumn.addView(buildHeaderSection(density))
        contentColumn.addView(spacer(16, density))
        contentColumn.addView(buildPermissionsCard(density))
        contentColumn.addView(spacer(16, density))
        contentColumn.addView(buildControlsCard(density))
        contentColumn.addView(spacer(16, density))
        contentColumn.addView(buildMechanicsCard(density))

        scrollView.addView(contentColumn)
        rootFrame.addView(scrollView)

        rootFrame.setOnApplyWindowInsetsListener { view, insets ->
            val sysBars = insets.getInsets(WindowInsets.Type.systemBars())
            view.setPadding(sysBars.left, sysBars.top, sysBars.right, sysBars.bottom)
            insets
        }

        setContentView(rootFrame)
        observeServiceState()
    }

    override fun onResume() {
        super.onResume()
        refreshStatuses()
    }

    override fun onDestroy() {
        serviceStateJob?.cancel()
        super.onDestroy()
    }

    private fun observeServiceState() {
        serviceStateJob?.cancel()
        serviceStateJob = uiScope.launch {
            DunkOverlayService.isRunning.collect {
                refreshStatuses()
            }
        }
    }

    private fun buildHeaderSection(density: Float): LinearLayout {
        return LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            val title = TextView(this@MainActivity).apply {
                text = "DunkFlowBot"
                setTextColor(Color.parseColor("#F8FAFC"))
                setTextSize(TypedValue.COMPLEX_UNIT_SP, 28f)
                typeface = Typeface.create(Typeface.DEFAULT, Typeface.BOLD)
            }
            val subtitle = TextView(this@MainActivity).apply {
                text = "Automated Visual Solver & Bomb-Safe Ramp HUD"
                setTextColor(Color.parseColor("#94A3B8"))
                setTextSize(TypedValue.COMPLEX_UNIT_SP, 14f)
                setPadding(0, (4 * density).toInt(), 0, 0)
            }
            addView(title)
            addView(subtitle)
        }
    }

    private fun buildPermissionsCard(density: Float): LinearLayout {
        return createCard(density).apply {
            addView(sectionHeader("System Permissions & Status", density))
            addView(spacer(12, density))

            overlayStatusBadge = addStatusRow("Overlay Permission", density)
            addView(spacer(10, density))
            accessibilityStatusBadge = addStatusRow("Accessibility Service", density)
            addView(spacer(10, density))
            serviceStatusBadge = addStatusRow("Overlay Bot Service", density)
        }
    }

    private fun buildControlsCard(density: Float): LinearLayout {
        return createCard(density).apply {
            addView(sectionHeader("Setup & Launch Controls", density))
            addView(spacer(12, density))

            addView(
                createActionButton(
                    label = "Grant Overlay Permission",
                    bgHex = "#1E293B",
                    strokeHex = "#38BDF8",
                    density = density
                ) {
                    val intent = Intent(
                        Settings.ACTION_MANAGE_OVERLAY_PERMISSION,
                        Uri.parse("package:$packageName")
                    )
                    startActivity(intent)
                }
            )
            addView(spacer(10, density))

            addView(
                createActionButton(
                    label = "Enable Accessibility Service",
                    bgHex = "#1E293B",
                    strokeHex = "#F59E0B",
                    density = density
                ) {
                    startActivity(Intent(Settings.ACTION_ACCESSIBILITY_SETTINGS))
                }
            )
            addView(spacer(14, density))

            startOverlayButton = createActionButton(
                label = "Start DunkFlowBot Overlay Service",
                bgHex = "#15803D",
                strokeHex = "#22C55E",
                density = density
            ) {
                startOverlayServiceFlow()
            }
            addView(startOverlayButton)
            addView(spacer(10, density))

            stopOverlayButton = createActionButton(
                label = "Stop Overlay Service",
                bgHex = "#7F1D1D",
                strokeHex = "#EF4444",
                density = density
            ) {
                stopService(Intent(this@MainActivity, DunkOverlayService::class.java))
                refreshStatuses()
            }
            addView(stopOverlayButton)
        }
    }

    private fun buildMechanicsCard(density: Float): LinearLayout {
        return createCard(density).apply {
            addView(sectionHeader("Solver Strategy", density))
            addView(spacer(8, density))
            val rules = listOf(
                "• Freeze-on-Draw: Smooth stroke holds ball steady, lifts to dunk.",
                "• Sequential Hoops: Always targets the next orange hoop below ball.",
                "• Ink-Optimal Path: Starts at ball.y + 34px and ends at hoop.y - 24px.",
                "• Bomb Keep-Out: Bezier quadTo detours outside 90 / 108 / 130px.",
                "• Moving Hoop Lead: Tracks horizontal vx and aims at x + vx * 0.48.",
                "• Bonus Star Detour: Curves through safe yellow stars automatically."
            )
            for (line in rules) {
                addView(TextView(this@MainActivity).apply {
                    text = line
                    setTextColor(Color.parseColor("#CBD5E1"))
                    setTextSize(TypedValue.COMPLEX_UNIT_SP, 13f)
                    setPadding(0, (3 * density).toInt(), 0, (3 * density).toInt())
                })
            }
        }
    }

    private fun startOverlayServiceFlow() {
        if (!Settings.canDrawOverlays(this)) {
            Toast.makeText(this, "Grant Overlay Permission first.", Toast.LENGTH_SHORT).show()
            return
        }
        if (!isAccessibilityServiceEnabled()) {
            Toast.makeText(this, "Enable HoldAccessibilityService first.", Toast.LENGTH_SHORT).show()
            return
        }
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU &&
            checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED
        ) {
            requestPermissions(arrayOf(Manifest.permission.POST_NOTIFICATIONS), REQ_POST_NOTIFICATIONS)
            return
        }

        launchOverlayAndBackground()
    }

    override fun onRequestPermissionsResult(
        requestCode: Int,
        permissions: Array<out String>,
        grantResults: IntArray
    ) {
        super.onRequestPermissionsResult(requestCode, permissions, grantResults)
        if (requestCode == REQ_POST_NOTIFICATIONS &&
            Settings.canDrawOverlays(this) &&
            isAccessibilityServiceEnabled()
        ) {
            launchOverlayAndBackground()
        }
    }

    private fun launchOverlayAndBackground() {
        val intent = Intent(this, DunkOverlayService::class.java)
        startForegroundService(intent)
        moveTaskToBack(true)
    }

    private fun refreshStatuses() {
        val hasOverlay = Settings.canDrawOverlays(this)
        val hasAccessibility = isAccessibilityServiceEnabled()
        val running = DunkOverlayService.isRunning.value

        updateBadge(
            badge = overlayStatusBadge,
            label = if (hasOverlay) "GRANTED" else "REQUIRED",
            ok = hasOverlay
        )
        updateBadge(
            badge = accessibilityStatusBadge,
            label = if (hasAccessibility) "ENABLED" else "REQUIRED",
            ok = hasAccessibility
        )
        updateBadge(
            badge = serviceStatusBadge,
            label = if (running) "RUNNING" else "STOPPED",
            ok = running
        )

        startOverlayButton.alpha = if (hasOverlay && hasAccessibility) 1.0f else 0.72f
        stopOverlayButton.isEnabled = running
        stopOverlayButton.alpha = if (running) 1.0f else 0.5f
    }

    private fun updateBadge(badge: TextView, label: String, ok: Boolean) {
        val density = resources.displayMetrics.density
        badge.text = label
        badge.setTextColor(Color.parseColor(if (ok) "#4ADE80" else "#FBBF24"))
        badge.background = GradientDrawable().apply {
            setColor(Color.parseColor(if (ok) "#14532D" else "#451A03"))
            cornerRadius = 10f * density
            setStroke(
                (1f * density).toInt(),
                Color.parseColor(if (ok) "#22C55E" else "#D97706")
            )
        }
    }

    private fun isAccessibilityServiceEnabled(): Boolean {
        if (HoldAccessibilityService.instance != null) return true
        val am = getSystemService(Context.ACCESSIBILITY_SERVICE) as AccessibilityManager
        val enabledServices = am.getEnabledAccessibilityServiceList(AccessibilityServiceInfo.FEEDBACK_ALL_MASK)
        val expected = ComponentName(this, HoldAccessibilityService::class.java)
        return enabledServices.any { info ->
            val serviceInfo = info.resolveInfo?.serviceInfo ?: return@any false
            ComponentName(serviceInfo.packageName, serviceInfo.name) == expected
        }
    }

    private fun createCard(density: Float): LinearLayout {
        val pad = (16 * density).toInt()
        return LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(pad, pad, pad, pad)
            background = GradientDrawable().apply {
                setColor(Color.parseColor("#162033"))
                cornerRadius = 18f * density
                setStroke((1.2f * density).toInt(), Color.parseColor("#26344D"))
            }
        }
    }

    private fun sectionHeader(text: String, density: Float): TextView {
        return TextView(this).apply {
            this.text = text
            setTextColor(Color.parseColor("#E2E8F0"))
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 16f)
            typeface = Typeface.create(Typeface.DEFAULT, Typeface.BOLD)
            setPadding(0, 0, 0, (2 * density).toInt())
        }
    }

    private fun LinearLayout.addStatusRow(label: String, density: Float): TextView {
        val row = LinearLayout(this@MainActivity).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }
        val title = TextView(this@MainActivity).apply {
            text = label
            setTextColor(Color.parseColor("#CBD5E1"))
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 14f)
            layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f)
        }
        val badge = TextView(this@MainActivity).apply {
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 11.5f)
            typeface = Typeface.create(Typeface.DEFAULT, Typeface.BOLD)
            setPadding((10 * density).toInt(), (4 * density).toInt(), (10 * density).toInt(), (4 * density).toInt())
        }
        row.addView(title)
        row.addView(badge)
        addView(row)
        return badge
    }

    private fun createActionButton(
        label: String,
        bgHex: String,
        strokeHex: String,
        density: Float,
        onClick: () -> Unit
    ): Button {
        val shape = GradientDrawable().apply {
            setColor(Color.parseColor(bgHex))
            cornerRadius = 14f * density
            setStroke((1.3f * density).toInt(), Color.parseColor(strokeHex))
        }
        val ripple = RippleDrawable(
            ColorStateList.valueOf(Color.argb(60, 255, 255, 255)),
            shape,
            null
        )
        return Button(this).apply {
            text = label
            isAllCaps = false
            setTextColor(Color.WHITE)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 15f)
            typeface = Typeface.create(Typeface.DEFAULT, Typeface.BOLD)
            minHeight = (50 * density).toInt()
            minimumHeight = (50 * density).toInt()
            background = ripple
            setOnClickListener { onClick() }
        }
    }

    private fun spacer(dp: Int, density: Float): View {
        return View(this).apply {
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                (dp * density).toInt()
            )
        }
    }
}
