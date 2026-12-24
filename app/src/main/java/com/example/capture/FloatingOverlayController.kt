package com.example.capture

import android.annotation.SuppressLint
import android.content.Context
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.Path
import android.graphics.PixelFormat
import android.graphics.RectF
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.os.Build
import android.util.DisplayMetrics
import android.util.TypedValue
import android.view.Gravity
import android.view.MotionEvent
import android.view.View
import android.view.ViewConfiguration
import android.view.WindowManager
import android.widget.Button
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import com.example.automation.AutoClickLoopCoordinator
import com.example.storage.MicroTaskAction
import com.example.storage.MicroTaskStep
import com.example.storage.PrTaskFilterMode
import com.example.storage.RecognitionSettings
import com.example.storage.RobotMode
import com.example.storage.ScrollDirection
import com.example.storage.TargetIntervalConfig
import com.example.storage.TargetPoint
import java.util.Locale
import kotlin.math.abs
import kotlin.math.roundToInt

/**
 * Panneau flottant épuré avec barre de contrôle verticale et panneau de réglage latéral :
 * - Capsule verticale (~66 dp de large) avec poignée de déplacement, compteur, bouton réglages et actions vectorielles.
 * - Deux modes uniquement :
 *   1) Tâches API : exécution automatique PR.social en arrière-plan via API officielle.
 *   2) Vidéo : boucle 1 à 8 cibles, lot Cible 1, détection orange / places prises, délais et onglets.
 */
class FloatingOverlayController(
    private val context: Context,
    private val onStartClicked: () -> Unit,
    private val onConfirmStartClicked: () -> Unit,
    private val onCancelPromptClicked: () -> Unit,
    private val onStopClicked: () -> Unit,
    private val onRobotModeChanged: (RobotMode) -> Unit,
    private val onSmartAutoCadenceChanged: (Int) -> Unit,
    private val onSmartAutoSubscriptionOnlyChanged: (Boolean) -> Unit,
    private val onPrSocialTaskFilterModeChanged: (PrTaskFilterMode) -> Unit = {},
    private val onPrSocialDailyCapChanged: (Int) -> Unit,
    private val onOpenPrApiConfigClicked: () -> Unit,
    private val onPaceChanged: (Int) -> Unit,
    private val onTargetCountChanged: (Int) -> Unit,
    private val onOrangeTriggerChanged: (Boolean) -> Unit,
    private val onFullSpotsTriggerChanged: (Boolean) -> Unit,
    private val onBatchCountChanged: (Int) -> Unit,
    private val onForwardIntervalDelayChanged: (Int, Int) -> Unit,
    private val onForwardIntervalRecentsChanged: (Int, Boolean) -> Unit,
    private val onReturnIntervalDelayChanged: (Int) -> Unit,
    private val onReturnIntervalRecentsChanged: (Boolean) -> Unit,
    private val onSwipeEnabledChanged: (Boolean) -> Unit,
    private val onSwipeDirectionChanged: (ScrollDirection) -> Unit,
    private val onSwipeDistanceChanged: (Int) -> Unit,
    private val onOpenRecentsPreviewClicked: () -> Unit,
    private val onResetCounterClicked: () -> Unit,
    private val onCloseClicked: () -> Unit,
    private val onTargetMoved: (Int, Int, Int) -> Unit
) {
    private val windowManager = context.getSystemService(Context.WINDOW_SERVICE) as WindowManager

    private var controlRootView: LinearLayout? = null
    private var controlParams: WindowManager.LayoutParams? = null
    private var expandedPanel: LinearLayout? = null
    private var collapsedBubble: LinearLayout? = null
    private var speedPopoverCard: LinearLayout? = null

    private var statusDotView: View? = null
    private var counterValueView: TextView? = null
    private var counterSubView: TextView? = null
    private var startIconButton: CircleActionIconView? = null
    private var pauseIconButton: CircleActionIconView? = null
    private var bubbleDotView: View? = null
    private var bubbleCountView: TextView? = null

    private var modeSmartTabBtn: Button? = null
    private var modeVideoTabBtn: Button? = null
    private var popoverStatusBadge: TextView? = null
    private var smartAutoSection: LinearLayout? = null
    private var videoLoopSection: LinearLayout? = null
    private var scrollSettingsBox: LinearLayout? = null

    private var smartAutoStatusText: TextView? = null
    private var smartAutoLimitsText: TextView? = null
    private var smartAutoDescText: TextView? = null
    private var smartAutoCadenceText: TextView? = null
    private var smartAutoDailyCapText: TextView? = null
    private var smartAutoSubToggleBtn: Button? = null
    private var smartAutoPrApiConfigBtn: Button? = null

    private var popoverCardWidthPx: Int = 0
    private var pillAnchorXBeforePopover: Int? = null

    private val countSelectorBtns = arrayOfNulls<Button>(RecognitionSettings.MAX_TARGETS)
    private var modeDescText: TextView? = null
    private var multiTargetSettingsContainer: LinearLayout? = null
    private var batchValueText: TextView? = null
    private var orangeToggleBtn: Button? = null
    private var fullSpotsToggleBtn: Button? = null

    private val forwardIntervalRows = arrayOfNulls<IntervalRowViews>(RecognitionSettings.MAX_TARGETS - 1)
    private var returnIntervalViews: IntervalRowViews? = null

    private var swipeToggleBtn: Button? = null
    private var swipeControlsSubBox: LinearLayout? = null
    private var swipeDirUpBtn: Button? = null
    private var swipeDirLeftBtn: Button? = null
    private var swipeDirRightBtn: Button? = null
    private var swipeDistValueText: TextView? = null

    private var popoverRateText: TextView? = null
    private var popoverIntervalText: TextView? = null

    private val targetViews = arrayOfNulls<TargetReticleView>(RecognitionSettings.MAX_TARGETS)
    private val targetParams = arrayOfNulls<WindowManager.LayoutParams>(RecognitionSettings.MAX_TARGETS)

    private var targetLocked = false
    private var isCollapsed = false
    private var isSpeedPopoverOpen = false
    private var isAwaitingConfirmation = false

    private var currentRobotMode = RobotMode.SMART_AUTO
    private var currentIsRunning = false
    private var currentSmartCadenceSeconds = 0
    private var currentSmartSubscriptionOnly = false
    private var currentPrTaskFilterMode = PrTaskFilterMode.ALL
    private var currentPrSocialDailyCount = 0
    private var currentPrSocialDailyCap = 100
    private var currentPrSocialApiConfigured = false
    private var currentSmartStatusText = "Prêt au démarrage"
    private var currentPrSocialLimitsSummary = ""
    private var currentSmartErrorText: String? = null
    private var currentDailyRate = 7500
    private var currentTargetCount = 2
    private var currentOrangeTriggerEnabled = true
    private var currentFullSpotsTriggerEnabled = true
    private var currentBatchTarget = 100
    private var currentForwardIntervals = RecognitionSettings.defaultForwardIntervals()
    private var currentReturnInterval = TargetIntervalConfig(delaySeconds = 8, openRecents = false)
    private var currentSwipeEnabled = true
    private var currentSwipeDirection = ScrollDirection.UP
    private var currentSwipeDistancePercent = 55

    val isShowing: Boolean
        get() = controlRootView != null

    private data class IntervalRowViews(
        val row: LinearLayout,
        val titleText: TextView,
        val delayValueText: TextView,
        val recentsBtn: Button
    )

    @SuppressLint("ClickableViewAccessibility")
    fun show(
        initialPositions: List<TargetPoint>,
        targetCount: Int
    ) {
        currentTargetCount = targetCount.coerceIn(1, RecognitionSettings.MAX_TARGETS)
        if (controlRootView != null) {
            if (isCollapsed) setCollapsed(false)
            updateVisibleTargets()
            return
        }

        for (i in 0 until RecognitionSettings.MAX_TARGETS) {
            val pt = initialPositions.getOrNull(i) ?: TargetPoint()
            showTargetReticle(i, pt.x, pt.y)
        }
        updateVisibleTargets()

        val params = WindowManager.LayoutParams(
            WindowManager.LayoutParams.WRAP_CONTENT,
            WindowManager.LayoutParams.WRAP_CONTENT,
            WindowManager.LayoutParams.TYPE_ACCESSIBILITY_OVERLAY,
            WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or
                WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN,
            PixelFormat.TRANSLUCENT
        ).apply {
            gravity = Gravity.TOP or Gravity.START
            x = dp(10)
            y = dp(140)
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
                layoutInDisplayCutoutMode =
                    WindowManager.LayoutParams.LAYOUT_IN_DISPLAY_CUTOUT_MODE_SHORT_EDGES
            }
        }

        val root = buildVerticalPillWithPopover(params)
        controlParams = params
        controlRootView = root
        windowManager.addView(root, params)
    }

    fun updateLoopState(
        status: LiveCaptureStatus,
        awaitingPositionConfirmation: Boolean,
        accessibilityEnabled: Boolean,
        robotMode: RobotMode,
        smartAutoCadenceSeconds: Int,
        smartAutoSubscriptionOnly: Boolean,
        prSocialApiConfigured: Boolean,
        statusMessage: String,
        lastError: String?,
        targetCount: Int,
        orangeTriggerEnabled: Boolean,
        fullSpotsTriggerEnabled: Boolean,
        target1BatchCount: Int,
        forwardIntervals: List<TargetIntervalConfig>,
        returnInterval: TargetIntervalConfig,
        swipeEnabled: Boolean,
        swipeDirection: ScrollDirection,
        swipeDistancePercent: Int,
        batchProgress: Int,
        waitRemainingSeconds: Int,
        waitPhase: AutoClickLoopCoordinator.WaitPhase,
        activeTargetNumber: Int,
        nextTargetNumber: Int,
        intervalRecentsActive: Boolean,
        dailyCount: Int,
        dailyLimit: Int,
        prSocialDailyCount: Int = 0,
        prSocialDailyCap: Int = 100,
        prSocialLimitsSummary: String = "",
        prSocialTaskFilterMode: PrTaskFilterMode = PrTaskFilterMode.ALL
    ) {
        val dot = statusDotView ?: return
        val countTxt = counterValueView ?: return
        val subTxt = counterSubView ?: return
        val startBtn = startIconButton ?: return
        val pauseBtn = pauseIconButton ?: return

        val isRunning = status == LiveCaptureStatus.RUNNING
        isAwaitingConfirmation = awaitingPositionConfirmation
        currentIsRunning = isRunning
        currentRobotMode = robotMode
        currentSmartCadenceSeconds = smartAutoCadenceSeconds.coerceIn(0, 15)
        currentSmartSubscriptionOnly = smartAutoSubscriptionOnly
        currentPrTaskFilterMode = prSocialTaskFilterMode
        currentPrSocialDailyCount = prSocialDailyCount.coerceAtLeast(0)
        currentPrSocialDailyCap = prSocialDailyCap.coerceIn(0, 2000)
        currentPrSocialApiConfigured = prSocialApiConfigured
        currentSmartStatusText = statusMessage.ifBlank { "Prêt au démarrage" }
        currentPrSocialLimitsSummary = prSocialLimitsSummary.trim()
        currentSmartErrorText = lastError?.takeIf { it.isNotBlank() }
        currentDailyRate = dailyLimit.coerceIn(500, 10_000)
        currentTargetCount = targetCount.coerceIn(1, RecognitionSettings.MAX_TARGETS)
        currentOrangeTriggerEnabled = orangeTriggerEnabled
        currentFullSpotsTriggerEnabled = fullSpotsTriggerEnabled
        currentBatchTarget = target1BatchCount.coerceIn(1, 500)
        if (forwardIntervals.size == RecognitionSettings.MAX_TARGETS - 1) {
            currentForwardIntervals = forwardIntervals
        }
        currentReturnInterval = returnInterval
        currentSwipeEnabled = swipeEnabled
        currentSwipeDirection = swipeDirection
        currentSwipeDistancePercent = swipeDistancePercent.coerceIn(25, 80)
        setTargetsLocked(isRunning)

        if (awaitingPositionConfirmation) {
            if (isCollapsed) setCollapsed(false)
            if (isSpeedPopoverOpen) setSpeedPopoverVisible(false)
        }

        val isSmartAuto = currentRobotMode == RobotMode.SMART_AUTO
        val multiTargets = currentTargetCount >= 2
        val isOrangePreWait = currentRobotMode == RobotMode.VIDEO_LOOP &&
            multiTargets &&
            waitRemainingSeconds > 0 &&
            waitPhase == AutoClickLoopCoordinator.WaitPhase.ORANGE_PRE_CLICK

        countTxt.text = "$dailyCount"
        when {
            isSmartAuto && currentSmartErrorText != null && !isRunning -> {
                subTxt.text = "Erreur"
                subTxt.setTextColor(Color.parseColor("#DC2626"))
            }
            isSmartAuto && waitRemainingSeconds > 0 -> {
                val timeStr = formatCountdownCompact(waitRemainingSeconds)
                subTxt.text = timeStr
                subTxt.setTextColor(Color.parseColor("#1D4ED8"))
            }
            isSmartAuto && isRunning -> {
                subTxt.text = "Actif"
                subTxt.setTextColor(Color.parseColor("#1D4ED8"))
            }
            isSmartAuto -> {
                subTxt.text = "API"
                subTxt.setTextColor(Color.parseColor("#1D4ED8"))
            }
            multiTargets && waitRemainingSeconds > 0 -> {
                val timeStr = formatCountdownCompact(waitRemainingSeconds)
                val prefix = when {
                    isOrangePreWait -> "C$nextTargetNumber"
                    intervalRecentsActive -> "O$nextTargetNumber"
                    nextTargetNumber == 1 -> "R1"
                    else -> "C$nextTargetNumber"
                }
                subTxt.text = "$prefix $timeStr"
                val colorHex = when {
                    isOrangePreWait -> "#EA580C"
                    intervalRecentsActive -> "#0F766E"
                    else -> "#1D4ED8"
                }
                subTxt.setTextColor(Color.parseColor(colorHex))
            }
            multiTargets && isRunning && activeTargetNumber > 1 -> {
                subTxt.text = "C$activeTargetNumber/$currentTargetCount"
                subTxt.setTextColor(TARGET_COLORS.getOrElse(activeTargetNumber - 1) { Color.parseColor("#1D4ED8") })
            }
            multiTargets && isRunning -> {
                subTxt.text = "$batchProgress/$currentBatchTarget"
                subTxt.setTextColor(Color.parseColor("#0F766E"))
            }
            else -> {
                subTxt.text = "${formatShortRate(currentDailyRate)}/j"
                subTxt.setTextColor(Color.parseColor("#0F766E"))
            }
        }
        bubbleCountView?.text = if ((isSmartAuto || multiTargets) && waitRemainingSeconds > 0) {
            formatCountdownCompact(waitRemainingSeconds)
        } else {
            "$dailyCount"
        }
        refreshPopoverTexts()

        val dotColor: Int
        when {
            awaitingPositionConfirmation -> {
                dotColor = Color.parseColor("#F59E0B")
                startBtn.setIconMode(
                    mode = CircleActionIconView.Mode.CONFIRM,
                    fillColor = Color.parseColor("#16A34A"),
                    glyphColor = Color.WHITE,
                    enabled = true
                )
                pauseBtn.setIconMode(
                    mode = CircleActionIconView.Mode.CANCEL,
                    fillColor = Color.parseColor("#F3F6F4"),
                    glyphColor = Color.parseColor("#56635C"),
                    enabled = true
                )
            }
            isRunning && waitRemainingSeconds > 0 -> {
                dotColor = Color.parseColor(
                    when {
                        isOrangePreWait -> "#FF7300"
                        intervalRecentsActive -> "#0D9488"
                        else -> "#2563EB"
                    }
                )
                startBtn.setIconMode(
                    mode = CircleActionIconView.Mode.PLAY,
                    fillColor = Color.parseColor("#2E6F4E"),
                    glyphColor = Color.WHITE,
                    enabled = false
                )
                pauseBtn.setIconMode(
                    mode = CircleActionIconView.Mode.PAUSE,
                    fillColor = Color.parseColor("#FEE2E2"),
                    glyphColor = Color.parseColor("#DC2626"),
                    enabled = true
                )
            }
            isRunning -> {
                dotColor = Color.parseColor("#16A34A")
                startBtn.setIconMode(
                    mode = CircleActionIconView.Mode.PLAY,
                    fillColor = Color.parseColor("#2E6F4E"),
                    glyphColor = Color.WHITE,
                    enabled = false
                )
                pauseBtn.setIconMode(
                    mode = CircleActionIconView.Mode.PAUSE,
                    fillColor = Color.parseColor("#FEE2E2"),
                    glyphColor = Color.parseColor("#DC2626"),
                    enabled = true
                )
            }
            !accessibilityEnabled -> {
                dotColor = Color.parseColor("#F59E0B")
                startBtn.setIconMode(
                    mode = CircleActionIconView.Mode.PLAY,
                    fillColor = Color.parseColor("#D97706"),
                    glyphColor = Color.WHITE,
                    enabled = true
                )
                pauseBtn.setIconMode(
                    mode = CircleActionIconView.Mode.PAUSE,
                    fillColor = Color.parseColor("#EEF3F0"),
                    glyphColor = Color.parseColor("#56635C"),
                    enabled = false
                )
            }
            status == LiveCaptureStatus.STOPPED -> {
                dotColor = Color.parseColor("#9CA3AF")
                startBtn.setIconMode(
                    mode = CircleActionIconView.Mode.PLAY,
                    fillColor = Color.parseColor("#2E6F4E"),
                    glyphColor = Color.WHITE,
                    enabled = true
                )
                pauseBtn.setIconMode(
                    mode = CircleActionIconView.Mode.PAUSE,
                    fillColor = Color.parseColor("#EEF3F0"),
                    glyphColor = Color.parseColor("#56635C"),
                    enabled = false
                )
            }
            else -> {
                dotColor = Color.parseColor("#2E6F4E")
                startBtn.setIconMode(
                    mode = CircleActionIconView.Mode.PLAY,
                    fillColor = Color.parseColor("#2E6F4E"),
                    glyphColor = Color.WHITE,
                    enabled = true
                )
                pauseBtn.setIconMode(
                    mode = CircleActionIconView.Mode.PAUSE,
                    fillColor = Color.parseColor("#EEF3F0"),
                    glyphColor = Color.parseColor("#56635C"),
                    enabled = false
                )
            }
        }

        dot.background = pillDrawable(dotColor, dp(6).toFloat())
        bubbleDotView?.background = pillDrawable(dotColor, dp(6).toFloat())

        updateVisibleTargets()
        for (i in 0 until RecognitionSettings.MAX_TARGETS) {
            targetViews[i]?.setHighlightPrompt(awaitingPositionConfirmation)
        }
    }

    fun hide() {
        controlRootView?.let { view ->
            runCatching { windowManager.removeView(view) }
        }
        controlRootView = null
        controlParams = null
        expandedPanel = null
        collapsedBubble = null
        speedPopoverCard = null
        statusDotView = null
        counterValueView = null
        counterSubView = null
        startIconButton = null
        pauseIconButton = null
        bubbleDotView = null
        bubbleCountView = null
        modeSmartTabBtn = null
        modeVideoTabBtn = null
        popoverStatusBadge = null
        smartAutoSection = null
        videoLoopSection = null
        scrollSettingsBox = null
        smartAutoStatusText = null
        smartAutoDescText = null
        smartAutoCadenceText = null
        smartAutoSubToggleBtn = null
        smartAutoPrApiConfigBtn = null
        pillAnchorXBeforePopover = null
        for (i in countSelectorBtns.indices) countSelectorBtns[i] = null
        modeDescText = null
        multiTargetSettingsContainer = null
        batchValueText = null
        orangeToggleBtn = null
        fullSpotsToggleBtn = null
        for (i in forwardIntervalRows.indices) forwardIntervalRows[i] = null
        returnIntervalViews = null
        swipeToggleBtn = null
        swipeControlsSubBox = null
        swipeDirUpBtn = null
        swipeDirLeftBtn = null
        swipeDirRightBtn = null
        swipeDistValueText = null
        popoverRateText = null
        popoverIntervalText = null

        for (i in 0 until RecognitionSettings.MAX_TARGETS) {
            targetViews[i]?.let { view ->
                runCatching { windowManager.removeView(view) }
            }
            targetViews[i] = null
            targetParams[i] = null
        }
    }

    fun setOverlayTemporarilyHiddenForScreenshot(hidden: Boolean) {
        controlRootView?.visibility = if (hidden) View.INVISIBLE else View.VISIBLE
        if (hidden) {
            for (i in 0 until RecognitionSettings.MAX_TARGETS) {
                val view = targetViews[i] ?: continue
                if (view.visibility == View.VISIBLE) {
                    view.visibility = View.INVISIBLE
                }
            }
        } else {
            updateVisibleTargets()
        }
    }

    private fun updateVisibleTargets() {
        for (i in 0 until RecognitionSettings.MAX_TARGETS) {
            val shouldShow = when (currentRobotMode) {
                RobotMode.SMART_AUTO -> false
                RobotMode.VIDEO_LOOP -> i < currentTargetCount
            }
            targetViews[i]?.visibility = if (shouldShow) View.VISIBLE else View.GONE
        }
    }

    private fun setCollapsed(collapsed: Boolean) {
        isCollapsed = collapsed
        if (collapsed && isSpeedPopoverOpen) {
            setSpeedPopoverVisible(false)
        }
        expandedPanel?.visibility = if (collapsed) View.GONE else View.VISIBLE
        collapsedBubble?.visibility = if (collapsed) View.VISIBLE else View.GONE
    }

    private fun setSpeedPopoverVisible(visible: Boolean) {
        val root = controlRootView ?: return
        val pill = expandedPanel ?: return
        val popover = speedPopoverCard ?: return
        val params = controlParams ?: return

        isSpeedPopoverOpen = visible
        if (visible) {
            val (screenW, _) = readScreenDimensions()
            val cardW = if (popoverCardWidthPx > 0) popoverCardWidthPx else dp(288)
            val pillW = dp(68)
            val anchorX = params.x
            pillAnchorXBeforePopover = anchorX
            val openOnLeft = anchorX > screenW / 2
            root.removeView(popover)
            val pillIndex = root.indexOfChild(pill).coerceAtLeast(0)
            val targetIndex = if (openOnLeft) pillIndex else pillIndex + 1
            root.addView(popover, targetIndex)
            params.x = if (openOnLeft) {
                (anchorX - cardW - dp(10)).coerceAtLeast(dp(6))
            } else {
                anchorX.coerceAtMost((screenW - pillW - cardW - dp(16)).coerceAtLeast(dp(6)))
            }
            popover.visibility = View.VISIBLE
            refreshPopoverTexts()
            runCatching { windowManager.updateViewLayout(root, params) }
        } else {
            popover.visibility = View.GONE
            pillAnchorXBeforePopover?.let { savedX ->
                params.x = savedX
                pillAnchorXBeforePopover = null
                runCatching { windowManager.updateViewLayout(root, params) }
            }
        }
    }

    private fun refreshPopoverTexts() {
        val rate = currentDailyRate
        val secondsPerCycle = (15_000.0 / rate.toDouble()).coerceAtLeast(1.5)
        popoverRateText?.text = "${formatSpacedRate(rate)} / j"
        popoverIntervalText?.text = String.format(
            Locale.FRANCE,
            "1 clic / %.1f s - Continu",
            secondsPerCycle
        )

        popoverStatusBadge?.apply {
            when {
                currentSmartErrorText != null && !currentIsRunning -> {
                    text = "Erreur"
                    background = pillDrawable(Color.parseColor("#FEE2E2"), dp(10).toFloat())
                    setTextColor(Color.parseColor("#B91C1C"))
                }
                currentIsRunning -> {
                    text = "En cours"
                    background = pillDrawable(Color.parseColor("#DCFCE7"), dp(10).toFloat())
                    setTextColor(Color.parseColor("#15803D"))
                }
                else -> {
                    text = "Prêt"
                    background = pillDrawable(Color.parseColor("#E2E8F0"), dp(10).toFloat())
                    setTextColor(Color.parseColor("#334155"))
                }
            }
        }

        for (i in 0 until RecognitionSettings.MAX_TARGETS) {
            val countNum = i + 1
            val isSelected = countNum == currentTargetCount
            val isActive = countNum <= currentTargetCount
            val btn = countSelectorBtns[i] ?: continue
            val accent = TARGET_COLORS[i]
            when {
                isSelected -> {
                    btn.background = pillDrawable(accent, dp(8).toFloat())
                    btn.setTextColor(Color.WHITE)
                }
                isActive -> {
                    btn.background = pillDrawable(
                        Color.argb(34, Color.red(accent), Color.green(accent), Color.blue(accent)),
                        dp(8).toFloat()
                    )
                    btn.setTextColor(accent)
                }
                else -> {
                    btn.background = pillDrawable(Color.parseColor("#F2F6F4"), dp(8).toFloat())
                    btn.setTextColor(Color.parseColor("#56635C"))
                }
            }
        }

        val multiOn = currentTargetCount >= 2
        modeDescText?.text = when {
            !multiOn -> "Cible 1 uniquement en mode continu"
            currentOrangeTriggerEnabled && Build.VERSION.SDK_INT >= Build.VERSION_CODES.R ->
                "$currentTargetCount cibles - Orange (5 s) ou ${currentBatchTarget}x - Reprise ${formatWaitShort(currentReturnInterval.delaySeconds)}"
            else ->
                "$currentTargetCount cibles - ${currentBatchTarget}x Cible 1 - Reprise ${formatWaitShort(currentReturnInterval.delaySeconds)}"
        }

        multiTargetSettingsContainer?.visibility = if (multiOn) View.VISIBLE else View.GONE
        batchValueText?.text = "$currentBatchTarget"

        orangeToggleBtn?.apply {
            if (Build.VERSION.SDK_INT < Build.VERSION_CODES.R) {
                text = "And. 11+"
                background = pillDrawable(Color.parseColor("#E2E8F0"), dp(8).toFloat())
                setTextColor(Color.parseColor("#64748B"))
            } else if (currentOrangeTriggerEnabled) {
                text = "Actif"
                background = pillDrawable(Color.parseColor("#EA580C"), dp(8).toFloat())
                setTextColor(Color.WHITE)
            } else {
                text = "Inactif"
                background = pillDrawable(Color.parseColor("#FFFFFF"), dp(8).toFloat())
                setTextColor(Color.parseColor("#475569"))
            }
        }

        fullSpotsToggleBtn?.apply {
            if (currentFullSpotsTriggerEnabled) {
                text = "Actif"
                background = pillDrawable(Color.parseColor("#DC2626"), dp(8).toFloat())
                setTextColor(Color.WHITE)
            } else {
                text = "Inactif"
                background = pillDrawable(Color.parseColor("#FFFFFF"), dp(8).toFloat())
                setTextColor(Color.parseColor("#475569"))
            }
        }

        for (idx in 0 until (RecognitionSettings.MAX_TARGETS - 1)) {
            val rowViews = forwardIntervalRows[idx] ?: continue
            val visible = idx < (currentTargetCount - 1)
            rowViews.row.visibility = if (visible) View.VISIBLE else View.GONE
            if (visible) {
                val cfg = currentForwardIntervals.getOrNull(idx) ?: TargetIntervalConfig()
                rowViews.titleText.text = "Cible ${idx + 1} vers ${idx + 2}"
                rowViews.delayValueText.text = formatWaitShort(cfg.delaySeconds)
                styleRecentsButton(rowViews.recentsBtn, cfg.openRecents)
            }
        }

        returnIntervalViews?.let { retViews ->
            retViews.row.visibility = if (multiOn) View.VISIBLE else View.GONE
            retViews.titleText.text = "Reprise $currentTargetCount vers 1"
            retViews.delayValueText.text = formatWaitShort(currentReturnInterval.delaySeconds)
            styleRecentsButton(retViews.recentsBtn, currentReturnInterval.openRecents)
        }

        val isSmart = currentRobotMode == RobotMode.SMART_AUTO
        val isVideo = currentRobotMode == RobotMode.VIDEO_LOOP
        styleModeTabButton(modeSmartTabBtn, isSmart, "#1D4ED8")
        styleModeTabButton(modeVideoTabBtn, isVideo, "#0F766E")
        smartAutoSection?.visibility = if (isSmart) View.VISIBLE else View.GONE
        videoLoopSection?.visibility = if (isVideo) View.VISIBLE else View.GONE
        scrollSettingsBox?.visibility = if (isSmart) View.GONE else View.VISIBLE

        smartAutoStatusText?.apply {
            val err = currentSmartErrorText
            if (err != null) {
                text = "Erreur : $err"
                setTextColor(Color.parseColor("#B91C1C"))
            } else {
                text = currentSmartStatusText
                setTextColor(Color.parseColor("#0F172A"))
            }
        }
        smartAutoLimitsText?.apply {
            if (currentPrSocialLimitsSummary.isNotBlank()) {
                text = currentPrSocialLimitsSummary
                visibility = View.VISIBLE
            } else {
                visibility = View.GONE
            }
        }
        smartAutoDescText?.text = when {
            !currentPrSocialApiConfigured ->
                "Touchez « Config » pour renseigner votre clé API PR.social (prsa_...)."
            currentPrTaskFilterMode == PrTaskFilterMode.LIKE_ONLY ->
                "Exécute uniquement les tâches J'aime via l'API PR.social (aucun abonnement)."
            currentPrTaskFilterMode == PrTaskFilterMode.FOLLOW_ONLY || currentSmartSubscriptionOnly ->
                "Privilégie les Abonnements via l'API PR.social en arrière-plan, avec bascule J'aime si besoin."
            else ->
                "Récupère et valide Abonnements et J'aime via l'API PR.social sur Instagram, TikTok et X."
        }
        smartAutoCadenceText?.text = if (currentSmartCadenceSeconds == 0) {
            "Fluide"
        } else {
            "${currentSmartCadenceSeconds}s"
        }
        smartAutoDailyCapText?.apply {
            if (currentPrSocialDailyCap <= 0) {
                text = "${currentPrSocialDailyCount}/∞"
                setTextColor(Color.parseColor("#0F172A"))
            } else {
                text = "${currentPrSocialDailyCount}/${currentPrSocialDailyCap}"
                setTextColor(
                    if (currentPrSocialDailyCount >= currentPrSocialDailyCap) {
                        Color.parseColor("#B45309")
                    } else {
                        Color.parseColor("#0F172A")
                    }
                )
            }
        }
        smartAutoSubToggleBtn?.apply {
            when (currentPrTaskFilterMode) {
                PrTaskFilterMode.LIKE_ONLY -> {
                    text = "J'aime seuls"
                    background = pillDrawable(Color.parseColor("#BE123C"), dp(8).toFloat())
                    setTextColor(Color.WHITE)
                }
                PrTaskFilterMode.FOLLOW_ONLY -> {
                    text = "Abonnements"
                    background = pillDrawable(Color.parseColor("#0F766E"), dp(8).toFloat())
                    setTextColor(Color.WHITE)
                }
                PrTaskFilterMode.ALL -> {
                    text = "Toutes"
                    background = pillDrawable(Color.parseColor("#FFFFFF"), dp(8).toFloat())
                    setTextColor(Color.parseColor("#475569"))
                }
            }
        }
        smartAutoPrApiConfigBtn?.apply {
            if (currentPrSocialApiConfigured) {
                text = "Config ✓"
                background = pillDrawable(Color.parseColor("#DCFCE7"), dp(8).toFloat())
                setTextColor(Color.parseColor("#15803D"))
            } else {
                text = "Config !"
                background = pillDrawable(Color.parseColor("#FEF3C7"), dp(8).toFloat())
                setTextColor(Color.parseColor("#B45309"))
            }
        }

        swipeToggleBtn?.apply {
            if (currentSwipeEnabled) {
                text = "Actif"
                background = pillDrawable(Color.parseColor("#0F766E"), dp(8).toFloat())
                setTextColor(Color.WHITE)
            } else {
                text = "En pause"
                background = pillDrawable(Color.parseColor("#FEF3C7"), dp(8).toFloat())
                setTextColor(Color.parseColor("#92400E"))
            }
        }
        swipeControlsSubBox?.visibility = if (currentSwipeEnabled) View.VISIBLE else View.GONE
        styleScrollDirButton(swipeDirUpBtn, currentSwipeDirection == ScrollDirection.UP)
        styleScrollDirButton(swipeDirLeftBtn, currentSwipeDirection == ScrollDirection.LEFT)
        styleScrollDirButton(swipeDirRightBtn, currentSwipeDirection == ScrollDirection.RIGHT)
        swipeDistValueText?.text = "${currentSwipeDistancePercent}%"
    }

    private fun styleModeTabButton(btn: Button?, selected: Boolean, activeHex: String) {
        btn ?: return
        if (selected) {
            btn.background = pillDrawable(Color.parseColor(activeHex), dp(9).toFloat())
            btn.setTextColor(Color.WHITE)
        } else {
            btn.background = pillDrawable(Color.TRANSPARENT, dp(9).toFloat())
            btn.setTextColor(Color.parseColor("#475569"))
        }
    }

    private fun styleScrollDirButton(btn: Button?, selected: Boolean) {
        btn ?: return
        if (selected) {
            btn.background = pillDrawable(Color.parseColor("#0F766E"), dp(8).toFloat())
            btn.setTextColor(Color.WHITE)
        } else {
            btn.background = pillDrawable(Color.parseColor("#FFFFFF"), dp(8).toFloat())
            btn.setTextColor(Color.parseColor("#475569"))
        }
    }

    private fun styleRecentsButton(btn: Button, active: Boolean) {
        if (active) {
            btn.text = "Onglets : Oui"
            btn.background = pillDrawable(Color.parseColor("#0F766E"), dp(8).toFloat())
            btn.setTextColor(Color.WHITE)
        } else {
            btn.text = "Onglets"
            btn.background = pillDrawable(Color.parseColor("#FFFFFF"), dp(8).toFloat())
            btn.setTextColor(Color.parseColor("#475569"))
        }
    }

    private fun showTargetReticle(index: Int, initialX: Int, initialY: Int) {
        if (targetViews[index] != null) return
        val (defaultXF, defaultYF) = DEFAULT_TARGET_FRACTIONS[index]
        val (view, params) = createReticleWindow(
            label = "${index + 1}",
            baseColor = TARGET_COLORS[index],
            initialX = initialX,
            initialY = initialY,
            defaultXFraction = defaultXF,
            defaultYFraction = defaultYF,
            onMoved = { x, y -> onTargetMoved(index, x, y) }
        )
        targetViews[index] = view
        targetParams[index] = params
    }

    @SuppressLint("ClickableViewAccessibility")
    private fun createReticleWindow(
        label: String,
        baseColor: Int,
        initialX: Int,
        initialY: Int,
        defaultXFraction: Float,
        defaultYFraction: Float,
        onMoved: (Int, Int) -> Unit
    ): Pair<TargetReticleView, WindowManager.LayoutParams> {
        val (screenW, screenH) = readScreenDimensions()
        val reticleSize = dp(42)
        val halfSize = reticleSize / 2
        val edgeMargin = dp(4)

        val centerX = if (initialX in edgeMargin..(screenW - edgeMargin)) {
            initialX
        } else {
            (screenW * defaultXFraction).roundToInt().coerceIn(edgeMargin, screenW - edgeMargin)
        }
        val centerY = if (initialY in edgeMargin..(screenH - edgeMargin)) {
            initialY
        } else {
            (screenH * defaultYFraction).roundToInt().coerceIn(edgeMargin, screenH - edgeMargin)
        }
        onMoved(centerX, centerY)

        val params = WindowManager.LayoutParams(
            reticleSize,
            reticleSize,
            WindowManager.LayoutParams.TYPE_ACCESSIBILITY_OVERLAY,
            WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or
                WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN or
                WindowManager.LayoutParams.FLAG_LAYOUT_NO_LIMITS,
            PixelFormat.TRANSLUCENT
        ).apply {
            gravity = Gravity.TOP or Gravity.START
            x = centerX - halfSize
            y = centerY - halfSize
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
                layoutInDisplayCutoutMode =
                    WindowManager.LayoutParams.LAYOUT_IN_DISPLAY_CUTOUT_MODE_SHORT_EDGES
            }
        }

        val reticle = TargetReticleView(context, label, baseColor)
        var startCenterX = centerX
        var startCenterY = centerY
        var startRawX = 0f
        var startRawY = 0f

        reticle.setOnTouchListener { _, event ->
            if (targetLocked) return@setOnTouchListener false
            when (event.action) {
                MotionEvent.ACTION_DOWN -> {
                    startCenterX = params.x + halfSize
                    startCenterY = params.y + halfSize
                    startRawX = event.rawX
                    startRawY = event.rawY
                    true
                }
                MotionEvent.ACTION_MOVE -> {
                    val newCenterX = (startCenterX + (event.rawX - startRawX).roundToInt())
                        .coerceIn(edgeMargin, (screenW - edgeMargin).coerceAtLeast(edgeMargin))
                    val newCenterY = (startCenterY + (event.rawY - startRawY).roundToInt())
                        .coerceIn(edgeMargin, (screenH - edgeMargin).coerceAtLeast(edgeMargin))
                    params.x = newCenterX - halfSize
                    params.y = newCenterY - halfSize
                    runCatching { windowManager.updateViewLayout(reticle, params) }
                    onMoved(newCenterX, newCenterY)
                    true
                }
                else -> true
            }
        }

        runCatching { windowManager.addView(reticle, params) }
        return reticle to params
    }

    private fun setTargetsLocked(locked: Boolean) {
        if (targetLocked == locked) return
        targetLocked = locked
        for (i in 0 until RecognitionSettings.MAX_TARGETS) {
            val view = targetViews[i]
            val params = targetParams[i]
            if (view != null && params != null) {
                params.flags = if (locked) {
                    WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or
                        WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE or
                        WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN or
                        WindowManager.LayoutParams.FLAG_LAYOUT_NO_LIMITS
                } else {
                    WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or
                        WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN or
                        WindowManager.LayoutParams.FLAG_LAYOUT_NO_LIMITS
                }
                view.alpha = if (locked) 0.36f else 1.0f
                runCatching { windowManager.updateViewLayout(view, params) }
            }
        }
    }

    @SuppressLint("ClickableViewAccessibility")
    private fun buildVerticalPillWithPopover(params: WindowManager.LayoutParams): LinearLayout {
        val root = LinearLayout(context).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.TOP
        }

        // --- 1. Capsule verticale ergonomique ---
        val pill = LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
            gravity = Gravity.CENTER_HORIZONTAL
            setPadding(dp(8), dp(10), dp(8), dp(8))
            background = GradientDrawable().apply {
                setColor(Color.parseColor("#FCFDFF"))
                cornerRadius = dp(28).toFloat()
                setStroke(dp(1), Color.parseColor("#DCE4EE"))
            }
            elevation = dp(12).toFloat()
        }
        expandedPanel = pill

        val topHandle = LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
            gravity = Gravity.CENTER
            layoutParams = LinearLayout.LayoutParams(dp(50), dp(22))
        }
        val gripBar = View(context).apply {
            layoutParams = LinearLayout.LayoutParams(dp(22), dp(3)).apply {
                bottomMargin = dp(5)
            }
            background = pillDrawable(Color.parseColor("#CBD5E1"), dp(2).toFloat())
        }
        val statusDot = View(context).apply {
            layoutParams = LinearLayout.LayoutParams(dp(8), dp(8))
            background = pillDrawable(Color.parseColor("#0F766E"), dp(4).toFloat())
        }
        statusDotView = statusDot
        topHandle.addView(gripBar)
        topHandle.addView(statusDot)

        val counterBox = LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
            gravity = Gravity.CENTER
            layoutParams = LinearLayout.LayoutParams(dp(52), LinearLayout.LayoutParams.WRAP_CONTENT).apply {
                topMargin = dp(6)
                bottomMargin = dp(8)
            }
            setPadding(dp(4), dp(7), dp(4), dp(7))
            background = roundedBox(
                fill = Color.parseColor("#F1F5F9"),
                stroke = Color.parseColor("#CBD5E1"),
                radius = dp(12).toFloat()
            )
        }

        val countValue = TextView(context).apply {
            text = "0"
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 13.5f)
            setTypeface(Typeface.MONOSPACE, Typeface.BOLD)
            setTextColor(Color.parseColor("#0F172A"))
            gravity = Gravity.CENTER
            maxLines = 1
        }
        counterValueView = countValue

        val countSub = TextView(context).apply {
            text = "Auto"
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 9.5f)
            setTypeface(Typeface.DEFAULT_BOLD)
            setTextColor(Color.parseColor("#1D4ED8"))
            gravity = Gravity.CENTER
            maxLines = 1
            setPadding(0, dp(2), 0, 0)
        }
        counterSubView = countSub

        counterBox.addView(countValue)
        counterBox.addView(countSub)

        val startBtn = CircleActionIconView(context).apply {
            layoutParams = LinearLayout.LayoutParams(dp(46), dp(46)).apply {
                bottomMargin = dp(8)
            }
            contentDescription = "Démarrer"
            setOnClickListener {
                if (isSpeedPopoverOpen) setSpeedPopoverVisible(false)
                if (isAwaitingConfirmation) {
                    onConfirmStartClicked()
                } else {
                    onStartClicked()
                }
            }
        }
        startIconButton = startBtn

        val pauseBtn = CircleActionIconView(context).apply {
            layoutParams = LinearLayout.LayoutParams(dp(46), dp(46)).apply {
                bottomMargin = dp(8)
            }
            contentDescription = "Pause"
            setOnClickListener {
                if (isAwaitingConfirmation) {
                    onCancelPromptClicked()
                } else {
                    onStopClicked()
                }
            }
        }
        pauseIconButton = pauseBtn

        val settingsBtn = SettingsSlidersGlyphView(context).apply {
            layoutParams = LinearLayout.LayoutParams(dp(44), dp(34)).apply {
                bottomMargin = dp(6)
            }
            background = roundedBox(
                fill = Color.parseColor("#EEF2F6"),
                stroke = Color.parseColor("#DCE4EE"),
                radius = dp(11).toFloat()
            )
            contentDescription = "Ouvrir les réglages"
            setOnClickListener { setSpeedPopoverVisible(!isSpeedPopoverOpen) }
        }

        val closeBtn = CloseGlyphView(context).apply {
            layoutParams = LinearLayout.LayoutParams(dp(36), dp(28))
            contentDescription = "Fermer le panneau"
            setOnClickListener { onCloseClicked() }
        }

        pill.addView(topHandle)
        pill.addView(counterBox)
        pill.addView(startBtn)
        pill.addView(pauseBtn)
        pill.addView(settingsBtn)
        pill.addView(closeBtn)

        // --- 2. Panneau de contrôle latéral ---
        val popover = buildSpeedPopoverCard()
        speedPopoverCard = popover

        // --- 3. Bulle miniature réduite ---
        val bubble = LinearLayout(context).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(dp(14), dp(10), dp(14), dp(10))
            background = roundedBox(
                fill = Color.parseColor("#FCFDFF"),
                stroke = Color.parseColor("#0F172A"),
                radius = dp(24).toFloat()
            )
            elevation = dp(12).toFloat()
            visibility = View.GONE
        }
        collapsedBubble = bubble

        val bDot = View(context).apply {
            layoutParams = LinearLayout.LayoutParams(dp(9), dp(9)).apply {
                marginEnd = dp(7)
            }
            background = pillDrawable(Color.parseColor("#0F766E"), dp(5).toFloat())
        }
        bubbleDotView = bDot

        val bCount = TextView(context).apply {
            text = "0"
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 13f)
            setTypeface(Typeface.MONOSPACE, Typeface.BOLD)
            setTextColor(Color.parseColor("#0F172A"))
        }
        bubbleCountView = bCount

        bubble.addView(bDot)
        bubble.addView(bCount)

        attachDragListener(topHandle, root, params, onTap = { setCollapsed(true) })
        attachDragListener(
            handleView = counterBox,
            rootView = root,
            params = params,
            onTap = { setSpeedPopoverVisible(!isSpeedPopoverOpen) }
        )
        attachDragListener(bubble, root, params, onTap = { setCollapsed(false) })

        root.addView(pill)
        root.addView(popover)
        root.addView(bubble)
        return root
    }

    private fun buildSpeedPopoverCard(): LinearLayout {
        val (screenW, screenH) = readScreenDimensions()
        val density = context.resources.displayMetrics.density.coerceAtLeast(1f)
        val screenWidthDp = (screenW / density).roundToInt()
        val cardWidthDp = (screenWidthDp - 90).coerceIn(272, 328)
        popoverCardWidthPx = dp(cardWidthDp)
        val maxScrollHeight = (screenH * 0.74f).toInt().coerceIn(dp(290), dp(560))

        val card = LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
            layoutParams = LinearLayout.LayoutParams(
                popoverCardWidthPx,
                LinearLayout.LayoutParams.WRAP_CONTENT
            ).apply {
                marginStart = dp(8)
                marginEnd = dp(8)
            }
            background = GradientDrawable().apply {
                setColor(Color.parseColor("#FCFDFF"))
                cornerRadius = dp(20).toFloat()
                setStroke(dp(1), Color.parseColor("#DCE4EE"))
            }
            elevation = dp(14).toFloat()
            visibility = View.GONE
        }

        val scrollView = MaxHeightScrollView(context, maxScrollHeight).apply {
            isVerticalScrollBarEnabled = true
            overScrollMode = View.OVER_SCROLL_IF_CONTENT_SCROLLS
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
            )
        }

        val inner = LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(14), dp(14), dp(14), dp(14))
        }

        // En-tête épuré
        val headerRow = LinearLayout(context).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(0, 0, 0, dp(10))
        }

        val headerTitle = TextView(context).apply {
            text = "Panneau de contrôle"
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 14f)
            setTypeface(Typeface.DEFAULT_BOLD)
            setTextColor(Color.parseColor("#0F172A"))
            layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f)
        }

        val statusBadge = TextView(context).apply {
            text = "Prêt"
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 10.5f)
            setTypeface(Typeface.DEFAULT_BOLD)
            setTextColor(Color.parseColor("#334155"))
            background = pillDrawable(Color.parseColor("#E2E8F0"), dp(10).toFloat())
            setPadding(dp(10), dp(4), dp(10), dp(4))
        }
        popoverStatusBadge = statusBadge

        headerRow.addView(headerTitle)
        headerRow.addView(statusBadge)

        // Sélecteur segmenté : uniquement Tâches API et Vidéo
        val modeTabRow = LinearLayout(context).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
            ).apply {
                bottomMargin = dp(12)
            }
            setPadding(dp(3), dp(3), dp(3), dp(3))
            background = roundedBox(
                fill = Color.parseColor("#EEF2F6"),
                stroke = Color.parseColor("#E2E8F0"),
                radius = dp(12).toFloat()
            )
        }
        val smartModeBtn = smallActionButton("Tâches API", fill = "#1D4ED8", textColor = "#FFFFFF") {
            currentRobotMode = RobotMode.SMART_AUTO
            refreshPopoverTexts()
            updateVisibleTargets()
            onRobotModeChanged(RobotMode.SMART_AUTO)
        }.apply {
            layoutParams = LinearLayout.LayoutParams(0, dp(34), 1f).apply {
                marginEnd = dp(3)
            }
        }
        modeSmartTabBtn = smartModeBtn

        val videoModeBtn = smallActionButton("Vidéo", fill = "#00000000", textColor = "#475569") {
            currentRobotMode = RobotMode.VIDEO_LOOP
            refreshPopoverTexts()
            updateVisibleTargets()
            onRobotModeChanged(RobotMode.VIDEO_LOOP)
        }.apply {
            layoutParams = LinearLayout.LayoutParams(0, dp(34), 1f)
        }
        modeVideoTabBtn = videoModeBtn

        modeTabRow.addView(smartModeBtn)
        modeTabRow.addView(videoModeBtn)

        val smartSection = buildSmartAutoSection()
        smartAutoSection = smartSection

        val videoSection = LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
            visibility = if (currentRobotMode == RobotMode.VIDEO_LOOP) View.VISIBLE else View.GONE
        }
        videoLoopSection = videoSection

        val targetTitle = TextView(context).apply {
            text = "Nombre de cibles (1 à 8)"
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 11.5f)
            setTypeface(Typeface.DEFAULT_BOLD)
            setTextColor(Color.parseColor("#334155"))
            setPadding(0, 0, 0, dp(6))
        }

        val countRow = LinearLayout(context).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }
        for (i in 0 until RecognitionSettings.MAX_TARGETS) {
            val num = i + 1
            val btn = smallActionButton("$num", fill = "#EEF2F6", textColor = "#0F172A") {
                currentTargetCount = num
                refreshPopoverTexts()
                updateVisibleTargets()
                onTargetCountChanged(num)
            }.apply {
                layoutParams = LinearLayout.LayoutParams(0, dp(30), 1f).apply {
                    if (i > 0) marginStart = dp(3)
                }
            }
            countSelectorBtns[i] = btn
            countRow.addView(btn)
        }

        val mDesc = TextView(context).apply {
            text = ""
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 11f)
            setTextColor(Color.parseColor("#64748B"))
            setPadding(0, dp(6), 0, dp(8))
        }
        modeDescText = mDesc

        val multiContainer = LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
            visibility = if (currentTargetCount >= 2) View.VISIBLE else View.GONE
        }
        multiTargetSettingsContainer = multiContainer

        val target1Box = LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
            ).apply {
                bottomMargin = dp(10)
            }
            setPadding(dp(12), dp(10), dp(10), dp(10))
            background = roundedBox(
                fill = Color.parseColor("#F6F8FA"),
                stroke = Color.parseColor("#E2E8F0"),
                radius = dp(14).toFloat()
            )
        }

        val batchRow = LinearLayout(context).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }

        val batchLabel = TextView(context).apply {
            text = "Clics cible 1"
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 11.5f)
            setTypeface(Typeface.DEFAULT_BOLD)
            setTextColor(Color.parseColor("#1E293B"))
            layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f)
        }

        val batchMinusBtn = smallActionButton("-", fill = "#FFFFFF", textColor = "#0F172A") {
            val step = when {
                currentBatchTarget <= 10 -> 1
                currentBatchTarget <= 20 -> 5
                else -> 10
            }
            val next = (currentBatchTarget - step).coerceIn(1, 500)
            currentBatchTarget = next
            refreshPopoverTexts()
            onBatchCountChanged(next)
        }.apply {
            layoutParams = LinearLayout.LayoutParams(dp(30), dp(30))
        }

        val batchVal = TextView(context).apply {
            text = "$currentBatchTarget"
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 12.5f)
            setTypeface(Typeface.MONOSPACE, Typeface.BOLD)
            setTextColor(Color.parseColor("#0F766E"))
            gravity = Gravity.CENTER
            layoutParams = LinearLayout.LayoutParams(dp(42), LinearLayout.LayoutParams.WRAP_CONTENT)
        }
        batchValueText = batchVal

        val batchPlusBtn = smallActionButton("+", fill = "#E6F4F1", textColor = "#0F766E") {
            val step = when {
                currentBatchTarget < 10 -> 1
                currentBatchTarget < 20 -> 5
                else -> 10
            }
            val next = (currentBatchTarget + step).coerceIn(1, 500)
            currentBatchTarget = next
            refreshPopoverTexts()
            onBatchCountChanged(next)
        }.apply {
            layoutParams = LinearLayout.LayoutParams(dp(30), dp(30))
        }

        batchRow.addView(batchLabel)
        batchRow.addView(batchMinusBtn)
        batchRow.addView(batchVal)
        batchRow.addView(batchPlusBtn)

        val t1Divider = horizontalDivider(topMarginDp = 8, bottomMarginDp = 8)

        val orangeRow = LinearLayout(context).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }

        val orangeSwatch = OrangeHeartBadgeView(context).apply {
            layoutParams = LinearLayout.LayoutParams(dp(16), dp(16)).apply {
                marginEnd = dp(8)
            }
        }

        val orangeLabel = TextView(context).apply {
            text = "Bouton orange (5 s)"
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 11.5f)
            setTypeface(Typeface.DEFAULT_BOLD)
            setTextColor(Color.parseColor("#1E293B"))
            layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f)
        }

        val orangeBtn = smallActionButton(
            label = if (Build.VERSION.SDK_INT < Build.VERSION_CODES.R) "And. 11+" else "Actif",
            fill = if (Build.VERSION.SDK_INT < Build.VERSION_CODES.R) "#E2E8F0" else "#EA580C",
            textColor = if (Build.VERSION.SDK_INT < Build.VERSION_CODES.R) "#64748B" else "#FFFFFF"
        ) {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
                val next = !currentOrangeTriggerEnabled
                currentOrangeTriggerEnabled = next
                refreshPopoverTexts()
                onOrangeTriggerChanged(next)
            }
        }.apply {
            layoutParams = LinearLayout.LayoutParams(dp(72), dp(30))
        }
        orangeToggleBtn = orangeBtn

        orangeRow.addView(orangeSwatch)
        orangeRow.addView(orangeLabel)
        orangeRow.addView(orangeBtn)

        val t1Divider2 = horizontalDivider(topMarginDp = 8, bottomMarginDp = 8)

        val fullSpotsRow = LinearLayout(context).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }

        val fullSpotsBadge = TextView(context).apply {
            text = "!"
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 10.5f)
            setTypeface(Typeface.DEFAULT_BOLD)
            setTextColor(Color.WHITE)
            gravity = Gravity.CENTER
            background = pillDrawable(Color.parseColor("#DC2626"), dp(8).toFloat())
            layoutParams = LinearLayout.LayoutParams(dp(16), dp(16)).apply {
                marginEnd = dp(8)
            }
        }

        val fullSpotsLabel = TextView(context).apply {
            text = "Places prises"
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 11.5f)
            setTypeface(Typeface.DEFAULT_BOLD)
            setTextColor(Color.parseColor("#1E293B"))
            layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f)
        }

        val fullSpotsBtn = smallActionButton("Actif", fill = "#DC2626", textColor = "#FFFFFF") {
            val next = !currentFullSpotsTriggerEnabled
            currentFullSpotsTriggerEnabled = next
            refreshPopoverTexts()
            onFullSpotsTriggerChanged(next)
        }.apply {
            layoutParams = LinearLayout.LayoutParams(dp(72), dp(30))
        }
        fullSpotsToggleBtn = fullSpotsBtn

        fullSpotsRow.addView(fullSpotsBadge)
        fullSpotsRow.addView(fullSpotsLabel)
        fullSpotsRow.addView(fullSpotsBtn)

        target1Box.addView(batchRow)
        target1Box.addView(t1Divider)
        target1Box.addView(orangeRow)
        target1Box.addView(t1Divider2)
        target1Box.addView(fullSpotsRow)

        val intervalsHeaderRow = LinearLayout(context).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(0, 0, 0, dp(6))
        }

        val intervalsTitle = TextView(context).apply {
            text = "Délais et onglets"
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 11.5f)
            setTypeface(Typeface.DEFAULT_BOLD)
            setTextColor(Color.parseColor("#334155"))
            layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f)
        }

        val testRecentsBtn = smallActionButton("Voir onglets", fill = "#E6F4F1", textColor = "#0F766E") {
            onOpenRecentsPreviewClicked()
        }.apply {
            layoutParams = LinearLayout.LayoutParams(dp(92), dp(28))
        }

        intervalsHeaderRow.addView(intervalsTitle)
        intervalsHeaderRow.addView(testRecentsBtn)

        val intervalsBox = LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
            ).apply {
                bottomMargin = dp(10)
            }
            setPadding(dp(12), dp(8), dp(10), dp(8))
            background = roundedBox(
                fill = Color.parseColor("#F6F8FA"),
                stroke = Color.parseColor("#E2E8F0"),
                radius = dp(14).toFloat()
            )
        }

        for (idx in 0 until (RecognitionSettings.MAX_TARGETS - 1)) {
            val rowViews = buildIntervalRow(
                initialTitle = "Cible ${idx + 1} vers ${idx + 2}",
                titleColorHex = "#1E293B",
                onStepDelta = { dir ->
                    val current = currentForwardIntervals.getOrNull(idx)?.delaySeconds ?: 0
                    val next = stepDelaySeconds(current, dir)
                    val mutable = currentForwardIntervals.toMutableList()
                    mutable[idx] = mutable[idx].copy(delaySeconds = next)
                    currentForwardIntervals = mutable
                    refreshPopoverTexts()
                    onForwardIntervalDelayChanged(idx, next)
                },
                onToggleRecents = {
                    val current = currentForwardIntervals.getOrNull(idx)?.openRecents ?: false
                    val next = !current
                    val mutable = currentForwardIntervals.toMutableList()
                    mutable[idx] = mutable[idx].copy(openRecents = next)
                    currentForwardIntervals = mutable
                    refreshPopoverTexts()
                    onForwardIntervalRecentsChanged(idx, next)
                }
            )
            forwardIntervalRows[idx] = rowViews
            intervalsBox.addView(rowViews.row)
        }

        val retDivider = horizontalDivider(topMarginDp = 6, bottomMarginDp = 6)
        intervalsBox.addView(retDivider)

        val retViews = buildIntervalRow(
            initialTitle = "Reprise $currentTargetCount vers 1",
            titleColorHex = "#0F766E",
            onStepDelta = { dir ->
                val next = stepDelaySeconds(currentReturnInterval.delaySeconds, dir)
                currentReturnInterval = currentReturnInterval.copy(delaySeconds = next)
                refreshPopoverTexts()
                onReturnIntervalDelayChanged(next)
            },
            onToggleRecents = {
                val next = !currentReturnInterval.openRecents
                currentReturnInterval = currentReturnInterval.copy(openRecents = next)
                refreshPopoverTexts()
                onReturnIntervalRecentsChanged(next)
            }
        )
        returnIntervalViews = retViews
        intervalsBox.addView(retViews.row)

        multiContainer.addView(target1Box)
        multiContainer.addView(intervalsHeaderRow)
        multiContainer.addView(intervalsBox)

        val swipeBox = buildScrollSettingsBox()

        val speedBox = LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
            ).apply {
                bottomMargin = dp(10)
            }
            setPadding(dp(12), dp(10), dp(12), dp(10))
            background = roundedBox(
                fill = Color.parseColor("#F6F8FA"),
                stroke = Color.parseColor("#E2E8F0"),
                radius = dp(14).toFloat()
            )
        }

        val title = TextView(context).apply {
            text = "Cadence Cible 1"
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 11.5f)
            setTypeface(Typeface.DEFAULT_BOLD)
            setTextColor(Color.parseColor("#334155"))
        }

        val rateText = TextView(context).apply {
            text = "7 500 / j"
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 15.5f)
            setTypeface(Typeface.MONOSPACE, Typeface.BOLD)
            setTextColor(Color.parseColor("#0F172A"))
            setPadding(0, dp(2), 0, 0)
        }
        popoverRateText = rateText

        val intervalText = TextView(context).apply {
            text = "1 clic / 2,0 s - Continu"
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 11f)
            setTextColor(Color.parseColor("#0F766E"))
            setPadding(0, dp(2), 0, dp(8))
        }
        popoverIntervalText = intervalText

        val stepRow = LinearLayout(context).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }

        val minusBtn = smallActionButton("-500", fill = "#FFFFFF", textColor = "#0F172A") {
            val next = (currentDailyRate - 500).coerceIn(500, 10_000)
            onPaceChanged(next)
        }.apply {
            layoutParams = LinearLayout.LayoutParams(0, dp(32), 1f).apply {
                marginEnd = dp(4)
            }
        }

        val plusBtn = smallActionButton("+500", fill = "#E6F4F1", textColor = "#0F766E") {
            val next = (currentDailyRate + 500).coerceIn(500, 10_000)
            onPaceChanged(next)
        }.apply {
            layoutParams = LinearLayout.LayoutParams(0, dp(32), 1f).apply {
                marginStart = dp(4)
            }
        }

        stepRow.addView(minusBtn)
        stepRow.addView(plusBtn)

        val presetsRow = LinearLayout(context).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(0, dp(6), 0, 0)
        }

        listOf(3000 to "3k", 5000 to "5k", 8000 to "8k", 10_000 to "10k").forEachIndexed { idx, (value, label) ->
            val btn = smallActionButton(label, fill = "#FFFFFF", textColor = "#1E293B") {
                onPaceChanged(value)
            }.apply {
                layoutParams = LinearLayout.LayoutParams(0, dp(30), 1f).apply {
                    if (idx > 0) marginStart = dp(4)
                }
            }
            presetsRow.addView(btn)
        }

        speedBox.addView(title)
        speedBox.addView(rateText)
        speedBox.addView(intervalText)
        speedBox.addView(stepRow)
        speedBox.addView(presetsRow)

        val footerRow = LinearLayout(context).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(0, dp(2), 0, 0)
        }

        val resetBtn = smallActionButton("Réinitialiser", fill = "#EEF2F6", textColor = "#475569") {
            onResetCounterClicked()
        }.apply {
            layoutParams = LinearLayout.LayoutParams(0, dp(34), 1f).apply {
                marginEnd = dp(6)
            }
        }

        val okBtn = smallActionButton("Fermer", fill = "#0F172A", textColor = "#FFFFFF") {
            setSpeedPopoverVisible(false)
        }.apply {
            layoutParams = LinearLayout.LayoutParams(dp(84), dp(34))
        }

        footerRow.addView(resetBtn)
        footerRow.addView(okBtn)

        videoSection.addView(targetTitle)
        videoSection.addView(countRow)
        videoSection.addView(mDesc)
        videoSection.addView(multiContainer)
        videoSection.addView(speedBox)

        scrollSettingsBox = swipeBox

        inner.addView(headerRow)
        inner.addView(modeTabRow)
        inner.addView(smartSection)
        inner.addView(videoSection)
        inner.addView(swipeBox)
        inner.addView(footerRow)

        scrollView.addView(inner)
        card.addView(scrollView)
        return card
    }

    private fun buildSmartAutoSection(): LinearLayout {
        val section = LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
            visibility = if (currentRobotMode == RobotMode.SMART_AUTO) View.VISIBLE else View.GONE
        }

        val infoBox = LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
            ).apply {
                bottomMargin = dp(10)
            }
            setPadding(dp(12), dp(12), dp(12), dp(12))
            background = roundedBox(
                fill = Color.parseColor("#F1F5F9"),
                stroke = Color.parseColor("#CBD5E1"),
                radius = dp(14).toFloat()
            )
        }

        val infoTitle = TextView(context).apply {
            text = "Tâches automatiques API"
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 12.5f)
            setTypeface(Typeface.DEFAULT_BOLD)
            setTextColor(Color.parseColor("#0F172A"))
        }

        val infoDesc = TextView(context).apply {
            text = "Récupère et valide les tâches PR.social en arrière-plan, ouvre uniquement Instagram ou TikTok."
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 11f)
            setTextColor(Color.parseColor("#475569"))
            setPadding(0, dp(4), 0, dp(10))
        }
        smartAutoDescText = infoDesc

        val statusCard = LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(10), dp(8), dp(10), dp(8))
            background = roundedBox(
                fill = Color.parseColor("#FFFFFF"),
                stroke = Color.parseColor("#DCE4EE"),
                radius = dp(10).toFloat()
            )
        }

        val statusCaption = TextView(context).apply {
            text = "Situation actuelle"
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 10f)
            setTypeface(Typeface.DEFAULT_BOLD)
            setTextColor(Color.parseColor("#64748B"))
        }

        val statusTxt = TextView(context).apply {
            text = currentSmartStatusText
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 11.5f)
            setTypeface(Typeface.DEFAULT_BOLD)
            setTextColor(Color.parseColor("#0F172A"))
            setPadding(0, dp(2), 0, 0)
        }
        smartAutoStatusText = statusTxt

        val limitsTxt = TextView(context).apply {
            text = currentPrSocialLimitsSummary
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 10f)
            setTypeface(Typeface.MONOSPACE, Typeface.BOLD)
            setTextColor(Color.parseColor("#475569"))
            setPadding(0, dp(4), 0, 0)
            visibility = if (currentPrSocialLimitsSummary.isNotBlank()) View.VISIBLE else View.GONE
        }
        smartAutoLimitsText = limitsTxt

        statusCard.addView(statusCaption)
        statusCard.addView(statusTxt)
        statusCard.addView(limitsTxt)

        infoBox.addView(infoTitle)
        infoBox.addView(infoDesc)
        infoBox.addView(statusCard)

        val settingsBox = LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
            ).apply {
                bottomMargin = dp(10)
            }
            setPadding(dp(12), dp(10), dp(10), dp(10))
            background = roundedBox(
                fill = Color.parseColor("#F6F8FA"),
                stroke = Color.parseColor("#E2E8F0"),
                radius = dp(14).toFloat()
            )
        }

        val cadenceRow = LinearLayout(context).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }

        val cadenceLabel = TextView(context).apply {
            text = "Cadence minimale"
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 11.5f)
            setTypeface(Typeface.DEFAULT_BOLD)
            setTextColor(Color.parseColor("#1E293B"))
            layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f)
        }

        val cadMinusBtn = smallActionButton("-", fill = "#FFFFFF", textColor = "#0F172A") {
            val next = (currentSmartCadenceSeconds - 1).coerceIn(0, 15)
            currentSmartCadenceSeconds = next
            refreshPopoverTexts()
            onSmartAutoCadenceChanged(next)
        }.apply {
            layoutParams = LinearLayout.LayoutParams(dp(30), dp(30))
        }

        val cadVal = TextView(context).apply {
            text = if (currentSmartCadenceSeconds == 0) "Fluide" else "${currentSmartCadenceSeconds}s"
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 11.5f)
            setTypeface(Typeface.MONOSPACE, Typeface.BOLD)
            setTextColor(Color.parseColor("#0F172A"))
            gravity = Gravity.CENTER
            layoutParams = LinearLayout.LayoutParams(dp(48), LinearLayout.LayoutParams.WRAP_CONTENT)
        }
        smartAutoCadenceText = cadVal

        val cadPlusBtn = smallActionButton("+", fill = "#DBEAFE", textColor = "#1D4ED8") {
            val next = (currentSmartCadenceSeconds + 1).coerceIn(0, 15)
            currentSmartCadenceSeconds = next
            refreshPopoverTexts()
            onSmartAutoCadenceChanged(next)
        }.apply {
            layoutParams = LinearLayout.LayoutParams(dp(30), dp(30))
        }

        cadenceRow.addView(cadenceLabel)
        cadenceRow.addView(cadMinusBtn)
        cadenceRow.addView(cadVal)
        cadenceRow.addView(cadPlusBtn)

        val sep = horizontalDivider(topMarginDp = 8, bottomMarginDp = 8)

        val subRow = LinearLayout(context).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }

        val subLabel = TextView(context).apply {
            text = "Filtre des tâches"
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 11.5f)
            setTypeface(Typeface.DEFAULT_BOLD)
            setTextColor(Color.parseColor("#1E293B"))
            layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f)
        }

        val subToggleBtn = smallActionButton("Toutes", fill = "#FFFFFF", textColor = "#475569") {
            val nextMode = currentPrTaskFilterMode.next()
            currentPrTaskFilterMode = nextMode
            currentSmartSubscriptionOnly = (nextMode == PrTaskFilterMode.FOLLOW_ONLY)
            refreshPopoverTexts()
            onPrSocialTaskFilterModeChanged(nextMode)
        }.apply {
            layoutParams = LinearLayout.LayoutParams(dp(106), dp(30))
        }
        smartAutoSubToggleBtn = subToggleBtn

        subRow.addView(subLabel)
        subRow.addView(subToggleBtn)

        val sep2 = horizontalDivider(topMarginDp = 8, bottomMarginDp = 8)

        val apiRow = LinearLayout(context).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }

        val apiLabel = TextView(context).apply {
            text = "Clé API PR.social"
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 11.5f)
            setTypeface(Typeface.DEFAULT_BOLD)
            setTextColor(Color.parseColor("#1E293B"))
            layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f)
        }

        val apiConfigBtn = smallActionButton("Config", fill = "#E2E8F0", textColor = "#334155") {
            setSpeedPopoverVisible(false)
            onOpenPrApiConfigClicked()
        }.apply {
            layoutParams = LinearLayout.LayoutParams(dp(92), dp(30))
        }
        smartAutoPrApiConfigBtn = apiConfigBtn

        apiRow.addView(apiLabel)
        apiRow.addView(apiConfigBtn)

        val sepCap = horizontalDivider(topMarginDp = 8, bottomMarginDp = 8)

        val capRow = LinearLayout(context).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }

        val capLabel = TextView(context).apply {
            text = "Plafond / jour"
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 11.5f)
            setTypeface(Typeface.DEFAULT_BOLD)
            setTextColor(Color.parseColor("#1E293B"))
            layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f)
        }

        val capMinusBtn = smallActionButton("-", fill = "#FFFFFF", textColor = "#0F172A") {
            val next = (currentPrSocialDailyCap - 10).coerceIn(0, 2000)
            currentPrSocialDailyCap = next
            refreshPopoverTexts()
            onPrSocialDailyCapChanged(next)
        }.apply {
            layoutParams = LinearLayout.LayoutParams(dp(30), dp(30))
        }

        val capVal = TextView(context).apply {
            text = if (currentPrSocialDailyCap <= 0) {
                "${currentPrSocialDailyCount}/∞"
            } else {
                "${currentPrSocialDailyCount}/${currentPrSocialDailyCap}"
            }
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 10.5f)
            setTypeface(Typeface.MONOSPACE, Typeface.BOLD)
            setTextColor(Color.parseColor("#0F172A"))
            gravity = Gravity.CENTER
            layoutParams = LinearLayout.LayoutParams(dp(58), LinearLayout.LayoutParams.WRAP_CONTENT)
        }
        smartAutoDailyCapText = capVal

        val capPlusBtn = smallActionButton("+", fill = "#DBEAFE", textColor = "#1D4ED8") {
            val next = (currentPrSocialDailyCap + 10).coerceIn(0, 2000)
            currentPrSocialDailyCap = next
            refreshPopoverTexts()
            onPrSocialDailyCapChanged(next)
        }.apply {
            layoutParams = LinearLayout.LayoutParams(dp(30), dp(30))
        }

        capRow.addView(capLabel)
        capRow.addView(capMinusBtn)
        capRow.addView(capVal)
        capRow.addView(capPlusBtn)

        settingsBox.addView(cadenceRow)
        settingsBox.addView(sep)
        settingsBox.addView(subRow)
        settingsBox.addView(sepCap)
        settingsBox.addView(capRow)
        settingsBox.addView(sep2)
        settingsBox.addView(apiRow)

        section.addView(infoBox)
        section.addView(settingsBox)
        return section
    }

    private fun buildScrollSettingsBox(): LinearLayout {
        val box = LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
            ).apply {
                bottomMargin = dp(10)
            }
            setPadding(dp(12), dp(10), dp(10), dp(10))
            background = roundedBox(
                fill = Color.parseColor("#F6F8FA"),
                stroke = Color.parseColor("#E2E8F0"),
                radius = dp(14).toFloat()
            )
        }

        val headerRow = LinearLayout(context).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }

        val headerLabel = TextView(context).apply {
            text = "Défilement"
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 11.5f)
            setTypeface(Typeface.DEFAULT_BOLD)
            setTextColor(Color.parseColor("#1E293B"))
            layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f)
        }

        val toggleBtn = smallActionButton("Actif", fill = "#0F766E", textColor = "#FFFFFF") {
            val next = !currentSwipeEnabled
            currentSwipeEnabled = next
            refreshPopoverTexts()
            onSwipeEnabledChanged(next)
        }.apply {
            layoutParams = LinearLayout.LayoutParams(dp(78), dp(30))
        }
        swipeToggleBtn = toggleBtn

        headerRow.addView(headerLabel)
        headerRow.addView(toggleBtn)

        val subBox = LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
            visibility = if (currentSwipeEnabled) View.VISIBLE else View.GONE
        }
        swipeControlsSubBox = subBox

        val sep = horizontalDivider(topMarginDp = 8, bottomMarginDp = 8)

        val dirRow = LinearLayout(context).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(0, 0, 0, dp(8))
        }

        val upBtn = smallActionButton("Haut", fill = "#0F766E", textColor = "#FFFFFF") {
            currentSwipeDirection = ScrollDirection.UP
            refreshPopoverTexts()
            onSwipeDirectionChanged(ScrollDirection.UP)
        }.apply {
            layoutParams = LinearLayout.LayoutParams(0, dp(30), 1f).apply {
                marginEnd = dp(4)
            }
        }
        swipeDirUpBtn = upBtn

        val leftBtn = smallActionButton("Gauche", fill = "#FFFFFF", textColor = "#475569") {
            currentSwipeDirection = ScrollDirection.LEFT
            refreshPopoverTexts()
            onSwipeDirectionChanged(ScrollDirection.LEFT)
        }.apply {
            layoutParams = LinearLayout.LayoutParams(0, dp(30), 1f).apply {
                marginEnd = dp(4)
            }
        }
        swipeDirLeftBtn = leftBtn

        val rightBtn = smallActionButton("Droite", fill = "#FFFFFF", textColor = "#475569") {
            currentSwipeDirection = ScrollDirection.RIGHT
            refreshPopoverTexts()
            onSwipeDirectionChanged(ScrollDirection.RIGHT)
        }.apply {
            layoutParams = LinearLayout.LayoutParams(0, dp(30), 1f)
        }
        swipeDirRightBtn = rightBtn

        dirRow.addView(upBtn)
        dirRow.addView(leftBtn)
        dirRow.addView(rightBtn)

        val distRow = LinearLayout(context).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }

        val distLabel = TextView(context).apply {
            text = "Amplitude"
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 11.5f)
            setTypeface(Typeface.DEFAULT_BOLD)
            setTextColor(Color.parseColor("#475569"))
            layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f)
        }

        val distMinusBtn = smallActionButton("-", fill = "#FFFFFF", textColor = "#0F172A") {
            val next = (currentSwipeDistancePercent - 5).coerceIn(25, 80)
            currentSwipeDistancePercent = next
            refreshPopoverTexts()
            onSwipeDistanceChanged(next)
        }.apply {
            layoutParams = LinearLayout.LayoutParams(dp(30), dp(30))
        }

        val distVal = TextView(context).apply {
            text = "${currentSwipeDistancePercent}%"
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 12f)
            setTypeface(Typeface.MONOSPACE, Typeface.BOLD)
            setTextColor(Color.parseColor("#0F766E"))
            gravity = Gravity.CENTER
            layoutParams = LinearLayout.LayoutParams(dp(44), LinearLayout.LayoutParams.WRAP_CONTENT)
        }
        swipeDistValueText = distVal

        val distPlusBtn = smallActionButton("+", fill = "#E6F4F1", textColor = "#0F766E") {
            val next = (currentSwipeDistancePercent + 5).coerceIn(25, 80)
            currentSwipeDistancePercent = next
            refreshPopoverTexts()
            onSwipeDistanceChanged(next)
        }.apply {
            layoutParams = LinearLayout.LayoutParams(dp(30), dp(30))
        }

        distRow.addView(distLabel)
        distRow.addView(distMinusBtn)
        distRow.addView(distVal)
        distRow.addView(distPlusBtn)

        subBox.addView(sep)
        subBox.addView(dirRow)
        subBox.addView(distRow)

        box.addView(headerRow)
        box.addView(subBox)
        return box
    }

    private fun buildIntervalRow(
        initialTitle: String,
        titleColorHex: String,
        onStepDelta: (Int) -> Unit,
        onToggleRecents: () -> Unit
    ): IntervalRowViews {
        val row = LinearLayout(context).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(0, dp(3), 0, dp(3))
        }

        val label = TextView(context).apply {
            text = initialTitle
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 10.8f)
            setTypeface(Typeface.DEFAULT_BOLD)
            setTextColor(Color.parseColor(titleColorHex))
            layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f)
            maxLines = 1
        }

        val minusBtn = smallActionButton("-", fill = "#FFFFFF", textColor = "#0F172A") {
            onStepDelta(-1)
        }.apply {
            layoutParams = LinearLayout.LayoutParams(dp(26), dp(28))
        }

        val delayTxt = TextView(context).apply {
            text = "0s"
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 11.2f)
            setTypeface(Typeface.MONOSPACE, Typeface.BOLD)
            setTextColor(Color.parseColor("#1D4ED8"))
            gravity = Gravity.CENTER
            layoutParams = LinearLayout.LayoutParams(dp(36), LinearLayout.LayoutParams.WRAP_CONTENT)
            maxLines = 1
        }

        val plusBtn = smallActionButton("+", fill = "#DBEAFE", textColor = "#1D4ED8") {
            onStepDelta(1)
        }.apply {
            layoutParams = LinearLayout.LayoutParams(dp(26), dp(28)).apply {
                marginEnd = dp(4)
            }
        }

        val recentsBtn = smallActionButton("Onglets", fill = "#FFFFFF", textColor = "#475569") {
            onToggleRecents()
        }.apply {
            layoutParams = LinearLayout.LayoutParams(dp(64), dp(28))
        }

        row.addView(label)
        row.addView(minusBtn)
        row.addView(delayTxt)
        row.addView(plusBtn)
        row.addView(recentsBtn)

        return IntervalRowViews(
            row = row,
            titleText = label,
            delayValueText = delayTxt,
            recentsBtn = recentsBtn
        )
    }

    private fun stepDelaySeconds(current: Int, direction: Int): Int {
        val step = if (direction < 0) {
            when {
                current <= 15 -> 1
                current <= 60 -> 5
                else -> 30
            }
        } else {
            when {
                current < 15 -> 1
                current < 60 -> 5
                else -> 30
            }
        }
        return (current + direction * step).coerceIn(0, 600)
    }

    private fun horizontalDivider(topMarginDp: Int, bottomMarginDp: Int): View =
        View(context).apply {
            layoutParams = LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, dp(1)).apply {
                topMargin = dp(topMarginDp)
                bottomMargin = dp(bottomMarginDp)
            }
            setBackgroundColor(Color.parseColor("#E2E8F0"))
        }

    private fun formatWaitShort(seconds: Int): String = when {
        seconds < 60 -> "${seconds}s"
        seconds % 60 == 0 -> "${seconds / 60}min"
        else -> String.format(Locale.US, "%dm%02d", seconds / 60, seconds % 60)
    }

    private fun formatCountdownCompact(seconds: Int): String =
        if (seconds < 60) {
            "${seconds}s"
        } else {
            String.format(Locale.US, "%d:%02d", seconds / 60, seconds % 60)
        }

    private fun smallActionButton(
        label: String,
        fill: String,
        textColor: String,
        onClick: () -> Unit
    ): Button = Button(context).apply {
        text = label
        isAllCaps = false
        includeFontPadding = false
        stateListAnimator = null
        setTextSize(TypedValue.COMPLEX_UNIT_SP, 11f)
        setTypeface(Typeface.DEFAULT_BOLD)
        setTextColor(Color.parseColor(textColor))
        background = pillDrawable(Color.parseColor(fill), dp(8).toFloat())
        setPadding(dp(5), 0, dp(5), 0)
        minimumHeight = dp(26)
        minHeight = dp(26)
        minimumWidth = 0
        minWidth = 0
        setOnClickListener { onClick() }
    }

    private fun formatShortRate(rate: Int): String =
        if (rate % 1000 == 0) {
            "${rate / 1000}k"
        } else {
            String.format(Locale.US, "%.1fk", rate / 1000f)
        }

    private fun formatSpacedRate(rate: Int): String {
        val thousands = rate / 1000
        val rem = rate % 1000
        return if (thousands > 0) {
            String.format(Locale.US, "%d %03d", thousands, rem)
        } else {
            rate.toString()
        }
    }

    @SuppressLint("ClickableViewAccessibility")
    private fun attachDragListener(
        handleView: View,
        rootView: View,
        params: WindowManager.LayoutParams,
        onTap: (() -> Unit)?
    ) {
        val touchSlop = ViewConfiguration.get(context).scaledTouchSlop
        var initialX = 0
        var initialY = 0
        var initialTouchX = 0f
        var initialTouchY = 0f
        var dragging = false

        handleView.setOnTouchListener { _, event ->
            when (event.action) {
                MotionEvent.ACTION_DOWN -> {
                    initialX = params.x
                    initialY = params.y
                    initialTouchX = event.rawX
                    initialTouchY = event.rawY
                    dragging = false
                    true
                }
                MotionEvent.ACTION_MOVE -> {
                    val dx = (event.rawX - initialTouchX).roundToInt()
                    val dy = (event.rawY - initialTouchY).roundToInt()
                    if (abs(dx) > touchSlop || abs(dy) > touchSlop) {
                        dragging = true
                    }
                    if (dragging) {
                        params.x = (initialX + dx).coerceAtLeast(0)
                        params.y = (initialY + dy).coerceAtLeast(0)
                        runCatching { windowManager.updateViewLayout(rootView, params) }
                    }
                    true
                }
                MotionEvent.ACTION_UP -> {
                    if (!dragging) {
                        onTap?.invoke()
                    }
                    true
                }
                else -> dragging
            }
        }
    }

    private fun readScreenDimensions(): Pair<Int, Int> {
        return if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            val bounds = windowManager.currentWindowMetrics.bounds
            bounds.width().coerceAtLeast(360) to bounds.height().coerceAtLeast(640)
        } else {
            @Suppress("DEPRECATION")
            val metrics = DisplayMetrics()
            @Suppress("DEPRECATION")
            windowManager.defaultDisplay.getRealMetrics(metrics)
            metrics.widthPixels.coerceAtLeast(360) to metrics.heightPixels.coerceAtLeast(640)
        }
    }

    private fun pillDrawable(color: Int, radius: Float): GradientDrawable =
        GradientDrawable().apply {
            setColor(color)
            cornerRadius = radius
        }

    private fun roundedBox(fill: Int, stroke: Int, radius: Float): GradientDrawable =
        GradientDrawable().apply {
            setColor(fill)
            cornerRadius = radius
            setStroke(dp(1), stroke)
        }

    private fun dp(value: Int): Int =
        TypedValue.applyDimension(
            TypedValue.COMPLEX_UNIT_DIP,
            value.toFloat(),
            context.resources.displayMetrics
        ).roundToInt()

    companion object {
        val TARGET_COLORS = intArrayOf(
            Color.parseColor("#2E6F4E"), // 1 : Vert
            Color.parseColor("#2563EB"), // 2 : Bleu
            Color.parseColor("#9333EA"), // 3 : Violet
            Color.parseColor("#D97706"), // 4 : Ambre
            Color.parseColor("#0D9488"), // 5 : Turquoise
            Color.parseColor("#DB2777"), // 6 : Rose
            Color.parseColor("#4F46E5"), // 7 : Indigo
            Color.parseColor("#0284C7")  // 8 : Cyan
        )

        val DEFAULT_TARGET_FRACTIONS = arrayOf(
            0.86f to 0.62f,
            0.50f to 0.44f,
            0.24f to 0.34f,
            0.74f to 0.34f,
            0.24f to 0.56f,
            0.50f to 0.70f,
            0.76f to 0.56f,
            0.50f to 0.24f
        )
    }
}

private class MaxHeightScrollView(
    context: Context,
    private val maxHeightPx: Int
) : ScrollView(context) {
    override fun onMeasure(widthMeasureSpec: Int, heightMeasureSpec: Int) {
        val cappedHeightSpec = MeasureSpec.makeMeasureSpec(maxHeightPx, MeasureSpec.AT_MOST)
        super.onMeasure(widthMeasureSpec, cappedHeightSpec)
    }
}

/**
 * Bouton circulaire vectoriel sans texte (▶ Démarrer, ⏸ Pause, ✓ Confirmer, ✕ Annuler).
 */
private class CircleActionIconView(context: Context) : View(context) {

    enum class Mode { PLAY, PAUSE, CONFIRM, CANCEL }

    private var mode: Mode = Mode.PLAY

    private val circlePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.FILL
        color = Color.parseColor("#2E6F4E")
    }

    private val glyphPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.FILL
        color = Color.WHITE
        strokeCap = Paint.Cap.ROUND
        strokeJoin = Paint.Join.ROUND
    }

    private val path = Path()
    private val rect = RectF()

    fun setIconMode(
        mode: Mode,
        fillColor: Int,
        glyphColor: Int,
        enabled: Boolean
    ) {
        this.mode = mode
        circlePaint.color = fillColor
        glyphPaint.color = glyphColor
        isEnabled = enabled
        alpha = if (enabled) 1.0f else 0.36f
        invalidate()
    }

    override fun onDraw(canvas: Canvas) {
        super.onDraw(canvas)
        val cx = width / 2f
        val cy = height / 2f
        val radius = minOf(width, height) / 2f
        canvas.drawCircle(cx, cy, radius, circlePaint)

        when (mode) {
            Mode.PLAY -> {
                glyphPaint.style = Paint.Style.FILL
                val r = radius * 0.42f
                path.reset()
                path.moveTo(cx - r * 0.45f, cy - r * 0.85f)
                path.lineTo(cx + r * 0.95f, cy)
                path.lineTo(cx - r * 0.45f, cy + r * 0.85f)
                path.close()
                canvas.drawPath(path, glyphPaint)
            }
            Mode.PAUSE -> {
                glyphPaint.style = Paint.Style.FILL
                val barW = radius * 0.22f
                val barH = radius * 0.78f
                val gap = radius * 0.16f
                val corner = barW / 2f
                rect.set(cx - gap - barW, cy - barH / 2f, cx - gap, cy + barH / 2f)
                canvas.drawRoundRect(rect, corner, corner, glyphPaint)
                rect.set(cx + gap, cy - barH / 2f, cx + gap + barW, cy + barH / 2f)
                canvas.drawRoundRect(rect, corner, corner, glyphPaint)
            }
            Mode.CONFIRM -> {
                glyphPaint.style = Paint.Style.STROKE
                glyphPaint.strokeWidth = radius * 0.20f
                path.reset()
                path.moveTo(cx - radius * 0.36f, cy + radius * 0.02f)
                path.lineTo(cx - radius * 0.08f, cy + radius * 0.30f)
                path.lineTo(cx + radius * 0.38f, cy - radius * 0.26f)
                canvas.drawPath(path, glyphPaint)
            }
            Mode.CANCEL -> {
                glyphPaint.style = Paint.Style.STROKE
                glyphPaint.strokeWidth = radius * 0.18f
                val d = radius * 0.28f
                canvas.drawLine(cx - d, cy - d, cx + d, cy + d, glyphPaint)
                canvas.drawLine(cx + d, cy - d, cx - d, cy + d, glyphPaint)
            }
        }
    }
}

/**
 * Icône vectorielle de curseurs pour ouvrir ou fermer le panneau de contrôle.
 */
private class SettingsSlidersGlyphView(context: Context) : View(context) {
    private val linePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.parseColor("#334155")
        style = Paint.Style.STROKE
        strokeWidth = 4.2f
        strokeCap = Paint.Cap.ROUND
    }
    private val knobPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.parseColor("#0F172A")
        style = Paint.Style.FILL
    }

    override fun onDraw(canvas: Canvas) {
        super.onDraw(canvas)
        val w = width.toFloat()
        val h = height.toFloat()
        val left = w * 0.25f
        val right = w * 0.75f
        val topY = h * 0.36f
        val botY = h * 0.64f
        val knobR = minOf(w, h) * 0.085f

        canvas.drawLine(left, topY, right, topY, linePaint)
        canvas.drawLine(left, botY, right, botY, linePaint)
        canvas.drawCircle(left + (right - left) * 0.68f, topY, knobR, knobPaint)
        canvas.drawCircle(left + (right - left) * 0.32f, botY, knobR, knobPaint)
    }
}

/**
 * Petite croix vectorielle discrète pour fermer le panneau.
 */
private class CloseGlyphView(context: Context) : View(context) {
    private val paint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.parseColor("#64748B")
        style = Paint.Style.STROKE
        strokeWidth = 4.5f
        strokeCap = Paint.Cap.ROUND
    }

    override fun onDraw(canvas: Canvas) {
        super.onDraw(canvas)
        val cx = width / 2f
        val cy = height / 2f
        val d = minOf(width, height) * 0.20f
        canvas.drawLine(cx - d, cy - d, cx + d, cy + d, paint)
        canvas.drawLine(cx + d, cy - d, cx - d, cy + d, paint)
    }
}

/**
 * Petite cible circulaire numérotée ("1" à "6") capable d'atteindre tous les bords.
 */
private class TargetReticleView(
    context: Context,
    private val badgeLabel: String,
    private val baseColor: Int
) : View(context) {

    private var highlighted = false

    private val fillPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.argb(46, Color.red(baseColor), Color.green(baseColor), Color.blue(baseColor))
        style = Paint.Style.FILL
    }

    private val outerHaloPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.argb(235, 255, 255, 255)
        style = Paint.Style.STROKE
        strokeWidth = 6f
    }

    private val ringPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = baseColor
        style = Paint.Style.STROKE
        strokeWidth = 4f
    }

    private val crossPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = baseColor
        style = Paint.Style.STROKE
        strokeWidth = 2.6f
    }

    private val centerDotPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = baseColor
        style = Paint.Style.FILL
    }

    private val badgeBgPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = baseColor
        style = Paint.Style.FILL
    }

    private val badgeTextPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.WHITE
        textSize = 20f
        typeface = Typeface.DEFAULT_BOLD
        textAlign = Paint.Align.CENTER
    }

    fun setHighlightPrompt(active: Boolean) {
        if (highlighted == active) return
        highlighted = active
        val accent = if (active) Color.parseColor("#F59E0B") else baseColor
        ringPaint.color = accent
        crossPaint.color = accent
        centerDotPaint.color = accent
        badgeBgPaint.color = accent
        fillPaint.color = Color.argb(
            if (active) 74 else 46,
            Color.red(accent),
            Color.green(accent),
            Color.blue(accent)
        )
        invalidate()
    }

    override fun onDraw(canvas: Canvas) {
        super.onDraw(canvas)
        val cx = width / 2f
        val cy = height / 2f
        val r = (minOf(width, height) / 2f) - 6f

        canvas.drawCircle(cx, cy, r, fillPaint)
        canvas.drawCircle(cx, cy, r, outerHaloPaint)
        canvas.drawCircle(cx, cy, r, ringPaint)

        canvas.drawLine(cx - r * 0.55f, cy, cx - 4f, cy, crossPaint)
        canvas.drawLine(cx + 4f, cy, cx + r * 0.55f, cy, crossPaint)
        canvas.drawLine(cx, cy - r * 0.55f, cx, cy - 4f, crossPaint)
        canvas.drawLine(cx, cy + 4f, cx, cy + r * 0.55f, crossPaint)

        canvas.drawCircle(cx, cy, 3.2f, centerDotPaint)

        val badgeR = r * 0.44f
        val bx = cx + r * 0.68f
        val by = cy - r * 0.68f
        canvas.drawCircle(bx, by, badgeR, badgeBgPaint)
        val textOffset = (badgeTextPaint.descent() + badgeTextPaint.ascent()) / 2f
        canvas.drawText(badgeLabel, bx, by - textOffset, badgeTextPaint)
    }
}

/**
 * Miniature du bouton orange circulaire avec cœur blanc pour identifier l'option dans le panneau.
 */
private class OrangeHeartBadgeView(context: Context) : View(context) {
    private val circlePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.parseColor("#FF7300")
        style = Paint.Style.FILL
    }
    private val heartPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.WHITE
        style = Paint.Style.FILL
    }
    private val heartPath = Path()

    override fun onDraw(canvas: Canvas) {
        super.onDraw(canvas)
        val cx = width / 2f
        val cy = height / 2f
        val r = minOf(width, height) / 2f
        canvas.drawCircle(cx, cy, r, circlePaint)

        val hs = r * 0.56f
        heartPath.reset()
        heartPath.moveTo(cx, cy + hs * 0.72f)
        heartPath.cubicTo(
            cx - hs * 1.1f, cy + hs * 0.05f,
            cx - hs * 0.95f, cy - hs * 0.85f,
            cx, cy - hs * 0.25f
        )
        heartPath.cubicTo(
            cx + hs * 0.95f, cy - hs * 0.85f,
            cx + hs * 1.1f, cy + hs * 0.05f,
            cx, cy + hs * 0.72f
        )
        heartPath.close()
        canvas.drawPath(heartPath, heartPaint)
    }
}
