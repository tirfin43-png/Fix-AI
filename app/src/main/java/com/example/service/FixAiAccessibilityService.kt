package com.example.service

import android.accessibilityservice.AccessibilityService
import android.accessibilityservice.AccessibilityServiceInfo
import android.annotation.SuppressLint
import android.content.ClipData
import android.content.ClipboardManager
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.graphics.Color
import android.graphics.Outline
import android.graphics.PixelFormat
import android.graphics.Rect
import android.graphics.Typeface
import android.graphics.drawable.Drawable
import android.graphics.drawable.GradientDrawable
import android.graphics.drawable.LayerDrawable
import android.hardware.display.DisplayManager
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.provider.Settings
import android.text.TextUtils
import android.util.Log
import android.util.TypedValue
import android.view.Display
import android.view.Gravity
import android.view.MotionEvent
import android.view.View
import android.view.ViewGroup
import android.view.ViewOutlineProvider
import android.view.WindowManager
import android.view.accessibility.AccessibilityEvent
import android.view.accessibility.AccessibilityManager
import android.view.accessibility.AccessibilityNodeInfo
import android.view.accessibility.AccessibilityWindowInfo
import android.view.animation.OvershootInterpolator
import android.widget.FrameLayout
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.ProgressBar
import android.widget.ScrollView
import android.widget.TextView
import android.widget.Toast
import com.example.MainActivity
import com.example.R
import com.example.ai.GeminiTextFixer
import com.example.ai.KeyVerificationResult
import com.example.ai.StreamEvent
import com.example.data.FixPreferencesRepository
import com.example.data.SecureApiKeyStore
import com.example.model.FixMode
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineExceptionHandler
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.TimeoutCancellationException
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlin.math.abs

private const val TAG = "FixAiAccessibility"
private const val MAX_NODE_TRAVERSAL_DEPTH = 30
private const val CIRCLE_BUTTON_SIZE_DP = 56
private const val EDGE_STRIP_TOUCH_WIDTH_DP = 28
private const val EDGE_STRIP_TOUCH_HEIGHT_DP = 64
private const val VISUAL_STRIP_WIDTH_DP = 7
private const val VISUAL_STRIP_HEIGHT_DP = 44
private const val PULL_REVEAL_THRESHOLD_DP = 18

private enum class FloatingButtonState {
    IDLE,
    LOADING,
    SUCCESS,
    ERROR
}

class FixAiAccessibilityService : AccessibilityService() {

    private val exceptionHandler = CoroutineExceptionHandler { _, throwable ->
        Log.e(TAG, "Unhandled coroutine exception in accessibility service", throwable)
    }
    private val serviceJob = SupervisorJob()
    private val serviceScope = CoroutineScope(
        Dispatchers.Main.immediate + serviceJob + exceptionHandler
    )

    private var overlayWindowManager: WindowManager? = null
    private val keyStore: SecureApiKeyStore by lazy { SecureApiKeyStore(applicationContext) }
    private val repository: FixPreferencesRepository by lazy {
        FixPreferencesRepository(applicationContext)
    }
    private val fixer = GeminiTextFixer()

    private var overlayContainer: FrameLayout? = null
    private var edgeHandleContainer: FrameLayout? = null
    private var edgeVisualStrip: View? = null
    private var circleButtonView: FrameLayout? = null
    private var iconView: ImageView? = null
    private var progressBar: ProgressBar? = null
    private var overlayParams: WindowManager.LayoutParams? = null
    private var isOverlayAttached = false

    private var confirmPopupRoot: FrameLayout? = null
    private var isConfirmPopupAttached = false

    private var isServiceBound = false
    private var needsReevaluation = false
    private var isExpanded = false
    private var dockedOnRight = true

    private var userCustomOffsetX: Int? = null
    private var userCustomOffsetYFromIme: Int? = null
    private var currentImeTop: Int = 0
    private var buttonState: FloatingButtonState = FloatingButtonState.IDLE
    private var fixJob: Job? = null
    private var updatePositionJob: Job? = null

    override fun onServiceConnected() {
        super.onServiceConnected()
        try {
            overlayWindowManager = getSystemService(WindowManager::class.java)
            isServiceBound = true
            Log.d(TAG, "FixAiAccessibilityService connected")
            scheduleOverlayEvaluation()
        } catch (t: Throwable) {
            Log.e(TAG, "Failed during onServiceConnected", t)
        }
    }

    override fun onAccessibilityEvent(event: AccessibilityEvent?) {
        if (event == null || !isServiceBound) return
        try {
            when (event.eventType) {
                AccessibilityEvent.TYPE_WINDOWS_CHANGED,
                AccessibilityEvent.TYPE_WINDOW_STATE_CHANGED,
                AccessibilityEvent.TYPE_VIEW_FOCUSED -> {
                    scheduleOverlayEvaluation()
                }
            }
        } catch (t: Throwable) {
            Log.w(TAG, "Error handling accessibility event", t)
        }
    }

    override fun onInterrupt() {
        try {
            removeConfirmationPopup()
            removeOverlay()
        } catch (t: Throwable) {
            Log.w(TAG, "Error in onInterrupt", t)
        }
    }

    override fun onUnbind(intent: Intent?): Boolean {
        isServiceBound = false
        try {
            fixJob?.cancel()
            updatePositionJob?.cancel()
            removeConfirmationPopup()
            removeOverlay()
        } catch (t: Throwable) {
            Log.w(TAG, "Error in onUnbind", t)
        }
        return super.onUnbind(intent)
    }

    override fun onDestroy() {
        isServiceBound = false
        try {
            fixJob?.cancel()
            updatePositionJob?.cancel()
            removeConfirmationPopup()
            removeOverlay()
            serviceScope.cancel()
        } catch (t: Throwable) {
            Log.w(TAG, "Error in onDestroy", t)
        }
        super.onDestroy()
    }

    private fun scheduleOverlayEvaluation() {
        if (!isServiceBound) return
        if (updatePositionJob?.isActive == true) {
            needsReevaluation = true
            return
        }
        needsReevaluation = false
        updatePositionJob = serviceScope.launch {
            try {
                delay(90L)
                if (isServiceBound) {
                    evaluateKeyboardAndOverlay()
                }
                if (needsReevaluation && isServiceBound) {
                    needsReevaluation = false
                    delay(80L)
                    if (isServiceBound) {
                        evaluateKeyboardAndOverlay()
                    }
                }
            } catch (e: CancellationException) {
                throw e
            } catch (t: Throwable) {
                Log.w(TAG, "Overlay evaluation failed", t)
            }
        }
    }

    private fun evaluateKeyboardAndOverlay() {
        try {
            if (isConfirmPopupAttached) return

            val screenSize = getScreenSize()
            val screenWidth = screenSize.first
            val screenHeight = screenSize.second

            val imeRect = findVisibleImeBounds(screenHeight)
            if (imeRect == null) {
                if (buttonState != FloatingButtonState.LOADING) {
                    removeOverlay()
                }
                return
            }

            val focusedEditable = findActiveEditableNode()
            val isPassword = try {
                focusedEditable?.isPassword == true
            } catch (_: Throwable) {
                false
            }
            if (isPassword) {
                removeOverlay()
                return
            }

            currentImeTop = imeRect.top
            showOrUpdateOverlay(screenWidth, screenHeight, imeRect)
        } catch (t: Throwable) {
            Log.w(TAG, "evaluateKeyboardAndOverlay caught error", t)
        }
    }

    private fun findVisibleImeBounds(screenHeight: Int): Rect? {
        val currentWindows = try {
            windows
        } catch (t: Throwable) {
            Log.w(TAG, "Unable to read windows", t)
            return null
        } ?: return null

        val imeWindow = try {
            currentWindows.firstOrNull { window ->
                try {
                    window.type == AccessibilityWindowInfo.TYPE_INPUT_METHOD
                } catch (_: Throwable) {
                    false
                }
            }
        } catch (_: Throwable) {
            null
        } ?: return null

        return try {
            val rect = Rect()
            imeWindow.getBoundsInScreen(rect)
            val minImeHeight = dpToPx(80)
            val minNavBuffer = dpToPx(56)
            if (rect.height() >= minImeHeight && rect.top < screenHeight - minNavBuffer) {
                rect
            } else {
                null
            }
        } catch (t: Throwable) {
            Log.w(TAG, "Failed reading IME window bounds", t)
            null
        }
    }

    @SuppressLint("ClickableViewAccessibility")
    private fun ensureOverlayViewCreated() {
        if (overlayContainer != null) return

        val root = FrameLayout(this).apply {
            clipChildren = false
            clipToPadding = false
        }

        // 1. Semi-transparent edge strip handle (collapsed state)
        val stripContainer = FrameLayout(this).apply {
            contentDescription = getString(R.string.floating_strip_cd)
        }
        val visualBar = View(this).apply {
            background = createSemiTransparentStripDrawable()
            elevation = dpToPx(4).toFloat()
            layoutParams = FrameLayout.LayoutParams(
                dpToPx(VISUAL_STRIP_WIDTH_DP),
                dpToPx(VISUAL_STRIP_HEIGHT_DP),
                Gravity.END or Gravity.CENTER_VERTICAL
            ).apply {
                marginEnd = dpToPx(3)
                marginStart = dpToPx(3)
            }
        }
        stripContainer.addView(visualBar)

        // 2. Frosted circular 3-star button (expanded state)
        val circle = FrameLayout(this).apply {
            contentDescription = getString(R.string.floating_button_label)
            elevation = dpToPx(8).toFloat()
            clipToOutline = true
            outlineProvider = object : ViewOutlineProvider() {
                override fun getOutline(view: View, outline: Outline) {
                    outline.setOval(0, 0, view.width, view.height)
                }
            }
            background = createFrostedCircleBackground(FloatingButtonState.IDLE)
            visibility = View.GONE
        }

        val spark = ImageView(this).apply {
            setImageResource(R.drawable.ic_fix_ai_spark)
            contentDescription = null
            layoutParams = FrameLayout.LayoutParams(dpToPx(26), dpToPx(26), Gravity.CENTER)
        }

        val spinner = ProgressBar(this, null, android.R.attr.progressBarStyleSmall).apply {
            isIndeterminate = true
            visibility = View.GONE
            indeterminateTintList = android.content.res.ColorStateList.valueOf(Color.WHITE)
            layoutParams = FrameLayout.LayoutParams(dpToPx(24), dpToPx(24), Gravity.CENTER)
        }

        circle.addView(spark)
        circle.addView(spinner)

        root.addView(
            stripContainer,
            FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.MATCH_PARENT
            )
        )
        root.addView(
            circle,
            FrameLayout.LayoutParams(
                dpToPx(CIRCLE_BUTTON_SIZE_DP),
                dpToPx(CIRCLE_BUTTON_SIZE_DP),
                Gravity.CENTER
            )
        )

        var downRawX = 0f
        var downRawY = 0f
        var startParamX = 0
        var startParamY = 0
        var isDragging = false
        var expandedDuringThisGesture = false
        val touchSlop = dpToPx(7)
        val pullRevealThreshold = dpToPx(PULL_REVEAL_THRESHOLD_DP)

        root.setOnTouchListener { _, event ->
            val params = overlayParams ?: return@setOnTouchListener false
            when (event.actionMasked) {
                MotionEvent.ACTION_OUTSIDE -> {
                    if (isExpanded && buttonState == FloatingButtonState.IDLE && !isConfirmPopupAttached) {
                        collapseToEdge()
                    }
                    false
                }
                MotionEvent.ACTION_DOWN -> {
                    downRawX = event.rawX
                    downRawY = event.rawY
                    startParamX = params.x
                    startParamY = params.y
                    isDragging = false
                    expandedDuringThisGesture = false
                    if (!isExpanded) {
                        visualBar.animate().scaleX(1.25f).alpha(1f).setDuration(80L).start()
                    }
                    true
                }
                MotionEvent.ACTION_MOVE -> {
                    val dx = (event.rawX - downRawX).toInt()
                    val dy = (event.rawY - downRawY).toInt()

                    if (!isExpanded) {
                        val inwardDx = if (dockedOnRight) -dx else dx
                        val peekShift = (if (dockedOnRight) -1f else 1f) *
                            inwardDx.coerceIn(0, dpToPx(12)).toFloat()
                        visualBar.translationX = peekShift

                        if (inwardDx >= pullRevealThreshold) {
                            isDragging = true
                            expandedDuringThisGesture = true
                            visualBar.translationX = 0f
                            visualBar.scaleX = 1f
                            expandFromEdge(
                                fingerRawX = event.rawX.toInt(),
                                fingerRawY = event.rawY.toInt()
                            )
                            startParamX = params.x
                            startParamY = params.y
                            downRawX = event.rawX
                            downRawY = event.rawY
                        } else if (abs(dy) > touchSlop) {
                            isDragging = true
                            val (_, screenH) = getScreenSize()
                            val stripH = dpToPx(EDGE_STRIP_TOUCH_HEIGHT_DP)
                            val maxY = (screenH - stripH - dpToPx(8)).coerceAtLeast(dpToPx(40))
                            params.y = (startParamY + dy).coerceIn(dpToPx(40), maxY)
                            userCustomOffsetYFromIme = currentImeTop - params.y
                            if (isOverlayAttached) {
                                try {
                                    overlayWindowManager?.updateViewLayout(root, params)
                                } catch (_: Throwable) {
                                }
                            }
                        }
                    } else {
                        if (abs(dx) > touchSlop || abs(dy) > touchSlop) {
                            isDragging = true
                        }
                        if (isDragging) {
                            val (screenW, screenH) = getScreenSize()
                            val buttonSize = dpToPx(CIRCLE_BUTTON_SIZE_DP)
                            val maxX = (screenW - buttonSize - dpToPx(8)).coerceAtLeast(dpToPx(8))
                            val maxY = (screenH - buttonSize - dpToPx(8)).coerceAtLeast(dpToPx(40))
                            params.x = (startParamX + dx).coerceIn(dpToPx(8), maxX)
                            params.y = (startParamY + dy).coerceIn(dpToPx(40), maxY)
                            userCustomOffsetX = params.x
                            userCustomOffsetYFromIme = currentImeTop - params.y
                            if (isOverlayAttached) {
                                try {
                                    overlayWindowManager?.updateViewLayout(root, params)
                                } catch (_: Throwable) {
                                }
                            }
                        }
                    }
                    true
                }
                MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> {
                    visualBar.animate().scaleX(1f).translationX(0f).setDuration(100L).start()
                    if (!isExpanded) {
                        if (!isDragging && event.actionMasked == MotionEvent.ACTION_UP) {
                            expandFromEdge()
                        }
                    } else {
                        if (expandedDuringThisGesture) {
                            // Keep popped-out circle ready for tap after pull gesture finishes.
                            userCustomOffsetX = params.x
                        } else if (isDragging) {
                            val (screenW, _) = getScreenSize()
                            val buttonSize = dpToPx(CIRCLE_BUTTON_SIZE_DP)
                            val centerX = params.x + buttonSize / 2
                            val edgeSnapMargin = dpToPx(42)
                            if (centerX <= edgeSnapMargin || centerX >= screenW - edgeSnapMargin) {
                                dockedOnRight = centerX > screenW / 2
                                collapseToEdge()
                            }
                        } else if (event.actionMasked == MotionEvent.ACTION_UP) {
                            onFixButtonClicked()
                        }
                    }
                    true
                }
                else -> false
            }
        }

        overlayContainer = root
        edgeHandleContainer = stripContainer
        edgeVisualStrip = visualBar
        circleButtonView = circle
        iconView = spark
        progressBar = spinner
    }

    private fun expandFromEdge(fingerRawX: Int? = null, fingerRawY: Int? = null) {
        if (!isServiceBound) return
        val wm = overlayWindowManager ?: getSystemService(WindowManager::class.java).also {
            overlayWindowManager = it
        } ?: return
        val root = overlayContainer ?: return
        val params = overlayParams ?: return

        val (screenW, screenH) = getScreenSize()
        val buttonSize = dpToPx(CIRCLE_BUTTON_SIZE_DP)

        val defaultPopX = if (dockedOnRight) {
            screenW - buttonSize - dpToPx(18)
        } else {
            dpToPx(18)
        }
        val targetX = if (fingerRawX != null) {
            val rawTarget = fingerRawX - buttonSize / 2
            val minPopX = dpToPx(12)
            val maxPopX = (screenW - buttonSize - dpToPx(12)).coerceAtLeast(minPopX)
            val constrained = rawTarget.coerceIn(minPopX, maxPopX)
            // Ensure it steps cleanly inward away from the screen border.
            if (dockedOnRight) minOf(constrained, defaultPopX) else maxOf(constrained, defaultPopX)
        } else {
            defaultPopX
        }

        val currentCenterY = fingerRawY ?: (params.y + params.height / 2)
        val maxY = (screenH - buttonSize - dpToPx(12)).coerceAtLeast(dpToPx(40))
        val targetY = (currentCenterY - buttonSize / 2).coerceIn(dpToPx(40), maxY)

        isExpanded = true
        userCustomOffsetX = targetX
        userCustomOffsetYFromIme = currentImeTop - targetY

        params.width = buttonSize
        params.height = buttonSize
        params.x = targetX
        params.y = targetY
        params.flags = WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or
            WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN or
            WindowManager.LayoutParams.FLAG_WATCH_OUTSIDE_TOUCH

        edgeHandleContainer?.visibility = View.GONE
        circleButtonView?.apply {
            visibility = View.VISIBLE
            scaleX = 0.65f
            scaleY = 0.65f
            alpha = 0.6f
            animate()
                .scaleX(1f)
                .scaleY(1f)
                .alpha(1f)
                .setDuration(190L)
                .setInterpolator(OvershootInterpolator(1.35f))
                .start()
        }

        if (isOverlayAttached) {
            try {
                wm.updateViewLayout(root, params)
            } catch (t: Throwable) {
                Log.w(TAG, "Failed expanding overlay from edge", t)
            }
        }
    }

    private fun collapseToEdge() {
        val wm = overlayWindowManager ?: return
        val root = overlayContainer ?: return
        val params = overlayParams ?: return

        val (screenW, screenH) = getScreenSize()
        val stripW = dpToPx(EDGE_STRIP_TOUCH_WIDTH_DP)
        val stripH = dpToPx(EDGE_STRIP_TOUCH_HEIGHT_DP)

        val currentCenterY = params.y + params.height / 2
        val maxY = (screenH - stripH - dpToPx(12)).coerceAtLeast(dpToPx(40))
        val targetY = (currentCenterY - stripH / 2).coerceIn(dpToPx(40), maxY)

        isExpanded = false
        userCustomOffsetX = null
        userCustomOffsetYFromIme = currentImeTop - targetY

        updateStripGravity()
        circleButtonView?.visibility = View.GONE
        edgeHandleContainer?.visibility = View.VISIBLE

        params.width = stripW
        params.height = stripH
        params.x = if (dockedOnRight) screenW - stripW else 0
        params.y = targetY
        params.flags = WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or
            WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN

        if (isOverlayAttached) {
            try {
                wm.updateViewLayout(root, params)
            } catch (t: Throwable) {
                Log.w(TAG, "Failed collapsing overlay to edge", t)
            }
        }
    }

    private fun updateStripGravity() {
        val bar = edgeVisualStrip ?: return
        val lp = (bar.layoutParams as? FrameLayout.LayoutParams) ?: return
        val targetGravity = (if (dockedOnRight) Gravity.END else Gravity.START) or Gravity.CENTER_VERTICAL
        if (lp.gravity != targetGravity) {
            lp.gravity = targetGravity
            bar.layoutParams = lp
        }
    }

    private fun showOrUpdateOverlay(screenWidth: Int, screenHeight: Int, imeRect: Rect) {
        if (!isServiceBound) return
        val wm = overlayWindowManager ?: getSystemService(WindowManager::class.java).also {
            overlayWindowManager = it
        } ?: return

        ensureOverlayViewCreated()
        val root = overlayContainer ?: return

        val widthPx: Int
        val heightPx: Int
        val targetX: Int
        val flags: Int

        if (isExpanded) {
            val buttonSize = dpToPx(CIRCLE_BUTTON_SIZE_DP)
            widthPx = buttonSize
            heightPx = buttonSize
            val defaultPopX = if (dockedOnRight) {
                screenWidth - buttonSize - dpToPx(18)
            } else {
                dpToPx(18)
            }
            val maxX = (screenWidth - buttonSize - dpToPx(8)).coerceAtLeast(dpToPx(8))
            targetX = (userCustomOffsetX ?: defaultPopX).coerceIn(dpToPx(8), maxX)
            flags = WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or
                WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN or
                WindowManager.LayoutParams.FLAG_WATCH_OUTSIDE_TOUCH
            edgeHandleContainer?.visibility = View.GONE
            circleButtonView?.visibility = View.VISIBLE
        } else {
            widthPx = dpToPx(EDGE_STRIP_TOUCH_WIDTH_DP)
            heightPx = dpToPx(EDGE_STRIP_TOUCH_HEIGHT_DP)
            targetX = if (dockedOnRight) screenWidth - widthPx else 0
            flags = WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or
                WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN
            updateStripGravity()
            circleButtonView?.visibility = View.GONE
            edgeHandleContainer?.visibility = View.VISIBLE
        }

        val defaultYFromIme = heightPx + dpToPx(14)
        val offsetAboveIme = userCustomOffsetYFromIme ?: defaultYFromIme
        val maxY = (screenHeight - heightPx - dpToPx(12)).coerceAtLeast(dpToPx(40))
        val targetY = (imeRect.top - offsetAboveIme).coerceIn(dpToPx(40), maxY)

        val params = overlayParams ?: WindowManager.LayoutParams(
            widthPx,
            heightPx,
            WindowManager.LayoutParams.TYPE_ACCESSIBILITY_OVERLAY,
            flags,
            PixelFormat.TRANSLUCENT
        ).apply {
            gravity = Gravity.TOP or Gravity.START
        }

        params.width = widthPx
        params.height = heightPx
        params.x = targetX
        params.y = targetY
        params.flags = flags
        overlayParams = params

        if (!isOverlayAttached) {
            try {
                wm.addView(root, params)
                isOverlayAttached = true
            } catch (t: Throwable) {
                isOverlayAttached = false
                Log.e(TAG, "Failed to add accessibility overlay", t)
            }
        } else {
            try {
                wm.updateViewLayout(root, params)
            } catch (t: Throwable) {
                Log.w(TAG, "Failed to update accessibility overlay layout", t)
            }
        }
    }

    private fun removeOverlay() {
        val root = overlayContainer
        val wm = overlayWindowManager
        if (root != null && isOverlayAttached && wm != null) {
            try {
                wm.removeViewImmediate(root)
            } catch (_: Throwable) {
                try {
                    wm.removeView(root)
                } catch (_: Throwable) {
                }
            }
        }
        isOverlayAttached = false
        isExpanded = false
        userCustomOffsetX = null
        setButtonState(FloatingButtonState.IDLE)
    }

    private fun setButtonState(state: FloatingButtonState) {
        buttonState = state
        val circle = circleButtonView ?: return
        val icon = iconView ?: return
        val spinner = progressBar ?: return

        try {
            circle.background = createFrostedCircleBackground(state)
            when (state) {
                FloatingButtonState.IDLE -> {
                    icon.setImageResource(R.drawable.ic_fix_ai_spark)
                    icon.visibility = View.VISIBLE
                    spinner.visibility = View.GONE
                }
                FloatingButtonState.LOADING -> {
                    icon.visibility = View.GONE
                    spinner.visibility = View.VISIBLE
                }
                FloatingButtonState.SUCCESS -> {
                    icon.setImageResource(R.drawable.ic_check_white)
                    icon.visibility = View.VISIBLE
                    spinner.visibility = View.GONE
                }
                FloatingButtonState.ERROR -> {
                    icon.setImageResource(R.drawable.ic_fix_ai_spark)
                    icon.visibility = View.VISIBLE
                    spinner.visibility = View.GONE
                }
            }
        } catch (t: Throwable) {
            Log.w(TAG, "Error updating button state", t)
        }
    }

    private fun onFixButtonClicked() {
        try {
            if (buttonState == FloatingButtonState.LOADING || isConfirmPopupAttached) return

            val apiKey = try {
                keyStore.getApiKey()
            } catch (t: Throwable) {
                Log.e(TAG, "Failed to read API key", t)
                null
            }

            if (apiKey.isNullOrBlank()) {
                Toast.makeText(this, R.string.overlay_missing_key_error, Toast.LENGTH_LONG).show()
                try {
                    val intent = Intent(this, MainActivity::class.java).apply {
                        putExtra(MainActivity.EXTRA_OPEN_SETTINGS, true)
                        addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TOP)
                    }
                    startActivity(intent)
                } catch (t: Throwable) {
                    Log.w(TAG, "Could not launch MainActivity from overlay", t)
                }
                return
            }

            val targetNode = findActiveEditableNode()
            if (targetNode == null) {
                Toast.makeText(this, R.string.floating_no_input_field, Toast.LENGTH_SHORT).show()
                flashErrorState()
                return
            }

            val isPasswordField = try {
                targetNode.isPassword
            } catch (_: Throwable) {
                false
            }
            if (isPasswordField) {
                Toast.makeText(this, R.string.floating_password_blocked, Toast.LENGTH_SHORT).show()
                return
            }

            val originalText = extractFieldText(targetNode)
            if (originalText.isBlank()) {
                Toast.makeText(this, R.string.floating_empty_input_field, Toast.LENGTH_SHORT).show()
                return
            }

            fixJob?.cancel()
            fixJob = serviceScope.launch {
                setButtonState(FloatingButtonState.LOADING)
                try {
                    var settings = repository.settingsFlow.first()
                    var models = repository.availableModelsFlow.first()
                    if (models.isEmpty()) {
                        val verification = fixer.verifyAndFetchModels(apiKey)
                        if (verification is KeyVerificationResult.Valid && verification.models.isNotEmpty()) {
                            repository.saveAvailableModels(verification.models)
                            models = verification.models
                            settings = repository.settingsFlow.first()
                        }
                    }

                    var correctedText = ""
                    fixer.fixTextStream(originalText, apiKey, settings, models).collect { event ->
                        if (event is StreamEvent.Completed) {
                            correctedText = event.finalText
                        }
                    }

                    if (correctedText.isBlank()) {
                        throw IllegalStateException("Модель вернула пустой ответ.")
                    }

                    if (settings.confirmBeforeReplace) {
                        setButtonState(FloatingButtonState.IDLE)
                        showConfirmationPopup(
                            targetNode = targetNode,
                            originalText = originalText,
                            correctedText = correctedText,
                            mode = settings.mode
                        )
                    } else {
                        commitTextReplacement(
                            targetNode = targetNode,
                            originalText = originalText,
                            correctedText = correctedText,
                            mode = settings.mode
                        )
                    }
                } catch (e: TimeoutCancellationException) {
                    Log.e(TAG, "Gemini fix timed out", e)
                    Toast.makeText(
                        this@FixAiAccessibilityService,
                        R.string.overlay_timeout_error,
                        Toast.LENGTH_LONG
                    ).show()
                    flashErrorState()
                } catch (e: CancellationException) {
                    throw e
                } catch (t: Throwable) {
                    Log.e(TAG, "Gemini fix failed", t)
                    Toast.makeText(
                        this@FixAiAccessibilityService,
                        t.localizedMessage ?: getString(R.string.overlay_generic_error),
                        Toast.LENGTH_LONG
                    ).show()
                    flashErrorState()
                }
            }
        } catch (t: Throwable) {
            Log.e(TAG, "Error handling Fix AI tap", t)
            flashErrorState()
        }
    }

    private fun commitTextReplacement(
        targetNode: AccessibilityNodeInfo,
        originalText: String,
        correctedText: String,
        mode: FixMode
    ) {
        serviceScope.launch {
            val applied = applyTextToInputField(targetNode, originalText, correctedText)
            if (applied) {
                try {
                    repository.addHistoryItem(
                        original = originalText,
                        corrected = correctedText,
                        mode = mode
                    )
                } catch (t: Throwable) {
                    Log.w(TAG, "Could not persist history item", t)
                }
                setButtonState(FloatingButtonState.SUCCESS)
                delay(1100L)
                setButtonState(FloatingButtonState.IDLE)
                if (isOverlayAttached && isExpanded) {
                    collapseToEdge()
                }
            } else {
                copyToClipboard(correctedText)
                Toast.makeText(
                    this@FixAiAccessibilityService,
                    R.string.floating_copied_fallback,
                    Toast.LENGTH_LONG
                ).show()
                flashErrorState()
            }
        }
    }

    private fun showConfirmationPopup(
        targetNode: AccessibilityNodeInfo,
        originalText: String,
        correctedText: String,
        mode: FixMode
    ) {
        if (!isServiceBound) return
        val wm = overlayWindowManager ?: getSystemService(WindowManager::class.java).also {
            overlayWindowManager = it
        } ?: return

        removeConfirmationPopup()

        try {
            val (_, screenHeight) = getScreenSize()
            val maxTextBlockHeight = (screenHeight * 0.22f).toInt().coerceIn(dpToPx(96), dpToPx(220))

            val backdrop = FrameLayout(this).apply {
                setBackgroundColor(Color.argb(145, 6, 10, 18))
                setPadding(dpToPx(20), dpToPx(36), dpToPx(20), dpToPx(36))
                setOnClickListener {
                    removeConfirmationPopup()
                    if (isOverlayAttached && isExpanded) collapseToEdge()
                }
            }

            val card = LinearLayout(this).apply {
                orientation = LinearLayout.VERTICAL
                setPadding(dpToPx(18), dpToPx(18), dpToPx(18), dpToPx(16))
                elevation = dpToPx(14).toFloat()
                background = GradientDrawable().apply {
                    shape = GradientDrawable.RECTANGLE
                    cornerRadius = dpToPx(24).toFloat()
                    setColor(Color.parseColor("#EB151C2B"))
                    setStroke(dpToPx(1), Color.argb(80, 255, 255, 255))
                }
                isClickable = true
                isFocusable = false
                setOnClickListener { /* absorb backdrop taps */ }
            }

            // Header row
            val headerRow = LinearLayout(this).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.CENTER_VERTICAL
                layoutParams = LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT,
                    ViewGroup.LayoutParams.WRAP_CONTENT
                ).apply {
                    bottomMargin = dpToPx(14)
                }
            }

            val badge = FrameLayout(this).apply {
                layoutParams = LinearLayout.LayoutParams(dpToPx(36), dpToPx(36)).apply {
                    marginEnd = dpToPx(10)
                }
                background = createFrostedCircleBackground(FloatingButtonState.IDLE)
                addView(
                    ImageView(this@FixAiAccessibilityService).apply {
                        setImageResource(R.drawable.ic_fix_ai_spark)
                        contentDescription = null
                        layoutParams = FrameLayout.LayoutParams(dpToPx(18), dpToPx(18), Gravity.CENTER)
                    }
                )
            }

            val titleView = TextView(this).apply {
                text = getString(R.string.confirm_popup_title)
                setTextColor(Color.WHITE)
                setTextSize(TypedValue.COMPLEX_UNIT_SP, 17f)
                typeface = Typeface.create("sans-serif-medium", Typeface.BOLD)
                maxLines = 1
                ellipsize = TextUtils.TruncateAt.END
                layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
            }

            val closeButton = TextView(this).apply {
                text = "✕"
                setTextColor(Color.parseColor("#CBD5E1"))
                setTextSize(TypedValue.COMPLEX_UNIT_SP, 18f)
                gravity = Gravity.CENTER
                contentDescription = getString(R.string.confirm_popup_close_cd)
                layoutParams = LinearLayout.LayoutParams(dpToPx(48), dpToPx(48))
                setOnClickListener {
                    removeConfirmationPopup()
                    if (isOverlayAttached && isExpanded) collapseToEdge()
                }
            }

            headerRow.addView(badge)
            headerRow.addView(titleView)
            headerRow.addView(closeButton)
            card.addView(headerRow)

            // Original text section
            card.addView(
                createSectionLabel(
                    text = getString(R.string.confirm_popup_original_label),
                    color = Color.parseColor("#94A3B8")
                )
            )
            card.addView(
                createScrollableTextBox(
                    content = originalText,
                    textColor = Color.parseColor("#CBD5E1"),
                    fillColor = Color.parseColor("#1D2638"),
                    strokeColor = Color.argb(40, 255, 255, 255),
                    maxHeightPx = maxTextBlockHeight,
                    bottomMarginPx = dpToPx(12)
                )
            )

            // Corrected text section
            card.addView(
                createSectionLabel(
                    text = getString(R.string.confirm_popup_corrected_label),
                    color = Color.parseColor("#8AB4FF")
                )
            )
            card.addView(
                createScrollableTextBox(
                    content = correctedText,
                    textColor = Color.WHITE,
                    fillColor = Color.parseColor("#182A4E"),
                    strokeColor = Color.argb(140, 96, 165, 250),
                    maxHeightPx = maxTextBlockHeight,
                    bottomMarginPx = dpToPx(16)
                )
            )

            // Actions row
            val actionsRow = LinearLayout(this).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.CENTER_VERTICAL
                layoutParams = LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT,
                    ViewGroup.LayoutParams.WRAP_CONTENT
                )
            }

            val cancelButton = TextView(this).apply {
                text = getString(R.string.confirm_popup_cancel)
                setTextColor(Color.parseColor("#E2E8F0"))
                setTextSize(TypedValue.COMPLEX_UNIT_SP, 14f)
                typeface = Typeface.create("sans-serif-medium", Typeface.BOLD)
                gravity = Gravity.CENTER
                maxLines = 1
                ellipsize = TextUtils.TruncateAt.END
                minimumHeight = dpToPx(48)
                setPadding(dpToPx(14), dpToPx(12), dpToPx(14), dpToPx(12))
                background = GradientDrawable().apply {
                    shape = GradientDrawable.RECTANGLE
                    cornerRadius = dpToPx(24).toFloat()
                    setColor(Color.parseColor("#242E42"))
                    setStroke(dpToPx(1), Color.argb(60, 255, 255, 255))
                }
                layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 0.9f).apply {
                    marginEnd = dpToPx(10)
                }
                setOnClickListener {
                    removeConfirmationPopup()
                    if (isOverlayAttached && isExpanded) collapseToEdge()
                }
            }

            val confirmButton = TextView(this).apply {
                text = getString(R.string.confirm_popup_apply)
                setTextColor(Color.WHITE)
                setTextSize(TypedValue.COMPLEX_UNIT_SP, 14f)
                typeface = Typeface.create("sans-serif-medium", Typeface.BOLD)
                gravity = Gravity.CENTER
                maxLines = 1
                ellipsize = TextUtils.TruncateAt.END
                minimumHeight = dpToPx(48)
                setPadding(dpToPx(14), dpToPx(12), dpToPx(14), dpToPx(12))
                background = GradientDrawable().apply {
                    shape = GradientDrawable.RECTANGLE
                    cornerRadius = dpToPx(24).toFloat()
                    setColor(Color.parseColor("#2B59FF"))
                }
                layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1.35f)
                setOnClickListener {
                    removeConfirmationPopup()
                    commitTextReplacement(
                        targetNode = targetNode,
                        originalText = originalText,
                        correctedText = correctedText,
                        mode = mode
                    )
                }
            }

            actionsRow.addView(cancelButton)
            actionsRow.addView(confirmButton)
            card.addView(actionsRow)

            val cardParams = FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT,
                Gravity.CENTER
            )
            backdrop.addView(card, cardParams)

            val popupParams = WindowManager.LayoutParams(
                WindowManager.LayoutParams.MATCH_PARENT,
                WindowManager.LayoutParams.MATCH_PARENT,
                WindowManager.LayoutParams.TYPE_ACCESSIBILITY_OVERLAY,
                WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or
                    WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN,
                PixelFormat.TRANSLUCENT
            ).apply {
                gravity = Gravity.CENTER
            }

            wm.addView(backdrop, popupParams)
            confirmPopupRoot = backdrop
            isConfirmPopupAttached = true
        } catch (t: Throwable) {
            Log.e(TAG, "Failed to display confirmation popup", t)
            confirmPopupRoot = null
            isConfirmPopupAttached = false
        }
    }

    private fun createSectionLabel(text: String, color: Int): TextView =
        TextView(this).apply {
            this.text = text
            setTextColor(color)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 12f)
            typeface = Typeface.create("sans-serif-medium", Typeface.BOLD)
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT
            ).apply {
                bottomMargin = dpToPx(6)
            }
        }

    private fun createScrollableTextBox(
        content: String,
        textColor: Int,
        fillColor: Int,
        strokeColor: Int,
        maxHeightPx: Int,
        bottomMarginPx: Int
    ): ScrollView {
        val textView = TextView(this).apply {
            text = content
            setTextColor(textColor)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 14f)
            setLineSpacing(0f, 1.3f)
        }
        return object : ScrollView(this) {
            override fun onMeasure(widthMeasureSpec: Int, heightMeasureSpec: Int) {
                val cappedSpec = MeasureSpec.makeMeasureSpec(maxHeightPx, MeasureSpec.AT_MOST)
                super.onMeasure(widthMeasureSpec, cappedSpec)
            }
        }.apply {
            isVerticalScrollBarEnabled = true
            setPadding(dpToPx(12), dpToPx(10), dpToPx(12), dpToPx(10))
            background = GradientDrawable().apply {
                shape = GradientDrawable.RECTANGLE
                cornerRadius = dpToPx(14).toFloat()
                setColor(fillColor)
                setStroke(dpToPx(1), strokeColor)
            }
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT
            ).apply {
                bottomMargin = bottomMarginPx
            }
            addView(textView)
        }
    }

    private fun removeConfirmationPopup() {
        val popup = confirmPopupRoot
        val wm = overlayWindowManager
        if (popup != null && isConfirmPopupAttached && wm != null) {
            try {
                wm.removeViewImmediate(popup)
            } catch (_: Throwable) {
                try {
                    wm.removeView(popup)
                } catch (_: Throwable) {
                }
            }
        }
        confirmPopupRoot = null
        isConfirmPopupAttached = false
    }

    private fun flashErrorState() {
        serviceScope.launch {
            setButtonState(FloatingButtonState.ERROR)
            delay(1300L)
            setButtonState(FloatingButtonState.IDLE)
        }
    }

    private fun findActiveEditableNode(): AccessibilityNodeInfo? {
        try {
            findFocus(AccessibilityNodeInfo.FOCUS_INPUT)?.let { focused ->
                if (focused.isEditable) return focused
            }
        } catch (_: Throwable) {
        }

        try {
            rootInActiveWindow?.let { root ->
                findEditableRecursive(root, requireFocused = true, depth = 0)?.let { return it }
            }
        } catch (_: Throwable) {
        }

        try {
            for (window in windows.orEmpty()) {
                if (window.type == AccessibilityWindowInfo.TYPE_APPLICATION) {
                    window.root?.let { root ->
                        findEditableRecursive(root, requireFocused = true, depth = 0)?.let { return it }
                    }
                }
            }
        } catch (_: Throwable) {
        }

        try {
            rootInActiveWindow?.let { root ->
                findEditableRecursive(root, requireFocused = false, depth = 0)?.let { return it }
            }
        } catch (_: Throwable) {
        }

        return null
    }

    private fun findEditableRecursive(
        node: AccessibilityNodeInfo?,
        requireFocused: Boolean,
        depth: Int
    ): AccessibilityNodeInfo? {
        if (node == null || depth > MAX_NODE_TRAVERSAL_DEPTH) return null
        try {
            if (node.isEditable && node.isVisibleToUser && (!requireFocused || node.isFocused)) {
                return node
            }
            val count = node.childCount
            for (i in 0 until count) {
                val child = try {
                    node.getChild(i)
                } catch (_: Throwable) {
                    null
                }
                val found = findEditableRecursive(child, requireFocused, depth + 1)
                if (found != null) return found
            }
        } catch (_: Throwable) {
        }
        return null
    }

    private fun extractFieldText(node: AccessibilityNodeInfo): String {
        return try {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O && node.isShowingHintText) {
                ""
            } else {
                node.text?.toString().orEmpty()
            }
        } catch (_: Throwable) {
            ""
        }
    }

    private fun applyTextToInputField(
        initialNode: AccessibilityNodeInfo,
        originalText: String,
        correctedText: String
    ): Boolean {
        val node = findActiveEditableNode() ?: initialNode
        try {
            node.refresh()
        } catch (_: Throwable) {
        }

        return try {
            val setTextArgs = Bundle().apply {
                putCharSequence(
                    AccessibilityNodeInfo.ACTION_ARGUMENT_SET_TEXT_CHARSEQUENCE,
                    correctedText
                )
            }
            if (node.performAction(AccessibilityNodeInfo.ACTION_SET_TEXT, setTextArgs)) {
                val cursorArgs = Bundle().apply {
                    putInt(AccessibilityNodeInfo.ACTION_ARGUMENT_SELECTION_START_INT, correctedText.length)
                    putInt(AccessibilityNodeInfo.ACTION_ARGUMENT_SELECTION_END_INT, correctedText.length)
                }
                node.performAction(AccessibilityNodeInfo.ACTION_SET_SELECTION, cursorArgs)
                return true
            }

            // Fallback for custom editors/WebViews: select all and paste from clipboard.
            copyToClipboard(correctedText)
            val selectAllArgs = Bundle().apply {
                putInt(AccessibilityNodeInfo.ACTION_ARGUMENT_SELECTION_START_INT, 0)
                putInt(AccessibilityNodeInfo.ACTION_ARGUMENT_SELECTION_END_INT, originalText.length)
            }
            node.performAction(AccessibilityNodeInfo.ACTION_SET_SELECTION, selectAllArgs)
            node.performAction(AccessibilityNodeInfo.ACTION_PASTE)
        } catch (t: Throwable) {
            Log.w(TAG, "applyTextToInputField failed", t)
            false
        }
    }

    private fun copyToClipboard(text: String) {
        try {
            val clipboard = getSystemService(ClipboardManager::class.java)
            clipboard?.setPrimaryClip(ClipData.newPlainText(getString(R.string.app_name), text))
        } catch (t: Throwable) {
            Log.w(TAG, "copyToClipboard failed", t)
        }
    }

    private fun createSemiTransparentStripDrawable(): Drawable {
        val corner = dpToPx(8).toFloat()
        val frostedCore = GradientDrawable(
            GradientDrawable.Orientation.TOP_BOTTOM,
            intArrayOf(
                Color.argb(122, 30, 41, 59),
                Color.argb(98, 15, 23, 42)
            )
        ).apply {
            shape = GradientDrawable.RECTANGLE
            cornerRadius = corner
        }

        val glassSheen = GradientDrawable(
            GradientDrawable.Orientation.LEFT_RIGHT,
            intArrayOf(
                Color.argb(115, 255, 255, 255),
                Color.argb(46, 226, 232, 240)
            )
        ).apply {
            shape = GradientDrawable.RECTANGLE
            cornerRadius = corner
            setStroke(dpToPx(1), Color.argb(150, 255, 255, 255))
        }

        return LayerDrawable(arrayOf(frostedCore, glassSheen))
    }

    private fun createFrostedCircleBackground(state: FloatingButtonState): Drawable {
        val (topColor, bottomColor, strokeColor) = when (state) {
            FloatingButtonState.IDLE -> Triple(
                Color.parseColor("#B5243047"),
                Color.parseColor("#99111927"),
                Color.parseColor("#94FFFFFF")
            )
            FloatingButtonState.LOADING -> Triple(
                Color.parseColor("#C41D3B8A"),
                Color.parseColor("#A6152963"),
                Color.parseColor("#A693C5FD")
            )
            FloatingButtonState.SUCCESS -> Triple(
                Color.parseColor("#C40F8E52"),
                Color.parseColor("#A60A693B"),
                Color.parseColor("#A686EFAC")
            )
            FloatingButtonState.ERROR -> Triple(
                Color.parseColor("#C4B71C1C"),
                Color.parseColor("#A67F1313"),
                Color.parseColor("#A6FCA5A5")
            )
        }

        val frostedBase = GradientDrawable(
            GradientDrawable.Orientation.TL_BR,
            intArrayOf(topColor, bottomColor)
        ).apply {
            shape = GradientDrawable.OVAL
        }

        val specularSheen = GradientDrawable(
            GradientDrawable.Orientation.TOP_BOTTOM,
            intArrayOf(
                Color.argb(74, 255, 255, 255),
                Color.argb(12, 255, 255, 255),
                Color.argb(30, 255, 255, 255)
            )
        ).apply {
            shape = GradientDrawable.OVAL
            setStroke(dpToPx(1), strokeColor)
        }

        return LayerDrawable(arrayOf(frostedBase, specularSheen))
    }

    private fun getScreenSize(): Pair<Int, Int> {
        try {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
                val displayManager = getSystemService(DisplayManager::class.java)
                val defaultDisplay = displayManager?.getDisplay(Display.DEFAULT_DISPLAY)
                if (defaultDisplay != null) {
                    val displayWindowManager = createDisplayContext(defaultDisplay)
                        .getSystemService(WindowManager::class.java)
                    val bounds = displayWindowManager?.currentWindowMetrics?.bounds
                    if (bounds != null && bounds.width() > 0 && bounds.height() > 0) {
                        return bounds.width() to bounds.height()
                    }
                }
            }
        } catch (t: Throwable) {
            Log.w(TAG, "Display WindowMetrics unavailable, falling back to displayMetrics", t)
        }
        val metrics = resources.displayMetrics
        return metrics.widthPixels.coerceAtLeast(1) to metrics.heightPixels.coerceAtLeast(1)
    }

    private fun dpToPx(dp: Int): Int =
        TypedValue.applyDimension(
            TypedValue.COMPLEX_UNIT_DIP,
            dp.toFloat(),
            resources.displayMetrics
        ).toInt()

    companion object {
        fun isServiceEnabled(context: Context): Boolean {
            val am = context.getSystemService(AccessibilityManager::class.java)
            val enabledList = try {
                am?.getEnabledAccessibilityServiceList(
                    AccessibilityServiceInfo.FEEDBACK_ALL_MASK
                ).orEmpty()
            } catch (_: Throwable) {
                emptyList()
            }
            val expectedClass = FixAiAccessibilityService::class.java.name
            val expectedPackage = context.packageName

            if (enabledList.any {
                    val info = it.resolveInfo?.serviceInfo
                    info != null && info.packageName == expectedPackage && info.name == expectedClass
                }
            ) {
                return true
            }

            val enabledSetting = try {
                Settings.Secure.getString(
                    context.contentResolver,
                    Settings.Secure.ENABLED_ACCESSIBILITY_SERVICES
                ).orEmpty()
            } catch (_: Throwable) {
                ""
            }
            return enabledSetting.contains("$expectedPackage/$expectedClass") ||
                enabledSetting.contains("$expectedPackage/.service.FixAiAccessibilityService")
        }

        fun isXiaomiOrHyperOsDevice(): Boolean {
            val manufacturer = Build.MANUFACTURER.orEmpty().lowercase()
            val brand = Build.BRAND.orEmpty().lowercase()
            return manufacturer.contains("xiaomi") ||
                manufacturer.contains("redmi") ||
                manufacturer.contains("poco") ||
                brand.contains("xiaomi") ||
                brand.contains("redmi") ||
                brand.contains("poco")
        }

        fun openAccessibilitySettings(context: Context) {
            try {
                val intent = Intent(Settings.ACTION_ACCESSIBILITY_SETTINGS).apply {
                    addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                }
                context.startActivity(intent)
            } catch (t: Throwable) {
                Log.w(TAG, "Could not open accessibility settings", t)
            }
        }

        fun openAutostartSettings(context: Context) {
            val candidates = listOf(
                Intent().setComponent(
                    ComponentName(
                        "com.miui.securitycenter",
                        "com.miui.permcenter.autostart.AutoStartManagementActivity"
                    )
                ),
                Intent("miui.intent.action.OP_AUTO_START").addCategory(Intent.CATEGORY_DEFAULT)
            )
            for (intent in candidates) {
                try {
                    intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                    context.startActivity(intent)
                    return
                } catch (_: Throwable) {
                }
            }
            openAppDetailsSettings(context)
        }

        fun openBatterySettings(context: Context) {
            val candidates = listOf(
                Intent().apply {
                    component = ComponentName(
                        "com.miui.powerkeeper",
                        "com.miui.powerkeeper.ui.HiddenAppsConfigActivity"
                    )
                    putExtra("package_name", context.packageName)
                    putExtra("package_label", context.getString(R.string.app_name))
                },
                Intent(Settings.ACTION_IGNORE_BATTERY_OPTIMIZATION_SETTINGS),
                Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS).apply {
                    data = Uri.fromParts("package", context.packageName, null)
                }
            )
            for (intent in candidates) {
                try {
                    intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                    context.startActivity(intent)
                    return
                } catch (_: Throwable) {
                }
            }
            openAppDetailsSettings(context)
        }

        fun openAppDetailsSettings(context: Context) {
            try {
                val intent = Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS).apply {
                    data = Uri.fromParts("package", context.packageName, null)
                    addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                }
                context.startActivity(intent)
            } catch (t: Throwable) {
                Log.w(TAG, "Could not open app details settings", t)
            }
        }
    }
}
