package com.jarvis.assistant.automation

import android.animation.ValueAnimator
import android.content.Context
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.LinearGradient
import android.graphics.Paint
import android.graphics.PixelFormat
import android.graphics.RectF
import android.graphics.Shader
import android.graphics.drawable.GradientDrawable
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.provider.Settings
import android.view.Gravity
import android.view.View
import android.view.WindowManager
import android.view.animation.DecelerateInterpolator
import android.widget.Button
import android.widget.LinearLayout
import android.widget.TextView
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import java.util.concurrent.atomic.AtomicLong

/**
 * Pure Kotlin state holder + dual-layer Android WindowManager Panda-style HUD overlay:
 *  1) Touch-passthrough visual automation canvas (scan sweep, target reticle, moving pointer,
 *     post-execution success/failure ripple, and masked typing badge).
 *  2) Compact Obsidian HUD control pill (phase badge, step counter, Pause/Resume/Cancel/Off).
 *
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

    private val rippleSeq = AtomicLong(1L)
    private val mainHandler by lazy { Handler(Looper.getMainLooper()) }
    private var attachedCardView: View? = null
    private var attachedCanvasView: PandaVisualOverlayCanvasView? = null
    private var statusTitleView: TextView? = null
    private var statusPhaseBadgeView: TextView? = null
    private var statusDetailView: TextView? = null
    private var pauseButton: Button? = null
    private var cancelButton: Button? = null

    fun setOverlayEnabled(enabled: Boolean): Boolean {
        val permitted = canDrawOverlayCheck()
        val effective = enabled && permitted
        val systemReducedMotion = isSystemReducedMotion()
        _state.update {
            it.copy(
                featureEnabled = effective,
                permissionGranted = permitted,
                reducedMotionEnabled = it.reducedMotionEnabled || systemReducedMotion
            )
        }
        syncPlatformOverlay()
        return effective
    }

    fun setReducedMotion(enabled: Boolean) {
        _state.update { it.copy(reducedMotionEnabled = enabled) }
        syncPlatformOverlay()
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
                isPaused = isPaused,
                phase = if (isPaused) OverlayAutomationPhase.IDLE else cur.phase,
                statusBadgeText = if (isPaused) "Paused" else cur.phase.label
            )
        }
        syncPlatformOverlay()
    }

    fun beginScanning(
        runId: String?,
        agentName: String?,
        stepCounterText: String = "",
        statusText: String = "Scanning screen..."
    ) {
        val permitted = canDrawOverlayCheck()
        _state.update { cur ->
            cur.copy(
                permissionGranted = permitted,
                featureEnabled = cur.featureEnabled && permitted,
                activeRunId = runId ?: cur.activeRunId,
                activeAgentName = agentName ?: cur.activeAgentName,
                phase = OverlayAutomationPhase.SCANNING,
                statusBadgeText = OverlayAutomationPhase.SCANNING.label,
                stepCounterText = stepCounterText,
                statusText = DeviceSecurityGuard.redactSensitiveText(statusText).take(90),
                targetBounds = null,
                typingActive = false,
                typingLabel = null,
                isPaused = false
            )
        }
        syncPlatformOverlay()
    }

    fun showTargeting(
        bounds: UiNodeBounds?,
        pointerX: Float?,
        pointerY: Float?,
        statusText: String,
        typingFieldLabel: String? = null,
        stepCounterText: String? = null
    ) {
        val permitted = canDrawOverlayCheck()
        val safeField = typingFieldLabel?.let { DeviceSecurityGuard.redactSensitiveText(it).take(32) }
        _state.update { cur ->
            cur.copy(
                permissionGranted = permitted,
                featureEnabled = cur.featureEnabled && permitted,
                phase = OverlayAutomationPhase.TARGETING,
                statusBadgeText = OverlayAutomationPhase.TARGETING.label,
                stepCounterText = stepCounterText ?: cur.stepCounterText,
                statusText = DeviceSecurityGuard.redactSensitiveText(statusText).take(90),
                targetBounds = bounds,
                pointerX = pointerX ?: bounds?.centerX,
                pointerY = pointerY ?: bounds?.centerY,
                typingActive = safeField != null,
                typingLabel = safeField?.let { "Typing into $it" }
            )
        }
        syncPlatformOverlay()
    }

    fun markWaitingApproval(statusText: String) {
        val permitted = canDrawOverlayCheck()
        _state.update { cur ->
            cur.copy(
                permissionGranted = permitted,
                featureEnabled = cur.featureEnabled && permitted,
                phase = OverlayAutomationPhase.WAITING_APPROVAL,
                statusBadgeText = OverlayAutomationPhase.WAITING_APPROVAL.label,
                statusText = DeviceSecurityGuard.redactSensitiveText(statusText).take(90),
                typingActive = false
            )
        }
        syncPlatformOverlay()
    }

    /**
     * Triggers the visual execution ripple ONLY AFTER an actual executor attempt completes.
     */
    fun recordExecutionRipple(
        x: Float,
        y: Float,
        success: Boolean,
        statusText: String
    ) {
        val permitted = canDrawOverlayCheck()
        val nextPhase = if (success) OverlayAutomationPhase.COMPLETED else OverlayAutomationPhase.FAILED
        _state.update { cur ->
            cur.copy(
                permissionGranted = permitted,
                featureEnabled = cur.featureEnabled && permitted,
                phase = nextPhase,
                statusBadgeText = nextPhase.label,
                statusText = DeviceSecurityGuard.redactSensitiveText(statusText).take(90),
                pointerX = x,
                pointerY = y,
                rippleX = x,
                rippleY = y,
                rippleSuccess = success,
                rippleNonce = rippleSeq.getAndIncrement(),
                typingActive = false,
                typingLabel = null
            )
        }
        syncPlatformOverlay()
    }

    fun clearVisualFeedback(
        phase: OverlayAutomationPhase = OverlayAutomationPhase.IDLE,
        statusText: String = "Standby"
    ) {
        val permitted = canDrawOverlayCheck()
        _state.update { cur ->
            cur.copy(
                permissionGranted = permitted,
                featureEnabled = cur.featureEnabled && permitted,
                phase = phase,
                statusBadgeText = phase.label,
                statusText = DeviceSecurityGuard.redactSensitiveText(statusText).take(90),
                targetBounds = null,
                pointerX = null,
                pointerY = null,
                typingActive = false,
                typingLabel = null,
                stepCounterText = if (phase == OverlayAutomationPhase.IDLE) "" else cur.stepCounterText
            )
        }
        syncPlatformOverlay()
    }

    fun hideAndDisable() {
        _state.update {
            it.copy(
                featureEnabled = false,
                phase = OverlayAutomationPhase.IDLE,
                statusBadgeText = OverlayAutomationPhase.IDLE.label,
                targetBounds = null,
                pointerX = null,
                pointerY = null,
                typingActive = false,
                typingLabel = null
            )
        }
        syncPlatformOverlay()
    }

    private fun isSystemReducedMotion(): Boolean {
        val ctx = context ?: return false
        return runCatching {
            val scale = Settings.Global.getFloat(ctx.contentResolver, Settings.Global.ANIMATOR_DURATION_SCALE, 1f)
            scale == 0f
        }.getOrDefault(false)
    }

    private fun syncPlatformOverlay() {
        val ctx = context ?: return
        mainHandler.post {
            val current = _state.value
            if (!current.featureEnabled || !canDrawOverlayCheck()) {
                detachOverlayViews(ctx)
                return@post
            }
            if (attachedCanvasView == null || attachedCardView == null) {
                attachOverlayViews(ctx)
            }
            attachedCanvasView?.applyState(current)
            renderOverlayCard(current)
        }
    }

    private fun attachOverlayViews(ctx: Context) {
        val wm = ctx.getSystemService(WindowManager::class.java) ?: return
        val layoutType = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY
        } else {
            @Suppress("DEPRECATION")
            WindowManager.LayoutParams.TYPE_PHONE
        }

        // 1. Full-screen touch-passthrough visual canvas
        val canvasView = PandaVisualOverlayCanvasView(ctx)
        val canvasParams = WindowManager.LayoutParams(
            WindowManager.LayoutParams.MATCH_PARENT,
            WindowManager.LayoutParams.MATCH_PARENT,
            layoutType,
            WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE or
                WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or
                WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN,
            PixelFormat.TRANSLUCENT
        )

        // 2. Floating Obsidian HUD control card
        val bg = GradientDrawable().apply {
            setColor(Color.parseColor("#EC0B0F17"))
            cornerRadius = 24f
            setStroke(2, Color.parseColor("#55DCE3EE"))
        }

        val container = LinearLayout(ctx).apply {
            orientation = LinearLayout.VERTICAL
            background = bg
            setPadding(26, 18, 26, 18)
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

        val phaseBadge = TextView(ctx).apply {
            textSize = 10f
            setTextColor(Color.parseColor("#93C5FD"))
        }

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
        container.addView(phaseBadge)
        container.addView(detail)
        container.addView(controlsRow)

        val cardParams = WindowManager.LayoutParams(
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
            wm.addView(canvasView, canvasParams)
            wm.addView(container, cardParams)
            attachedCanvasView = canvasView
            attachedCardView = container
            statusTitleView = title
            statusPhaseBadgeView = phaseBadge
            statusDetailView = detail
            pauseButton = pauseBtn
            cancelButton = cancelBtn
        }
    }

    private fun renderOverlayCard(current: OverlayHudState) {
        val stepPart = if (current.stepCounterText.isNotBlank()) " • ${current.stepCounterText}" else ""
        statusTitleView?.text = current.activeAgentName?.let { "J.A.R.V.I.S. • $it" } ?: "J.A.R.V.I.S. HUD"
        statusPhaseBadgeView?.text = "${current.statusBadgeText}$stepPart"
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

    private fun detachOverlayViews(ctx: Context) {
        val wm = ctx.getSystemService(WindowManager::class.java)
        attachedCanvasView?.let { canvas ->
            canvas.stopAnimations()
            runCatching { wm?.removeView(canvas) }
        }
        attachedCardView?.let { card ->
            runCatching { wm?.removeView(card) }
        }
        attachedCanvasView = null
        attachedCardView = null
        statusTitleView = null
        statusPhaseBadgeView = null
        statusDetailView = null
        pauseButton = null
        cancelButton = null
    }
}

/**
 * Full-screen touch-passthrough Canvas drawing Panda-style visual feedback:
 *  - Scanning sweep beam
 *  - Corner-bracket bounding reticle + center crosshair
 *  - Animated pointer dot
 *  - Post-execution success/failure ripple ring
 *  - Masked typing indicator chip
 */
private class PandaVisualOverlayCanvasView(context: Context) : View(context) {
    private var currentState = OverlayHudState()
    private var scanFraction = 0f
    private var pointerXAnim = 0f
    private var pointerYAnim = 0f
    private var hasPointerPos = false
    private var rippleProgress = 1f
    private var lastRenderedRippleNonce = 0L

    private val scanAnimator = ValueAnimator.ofFloat(0f, 1f).apply {
        duration = 1600L
        repeatCount = ValueAnimator.INFINITE
        repeatMode = ValueAnimator.REVERSE
        addUpdateListener {
            scanFraction = it.animatedValue as Float
            invalidate()
        }
    }

    private var pointerAnimator: ValueAnimator? = null
    private var rippleAnimator: ValueAnimator? = null

    private val reticlePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeWidth = 5f
        color = Color.parseColor("#E2E8F0")
    }
    private val reticleGlowPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.FILL
        color = Color.parseColor("#2460A5FA")
    }
    private val pointerFillPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.FILL
        color = Color.parseColor("#F8FAFC")
    }
    private val pointerRingPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeWidth = 4f
        color = Color.parseColor("#93C5FD")
    }
    private val ripplePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeWidth = 5f
    }
    private val scanLinePaint = Paint(Paint.ANTI_ALIAS_FLAG)
    private val typingBgPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.FILL
        color = Color.parseColor("#DF0B0F17")
    }
    private val typingBorderPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeWidth = 2f
        color = Color.parseColor("#93C5FD")
    }
    private val typingTextPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.WHITE
        textSize = 34f
    }

    fun applyState(next: OverlayHudState) {
        val prev = currentState
        currentState = next

        if (next.phase == OverlayAutomationPhase.SCANNING && !next.reducedMotionEnabled) {
            if (!scanAnimator.isRunning) scanAnimator.start()
        } else {
            if (scanAnimator.isRunning) scanAnimator.cancel()
        }

        val targetPx = next.pointerX
        val targetPy = next.pointerY
        if (targetPx != null && targetPy != null) {
            if (!hasPointerPos || next.reducedMotionEnabled) {
                pointerXAnim = targetPx
                pointerYAnim = targetPy
                hasPointerPos = true
            } else if (prev.pointerX != targetPx || prev.pointerY != targetPy) {
                val startX = pointerXAnim
                val startY = pointerYAnim
                pointerAnimator?.cancel()
                pointerAnimator = ValueAnimator.ofFloat(0f, 1f).apply {
                    duration = 260L
                    interpolator = DecelerateInterpolator()
                    addUpdateListener { anim ->
                        val t = anim.animatedValue as Float
                        pointerXAnim = startX + (targetPx - startX) * t
                        pointerYAnim = startY + (targetPy - startY) * t
                        invalidate()
                    }
                    start()
                }
            }
        } else {
            hasPointerPos = false
        }

        if (next.rippleNonce > 0L && next.rippleNonce != lastRenderedRippleNonce && next.rippleX != null && next.rippleY != null) {
            lastRenderedRippleNonce = next.rippleNonce
            if (next.reducedMotionEnabled) {
                rippleProgress = 0.55f
            } else {
                rippleAnimator?.cancel()
                rippleProgress = 0f
                rippleAnimator = ValueAnimator.ofFloat(0f, 1f).apply {
                    duration = 460L
                    interpolator = DecelerateInterpolator()
                    addUpdateListener { anim ->
                        rippleProgress = anim.animatedValue as Float
                        invalidate()
                    }
                    start()
                }
            }
        }

        invalidate()
    }

    fun stopAnimations() {
        scanAnimator.cancel()
        pointerAnimator?.cancel()
        rippleAnimator?.cancel()
    }

    override fun onDraw(canvas: Canvas) {
        super.onDraw(canvas)
        val state = currentState
        if (!state.featureEnabled) return

        val w = width.toFloat()
        val h = height.toFloat()
        if (w <= 0f || h <= 0f) return

        // 1. Screen scanning beam during SCANNING phase
        if (state.phase == OverlayAutomationPhase.SCANNING) {
            val yPos = if (state.reducedMotionEnabled) h * 0.28f else (h * 0.14f) + (h * 0.72f * scanFraction)
            scanLinePaint.shader = LinearGradient(
                0f, yPos - 26f, 0f, yPos + 26f,
                intArrayOf(Color.TRANSPARENT, Color.parseColor("#8860A5FA"), Color.TRANSPARENT),
                floatArrayOf(0f, 0.5f, 1f),
                Shader.TileMode.CLAMP
            )
            canvas.drawRect(0f, yPos - 26f, w, yPos + 26f, scanLinePaint)
        }

        // 2. Target UI element corner reticle
        state.targetBounds?.let { b ->
            val rect = RectF(b.left.toFloat(), b.top.toFloat(), b.right.toFloat(), b.bottom.toFloat())
            canvas.drawRoundRect(rect, 14f, 14f, reticleGlowPaint)
            val corner = minOf(28f, rect.width() * 0.35f, rect.height() * 0.35f).coerceAtLeast(10f)
            // Top-left corner
            canvas.drawLine(rect.left, rect.top, rect.left + corner, rect.top, reticlePaint)
            canvas.drawLine(rect.left, rect.top, rect.left, rect.top + corner, reticlePaint)
            // Top-right corner
            canvas.drawLine(rect.right - corner, rect.top, rect.right, rect.top, reticlePaint)
            canvas.drawLine(rect.right, rect.top, rect.right, rect.top + corner, reticlePaint)
            // Bottom-left corner
            canvas.drawLine(rect.left, rect.bottom - corner, rect.left, rect.bottom, reticlePaint)
            canvas.drawLine(rect.left, rect.bottom, rect.left + corner, rect.bottom, reticlePaint)
            // Bottom-right corner
            canvas.drawLine(rect.right - corner, rect.bottom, rect.right, rect.bottom, reticlePaint)
            canvas.drawLine(rect.right, rect.bottom - corner, rect.right, rect.bottom, reticlePaint)
        }

        // 3. Moving touch pointer indicator
        if (hasPointerPos && state.pointerX != null && state.pointerY != null) {
            canvas.drawCircle(pointerXAnim, pointerYAnim, 22f, pointerRingPaint)
            canvas.drawCircle(pointerXAnim, pointerYAnim, 10f, pointerFillPaint)
        }

        // 4. Post-execution ripple ring (drawn only after executor completion)
        val rx = state.rippleX
        val ry = state.rippleY
        if (rx != null && ry != null && rippleProgress < 0.99f) {
            val alpha = ((1f - rippleProgress) * 230).toInt().coerceIn(0, 255)
            ripplePaint.color = if (state.rippleSuccess) {
                Color.argb(alpha, 52, 211, 153)
            } else {
                Color.argb(alpha, 248, 113, 113)
            }
            val radius = 22f + (rippleProgress * 64f)
            canvas.drawCircle(rx, ry, radius, ripplePaint)
        }

        // 5. Masked typing indicator chip
        val typingLabel = state.typingLabel
        if (state.typingActive && !typingLabel.isNullOrBlank()) {
            val textWidth = typingTextPaint.measureText(typingLabel)
            val boxW = (textWidth + 48f).coerceAtMost(w * 0.85f)
            val left = (w - boxW) / 2f
            val top = h * 0.16f
            val pillRect = RectF(left, top, left + boxW, top + 70f)
            canvas.drawRoundRect(pillRect, 20f, 20f, typingBgPaint)
            canvas.drawRoundRect(pillRect, 20f, 20f, typingBorderPaint)
            canvas.drawText(typingLabel, left + 24f, top + 46f, typingTextPaint)
        }
    }
}
