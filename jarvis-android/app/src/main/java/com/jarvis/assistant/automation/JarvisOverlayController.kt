package com.jarvis.assistant.automation

import android.content.Context
import android.graphics.Color
import android.graphics.PixelFormat
import android.graphics.drawable.GradientDrawable
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.provider.Settings
import android.view.Gravity
import android.view.View
import android.view.WindowManager
import android.widget.Button
import android.widget.LinearLayout
import android.widget.TextView
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update

/**
 * Pure Kotlin state holder + optional Android WindowManager floating HUD overlay.
 * Requires explicit SYSTEM_ALERT_WINDOW permission and user enable toggle.
 */
class JarvisOverlayController(
    private val context: Context?,
    private val onPauseOrResumeRun: (String) -> Unit = {},
    private val onCancelRun: (String) -> Unit = {},
    private val canDrawOverlayCheck: () -> Boolean = {
        context != null && Settings.canDrawOverlays(context)
    }
) {
    private val _state = MutableStateFlow(OverlayHudState())
    val state: StateFlow<OverlayHudState> = _state.asStateFlow()

    private val mainHandler by lazy { Handler(Looper.getMainLooper()) }
    private var attachedView: View? = null
    private var statusTitleView: TextView? = null
    private var statusDetailView: TextView? = null
    private var pauseButton: Button? = null
    private var cancelButton: Button? = null

    fun setOverlayEnabled(enabled: Boolean): Boolean {
        val permitted = canDrawOverlayCheck()
        val effective = enabled && permitted
        _state.update {
            it.copy(
                featureEnabled = effective,
                permissionGranted = permitted
            )
        }
        syncPlatformOverlay()
        return effective
    }

    fun updateAutomationStatus(
        activeRunId: String?,
        activeAgentName: String?,
        statusText: String,
        isPaused: Boolean
    ) {
        val permitted = canDrawOverlayCheck()
        _state.update { cur ->
            cur.copy(
                permissionGranted = permitted,
                featureEnabled = cur.featureEnabled && permitted,
                activeRunId = activeRunId,
                activeAgentName = activeAgentName,
                statusText = DeviceSecurityGuard.redactSensitiveText(statusText).take(90),
                isPaused = isPaused
            )
        }
        syncPlatformOverlay()
    }

    fun hideAndDisable() {
        _state.update { it.copy(featureEnabled = false) }
        syncPlatformOverlay()
    }

    private fun syncPlatformOverlay() {
        val ctx = context ?: return
        mainHandler.post {
            val current = _state.value
            if (!current.featureEnabled || !canDrawOverlayCheck()) {
                detachOverlayView(ctx)
                return@post
            }
            if (attachedView == null) {
                attachOverlayView(ctx)
            }
            renderOverlayText(current)
        }
    }

    private fun attachOverlayView(ctx: Context) {
        val wm = ctx.getSystemService(WindowManager::class.java) ?: return
        val bg = GradientDrawable().apply {
            setColor(Color.parseColor("#E60D1118"))
            cornerRadius = 24f
            setStroke(2, Color.parseColor("#40C4CCD8"))
        }

        val container = LinearLayout(ctx).apply {
            orientation = LinearLayout.VERTICAL
            background = bg
            setPadding(28, 20, 28, 20)
        }

        val headerRow = LinearLayout(ctx).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }

        val title = TextView(ctx).apply {
            text = "J.A.R.V.I.S."
            textSize = 12f
            setTextColor(Color.WHITE)
            layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f)
        }
        val closeBtn = Button(ctx).apply {
            text = "Off"
            textSize = 11f
            setTextColor(Color.parseColor("#CBD5E1"))
            setBackgroundColor(Color.TRANSPARENT)
            setOnClickListener { hideAndDisable() }
        }
        headerRow.addView(title)
        headerRow.addView(closeBtn)

        val detail = TextView(ctx).apply {
            textSize = 12f
            setTextColor(Color.parseColor("#DCE3EE"))
        }

        val controlsRow = LinearLayout(ctx).apply {
            orientation = LinearLayout.HORIZONTAL
        }
        val pauseBtn = Button(ctx).apply {
            textSize = 11f
            setTextColor(Color.WHITE)
            setBackgroundColor(Color.TRANSPARENT)
        }
        val cancelBtn = Button(ctx).apply {
            text = "Cancel"
            textSize = 11f
            setTextColor(Color.parseColor("#F87171"))
            setBackgroundColor(Color.TRANSPARENT)
        }
        controlsRow.addView(pauseBtn)
        controlsRow.addView(cancelBtn)

        container.addView(headerRow)
        container.addView(detail)
        container.addView(controlsRow)

        val layoutType = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY
        } else {
            @Suppress("DEPRECATION")
            WindowManager.LayoutParams.TYPE_PHONE
        }

        val params = WindowManager.LayoutParams(
            WindowManager.LayoutParams.WRAP_CONTENT,
            WindowManager.LayoutParams.WRAP_CONTENT,
            layoutType,
            WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN,
            PixelFormat.TRANSLUCENT
        ).apply {
            gravity = Gravity.TOP or Gravity.END
            x = 24
            y = 140
        }

        runCatching {
            wm.addView(container, params)
            attachedView = container
            statusTitleView = title
            statusDetailView = detail
            pauseButton = pauseBtn
            cancelButton = cancelBtn
        }
    }

    private fun renderOverlayText(current: OverlayHudState) {
        statusTitleView?.text = current.activeAgentName?.let { "J.A.R.V.I.S. • $it" } ?: "J.A.R.V.I.S. HUD"
        statusDetailView?.text = current.statusText

        val runId = current.activeRunId
        if (runId != null) {
            pauseButton?.visibility = View.VISIBLE
            cancelButton?.visibility = View.VISIBLE
            pauseButton?.text = if (current.isPaused) "Resume" else "Pause"
            pauseButton?.setOnClickListener { onPauseOrResumeRun(runId) }
            cancelButton?.setOnClickListener { onCancelRun(runId) }
        } else {
            pauseButton?.visibility = View.GONE
            cancelButton?.visibility = View.GONE
        }
    }

    private fun detachOverlayView(ctx: Context) {
        val view = attachedView ?: return
        val wm = ctx.getSystemService(WindowManager::class.java)
        runCatching { wm?.removeView(view) }
        attachedView = null
        statusTitleView = null
        statusDetailView = null
        pauseButton = null
        cancelButton = null
    }
}
