package com.example.automation

import android.accessibilityservice.AccessibilityService
import android.accessibilityservice.GestureDescription
import android.app.Notification
import android.content.Context
import android.content.Intent
import android.graphics.Bitmap
import android.graphics.Path
import android.os.Build
import android.os.SystemClock
import android.util.DisplayMetrics
import android.view.Display
import android.view.WindowManager
import android.view.accessibility.AccessibilityEvent
import android.view.accessibility.AccessibilityNodeInfo
import android.view.accessibility.AccessibilityWindowInfo
import android.widget.Toast
import androidx.annotation.RequiresApi
import java.text.Normalizer
import java.util.Locale
import com.example.capture.FloatingOverlayController
import com.example.capture.LiveCaptureCoordinator
import com.example.capture.LiveCaptureStatus
import com.example.storage.MicroTaskAction
import com.example.storage.MicroTaskStep
import com.example.storage.RecognitionSettings
import com.example.storage.RobotMode
import com.example.storage.ScrollDirection
import com.example.storage.SettingsRepository
import com.example.storage.TargetIntervalConfig
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.asExecutor
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import kotlin.coroutines.resume

/**
 * Service d'accessibilité unique gérant :
 * - Le panneau flottant et jusqu'à 6 cibles (TYPE_ACCESSIBILITY_OVERLAY).
 * - L'ouverture des onglets récents (GLOBAL_ACTION_RECENTS) activable dans n'importe quel intervalle.
 * - Les temps d'attente personnalisés entre chaque paire de cibles et avant la reprise de Cible 1.
 * - La détection du bouton orange/blanc sur Cible 1 (attente 5 s avant Cible 2 sur Android 11+).
 * - La détection de "Toutes les places sont prises" après clic sur Cible 1 pour passer immédiatement à la tâche suivante et relancer la boucle.
 * - La fermeture stricte : une fois fermé via ✕, le panneau et la boucle restent coupés et ne redémarrent pas seuls.
 */
class AutoGestureAccessibilityService : AccessibilityService() {

    private val serviceScope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    private lateinit var settingsRepository: SettingsRepository
    private var overlayController: FloatingOverlayController? = null
    private var observersJob: Job? = null
    private var loopJob: Job? = null

    @Volatile
    private var lastFullSpotsEventElapsedMs: Long = 0L

    override fun onServiceConnected() {
        super.onServiceConnected()
        settingsRepository = SettingsRepository(applicationContext)
        AutoClickLoopCoordinator.setAccessibilityConnected(true)
        AutoClickLoopCoordinator.registerServiceCallbacks(
            onStart = { startAutomationLoop() },
            onStop = { stopAutomationLoop(reason = "En pause") },
            onShowOverlay = { fromUserLaunch -> showFloatingOverlay(fromUserLaunch) },
            onHideOverlay = { hideFloatingOverlay() }
        )
        startObservingOverlayState()
        // Ne pas rouvrir automatiquement si l'utilisateur a explicitement fermé le panneau
        if (!AutoClickLoopCoordinator.isPanelClosedByUser()) {
            showFloatingOverlay(fromUserLaunch = false)
        }
    }

    override fun onAccessibilityEvent(event: AccessibilityEvent?) {
        if (event == null || loopJob?.isActive != true) return
        val pkg = event.packageName?.toString()
        if (pkg == packageName) return

        val relevantType = event.eventType == AccessibilityEvent.TYPE_NOTIFICATION_STATE_CHANGED ||
            event.eventType == AccessibilityEvent.TYPE_WINDOW_STATE_CHANGED ||
            event.eventType == AccessibilityEvent.TYPE_WINDOW_CONTENT_CHANGED
        if (!relevantType) return

        var matched = event.text.any { FullSpotsDetector.matchesText(it) } ||
            FullSpotsDetector.matchesText(event.contentDescription)

        if (!matched && event.eventType == AccessibilityEvent.TYPE_NOTIFICATION_STATE_CHANGED) {
            val notification = event.parcelableData as? Notification
            val extras = notification?.extras
            if (extras != null) {
                matched = FullSpotsDetector.matchesText(extras.getCharSequence(Notification.EXTRA_TEXT)) ||
                    FullSpotsDetector.matchesText(extras.getCharSequence(Notification.EXTRA_TITLE)) ||
                    FullSpotsDetector.matchesText(extras.getCharSequence(Notification.EXTRA_BIG_TEXT))
            }
        }

        if (matched) {
            lastFullSpotsEventElapsedMs = SystemClock.elapsedRealtime()
        }
    }

    override fun onInterrupt() {
        stopAutomationLoop(reason = "Service interrompu")
    }

    override fun onTaskRemoved(rootIntent: Intent?) {
        stopAutomationLoop(reason = "Application fermée")
        markClosedByUserAndHide()
        super.onTaskRemoved(rootIntent)
    }

    override fun onUnbind(intent: Intent?): Boolean {
        stopAutomationLoop(reason = "Service déconnecté")
        hideFloatingOverlay()
        observersJob?.cancel()
        AutoClickLoopCoordinator.clearServiceCallbacks()
        AutoClickLoopCoordinator.setAccessibilityConnected(false)
        // Si l'utilisateur a désactivé le service dans Accessibilité, permettre la réouverture lors de la réactivation
        if (!AutoClickLoopCoordinator.isAccessibilityEnabledInSystem(applicationContext)) {
            AutoClickLoopCoordinator.setPanelClosedByUser(false)
        }
        return super.onUnbind(intent)
    }

    override fun onDestroy() {
        stopAutomationLoop(reason = "Service arrêté")
        hideFloatingOverlay()
        observersJob?.cancel()
        AutoClickLoopCoordinator.clearServiceCallbacks()
        AutoClickLoopCoordinator.setAccessibilityConnected(false)
        serviceScope.cancel()
        super.onDestroy()
    }

    private fun markClosedByUserAndHide() {
        AutoClickLoopCoordinator.requestStop(closedByUser = true)
        hideFloatingOverlay()
        if (::settingsRepository.isInitialized) {
            serviceScope.launch {
                settingsRepository.updatePanelClosedByUser(true)
            }
        }
    }

    private fun startObservingOverlayState() {
        observersJob?.cancel()
        observersJob = serviceScope.launch {
            combine(
                settingsRepository.settings,
                AutoClickLoopCoordinator.status,
                AutoClickLoopCoordinator.awaitingPositionConfirmation,
                AutoClickLoopCoordinator.batchProgress,
                AutoClickLoopCoordinator.waitRemainingSeconds,
                AutoClickLoopCoordinator.waitPhase,
                AutoClickLoopCoordinator.activeTargetNumber,
                AutoClickLoopCoordinator.nextTargetNumber,
                AutoClickLoopCoordinator.intervalRecentsActive,
                AutoClickLoopCoordinator.statusMessage,
                AutoClickLoopCoordinator.lastError,
                AutoClickLoopCoordinator.prSocialLimitsSummary
            ) { values ->
                OverlayUiSnapshot(
                    settings = values[0] as RecognitionSettings,
                    status = values[1] as LiveCaptureStatus,
                    awaitingPositionConfirmation = values[2] as Boolean,
                    batchProgress = values[3] as Int,
                    waitRemainingSeconds = values[4] as Int,
                    waitPhase = values[5] as AutoClickLoopCoordinator.WaitPhase,
                    activeTargetNumber = values[6] as Int,
                    nextTargetNumber = values[7] as Int,
                    intervalRecentsActive = values[8] as Boolean,
                    statusMessage = values[9] as String,
                    lastError = values[10] as String?,
                    prSocialLimitsSummary = values[11] as String
                )
            }.collectLatest { snapshot ->
                overlayController?.updateLoopState(
                    status = snapshot.status,
                    awaitingPositionConfirmation = snapshot.awaitingPositionConfirmation,
                    accessibilityEnabled = true,
                    robotMode = snapshot.settings.robotMode,
                    smartAutoCadenceSeconds = snapshot.settings.smartAutoCadenceSeconds,
                    smartAutoSubscriptionOnly = snapshot.settings.smartAutoSubscriptionOnly,
                    prSocialApiConfigured = snapshot.settings.prSocialApiToken.isNotBlank(),
                    statusMessage = snapshot.statusMessage,
                    lastError = snapshot.lastError,
                    targetCount = snapshot.settings.targetCount,
                    orangeTriggerEnabled = snapshot.settings.orangeTriggerEnabled,
                    fullSpotsTriggerEnabled = snapshot.settings.fullSpotsTriggerEnabled,
                    target1BatchCount = snapshot.settings.target1BatchCount,
                    forwardIntervals = snapshot.settings.forwardIntervals,
                    returnInterval = snapshot.settings.returnInterval,
                    swipeEnabled = snapshot.settings.swipeEnabled,
                    swipeDirection = snapshot.settings.swipeDirection,
                    swipeDistancePercent = snapshot.settings.swipeDistancePercent,
                    batchProgress = snapshot.batchProgress,
                    waitRemainingSeconds = snapshot.waitRemainingSeconds,
                    waitPhase = snapshot.waitPhase,
                    activeTargetNumber = snapshot.activeTargetNumber,
                    nextTargetNumber = snapshot.nextTargetNumber,
                    intervalRecentsActive = snapshot.intervalRecentsActive,
                    dailyCount = snapshot.settings.dailyClickCount,
                    dailyLimit = snapshot.settings.dailyClickLimit,
                    prSocialDailyCount = snapshot.settings.prSocialDailyCount,
                    prSocialDailyCap = snapshot.settings.prSocialDailyCap,
                    prSocialLimitsSummary = snapshot.prSocialLimitsSummary,
                    prSocialTaskFilterMode = snapshot.settings.prSocialTaskFilterMode
                )
            }
        }
    }

    private data class OverlayUiSnapshot(
        val settings: RecognitionSettings,
        val status: LiveCaptureStatus,
        val awaitingPositionConfirmation: Boolean,
        val batchProgress: Int,
        val waitRemainingSeconds: Int,
        val waitPhase: AutoClickLoopCoordinator.WaitPhase,
        val activeTargetNumber: Int,
        val nextTargetNumber: Int,
        val intervalRecentsActive: Boolean,
        val statusMessage: String,
        val lastError: String?,
        val prSocialLimitsSummary: String
    )

    private fun showFloatingOverlay(fromUserLaunch: Boolean) {
        serviceScope.launch {
            settingsRepository.ensureTodayDate()
            if (fromUserLaunch) {
                AutoClickLoopCoordinator.setPanelClosedByUser(false)
                settingsRepository.updatePanelClosedByUser(false)
            }

            if (AppUpdateChecker.getPendingUpdate(applicationContext) != null) {
                blockForMandatoryUpdate()
                return@launch
            }

            val latest = settingsRepository.settings.first()
            if (!fromUserLaunch && (AutoClickLoopCoordinator.isPanelClosedByUser() || latest.panelClosedByUser)) {
                AutoClickLoopCoordinator.setPanelClosedByUser(true)
                return@launch
            }

            // Vérification automatique en arrière-plan à l'ouverture du panneau
            serviceScope.launch {
                val res = AppUpdateChecker.checkLatestRelease(applicationContext, force = fromUserLaunch)
                if (res is AppUpdateChecker.UpdateCheckResult.UpdateAvailable) {
                    blockForMandatoryUpdate()
                }
            }

            if (overlayController == null) {
                overlayController = FloatingOverlayController(
                    context = this@AutoGestureAccessibilityService,
                    onStartClicked = {
                        serviceScope.launch {
                            val activeMode = settingsRepository.settings.first().robotMode
                            if (activeMode == RobotMode.SMART_AUTO) {
                                AutoClickLoopCoordinator.confirmPositionAndStart(applicationContext)
                            } else {
                                AutoClickLoopCoordinator.beginPositionPrompt(applicationContext)
                            }
                        }
                    },
                    onConfirmStartClicked = {
                        AutoClickLoopCoordinator.confirmPositionAndStart(applicationContext)
                    },
                    onCancelPromptClicked = {
                        AutoClickLoopCoordinator.cancelPositionPrompt()
                    },
                    onStopClicked = {
                        AutoClickLoopCoordinator.requestStop(closedByUser = false)
                    },
                    onRobotModeChanged = { mode ->
                        if (mode == RobotMode.SMART_AUTO) {
                            AutoClickLoopCoordinator.cancelPositionPrompt()
                        }
                        serviceScope.launch {
                            settingsRepository.updateRobotMode(mode)
                        }
                    },
                    onSmartAutoCadenceChanged = { seconds ->
                        serviceScope.launch {
                            settingsRepository.updateSmartAutoCadenceSeconds(seconds)
                        }
                    },
                    onSmartAutoSubscriptionOnlyChanged = { subscriptionOnly ->
                        serviceScope.launch {
                            settingsRepository.updateSmartAutoSubscriptionOnly(subscriptionOnly)
                        }
                    },
                    onPrSocialTaskFilterModeChanged = { mode ->
                        serviceScope.launch {
                            settingsRepository.updatePrSocialTaskFilterMode(mode)
                        }
                    },
                    onPrSocialDailyCapChanged = { cap ->
                        serviceScope.launch {
                            settingsRepository.updatePrSocialDailyCap(cap)
                        }
                    },
                    onOpenPrApiConfigClicked = {
                        openPrSocialApiConfigActivity()
                    },
                    onPaceChanged = { newRate ->
                        serviceScope.launch {
                            settingsRepository.updateDailyClickLimit(newRate)
                        }
                    },
                    onTargetCountChanged = { count ->
                        serviceScope.launch {
                            settingsRepository.updateTargetCount(count)
                        }
                    },
                    onOrangeTriggerChanged = { enabled ->
                        serviceScope.launch {
                            settingsRepository.updateOrangeTriggerEnabled(enabled)
                        }
                    },
                    onFullSpotsTriggerChanged = { enabled ->
                        serviceScope.launch {
                            settingsRepository.updateFullSpotsTriggerEnabled(enabled)
                        }
                    },
                    onBatchCountChanged = { count ->
                        serviceScope.launch {
                            settingsRepository.updateTarget1BatchCount(count)
                        }
                    },
                    onForwardIntervalDelayChanged = { idx, sec ->
                        serviceScope.launch {
                            settingsRepository.updateForwardIntervalDelay(idx, sec)
                        }
                    },
                    onForwardIntervalRecentsChanged = { idx, enabled ->
                        serviceScope.launch {
                            settingsRepository.updateForwardIntervalRecents(idx, enabled)
                        }
                    },
                    onReturnIntervalDelayChanged = { sec ->
                        serviceScope.launch {
                            settingsRepository.updateReturnIntervalDelay(sec)
                        }
                    },
                    onReturnIntervalRecentsChanged = { enabled ->
                        serviceScope.launch {
                            settingsRepository.updateReturnIntervalRecents(enabled)
                        }
                    },
                    onSwipeEnabledChanged = { enabled ->
                        serviceScope.launch {
                            settingsRepository.updateSwipeEnabled(enabled)
                        }
                    },
                    onSwipeDirectionChanged = { direction ->
                        serviceScope.launch {
                            settingsRepository.updateSwipeDirection(direction)
                        }
                    },
                    onSwipeDistanceChanged = { percent ->
                        serviceScope.launch {
                            settingsRepository.updateSwipeDistancePercent(percent)
                        }
                    },
                    onOpenRecentsPreviewClicked = {
                        performGlobalAction(GLOBAL_ACTION_RECENTS)
                    },
                    onResetCounterClicked = {
                        serviceScope.launch {
                            settingsRepository.resetDailyClickCount()
                            settingsRepository.resetPrSocialDailyCount()
                            AutoClickLoopCoordinator.updateBatchState(0, 0)
                            AutoClickLoopCoordinator.updateWaitingMessage("Compteur remis à 0")
                        }
                    },
                    onCloseClicked = {
                        markClosedByUserAndHide()
                    },
                    onTargetMoved = { idx, x, y ->
                        serviceScope.launch {
                            settingsRepository.updateTargetPosition(idx, x, y)
                        }
                    }
                )
            }
            val controller = overlayController ?: return@launch
            controller.show(
                initialPositions = latest.targetPositions,
                targetCount = latest.targetCount
            )
            LiveCaptureCoordinator.updateOverlayVisible(controller.isShowing)
            controller.updateLoopState(
                status = AutoClickLoopCoordinator.status.value,
                awaitingPositionConfirmation = AutoClickLoopCoordinator.awaitingPositionConfirmation.value,
                accessibilityEnabled = true,
                robotMode = latest.robotMode,
                smartAutoCadenceSeconds = latest.smartAutoCadenceSeconds,
                smartAutoSubscriptionOnly = latest.smartAutoSubscriptionOnly,
                prSocialApiConfigured = latest.prSocialApiToken.isNotBlank(),
                statusMessage = AutoClickLoopCoordinator.statusMessage.value,
                lastError = AutoClickLoopCoordinator.lastError.value,
                targetCount = latest.targetCount,
                orangeTriggerEnabled = latest.orangeTriggerEnabled,
                fullSpotsTriggerEnabled = latest.fullSpotsTriggerEnabled,
                target1BatchCount = latest.target1BatchCount,
                forwardIntervals = latest.forwardIntervals,
                returnInterval = latest.returnInterval,
                swipeEnabled = latest.swipeEnabled,
                swipeDirection = latest.swipeDirection,
                swipeDistancePercent = latest.swipeDistancePercent,
                batchProgress = AutoClickLoopCoordinator.batchProgress.value,
                waitRemainingSeconds = AutoClickLoopCoordinator.waitRemainingSeconds.value,
                waitPhase = AutoClickLoopCoordinator.waitPhase.value,
                activeTargetNumber = AutoClickLoopCoordinator.activeTargetNumber.value,
                nextTargetNumber = AutoClickLoopCoordinator.nextTargetNumber.value,
                intervalRecentsActive = AutoClickLoopCoordinator.intervalRecentsActive.value,
                dailyCount = latest.dailyClickCount,
                dailyLimit = latest.dailyClickLimit,
                prSocialDailyCount = latest.prSocialDailyCount,
                prSocialDailyCap = latest.prSocialDailyCap,
                prSocialLimitsSummary = AutoClickLoopCoordinator.prSocialLimitsSummary.value,
                prSocialTaskFilterMode = latest.prSocialTaskFilterMode
            )
        }
    }

    private fun openPrSocialApiConfigActivity() {
        val intent = Intent(this@AutoGestureAccessibilityService, com.example.MainActivity::class.java).apply {
            putExtra(com.example.MainActivity.EXTRA_CONFIGURE_PR_API, true)
            addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_SINGLE_TOP)
        }
        runCatching { startActivity(intent) }
    }

    private fun blockForMandatoryUpdate() {
        val pending = AppUpdateChecker.getPendingUpdate(applicationContext)
        stopAutomationLoop(
            reason = if (pending != null) {
                "Mise à jour obligatoire requise (v${pending.latestVersion})"
            } else {
                "Mise à jour obligatoire requise"
            }
        )
        hideFloatingOverlay()
        val intent = Intent(this@AutoGestureAccessibilityService, com.example.MainActivity::class.java).apply {
            putExtra(com.example.MainActivity.EXTRA_FORCE_UPDATE, true)
            addFlags(
                Intent.FLAG_ACTIVITY_NEW_TASK or
                    Intent.FLAG_ACTIVITY_CLEAR_TOP or
                    Intent.FLAG_ACTIVITY_SINGLE_TOP
            )
        }
        runCatching { startActivity(intent) }
    }

    private fun buildPrSocialBridge(): PrSocialServiceBridge = object : PrSocialServiceBridge {
        override val applicationContext: Context
            get() = this@AutoGestureAccessibilityService.applicationContext

        override fun isLoopActive(): Boolean = loopJob?.isActive == true

        override fun readScreenDimensions(): Pair<Int, Int> =
            this@AutoGestureAccessibilityService.readScreenDimensions()

        override fun collectAccessibleWindowRoots(): List<AccessibilityNodeInfo?> =
            this@AutoGestureAccessibilityService.collectAccessibleWindowRoots()

        override fun resolveForegroundPackage(roots: List<AccessibilityNodeInfo?>): String? =
            this@AutoGestureAccessibilityService.resolveForegroundPackage(roots)

        override fun currentForegroundPackageQuick(): String? =
            this@AutoGestureAccessibilityService.currentForegroundPackageQuick()

        override fun isSocialAppPackage(pkg: String?): Boolean =
            this@AutoGestureAccessibilityService.isSocialAppPackage(pkg)

        override fun isFollowButtonLabel(normalized: String): Boolean =
            this@AutoGestureAccessibilityService.isFollowButtonLabel(normalized)

        override fun isStatsFollowingLabel(
            node: ScreenBrainAnalyzer.UiTargetNode,
            allNodes: List<ScreenBrainAnalyzer.UiTargetNode>,
            screenHeight: Int
        ): Boolean = this@AutoGestureAccessibilityService.isStatsFollowingLabel(node, allNodes, screenHeight)

        override fun hasFollowActionText(normalizedListItems: List<String>): Boolean =
            this@AutoGestureAccessibilityService.hasFollowActionText(normalizedListItems)

        override fun hasAlreadyFollowedText(normalizedListItems: List<String>): Boolean =
            this@AutoGestureAccessibilityService.hasAlreadyFollowedText(normalizedListItems)

        override fun hasAlreadyFollowedTextExcludingStats(normalizedListItems: List<String>): Boolean =
            this@AutoGestureAccessibilityService.hasAlreadyFollowedTextExcludingStats(normalizedListItems)

        override fun hasAlreadyLikedText(normalizedListItems: List<String>): Boolean =
            this@AutoGestureAccessibilityService.hasAlreadyLikedText(normalizedListItems)

        override fun hasSocialBrokenPageText(
            normalizedAllTexts: String,
            followWordPresent: Boolean,
            alreadyFollowedWordPresent: Boolean
        ): Boolean = this@AutoGestureAccessibilityService.hasSocialBrokenPageText(
            normalizedAllTexts,
            followWordPresent,
            alreadyFollowedWordPresent
        )

        override fun normalizeForMatch(raw: String): String =
            this@AutoGestureAccessibilityService.normalizeForMatch(raw)

        override suspend fun detectInstagramBlueFollowDecision(
            screenH: Int,
            suggestionsBoundaryY: Int?
        ): ScreenBrainAnalyzer.RobotDecision? =
            this@AutoGestureAccessibilityService.detectInstagramBlueFollowDecision(screenH, suggestionsBoundaryY)

        override suspend fun captureScaledObservationBitmap(): Bitmap? {
            if (Build.VERSION.SDK_INT < Build.VERSION_CODES.R) return null
            var raw: Bitmap? = null
            overlayController?.setOverlayTemporarilyHiddenForScreenshot(true)
            try {
                delay(55L)
                raw = withTimeoutOrNull(900L) { captureAccessibilityBitmap() }
            } finally {
                overlayController?.setOverlayTemporarilyHiddenForScreenshot(false)
            }
            val scaled = raw?.let { ScreenBrainAnalyzer.scaleForAi(it) }
            if (raw != null && scaled !== raw && !raw.isRecycled) {
                raw.recycle()
            }
            return scaled
        }

        override suspend fun dispatchTap(x: Float, y: Float): Boolean =
            this@AutoGestureAccessibilityService.dispatchTap(x, y)

        override fun performAccessibilityClickNear(
            targetX: Int,
            targetY: Int,
            normalizedHint: String
        ): Boolean = this@AutoGestureAccessibilityService.performAccessibilityClickNear(targetX, targetY, normalizedHint)

        override fun performGlobalActionBack(): Boolean = performGlobalAction(GLOBAL_ACTION_BACK)

        override fun performGlobalActionHome(): Boolean = performGlobalAction(GLOBAL_ACTION_HOME)

        override suspend fun performNaturalFeedGlance(): Boolean {
            val (screenW, screenH) = this@AutoGestureAccessibilityService.readScreenDimensions()
            val distance = kotlin.random.Random.nextInt(22, 35)
            return performDirectionalSwipe(
                direction = SwipeDir.UP,
                distancePercent = distance,
                screenW = screenW,
                screenH = screenH
            )
        }

        override fun setOverlayHiddenForAction(hidden: Boolean) {
            overlayController?.setOverlayTemporarilyHiddenForScreenshot(hidden)
        }

        override suspend fun waitForSocialAppLaunch(maxWaitSeconds: Int): Boolean =
            this@AutoGestureAccessibilityService.waitForSocialAppLaunch(maxWaitSeconds)
    }

    private fun hideFloatingOverlay() {
        overlayController?.hide()
        overlayController = null
        LiveCaptureCoordinator.updateOverlayVisible(false)
    }

    private fun startAutomationLoop() {
        if (loopJob?.isActive == true) return
        if (AppUpdateChecker.getPendingUpdate(applicationContext) != null) {
            blockForMandatoryUpdate()
            return
        }

        AutoClickLoopCoordinator.updateError(null)
        AutoClickLoopCoordinator.updateBatchState(0, 0)
        AutoClickLoopCoordinator.updateRunningState(
            running = true,
            message = "Vérification de la version..."
        )

        loopJob = serviceScope.launch {
            try {
                val updateCheck = AppUpdateChecker.checkLatestRelease(applicationContext, force = false)
                if (updateCheck is AppUpdateChecker.UpdateCheckResult.UpdateAvailable ||
                    AppUpdateChecker.getPendingUpdate(applicationContext) != null
                ) {
                    blockForMandatoryUpdate()
                    return@launch
                }

                settingsRepository.ensureTodayDate()
                val initialSettings = settingsRepository.settings.first()

                when (initialSettings.robotMode) {
                    RobotMode.SMART_AUTO -> {
                        PrSocialBackgroundExecutor.runLoop(
                            bridge = buildPrSocialBridge(),
                            settingsRepository = settingsRepository
                        )
                        return@launch
                    }
                    RobotMode.VIDEO_LOOP -> Unit
                }

            AutoClickLoopCoordinator.updateRunningState(
                running = true,
                message = "Vitesse ${initialSettings.dailyClickLimit}/j • Infini"
            )

            // Court délai initial pour laisser le doigt quitter le bouton de confirmation
            delay(350L)

            var batchCount = 0

            while (isActive) {
                val cycleStartMs = System.currentTimeMillis()
                settingsRepository.ensureTodayDate()
                val current = settingsRepository.settings.first()
                val targetCount = current.targetCount.coerceIn(1, RecognitionSettings.MAX_TARGETS)
                val dailyRate = current.dailyClickLimit.coerceIn(500, 10_000)
                val batchTarget = current.target1BatchCount.coerceIn(1, 500)
                val targetCycleMs = (ACTIVE_DAY_DURATION_MS / dailyRate).coerceAtLeast(1_500L)

                val (screenW, screenH) = readScreenDimensions()
                val (tap1X, tap1Y) = resolveTargetCoordinates(current, 0, screenW, screenH)

                // 0. Mode multi-cibles + détection du bouton orange & blanc sur Cible 1 :
                //    attend 5 s avant de déclencher Cible 2 -> ... -> dernier -> reprise Cible 1.
                if (targetCount >= 2 &&
                    current.orangeTriggerEnabled &&
                    Build.VERSION.SDK_INT >= Build.VERSION_CODES.R
                ) {
                    val orangeVisible = detectOrangeWhiteAtTarget(tap1X.toInt(), tap1Y.toInt())
                    if (!isActive) break
                    if (orangeVisible) {
                        val completed = runMultiTargetSequence(
                            batchProgressToShow = batchCount,
                            triggeredByOrange = true
                        )
                        if (!completed || !isActive) break
                        batchCount = 0
                        AutoClickLoopCoordinator.updateBatchState(0, 0)

                        // Si le même bouton orange est encore présent après la séquence, défiler si le défilement est actif
                        if (current.swipeEnabled && detectOrangeWhiteAtTarget(tap1X.toInt(), tap1Y.toInt())) {
                            performConfiguredSwipe(current, screenW, screenH)
                            delay(550L)
                        }
                        continue
                    }
                }

                // Réinitialiser le marqueur juste avant le clic sur Cible 1
                lastFullSpotsEventElapsedMs = 0L
                val tapAttemptStartElapsed = SystemClock.elapsedRealtime()

                // 1. Clic sur Cible 1
                AutoClickLoopCoordinator.updateBatchState(
                    batchCount = batchCount,
                    waitSeconds = 0,
                    activeTarget = 1,
                    nextTarget = 1
                )
                AutoClickLoopCoordinator.updateRunningState(
                    running = true,
                    message = if (targetCount >= 2) {
                        "Cible 1 : ${batchCount + 1}/$batchTarget"
                    } else {
                        "Clic #${current.dailyClickCount + 1} • $dailyRate/j"
                    }
                )
                val tapSuccess = dispatchTap(tap1X, tap1Y)
                if (!tapSuccess) {
                    AutoClickLoopCoordinator.updateError("Le geste de clic a été annulé par le système.")
                    AutoClickLoopCoordinator.updateRunningState(
                        running = false,
                        message = "Interrompu pendant le clic"
                    )
                    break
                }

                val updatedCount = settingsRepository.incrementDailyClickCount()
                if (targetCount >= 2) {
                    batchCount += 1
                    AutoClickLoopCoordinator.updateBatchState(
                        batchCount = batchCount,
                        waitSeconds = 0,
                        activeTarget = 1,
                        nextTarget = 1
                    )
                } else {
                    batchCount = 0
                    AutoClickLoopCoordinator.updateBatchState(0, 0)
                }

                val tapDelayMs = minOf(
                    current.tapToSwipeDelayMs,
                    (targetCycleMs * 0.35f).toLong()
                ).coerceAtLeast(350L)

                var fullSpotsDetected = false
                if (current.fullSpotsTriggerEnabled) {
                    val firstProbeDelay = minOf(380L, tapDelayMs)
                    delay(firstProbeDelay)
                    if (!isActive) break
                    fullSpotsDetected = checkFullSpotsSince(tapAttemptStartElapsed, runOcrIfNeeded = false)

                    val remainingTapDelay = (tapDelayMs - firstProbeDelay).coerceAtLeast(0L)
                    if (!fullSpotsDetected && remainingTapDelay > 0L) {
                        delay(remainingTapDelay)
                        if (!isActive) break
                    }
                    if (!fullSpotsDetected) {
                        fullSpotsDetected = checkFullSpotsSince(tapAttemptStartElapsed, runOcrIfNeeded = true)
                    }
                } else {
                    delay(tapDelayMs)
                }
                if (!isActive) break

                // 1b. Si "Toutes les places sont prises" s'est affiché après le clic sur Cible 1 :
                //     cliquer sur la tâche suivante (Cible 2 -> ... -> dernier) puis redémarrer la boucle !
                if (fullSpotsDetected) {
                    lastFullSpotsEventElapsedMs = 0L
                    if (targetCount >= 2) {
                        AutoClickLoopCoordinator.updateRunningState(
                            running = true,
                            message = "Places prises → tâche suivante"
                        )
                        val completed = runMultiTargetSequence(
                            batchProgressToShow = batchCount,
                            triggeredByOrange = false,
                            customFirstReason = "Places prises"
                        )
                        if (!completed || !isActive) break
                        batchCount = 0
                        AutoClickLoopCoordinator.updateBatchState(0, 0)
                    } else {
                        // Mode 1 cible : passer à l'élément suivant si le défilement est actif
                        if (current.swipeEnabled) {
                            performConfiguredSwipe(current, screenW, screenH)
                            delay(500L)
                        }
                    }
                    continue
                }

                // 2. Défilement configuré (haut, gauche ou droite) — ignoré s'il est mis en pause
                if (current.swipeEnabled) {
                    val dirLabel = when (current.swipeDirection) {
                        ScrollDirection.UP -> "Défilement haut"
                        ScrollDirection.LEFT -> "Défilement gauche"
                        ScrollDirection.RIGHT -> "Défilement droite"
                    }
                    AutoClickLoopCoordinator.updateRunningState(
                        running = true,
                        message = "$dirLabel (#$updatedCount • $dailyRate/j)"
                    )
                    val swipeSuccess = performConfiguredSwipe(current, screenW, screenH)
                    if (!swipeSuccess) {
                        AutoClickLoopCoordinator.updateError("Le geste de défilement a été annulé.")
                        AutoClickLoopCoordinator.updateRunningState(
                            running = false,
                            message = "Interrompu pendant le défilement"
                        )
                        break
                    }
                } else {
                    AutoClickLoopCoordinator.updateRunningState(
                        running = true,
                        message = "Défilement en pause (#$updatedCount • $dailyRate/j)"
                    )
                }

                // 3. En mode multi-cibles (2..6), une fois le lot Cible 1 terminé,
                //    exécuter Cible 2 → ... → Cible N avec leurs délais et onglets respectifs,
                //    puis attendre la reprise vers Cible 1.
                if (targetCount >= 2 && batchCount >= batchTarget) {
                    delay(450L)
                    if (!isActive) break

                    val completed = runMultiTargetSequence(
                        batchProgressToShow = batchTarget,
                        triggeredByOrange = false
                    )
                    if (!completed || !isActive) break

                    batchCount = 0
                    AutoClickLoopCoordinator.updateBatchState(0, 0)
                } else {
                    // 4. Attente constante calibrée pour maintenir la vitesse choisie
                    val elapsedMs = (System.currentTimeMillis() - cycleStartMs).coerceAtLeast(0L)
                    val remainingWaitMs = (targetCycleMs - elapsedMs).coerceAtLeast(250L)
                    delay(remainingWaitMs)
                }
            }
            } catch (e: kotlinx.coroutines.CancellationException) {
                throw e
            } catch (e: Exception) {
                AutoClickLoopCoordinator.updateError(e.message ?: "Erreur inattendue de la boucle.")
                AutoClickLoopCoordinator.updateRunningState(
                    running = false,
                    message = "Arrêté après erreur"
                )
            } finally {
                loopJob = null
            }
        }
    }

    private suspend fun runSmartAutoAutomation() {
        val recentHistory = ArrayDeque<String>(6)
        var lastBrowserPackage = "com.android.chrome"
        var hasVisitedSocialForTask = false
        var hasFollowedSocialForTask = false
        var hasTappedVideoPlusForTask = false
        var hasLikedSocialForTask = false
        var currentTaskKind = SmartTaskKind.UNKNOWN
        var currentTaskRequiresScreenshot = false
        var hasCapturedScreenshotForTask = false
        var currentTaskHandle: String? = null
        val followedTaskHandles = LinkedHashSet<String>()
        val skippedTaskHandles = LinkedHashSet<String>()
        var pendingScrollAfterSkip = false
        var shouldCancelTaskOnReturn = false
        var socialOpenAttemptsForTask = 0
        var socialFollowTapAttempts = 0
        var socialLikeTapAttempts = 0
        var socialFailedCyclesForTask = 0
        var verifyFailureCountForTask = 0
        var consecutiveActionFailures = 0
        var consecutiveListReads = 0
        var consecutiveTransientErrors = 0
        var lastScreenSignature = ""
        var consecutiveSameScreenCount = 0
        var socialLoadingWaitCount = 0
        var instagramPausedUntilMs = 0L
        var instagramPauseExplicitTimer = false
        var tiktokPausedUntilMs = 0L
        var tiktokPauseExplicitTimer = false
        var preferredActivePlatform: SocialTaskPlatform? = null
        var lastSwitchedTab: SocialTaskPlatform? = null
        var noSubTaskScrollCount = 0
        var lastProbePlatform = SocialTaskPlatform.INSTAGRAM
        var shouldReturnToTousTab = false
        var tasksOnSinglePlatformCount = 0
        val completedTaskKeys = LinkedHashSet<String>()

        AutoClickLoopCoordinator.updateError(null)
        AutoClickLoopCoordinator.updateRunningState(
            running = true,
            message = "Démarrage rapide..."
        )
        delay(40L)

        while (loopJob?.isActive == true) {
            settingsRepository.ensureTodayDate()
            val current = settingsRepository.settings.first()
            val (screenW, screenH) = readScreenDimensions()

            AutoClickLoopCoordinator.updateBatchState(batchCount = 0, waitSeconds = 0)

            // 1. Lecture instantanée (<5 ms) de l'arbre d'accessibilité sans capture d'écran
            val fastRoots = collectAccessibleWindowRoots()
            val foregroundPkg = resolveForegroundPackage(fastRoots)
            if (isBrowserPackage(foregroundPkg) && foregroundPkg != null) {
                lastBrowserPackage = foregroundPkg
            }

            val fastObservation = try {
                ScreenBrainAnalyzer.collectObservation(
                    roots = fastRoots,
                    foregroundPackage = foregroundPkg,
                    ownPackageName = packageName,
                    screenWidth = screenW,
                    screenHeight = screenH,
                    bitmap = null
                )
            } finally {
                fastRoots.forEach { node ->
                    @Suppress("DEPRECATION")
                    runCatching { node?.recycle() }
                }
            }

            val normalizedAllTexts = normalizeForMatch(fastObservation.visibleTexts.joinToString(" | "))
            val normalizedListItems = fastObservation.visibleTexts.map { normalizeForMatch(it) }
            val inSocialApp = isSocialAppPackage(foregroundPkg)
            val inPhotoPicker = !inSocialApp && isPhotoPickerScreen(
                pkg = foregroundPkg,
                normalizedListItems = normalizedListItems,
                normalizedAllTexts = normalizedAllTexts
            )
            val inAppChooser = !inSocialApp && !inPhotoPicker && isAppChooserScreen(
                pkg = foregroundPkg,
                normalizedAllTexts = normalizedAllTexts
            )
            val screenSignature = buildScreenSignature(foregroundPkg, fastObservation)
            if (screenSignature == lastScreenSignature) {
                consecutiveSameScreenCount += 1
            } else {
                lastScreenSignature = screenSignature
                consecutiveSameScreenCount = 0
            }

            val hasPreviewKeyword = !inSocialApp && !inPhotoPicker && !inAppChooser && normalizedListItems.any { line ->
                (line.startsWith("commencer") || (line.contains("commencer") && !line.contains("le lien apparait")))
            }
            val hasSendForVerify = !inSocialApp && !inPhotoPicker && !inAppChooser &&
                normalizedAllTexts.contains("envoyer pour verification")
            val hasAddScreenshotPrompt = !inSocialApp && !inPhotoPicker && !inAppChooser &&
                (normalizedAllTexts.contains("ajouter une capture d ecran") ||
                    normalizedAllTexts.contains("ajoutez une capture d ecran"))
            val hasUploadedScreenshotOnModal = !inSocialApp && !inPhotoPicker && !inAppChooser && (
                hasSendForVerify ||
                    (normalizedAllTexts.contains("changer") &&
                        (normalizedAllTexts.contains(" jpg") ||
                            normalizedAllTexts.contains(" png") ||
                            normalizedAllTexts.contains(" jpeg") ||
                            normalizedAllTexts.contains(" ko") ||
                            normalizedAllTexts.contains(" mo") ||
                            normalizedAllTexts.contains(" kb") ||
                            normalizedAllTexts.contains(" mb")))
                )
            val hasDashboardMarkers = !inSocialApp && !inPhotoPicker && !inAppChooser && (
                normalizedAllTexts.contains("trouver des taches") ||
                    normalizedAllTexts.contains("disponible maintenant") ||
                    normalizedAllTexts.contains("7 derniers jours") ||
                    normalizedAllTexts.contains("toutes les taches") ||
                    (normalizedAllTexts.contains("solde") && normalizedAllTexts.contains("accueil") && normalizedAllTexts.contains("retirer"))
                )
            val isInProgressSubScreen = !inSocialApp && !inPhotoPicker && !inAppChooser && (
                normalizedAllTexts.contains("verifier mon abonnement") ||
                    normalizedAllTexts.contains("verifier mon j aime") ||
                    hasSendForVerify ||
                    hasAddScreenshotPrompt ||
                    (normalizedAllTexts.contains("en cours") &&
                        (normalizedAllTexts.contains("ouvrez le profil") ||
                            normalizedAllTexts.contains("ouvrez la publication") ||
                            normalizedAllTexts.contains("instagram") ||
                            normalizedAllTexts.contains("tiktok")))
                )
            val isVerifyDoneScreen = !inSocialApp && !inPhotoPicker && !inAppChooser && !hasDashboardMarkers &&
                (normalizedAllTexts.contains("tache suivante") ||
                    (normalizedAllTexts.contains("en verification") && !normalizedAllTexts.contains("les mieux payees")))
            val isPreviewReadyScreen = hasPreviewKeyword && !isInProgressSubScreen && !isVerifyDoneScreen
            val isAlreadyTakenModal = !inSocialApp && !inPhotoPicker && !inAppChooser && (
                normalizedAllTexts.contains("vous avez deja pris cette tache") ||
                    normalizedAllTexts.contains("deja pris cette tache") ||
                    normalizedAllTexts.contains("vous la trouverez dans mes taches") ||
                    (normalizedAllTexts.contains("ouvrir mes taches") &&
                        !isVerifyDoneScreen &&
                        !hasPreviewKeyword &&
                        !isInProgressSubScreen)
                )
            val isExpiredOrBrokenModal = !inSocialApp && !inPhotoPicker && !inAppChooser && (
                normalizedAllTexts.contains("tache expiree") ||
                    normalizedAllTexts.contains("temps ecoule") ||
                    normalizedAllTexts.contains("n est plus disponible") ||
                    normalizedAllTexts.contains("tache introuvable") ||
                    normalizedAllTexts.contains("deja effectuee") ||
                    normalizedAllTexts.contains("deja verifiee")
                )
            val isTaskTypeFilterModal = !inSocialApp && !inPhotoPicker && !inAppChooser && (
                normalizedAllTexts.contains("type de tache") ||
                    normalizedAllTexts.contains("task type") ||
                    (normalizedAllTexts.contains("tous les types") && normalizedAllTexts.contains("abonnements"))
                )
            val lastSubHeaderIdx = normalizedListItems.indexOfLast { it.contains("abonnement sur") }
            val lastLikeHeaderIdx = normalizedListItems.indexOfLast { it.contains("j aime sur") }
            val lastOtherHeaderIdx = normalizedListItems.indexOfLast {
                it.contains("commenter sur") ||
                    it.contains("commentaire sur") ||
                    it.contains("partager sur") ||
                    it.contains("partage sur")
            }
            val hasTaskModalContext = !inSocialApp && !inPhotoPicker && !inAppChooser && (
                isPreviewReadyScreen ||
                    isInProgressSubScreen ||
                    isVerifyDoneScreen ||
                    isAlreadyTakenModal ||
                    isExpiredOrBrokenModal ||
                    normalizedAllTexts.contains("annuler la tache") ||
                    normalizedAllTexts.contains("places restantes") ||
                    normalizedAllTexts.contains("copiez le commentaire") ||
                    normalizedAllTexts.contains("publiez le commentaire")
                )
            val isUnsupportedTaskModal = !inSocialApp && !inPhotoPicker && !inAppChooser && (
                normalizedAllTexts.contains("copiez le commentaire") ||
                    normalizedAllTexts.contains("publiez le commentaire") ||
                    (hasTaskModalContext && lastOtherHeaderIdx >= 0 && lastOtherHeaderIdx > maxOf(lastSubHeaderIdx, lastLikeHeaderIdx))
                )
            val isModalOpen = !inSocialApp && !inPhotoPicker && !inAppChooser && (
                hasTaskModalContext ||
                    isTaskTypeFilterModal ||
                    isUnsupportedTaskModal
                )
            val hasTopTasksHeader = !inSocialApp && !inPhotoPicker && !inAppChooser && fastObservation.interactiveNodes.any { node ->
                node.centerY < (screenH * 0.22f) &&
                    normalizeForMatch(node.label).let { it == "taches" || it == "tasks" }
            }
            val hasTaskListChrome = !inSocialApp && !inPhotoPicker && !inAppChooser && (
                normalizedAllTexts.contains("tous les reseaux") ||
                    normalizedAllTexts.contains("les mieux payees") ||
                    normalizedAllTexts.contains("mieux payees") ||
                    normalizedAllTexts.contains("plus recentes") ||
                    hasTopTasksHeader
                )
            val hasMyTasksHeader = !inSocialApp && !inPhotoPicker && !inAppChooser && (
                fastObservation.interactiveNodes.any { node ->
                    node.centerY < (screenH * 0.30f) &&
                        normalizeForMatch(node.label).let { it == "mes taches" || it == "my tasks" || it.startsWith("mes taches ") }
                } || normalizedListItems.take(10).any { it == "mes taches" || it == "my tasks" }
                )
            val isDashboardPage = !inSocialApp && !inPhotoPicker && !inAppChooser && !isModalOpen &&
                !hasTaskListChrome && !hasMyTasksHeader && hasDashboardMarkers
            val isMyTasksPage = !inSocialApp && !inPhotoPicker && !inAppChooser && !isModalOpen &&
                !isDashboardPage && !hasTaskListChrome && hasMyTasksHeader
            val isTaskListPage = !inSocialApp && !inPhotoPicker && !inAppChooser && !isModalOpen &&
                !isDashboardPage && !isMyTasksPage && (
                hasTaskListChrome ||
                    normalizedAllTexts.contains("abonnement sur") ||
                    normalizedAllTexts.contains("j aime sur") ||
                    normalizedAllTexts.contains("commenter sur")
                )

            val isLikeTaskNow = !inSocialApp && !inPhotoPicker && !inAppChooser && !isUnsupportedTaskModal && (
                normalizedAllTexts.contains("verifier mon j aime") ||
                    normalizedAllTexts.contains("confirmez votre j aime") ||
                    normalizedAllTexts.contains("ouvrez la publication") ||
                    normalizedAllTexts.contains("aimez la publication") ||
                    normalizedAllTexts.contains("aimez la video") ||
                    (isModalOpen && lastLikeHeaderIdx >= 0 && lastLikeHeaderIdx > lastSubHeaderIdx)
                )
            val isFollowTaskNow = !inSocialApp && !inPhotoPicker && !inAppChooser && !isLikeTaskNow && !isUnsupportedTaskModal && (
                normalizedAllTexts.contains("verifier mon abonnement") ||
                    normalizedAllTexts.contains("ouvrez le profil") ||
                    (isModalOpen && lastSubHeaderIdx >= 0 && lastSubHeaderIdx > lastLikeHeaderIdx)
                )
            val modalNeedsScreenshot = !inSocialApp && !inPhotoPicker && !inAppChooser && isModalOpen && !isTaskTypeFilterModal && (
                hasSendForVerify ||
                    hasAddScreenshotPrompt ||
                    (normalizedAllTexts.contains("capture d ecran") && !normalizedAllTexts.contains("aucune capture"))
                )

            if (!inSocialApp && !inPhotoPicker && !inAppChooser && isModalOpen && !isTaskTypeFilterModal) {
                currentTaskKind = when {
                    isUnsupportedTaskModal -> SmartTaskKind.OTHER
                    isLikeTaskNow -> SmartTaskKind.LIKE
                    isFollowTaskNow -> SmartTaskKind.FOLLOW
                    else -> currentTaskKind
                }
                if (modalNeedsScreenshot) {
                    currentTaskRequiresScreenshot = true
                } else if (normalizedAllTexts.contains("aucune capture") ||
                    normalizedAllTexts.contains("verifier mon abonnement") ||
                    normalizedAllTexts.contains("verifier mon j aime")
                ) {
                    currentTaskRequiresScreenshot = false
                }
                val detectedHandle = extractModalTargetHandle(
                    rawVisibleTexts = fastObservation.visibleTexts,
                    modalAnchorIdx = maxOf(lastSubHeaderIdx, lastLikeHeaderIdx)
                )
                if (detectedHandle != null) {
                    if (currentTaskHandle != null && currentTaskHandle != detectedHandle) {
                        hasVisitedSocialForTask = false
                        hasFollowedSocialForTask = false
                        hasTappedVideoPlusForTask = false
                        hasLikedSocialForTask = false
                        hasCapturedScreenshotForTask = false
                        shouldCancelTaskOnReturn = false
                        socialOpenAttemptsForTask = 0
                        socialFollowTapAttempts = 0
                        socialLikeTapAttempts = 0
                        socialFailedCyclesForTask = 0
                        verifyFailureCountForTask = 0
                        currentTaskRequiresScreenshot = modalNeedsScreenshot
                    }
                    currentTaskHandle = detectedHandle
                }
            }

            val suggestionsBoundaryY = if (inSocialApp) {
                fastObservation.interactiveNodes
                    .filter { node ->
                        val n = normalizeForMatch(node.label)
                        node.centerY > (screenH * 0.25f) &&
                            (n.startsWith("suggestions pour vous") ||
                                n.startsWith("suggested for you") ||
                                n.startsWith("decouvrir des personnes") ||
                                n.startsWith("discover people"))
                    }
                    .minOfOrNull { it.centerY }
            } else null

            val headerFollowedNode = if (inSocialApp) {
                fastObservation.interactiveNodes.firstOrNull { node ->
                    val n = normalizeForMatch(node.label)
                    node.centerY in (screenH * 0.10f).toInt()..(screenH * 0.68f).toInt() &&
                        (suggestionsBoundaryY == null || node.centerY < suggestionsBoundaryY) &&
                        !isStatsFollowingLabel(node, fastObservation.interactiveNodes, screenH) &&
                        hasAlreadyFollowedText(listOf(n))
                }
            } else null

            val headerFollowNode = if (inSocialApp) {
                fastObservation.interactiveNodes.firstOrNull { node ->
                    val n = normalizeForMatch(node.label)
                    node.centerY in (screenH * 0.10f).toInt()..(screenH * 0.68f).toInt() &&
                        (suggestionsBoundaryY == null || node.centerY < suggestionsBoundaryY) &&
                        (headerFollowedNode == null || node.centerY <= headerFollowedNode.centerY + 25) &&
                        isFollowButtonLabel(n)
                }
            } else null

            val listBeforeSuggestions = if (inSocialApp) {
                val sugIdx = normalizedListItems.indexOfFirst { line ->
                    line.startsWith("suggestions pour vous") ||
                        line.startsWith("suggested for you") ||
                        line.startsWith("decouvrir des personnes") ||
                        line.startsWith("discover people")
                }
                if (sugIdx >= 0) normalizedListItems.take(sugIdx) else normalizedListItems
            } else {
                normalizedListItems
            }

            val followWordPresent = if (inSocialApp) {
                headerFollowNode != null || (headerFollowedNode == null && hasFollowActionText(listBeforeSuggestions))
            } else {
                hasFollowActionText(normalizedListItems)
            }
            val alreadyFollowedWordPresent = if (inSocialApp) {
                headerFollowedNode != null ||
                    (headerFollowNode == null && hasAlreadyFollowedTextExcludingStats(listBeforeSuggestions))
            } else {
                hasAlreadyFollowedText(normalizedListItems)
            }
            val alreadyLikedWordPresent = hasAlreadyLikedText(normalizedListItems)
            val isSocialBrokenPage = inSocialApp && hasSocialBrokenPageText(
                normalizedAllTexts = normalizedAllTexts,
                followWordPresent = followWordPresent,
                alreadyFollowedWordPresent = alreadyFollowedWordPresent
            )

            if (inSocialApp) {
                consecutiveListReads = 0
                hasVisitedSocialForTask = true
                socialOpenAttemptsForTask = 0
                if (followWordPresent && !alreadyFollowedWordPresent) {
                    hasFollowedSocialForTask = false
                }
                if (isSocialBrokenPage) {
                    shouldCancelTaskOnReturn = true
                    currentTaskHandle?.let { rememberFollowedHandle(skippedTaskHandles, it) }
                } else if (currentTaskKind != SmartTaskKind.LIKE && alreadyFollowedWordPresent && !followWordPresent) {
                    hasFollowedSocialForTask = true
                    socialFollowTapAttempts = 0
                    currentTaskHandle?.let { rememberFollowedHandle(followedTaskHandles, it) }
                } else if (currentTaskKind == SmartTaskKind.LIKE && alreadyLikedWordPresent) {
                    hasLikedSocialForTask = true
                    socialLikeTapAttempts = 0
                }
            } else if (inPhotoPicker || inAppChooser) {
                consecutiveListReads = 0
                socialLoadingWaitCount = 0
                socialFollowTapAttempts = 0
                socialLikeTapAttempts = 0
            } else {
                socialLoadingWaitCount = 0
                socialFollowTapAttempts = 0
                socialLikeTapAttempts = 0
                val isListScreen = !isModalOpen && (isTaskListPage || isDashboardPage || isMyTasksPage)
                if (isListScreen) {
                    consecutiveListReads += 1
                } else if (isModalOpen) {
                    consecutiveListReads = 0
                }
                val isVerifyFailed = isInProgressSubScreen && (
                    normalizedAllTexts.contains("non trouve") ||
                        normalizedAllTexts.contains("pas abonne") ||
                        normalizedAllTexts.contains("pas aime") ||
                        normalizedAllTexts.contains("introuvable") ||
                        normalizedAllTexts.contains("verification echouee") ||
                        normalizedAllTexts.contains("pas pu verifier") ||
                        normalizedAllTexts.contains("veuillez vous abonner") ||
                        normalizedAllTexts.contains("veuillez aimer") ||
                        normalizedAllTexts.contains("non verifie")
                    )

                if (isVerifyFailed) {
                    verifyFailureCountForTask += 1
                    hasVisitedSocialForTask = false
                    hasFollowedSocialForTask = false
                    hasTappedVideoPlusForTask = false
                    hasLikedSocialForTask = false
                    hasCapturedScreenshotForTask = false
                    currentTaskHandle?.let { followedTaskHandles.remove(it) }
                    if (verifyFailureCountForTask >= 2) {
                        shouldCancelTaskOnReturn = true
                        currentTaskHandle?.let { rememberFollowedHandle(skippedTaskHandles, it) }
                    }
                } else if (isPreviewReadyScreen || isVerifyDoneScreen || isListScreen) {
                    if (isVerifyDoneScreen) {
                        val h = currentTaskHandle
                        if (h != null && currentTaskKind != SmartTaskKind.UNKNOWN) {
                            rememberFollowedHandle(completedTaskKeys, "${currentTaskKind.name}:$h")
                        }
                    }
                    hasVisitedSocialForTask = false
                    hasFollowedSocialForTask = false
                    hasTappedVideoPlusForTask = false
                    hasLikedSocialForTask = false
                    hasCapturedScreenshotForTask = false
                    shouldCancelTaskOnReturn = false
                    socialOpenAttemptsForTask = 0
                    socialFollowTapAttempts = 0
                    socialLikeTapAttempts = 0
                    socialFailedCyclesForTask = 0
                    verifyFailureCountForTask = 0
                    if (isPreviewReadyScreen) {
                        currentTaskRequiresScreenshot = modalNeedsScreenshot
                    } else {
                        currentTaskRequiresScreenshot = false
                    }
                    if (isListScreen || isVerifyDoneScreen) {
                        currentTaskHandle = null
                        currentTaskKind = SmartTaskKind.UNKNOWN
                    }
                }
            }

            val isFullSpotsNow = !inSocialApp && !inPhotoPicker && !inAppChooser && (
                normalizedAllTexts.contains("toutes les places sont prise") ||
                    normalizedAllTexts.contains("places sont prise") ||
                    normalizedAllTexts.contains("plus de places disponible")
                )

            if (isFullSpotsNow || isAlreadyTakenModal || isExpiredOrBrokenModal || isUnsupportedTaskModal) {
                hasVisitedSocialForTask = false
                hasFollowedSocialForTask = false
                hasTappedVideoPlusForTask = false
                hasLikedSocialForTask = false
                hasCapturedScreenshotForTask = false
                currentTaskRequiresScreenshot = false
            }

            val effectiveVisitedForTask = hasVisitedSocialForTask ||
                hasFollowedSocialForTask ||
                hasLikedSocialForTask

            // 1b. Détection intelligente de pause / quota / indisponibilité (Instagram <-> TikTok)
            val nowElapsedMs = SystemClock.elapsedRealtime()
            if (instagramPausedUntilMs > 0L && nowElapsedMs >= instagramPausedUntilMs) {
                instagramPausedUntilMs = 0L
                instagramPauseExplicitTimer = false
                shouldReturnToTousTab = true
            }
            if (tiktokPausedUntilMs > 0L && nowElapsedMs >= tiktokPausedUntilMs) {
                tiktokPausedUntilMs = 0L
                tiktokPauseExplicitTimer = false
                shouldReturnToTousTab = true
            }

            val detectedPlatform = detectCurrentPlatform(
                foregroundPkg = foregroundPkg,
                rawVisibleTexts = fastObservation.visibleTexts,
                normalizedListItems = normalizedListItems,
                isModalOpen = isModalOpen,
                isDashboardPage = isDashboardPage
            )
            if (!inSocialApp && !isModalOpen && !isDashboardPage && isTaskListPage &&
                normalizedAllTexts.contains("tous les reseaux")
            ) {
                tasksOnSinglePlatformCount = 0
                shouldReturnToTousTab = false
            }
            if (detectedPlatform != null && !inSocialApp && !isDashboardPage) {
                lastSwitchedTab = detectedPlatform
            }
            if (detectedPlatform != null && !inSocialApp && !isModalOpen && !isDashboardPage &&
                instagramPausedUntilMs == 0L && tiktokPausedUntilMs == 0L
            ) {
                preferredActivePlatform = detectedPlatform
            }

            val detectedPause = detectLocalPlatformPause(
                rawVisibleTexts = fastObservation.visibleTexts,
                normalizedListItems = normalizedListItems,
                normalizedAllTexts = normalizedAllTexts,
                inSocialApp = inSocialApp,
                isModalOpen = isModalOpen,
                currentPlatform = detectedPlatform
            )
            if (detectedPause != null) {
                val untilMs = nowElapsedMs + detectedPause.durationMs
                when (detectedPause.platform) {
                    SocialTaskPlatform.INSTAGRAM -> {
                        if (untilMs > instagramPausedUntilMs) {
                            instagramPausedUntilMs = untilMs
                            instagramPauseExplicitTimer = detectedPause.explicitTimer
                        }
                    }
                    SocialTaskPlatform.TIKTOK -> {
                        if (untilMs > tiktokPausedUntilMs) {
                            tiktokPausedUntilMs = untilMs
                            tiktokPauseExplicitTimer = detectedPause.explicitTimer
                        }
                    }
                }
                noSubTaskScrollCount = 0
            }

            val igPaused = instagramPausedUntilMs > nowElapsedMs
            val ttPaused = tiktokPausedUntilMs > nowElapsedMs

            // Si les DEUX plateformes sont en pause : fermer toute fiche/app ouverte puis attendre le retour des tâches
            if (igPaused && ttPaused) {
                val dualOutcome = handleDualPlatformPause(
                    inSocialApp = inSocialApp,
                    isModalOpen = isModalOpen,
                    lastBrowserPackage = lastBrowserPackage,
                    fastObservation = fastObservation,
                    screenW = screenW,
                    screenH = screenH,
                    instagramPausedUntilMs = instagramPausedUntilMs,
                    instagramPauseExplicitTimer = instagramPauseExplicitTimer,
                    tiktokPausedUntilMs = tiktokPausedUntilMs,
                    tiktokPauseExplicitTimer = tiktokPauseExplicitTimer,
                    lastProbePlatform = lastProbePlatform
                )
                if (dualOutcome.shouldStop) return
                instagramPausedUntilMs = dualOutcome.instagramPausedUntilMs
                instagramPauseExplicitTimer = dualOutcome.instagramPauseExplicitTimer
                tiktokPausedUntilMs = dualOutcome.tiktokPausedUntilMs
                tiktokPauseExplicitTimer = dualOutcome.tiktokPauseExplicitTimer
                lastProbePlatform = dualOutcome.lastProbePlatform
                if (dualOutcome.clearSignatureAndScroll) {
                    preferredActivePlatform = dualOutcome.preferredActivePlatform
                    lastSwitchedTab = dualOutcome.lastSwitchedTab
                    lastScreenSignature = ""
                    consecutiveSameScreenCount = 0
                    noSubTaskScrollCount = 0
                }
                continue
            }

            // Si UNE seule plateforme est en pause : quitter celle en pause et basculer vers l'autre plateforme
            if (igPaused xor ttPaused) {
                val singleOutcome = handleSinglePlatformPause(
                    igPaused = igPaused,
                    inSocialApp = inSocialApp,
                    isModalOpen = isModalOpen,
                    detectedPlatform = detectedPlatform,
                    lastSwitchedTab = lastSwitchedTab,
                    lastBrowserPackage = lastBrowserPackage,
                    fastObservation = fastObservation,
                    screenW = screenW,
                    screenH = screenH
                )
                preferredActivePlatform = singleOutcome.preferredActivePlatform
                if (singleOutcome.handled) {
                    if (singleOutcome.clearSignatureAndScroll) {
                        lastSwitchedTab = singleOutcome.lastSwitchedTab
                        lastScreenSignature = ""
                        consecutiveSameScreenCount = 0
                        noSubTaskScrollCount = 0
                        tasksOnSinglePlatformCount = 0
                        shouldReturnToTousTab = false
                    }
                    continue
                }
            }

            val blockedPlatform: SocialTaskPlatform? = when {
                igPaused -> SocialTaskPlatform.INSTAGRAM
                ttPaused -> SocialTaskPlatform.TIKTOK
                else -> null
            }

            // 2. Voie rapide locale si l'écran est sans ambiguïté (et non bloqué)
            val localFastDecision = if (consecutiveSameScreenCount < 3 ||
                isAlreadyTakenModal ||
                isExpiredOrBrokenModal ||
                isTaskTypeFilterModal ||
                isDashboardPage ||
                isMyTasksPage ||
                isSocialBrokenPage ||
                (isModalOpen && consecutiveSameScreenCount >= 6)
            ) {
                tryBuildLocalSmartDecision(
                    observation = fastObservation,
                    normalizedAllTexts = normalizedAllTexts,
                    normalizedListItems = normalizedListItems,
                    screenWidth = screenW,
                    screenHeight = screenH,
                    subscriptionOnlyMode = current.smartAutoSubscriptionOnly,
                    allowScreenshots = current.smartAutoAllowScreenshots,
                    inSocialApp = inSocialApp,
                    inPhotoPicker = inPhotoPicker,
                    inAppChooser = inAppChooser,
                    isAlreadyTakenModal = isAlreadyTakenModal,
                    isExpiredOrBrokenModal = isExpiredOrBrokenModal,
                    isUnsupportedTaskModal = isUnsupportedTaskModal,
                    isTaskTypeFilterModal = isTaskTypeFilterModal,
                    isDashboardPage = isDashboardPage,
                    isTaskListPage = isTaskListPage,
                    isMyTasksPage = isMyTasksPage,
                    isSocialBrokenPage = isSocialBrokenPage,
                    shouldCancelTaskOnReturn = shouldCancelTaskOnReturn,
                    socialOpenAttemptsForTask = socialOpenAttemptsForTask,
                    socialFollowTapAttempts = socialFollowTapAttempts,
                    socialLikeTapAttempts = socialLikeTapAttempts,
                    pendingScrollAfterSkip = pendingScrollAfterSkip,
                    skippedTaskHandles = skippedTaskHandles,
                    completedTaskKeys = completedTaskKeys,
                    consecutiveSameScreenCount = consecutiveSameScreenCount,
                    isModalOpen = isModalOpen,
                    currentPlatform = detectedPlatform,
                    preferredPlatform = preferredActivePlatform,
                    isFullSpotsNow = isFullSpotsNow,
                    isLikeTaskNow = isLikeTaskNow,
                    currentTaskKind = currentTaskKind,
                    taskRequiresScreenshot = currentTaskRequiresScreenshot,
                    hasCapturedScreenshotForTask = hasCapturedScreenshotForTask,
                    hasUploadedScreenshotOnModal = hasUploadedScreenshotOnModal,
                    isVerifyDoneScreen = isVerifyDoneScreen,
                    isInProgressSubScreen = isInProgressSubScreen,
                    isPreviewReadyScreen = isPreviewReadyScreen,
                    hasVisitedSocialForTask = effectiveVisitedForTask,
                    hasFollowedSocialForTask = hasFollowedSocialForTask,
                    hasLikedSocialForTask = hasLikedSocialForTask,
                    blockedPlatform = blockedPlatform,
                    noSubTaskScrollCount = noSubTaskScrollCount,
                    shouldReturnToTousTab = shouldReturnToTousTab,
                    tasksOnSinglePlatformCount = tasksOnSinglePlatformCount
                )
            } else null

            // Si Instagram/TikTok charge encore le profil (aucun texte de suivi), patienter brièvement localement
            val profileAlreadyRendered = inSocialApp && (
                normalizedAllTexts.contains("followers") ||
                    normalizedAllTexts.contains("publications") ||
                    normalizedAllTexts.contains("suivi e s") ||
                    normalizedAllTexts.contains("envoyer un message")
                )
            val maxSocialWait = if (currentTaskKind == SmartTaskKind.LIKE) 1 else 3
            if (localFastDecision == null && inSocialApp && socialLoadingWaitCount < maxSocialWait &&
                !profileAlreadyRendered &&
                !followWordPresent &&
                !alreadyFollowedWordPresent &&
                !isSocialBrokenPage &&
                !(currentTaskKind == SmartTaskKind.LIKE && fastObservation.visibleTexts.isNotEmpty())
            ) {
                socialLoadingWaitCount += 1
                AutoClickLoopCoordinator.updateRunningState(
                    running = true,
                    message = "Chargement..."
                )
                delay(550L)
                continue
            }

            val instagramVisualFollowDecision = if (localFastDecision == null &&
                inSocialApp &&
                detectedPlatform == SocialTaskPlatform.INSTAGRAM &&
                currentTaskKind != SmartTaskKind.LIKE &&
                !alreadyFollowedWordPresent &&
                !isSocialBrokenPage &&
                socialFollowTapAttempts < 2
            ) {
                detectInstagramBlueFollowDecision(screenH, suggestionsBoundaryY)
            } else null

            var observationForAction = fastObservation
            val resolvedLocalDecision = localFastDecision ?: instagramVisualFollowDecision
            val decision: ScreenBrainAnalyzer.RobotDecision = if (resolvedLocalDecision != null) {
                consecutiveTransientErrors = 0
                resolvedLocalDecision
            } else {
                val workflowContext = buildAiWorkflowContext(
                    consecutiveSameScreenCount = consecutiveSameScreenCount,
                    isAlreadyTakenModal = isAlreadyTakenModal,
                    isExpiredOrBrokenModal = isExpiredOrBrokenModal,
                    isFullSpotsNow = isFullSpotsNow,
                    isTaskTypeFilterModal = isTaskTypeFilterModal,
                    isUnsupportedTaskModal = isUnsupportedTaskModal,
                    subscriptionOnlyMode = current.smartAutoSubscriptionOnly,
                    isLikeTaskNow = isLikeTaskNow,
                    isDashboardPage = isDashboardPage,
                    isMyTasksPage = isMyTasksPage,
                    inAppChooser = inAppChooser,
                    inPhotoPicker = inPhotoPicker,
                    inSocialApp = inSocialApp,
                    isSocialBrokenPage = isSocialBrokenPage,
                    foregroundPkg = foregroundPkg,
                    currentTaskKind = currentTaskKind,
                    hasTappedVideoPlusForTask = hasTappedVideoPlusForTask,
                    hasLikedSocialForTask = hasLikedSocialForTask,
                    currentTaskRequiresScreenshot = currentTaskRequiresScreenshot,
                    hasCapturedScreenshotForTask = hasCapturedScreenshotForTask,
                    hasFollowedSocialForTask = hasFollowedSocialForTask,
                    alreadyFollowedWordPresent = alreadyFollowedWordPresent,
                    followWordPresent = followWordPresent,
                    socialFollowTapAttempts = socialFollowTapAttempts,
                    isVerifyDoneScreen = isVerifyDoneScreen,
                    isInProgressSubScreen = isInProgressSubScreen,
                    shouldCancelTaskOnReturn = shouldCancelTaskOnReturn,
                    socialOpenAttemptsForTask = socialOpenAttemptsForTask,
                    hasUploadedScreenshotOnModal = hasUploadedScreenshotOnModal,
                    effectiveVisitedForTask = effectiveVisitedForTask,
                    isPreviewReadyScreen = isPreviewReadyScreen,
                    pendingScrollAfterSkip = pendingScrollAfterSkip,
                    isTaskListPage = isTaskListPage,
                    normalizedAllTexts = normalizedAllTexts,
                    detectedPlatform = detectedPlatform
                )
                val aiOutcome = escalateAiDecision(
                    fastObservation = fastObservation,
                    recentHistory = recentHistory,
                    current = current,
                    workflowContext = workflowContext,
                    taskRequiresScreenshot = currentTaskRequiresScreenshot,
                    consecutiveTransientErrors = consecutiveTransientErrors
                )
                consecutiveTransientErrors = aiOutcome.consecutiveTransientErrors
                if (aiOutcome.shouldStop) return
                val aiDecision = aiOutcome.decision ?: continue
                observationForAction = aiOutcome.observationForAction
                aiDecision
            }

            AutoClickLoopCoordinator.updateError(null)
            AutoClickLoopCoordinator.updateRunningState(
                running = true,
                message = decision.situation
            )

            // Si l'IA signale une plateforme en pause/quota, enregistrer immédiatement le cooldown
            val aiPausedPlatform = when (decision.pausedPlatform) {
                "INSTAGRAM" -> SocialTaskPlatform.INSTAGRAM
                "TIKTOK" -> SocialTaskPlatform.TIKTOK
                else -> null
            }
            if (aiPausedPlatform != null) {
                val durMs = ((decision.pauseSeconds ?: 180).coerceIn(30, 900)) * 1000L
                val untilMs = SystemClock.elapsedRealtime() + durMs
                if (aiPausedPlatform == SocialTaskPlatform.INSTAGRAM && untilMs > instagramPausedUntilMs) {
                    instagramPausedUntilMs = untilMs
                    instagramPauseExplicitTimer = decision.pauseSeconds != null
                } else if (aiPausedPlatform == SocialTaskPlatform.TIKTOK && untilMs > tiktokPausedUntilMs) {
                    tiktokPausedUntilMs = untilMs
                    tiktokPauseExplicitTimer = decision.pauseSeconds != null
                }
            }

            var tappedSocialLink = false
            val actionOk = when (decision.action) {
                ScreenBrainAnalyzer.RobotDecisionAction.TAP -> {
                    val matchedNode = decision.targetElementId?.let { id ->
                        observationForAction.interactiveNodes.firstOrNull { it.id == id }
                    }
                    val matchedNorm = normalizeForMatch(matchedNode?.label.orEmpty())

                    // Garde-fou strict 1 : ne jamais cliquer sur une tâche J'aime si Abonnements seuls est actif
                    val blockedLikeAction = current.smartAutoSubscriptionOnly && (
                        matchedNorm.contains("j aime") ||
                            matchedNorm.contains("verifier mon j aime") ||
                            (isLikeTaskNow && (matchedNorm.contains("commencer") ||
                                matchedNorm.contains("tiktok com") ||
                                matchedNorm.contains("instagram com")))
                        )

                    // Garde-fou strict 2 : après retour d'Instagram/TikTok, ne JAMAIS rouvrir le lien -> rediriger vers la bonne action Chrome
                    val redirectedVerifyNode = if (!inSocialApp && !inPhotoPicker &&
                        isInProgressSubScreen &&
                        effectiveVisitedForTask &&
                        !matchedNorm.contains("verifier") &&
                        !matchedNorm.contains("envoyer") &&
                        !matchedNorm.contains("ajouter une capture") &&
                        !matchedNorm.contains("annuler") &&
                        !matchedNorm.contains("fermer") &&
                        matchedNorm != "x"
                    ) {
                        findRedirectedVerifyNode(
                            nodes = observationForAction.interactiveNodes,
                            screenH = screenH,
                            hasUploadedScreenshotOnModal = hasUploadedScreenshotOnModal,
                            currentTaskRequiresScreenshot = currentTaskRequiresScreenshot,
                            hasCapturedScreenshotForTask = hasCapturedScreenshotForTask,
                            currentTaskKind = currentTaskKind
                        )
                    } else null

                    if (blockedLikeAction) {
                        val cancelNode = observationForAction.interactiveNodes.firstOrNull { node ->
                            val n = normalizeForMatch(node.label)
                            n.contains("annuler la tache") || n == "x" || n.contains("fermer")
                        }
                        if (cancelNode != null) {
                            dispatchTap(cancelNode.centerX.toFloat(), cancelNode.centerY.toFloat())
                        } else {
                            performGlobalAction(GLOBAL_ACTION_BACK)
                        }
                    } else {
                        val effectiveNode = redirectedVerifyNode ?: matchedNode
                        val effectiveNorm = normalizeForMatch(effectiveNode?.label.orEmpty())
                        val targetPair: Pair<Float, Float>? = when {
                            effectiveNode != null -> effectiveNode.centerX.toFloat() to effectiveNode.centerY.toFloat()
                            decision.xPermille != null && decision.yPermille != null -> {
                                val tx = ((decision.xPermille / 1000f) * screenW)
                                    .coerceIn(20f, (screenW - 20).toFloat())
                                val ty = ((decision.yPermille / 1000f) * screenH)
                                    .coerceIn(20f, (screenH - 20).toFloat())
                                tx to ty
                            }
                            else -> null
                        }
                        if (targetPair != null) {
                            // Masquer brièvement la pilule flottante pendant tout clic pour éviter qu'elle intercepte le toucher (ex: Suivre à gauche)
                            overlayController?.setOverlayTemporarilyHiddenForScreenshot(true)
                            delay(35L)
                            var tapped = try {
                                dispatchTap(targetPair.first, targetPair.second)
                            } finally {
                                overlayController?.setOverlayTemporarilyHiddenForScreenshot(false)
                            }
                            if (!tapped || (consecutiveSameScreenCount >= 1 && !inSocialApp)) {
                                val a11yClicked = performAccessibilityClickNear(
                                    targetX = targetPair.first.toInt(),
                                    targetY = targetPair.second.toInt(),
                                    normalizedHint = effectiveNorm
                                )
                                tapped = tapped || a11yClicked
                            } else if (inSocialApp && socialFollowTapAttempts >= 1 && effectiveNode != null && effectiveNode.clickable) {
                                val a11yClicked = performAccessibilityClickNear(
                                    targetX = targetPair.first.toInt(),
                                    targetY = targetPair.second.toInt(),
                                    normalizedHint = effectiveNorm
                                )
                                tapped = tapped || a11yClicked
                            }
                            if (tapped) {
                                settingsRepository.incrementDailyClickCount()
                                val situationNorm = normalizeForMatch(decision.situation)
                                if (inSocialApp && currentTaskKind != SmartTaskKind.LIKE &&
                                    (isFollowButtonLabel(effectiveNorm) ||
                                        situationNorm.contains("suivre") ||
                                        situationNorm.contains("abonner") ||
                                        situationNorm.contains("follow") ||
                                        decision.targetElementId == null)
                                ) {
                                    // Ne pas marquer comme suivi tout de suite : on vérifiera au cycle suivant que Suivre -> Suivi(e)/Abonné
                                    socialFollowTapAttempts += 1
                                } else if (inSocialApp && currentTaskKind == SmartTaskKind.LIKE) {
                                    val looksLikeHeartTap = (effectiveNorm.contains("j aime") ||
                                        effectiveNorm.contains("aimer") ||
                                        effectiveNorm.contains("like") ||
                                        situationNorm.contains("coeur") ||
                                        situationNorm.contains("j aime") ||
                                        situationNorm.contains("like")) &&
                                        !situationNorm.contains("plus") &&
                                        !situationNorm.contains("avatar") &&
                                        !isFollowButtonLabel(effectiveNorm)
                                    val looksLikePlusTap = isFollowButtonLabel(effectiveNorm) ||
                                        situationNorm.contains("plus") ||
                                        situationNorm.contains("avatar") ||
                                        situationNorm.contains("abonner") ||
                                        situationNorm.contains("suivre")
                                    if (looksLikeHeartTap) {
                                        socialLikeTapAttempts += 1
                                    } else if (looksLikePlusTap) {
                                        hasTappedVideoPlusForTask = true
                                    }
                                } else if (!inSocialApp && !inPhotoPicker &&
                                    (effectiveNorm.contains("utiliser l application") ||
                                        effectiveNorm.contains("ouvrir dans l application") ||
                                        effectiveNorm.contains("ouvrir dans l app") ||
                                        effectiveNorm.contains("continuer dans l application") ||
                                        effectiveNorm.contains("ouvrir tiktok") ||
                                        effectiveNorm.contains("ouvrir instagram") ||
                                        effectiveNorm == "open app" ||
                                        ((effectiveNorm == "ouvrir" || effectiveNorm == "open") && !isPreviewReadyScreen && !isVerifyDoneScreen))
                                ) {
                                    tappedSocialLink = true
                                } else if (!inSocialApp && !inPhotoPicker && isInProgressSubScreen &&
                                    (!effectiveVisitedForTask || (currentTaskRequiresScreenshot && !hasCapturedScreenshotForTask))
                                ) {
                                    val rawEffectiveLabel = effectiveNode?.label?.trim().orEmpty()
                                    val isCloseSymbol = rawEffectiveLabel == "×" ||
                                        rawEffectiveLabel == "✕" ||
                                        rawEffectiveLabel == "✖" ||
                                        effectiveNorm == "x" ||
                                        effectiveNorm == "close" ||
                                        effectiveNorm.contains("fermer")
                                    val looksLikeSocialLinkTap = !isCloseSymbol &&
                                        !effectiveNorm.contains("verifier") &&
                                        !effectiveNorm.contains("envoyer") &&
                                        !effectiveNorm.contains("ajouter une capture") &&
                                        !effectiveNorm.contains("changer") &&
                                        !effectiveNorm.contains("annuler") &&
                                        !effectiveNorm.contains("ne fonctionne pas") &&
                                        (effectiveNorm.contains("instagram") ||
                                            effectiveNorm.contains("tiktok") ||
                                            effectiveNorm.contains("http") ||
                                            effectiveNorm.contains("ouvrir le profil") ||
                                            effectiveNorm.contains("ouvrir la publication") ||
                                            situationNorm.contains("lien") ||
                                            (effectiveNode == null && (situationNorm.contains("fleche") || situationNorm.contains("profil") || situationNorm.contains("publication"))))
                                    if (looksLikeSocialLinkTap) {
                                        tappedSocialLink = true
                                    }
                                }
                            }
                            tapped
                        } else {
                            true
                        }
                    }
                }
                ScreenBrainAnalyzer.RobotDecisionAction.CLOSE_SOCIAL_RETURN_BROWSER -> {
                    val gaveUpSocial = inSocialApp && (
                        (currentTaskKind != SmartTaskKind.LIKE && socialFollowTapAttempts >= 4) ||
                            (currentTaskKind == SmartTaskKind.LIKE && socialLikeTapAttempts >= 4)
                        )
                    closeSocialAppAndReturnToBrowser(lastBrowserPackage)
                    hasVisitedSocialForTask = true
                    if (gaveUpSocial) {
                        socialFailedCyclesForTask += 1
                        if (socialFailedCyclesForTask >= 2 || !currentTaskRequiresScreenshot) {
                            shouldCancelTaskOnReturn = true
                            currentTaskHandle?.let { rememberFollowedHandle(skippedTaskHandles, it) }
                        }
                    } else if (currentTaskKind == SmartTaskKind.FOLLOW) {
                        hasFollowedSocialForTask = true
                        currentTaskHandle?.let { rememberFollowedHandle(followedTaskHandles, it) }
                    } else if (currentTaskKind == SmartTaskKind.LIKE) {
                        hasLikedSocialForTask = true
                    }
                    true
                }
                ScreenBrainAnalyzer.RobotDecisionAction.SCREENSHOT -> {
                    if (inSocialApp) {
                        delay(600L)
                    }
                    val saved = performCleanScreenshot()
                    if (saved) {
                        hasCapturedScreenshotForTask = true
                        if (inSocialApp) {
                            delay(220L)
                            closeSocialAppAndReturnToBrowser(lastBrowserPackage)
                            hasVisitedSocialForTask = true
                            if (currentTaskKind == SmartTaskKind.FOLLOW) {
                                hasFollowedSocialForTask = true
                                currentTaskHandle?.let { rememberFollowedHandle(followedTaskHandles, it) }
                            } else if (currentTaskKind == SmartTaskKind.LIKE) {
                                hasLikedSocialForTask = true
                            }
                        }
                    }
                    saved
                }
                else -> executeNonTapNavigationAction(
                    action = decision.action,
                    swipeDistancePercent = current.swipeDistancePercent,
                    screenW = screenW,
                    screenH = screenH
                )
            }

            if (!actionOk) {
                consecutiveActionFailures += 1
                if (consecutiveActionFailures < 4) {
                    AutoClickLoopCoordinator.updateRunningState(
                        running = true,
                        message = "Nouvel essai action ($consecutiveActionFailures/4)..."
                    )
                    delay(450L)
                    continue
                }
                AutoClickLoopCoordinator.updateError("L'action ${decision.action.name} a été annulée par le système.")
                AutoClickLoopCoordinator.updateRunningState(
                    running = false,
                    message = "Action interrompue"
                )
                return
            }
            consecutiveActionFailures = 0

            val wasCancelingOrClosingTask = !inSocialApp && !inPhotoPicker && !inAppChooser && (
                isAlreadyTakenModal ||
                    isExpiredOrBrokenModal ||
                    isFullSpotsNow ||
                    isUnsupportedTaskModal ||
                    (current.smartAutoSubscriptionOnly && isLikeTaskNow) ||
                    (isInProgressSubScreen && (shouldCancelTaskOnReturn || socialOpenAttemptsForTask >= 3)) ||
                    (isModalOpen && consecutiveSameScreenCount >= 6)
                )
            if (wasCancelingOrClosingTask &&
                (decision.action == ScreenBrainAnalyzer.RobotDecisionAction.TAP ||
                    decision.action == ScreenBrainAnalyzer.RobotDecisionAction.BACK)
            ) {
                val canceledHandle = currentTaskHandle
                if (canceledHandle != null) {
                    rememberFollowedHandle(skippedTaskHandles, canceledHandle)
                }
                pendingScrollAfterSkip = (canceledHandle == null || consecutiveSameScreenCount >= 1)
                shouldCancelTaskOnReturn = false
                socialOpenAttemptsForTask = 0
                socialFollowTapAttempts = 0
                socialLikeTapAttempts = 0
                socialFailedCyclesForTask = 0
                verifyFailureCountForTask = 0
                hasVisitedSocialForTask = false
                hasFollowedSocialForTask = false
                hasTappedVideoPlusForTask = false
                hasLikedSocialForTask = false
                hasCapturedScreenshotForTask = false
                currentTaskRequiresScreenshot = false
                currentTaskHandle = null
                currentTaskKind = SmartTaskKind.UNKNOWN
            } else if (!inSocialApp && !inPhotoPicker && !inAppChooser && !isModalOpen && !isMyTasksPage &&
                pendingScrollAfterSkip &&
                decision.action == ScreenBrainAnalyzer.RobotDecisionAction.SWIPE_UP
            ) {
                pendingScrollAfterSkip = false
            }

            if (!inSocialApp && !inPhotoPicker && !inAppChooser &&
                decision.action == ScreenBrainAnalyzer.RobotDecisionAction.TAP
            ) {
                if (isVerifyDoneScreen && detectedPlatform != null && !normalizedAllTexts.contains("tous les reseaux")) {
                    tasksOnSinglePlatformCount += 1
                } else if (decision.situation.startsWith("Retour Tous") || decision.situation.startsWith("Basculer vers ")) {
                    tasksOnSinglePlatformCount = 0
                    shouldReturnToTousTab = false
                }
            }

            if (recentHistory.size >= 6) {
                recentHistory.removeFirst()
            }
            recentHistory.addLast("${decision.action.name}: ${decision.situation}")

            if (!inSocialApp && !isModalOpen && !isMyTasksPage && !pendingScrollAfterSkip &&
                decision.action == ScreenBrainAnalyzer.RobotDecisionAction.SWIPE_UP
            ) {
                noSubTaskScrollCount += 1
                if (noSubTaskScrollCount >= 3 && detectedPlatform != null) {
                    val emptyUntil = SystemClock.elapsedRealtime() + 120_000L
                    when (detectedPlatform) {
                        SocialTaskPlatform.INSTAGRAM -> {
                            instagramPausedUntilMs = maxOf(instagramPausedUntilMs, emptyUntil)
                            instagramPauseExplicitTimer = false
                        }
                        SocialTaskPlatform.TIKTOK -> {
                            tiktokPausedUntilMs = maxOf(tiktokPausedUntilMs, emptyUntil)
                            tiktokPauseExplicitTimer = false
                        }
                    }
                    noSubTaskScrollCount = 0
                }
            } else {
                noSubTaskScrollCount = 0
            }

            val (nextVisited, nextOpenAttempts) = executeSmartPostActionDelay(
                tappedSocialLink = tappedSocialLink,
                action = decision.action,
                waitSeconds = decision.waitSeconds,
                cadenceSeconds = current.smartAutoCadenceSeconds,
                screenSignature = screenSignature,
                hasVisitedSocialForTask = hasVisitedSocialForTask,
                socialOpenAttemptsForTask = socialOpenAttemptsForTask
            )
            hasVisitedSocialForTask = nextVisited
            socialOpenAttemptsForTask = nextOpenAttempts
        }
    }

    private data class DualPauseOutcome(
        val shouldStop: Boolean,
        val instagramPausedUntilMs: Long,
        val instagramPauseExplicitTimer: Boolean,
        val tiktokPausedUntilMs: Long,
        val tiktokPauseExplicitTimer: Boolean,
        val preferredActivePlatform: SocialTaskPlatform?,
        val lastSwitchedTab: SocialTaskPlatform?,
        val lastProbePlatform: SocialTaskPlatform,
        val clearSignatureAndScroll: Boolean
    )

    private data class SinglePauseOutcome(
        val handled: Boolean,
        val preferredActivePlatform: SocialTaskPlatform,
        val lastSwitchedTab: SocialTaskPlatform?,
        val clearSignatureAndScroll: Boolean
    )

    private data class AiEscalationOutcome(
        val decision: ScreenBrainAnalyzer.RobotDecision?,
        val observationForAction: ScreenBrainAnalyzer.ScreenObservation,
        val consecutiveTransientErrors: Int,
        val shouldStop: Boolean
    )

    private suspend fun handleDualPlatformPause(
        inSocialApp: Boolean,
        isModalOpen: Boolean,
        lastBrowserPackage: String,
        fastObservation: ScreenBrainAnalyzer.ScreenObservation,
        screenW: Int,
        screenH: Int,
        instagramPausedUntilMs: Long,
        instagramPauseExplicitTimer: Boolean,
        tiktokPausedUntilMs: Long,
        tiktokPauseExplicitTimer: Boolean,
        lastProbePlatform: SocialTaskPlatform
    ): DualPauseOutcome {
        var igUntil = instagramPausedUntilMs
        var igExplicit = instagramPauseExplicitTimer
        var ttUntil = tiktokPausedUntilMs
        var ttExplicit = tiktokPauseExplicitTimer
        var probe = lastProbePlatform

        if (inSocialApp) {
            AutoClickLoopCoordinator.updateRunningState(
                running = true,
                message = "Instagram & TikTok en pause → Chrome"
            )
            closeSocialAppAndReturnToBrowser(lastBrowserPackage)
            delay(250L)
            return DualPauseOutcome(false, igUntil, igExplicit, ttUntil, ttExplicit, null, null, probe, false)
        }
        if (isModalOpen) {
            val cancelNode = fastObservation.interactiveNodes.firstOrNull { node ->
                normalizeForMatch(node.label).contains("annuler la tache")
            } ?: findModalCloseNode(fastObservation, screenW, screenH)
            if (cancelNode != null) {
                dispatchTap(cancelNode.centerX.toFloat(), cancelNode.centerY.toFloat())
            } else {
                performGlobalAction(GLOBAL_ACTION_BACK)
            }
            delay(450L)
            return DualPauseOutcome(false, igUntil, igExplicit, ttUntil, ttExplicit, null, null, probe, false)
        }

        val nowElapsedMs = SystemClock.elapsedRealtime()
        val earliestResumeMs = minOf(igUntil, ttUntil)
        val hasExplicitBoth = igExplicit || ttExplicit
        val probeIntervalMs = if (hasExplicitBoth) (earliestResumeMs - nowElapsedMs) else 25_000L
        val waitEndMs = minOf(earliestResumeMs, nowElapsedMs + probeIntervalMs.coerceAtLeast(5_000L))

        while (loopJob?.isActive == true && SystemClock.elapsedRealtime() < waitEndMs) {
            val remTotalSec = ((earliestResumeMs - SystemClock.elapsedRealtime() + 999L) / 1000L)
                .toInt()
                .coerceAtLeast(1)
            AutoClickLoopCoordinator.updateBatchState(
                batchCount = 0,
                waitSeconds = remTotalSec,
                phase = AutoClickLoopCoordinator.WaitPhase.POST_TARGET2,
                activeTarget = 1,
                nextTarget = 1
            )
            AutoClickLoopCoordinator.updateRunningState(
                running = true,
                message = "Instagram & TikTok en pause • Reprise ${formatCompactWait(remTotalSec)}"
            )
            delay(1000L)
        }
        if (loopJob?.isActive != true) {
            return DualPauseOutcome(true, igUntil, igExplicit, ttUntil, ttExplicit, null, null, probe, false)
        }

        val afterWaitMs = SystemClock.elapsedRealtime()
        val probePlatform = when {
            afterWaitMs >= ttUntil && afterWaitMs >= igUntil -> {
                if (ttUntil <= igUntil) SocialTaskPlatform.TIKTOK else SocialTaskPlatform.INSTAGRAM
            }
            afterWaitMs >= ttUntil -> SocialTaskPlatform.TIKTOK
            afterWaitMs >= igUntil -> SocialTaskPlatform.INSTAGRAM
            else -> {
                probe = if (probe == SocialTaskPlatform.INSTAGRAM) {
                    SocialTaskPlatform.TIKTOK
                } else {
                    SocialTaskPlatform.INSTAGRAM
                }
                probe
            }
        }
        if (afterWaitMs >= igUntil) {
            igUntil = 0L
            igExplicit = false
        }
        if (afterWaitMs >= ttUntil) {
            ttUntil = 0L
            ttExplicit = false
        }

        val tabPt = findPlatformTabCoordinates(fastObservation, probePlatform, screenW, screenH)
        AutoClickLoopCoordinator.updateRunningState(
            running = true,
            message = "Vérification tâches ${probePlatform.label}..."
        )
        dispatchTap(tabPt.first, tabPt.second)
        delay(900L)
        return DualPauseOutcome(
            shouldStop = false,
            instagramPausedUntilMs = igUntil,
            instagramPauseExplicitTimer = igExplicit,
            tiktokPausedUntilMs = ttUntil,
            tiktokPauseExplicitTimer = ttExplicit,
            preferredActivePlatform = probePlatform,
            lastSwitchedTab = probePlatform,
            lastProbePlatform = probe,
            clearSignatureAndScroll = true
        )
    }

    private suspend fun handleSinglePlatformPause(
        igPaused: Boolean,
        inSocialApp: Boolean,
        isModalOpen: Boolean,
        detectedPlatform: SocialTaskPlatform?,
        lastSwitchedTab: SocialTaskPlatform?,
        lastBrowserPackage: String,
        fastObservation: ScreenBrainAnalyzer.ScreenObservation,
        screenW: Int,
        screenH: Int
    ): SinglePauseOutcome {
        val desiredPlatform = if (igPaused) SocialTaskPlatform.TIKTOK else SocialTaskPlatform.INSTAGRAM
        val pausedPlatform = if (igPaused) SocialTaskPlatform.INSTAGRAM else SocialTaskPlatform.TIKTOK

        if (inSocialApp && detectedPlatform == pausedPlatform) {
            AutoClickLoopCoordinator.updateRunningState(
                running = true,
                message = "${pausedPlatform.label} en pause → ${desiredPlatform.label}"
            )
            closeSocialAppAndReturnToBrowser(lastBrowserPackage)
            delay(250L)
            return SinglePauseOutcome(true, desiredPlatform, lastSwitchedTab, false)
        }
        if (!inSocialApp && isModalOpen && detectedPlatform == pausedPlatform) {
            val cancelNode = fastObservation.interactiveNodes.firstOrNull { node ->
                normalizeForMatch(node.label).contains("annuler la tache")
            } ?: findModalCloseNode(fastObservation, screenW, screenH)
            AutoClickLoopCoordinator.updateRunningState(
                running = true,
                message = "${pausedPlatform.label} en pause → ${desiredPlatform.label}"
            )
            if (cancelNode != null) {
                dispatchTap(cancelNode.centerX.toFloat(), cancelNode.centerY.toFloat())
            } else {
                performGlobalAction(GLOBAL_ACTION_BACK)
            }
            delay(450L)
            return SinglePauseOutcome(true, desiredPlatform, lastSwitchedTab, false)
        }
        if (!inSocialApp && !isModalOpen &&
            (detectedPlatform == pausedPlatform || lastSwitchedTab != desiredPlatform)
        ) {
            val tabPt = findPlatformTabCoordinates(fastObservation, desiredPlatform, screenW, screenH)
            AutoClickLoopCoordinator.updateRunningState(
                running = true,
                message = "${pausedPlatform.label} en pause → ${desiredPlatform.label}"
            )
            dispatchTap(tabPt.first, tabPt.second)
            delay(900L)
            return SinglePauseOutcome(true, desiredPlatform, desiredPlatform, true)
        }
        return SinglePauseOutcome(false, desiredPlatform, lastSwitchedTab, false)
    }

    private fun buildAiWorkflowContext(
        consecutiveSameScreenCount: Int,
        isAlreadyTakenModal: Boolean,
        isExpiredOrBrokenModal: Boolean,
        isFullSpotsNow: Boolean,
        isTaskTypeFilterModal: Boolean,
        isUnsupportedTaskModal: Boolean,
        subscriptionOnlyMode: Boolean,
        isLikeTaskNow: Boolean,
        isDashboardPage: Boolean,
        isMyTasksPage: Boolean,
        inAppChooser: Boolean,
        inPhotoPicker: Boolean,
        inSocialApp: Boolean,
        isSocialBrokenPage: Boolean,
        foregroundPkg: String?,
        currentTaskKind: SmartTaskKind,
        hasTappedVideoPlusForTask: Boolean,
        hasLikedSocialForTask: Boolean,
        currentTaskRequiresScreenshot: Boolean,
        hasCapturedScreenshotForTask: Boolean,
        hasFollowedSocialForTask: Boolean,
        alreadyFollowedWordPresent: Boolean,
        followWordPresent: Boolean,
        socialFollowTapAttempts: Int,
        isVerifyDoneScreen: Boolean,
        isInProgressSubScreen: Boolean,
        shouldCancelTaskOnReturn: Boolean,
        socialOpenAttemptsForTask: Int,
        hasUploadedScreenshotOnModal: Boolean,
        effectiveVisitedForTask: Boolean,
        isPreviewReadyScreen: Boolean,
        pendingScrollAfterSkip: Boolean,
        isTaskListPage: Boolean,
        normalizedAllTexts: String,
        detectedPlatform: SocialTaskPlatform?
    ): String {
        val stuckWarning = if (consecutiveSameScreenCount >= 3) {
            "ATTENTION: Écran inchangé depuis $consecutiveSameScreenCount tentatives ! Change de stratégie (ferme X, BACK, annule ou SWIPE_UP). "
        } else ""

        return stuckWarning + when {
            isAlreadyTakenModal ->
                "Tâche déjà prise ('Vous avez déjà pris cette tâche') -> NE CLIQUE PAS sur 'Ouvrir « Mes tâches »'. Ferme la fiche via 'X' en haut à droite ou BACK."
            isExpiredOrBrokenModal || isFullSpotsNow ->
                "Places prises / tâche expirée ou indisponible -> clique sur 'Annuler la tâche', 'Tâche suivante', 'X' ou BACK."
            isTaskTypeFilterModal ->
                if (subscriptionOnlyMode) {
                    "Filtre 'Type de tâche' ouvert -> clique sur 'Abonnements' puis 'X' si besoin."
                } else {
                    "Filtre 'Type de tâche' ouvert -> clique sur 'Tous les types' (ou 'Abonnements'/'J'aime') pour faire Abonnements + J'aime, puis ferme avec 'X' si besoin."
                }
            isUnsupportedTaskModal ->
                "Tâche non supportée (Commenter/Partager) -> clique sur 'Annuler la tâche', 'X' ou BACK."
            subscriptionOnlyMode && isLikeTaskNow ->
                "ALERTE TÂCHE J'AIME DÉTECTÉE -> Mode Abonnements seuls actif : clique sur 'Annuler la tâche' ou 'X'."
            isDashboardPage ->
                "Tu es sur l'accueil PR.SOCIAL -> clique sur l'onglet 'Tâches' dans la barre tout en bas (ou 'Trouver des tâches')."
            isMyTasksPage ->
                "Tu es sur la page 'Mes tâches' -> clique sur l'onglet 'Tâches' dans la barre du bas (ou en haut) pour revenir aux tâches."
            inAppChooser ->
                "Sélecteur 'Ouvrir avec' affiché -> sélectionne Instagram/TikTok selon la tâche puis 'Une seule fois'."
            inPhotoPicker ->
                "Galerie Photo Picker ouverte : si 'OK' (ou 'Ajouter') est visible en bas à droite, clique dessus ; sinon clique sur la toute première photo tout en haut à gauche de la grille 'Photos'."
            inSocialApp && isSocialBrokenPage ->
                "Page Instagram/TikTok indisponible ou introuvable -> exécute CLOSE_SOCIAL_RETURN_BROWSER pour revenir annuler sur Chrome."
            inSocialApp && currentTaskKind == SmartTaskKind.LIKE ->
                buildString {
                    append("Dans l'app sociale ($foregroundPkg) pour tâche J'AIME : ")
                    append("plusClique=${if (hasTappedVideoPlusForTask) "OUI" else "NON"}, ")
                    append("coeurClique=${if (hasLikedSocialForTask) "OUI" else "NON"}, ")
                    append("capturePreuveRequise=${if (currentTaskRequiresScreenshot) "OUI" else "NON"}, ")
                    append("capturePrise=${if (hasCapturedScreenshotForTask) "OUI" else "NON"}. ")
                    append("Si un popup ('Plus tard'/'Pas maintenant'/'Not now') gêne, ferme-le. Sur vidéo TikTok : clique d'abord sur le '+' sur l'avatar à droite s'il est encore visible, puis sur le cœur blanc juste en dessous. Quand le cœur est rouge/aimé : choisis SCREENSHOT si capturePreuveRequise=OUI et pas encore prise, sinon CLOSE_SOCIAL_RETURN_BROWSER.")
                }
            inSocialApp ->
                if (hasFollowedSocialForTask || (alreadyFollowedWordPresent && !followWordPresent)) {
                    if (currentTaskRequiresScreenshot && !hasCapturedScreenshotForTask) {
                        "Dans l'app sociale ($foregroundPkg) : suivi confirmé et capture requise -> exécute SCREENSHOT maintenant !"
                    } else {
                        "Dans l'app sociale ($foregroundPkg) : suivi effectué -> exécute CLOSE_SOCIAL_RETURN_BROWSER."
                    }
                } else if (socialFollowTapAttempts >= 1) {
                    "Dans l'app sociale ($foregroundPkg) : $socialFollowTapAttempts clic(s) précédent(s) n'ont PAS validé le bouton Suivre ! Regarde VISUELLEMENT la capture d'écran, trouve le bouton BLEU 'Suivre' (pleine largeur ou moitié gauche à côté de 'Envoyer un message') ou ROUGE 'S'abonner', et donne directement les coordonnées visuelles (xPermille, yPermille) du centre du bouton coloré (ou targetElementId exact). NE QUITTES PAS tant qu'il reste bleu/rouge !"
                } else {
                    "Dans l'app sociale ($foregroundPkg) : ferme un popup éventuel ('Plus tard'/'Pas maintenant') ou clique au centre exact du bouton BLEU 'Suivre' / ROUGE 'S'abonner' / 'Follow' (jamais 'Envoyer un message' ni 'Contacter', WAIT si chargement)."
                }
            isVerifyDoneScreen ->
                "Vérification lancée -> clique sur 'Tâche suivante' (jamais 'Ouvrir « Mes tâches »')."
            isInProgressSubScreen && (shouldCancelTaskOnReturn || socialOpenAttemptsForTask >= 3) ->
                "Lien/page sociale cassée ou impossible à ouvrir -> clique sur 'Annuler la tâche', 'X' ou BACK."
            isInProgressSubScreen ->
                when {
                    hasUploadedScreenshotOnModal ->
                        "Capture déjà jointe -> clique UNIQUEMENT sur 'Envoyer pour vérification'."
                    currentTaskRequiresScreenshot && hasCapturedScreenshotForTask ->
                        "Preuve capturée -> clique sur le bouton orange en bas 'Ajouter une capture d'écran' (pas le titre plus haut)."
                    effectiveVisitedForTask && !currentTaskRequiresScreenshot ->
                        "Action sociale déjà faite -> clique UNIQUEMENT sur 'Vérifier mon abonnement' ou 'Vérifier mon J'aime'. Ne reclique pas sur le lien."
                    else ->
                        "Fiche 'En cours' avant ouverture -> clique sur le lien (www.instagram.../www.tiktok.../vt.tiktok...) ou flèche ↗ (JAMAIS l'icône copier)."
                }
            isPreviewReadyScreen ->
                "Fiche aperçu -> clique sur 'Commencer'."
            pendingScrollAfterSkip ->
                "Tâche précédente ignorée/fermée -> fais SWIPE_UP pour passer aux suivantes."
            isTaskListPage && normalizedAllTexts.contains("tous les reseaux") && detectedPlatform == null ->
                "Liste 'Tous les réseaux' -> exécute les tâches Instagram ET TikTok ('Abonnement sur Instagram/TikTok', 'J'aime sur Instagram/TikTok' si autorisé). Ignore YouTube, Telegram, LinkedIn et MAX. Tu peux changer d'onglet en haut si besoin."
            else ->
                if (subscriptionOnlyMode) {
                    "Liste des tâches : sélectionne la première tâche 'Abonnement sur Instagram' ou 'Abonnement sur TikTok' (jamais 'Commenter sur ...'), ou SWIPE_UP."
                } else {
                    "Liste des tâches : sélectionne la première tâche 'Abonnement sur ...' ou 'J'aime sur ...' pour Instagram ou TikTok (jamais 'Commenter sur ...' ni le rond vert '...' sur le bord), ou SWIPE_UP."
                }
        }
    }

    private suspend fun detectInstagramBlueFollowDecision(
        screenH: Int,
        suggestionsBoundaryY: Int?
    ): ScreenBrainAnalyzer.RobotDecision? {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.R) return null
        val maxYNorm = if (suggestionsBoundaryY != null && screenH > 0) {
            ((suggestionsBoundaryY.toFloat() / screenH.toFloat()) - 0.01f).coerceIn(0.25f, 0.68f)
        } else {
            0.68f
        }
        var rawBitmap: Bitmap? = null
        overlayController?.setOverlayTemporarilyHiddenForScreenshot(true)
        try {
            delay(50L)
            rawBitmap = withTimeoutOrNull(900L) {
                captureAccessibilityBitmap()
            }
        } finally {
            overlayController?.setOverlayTemporarilyHiddenForScreenshot(false)
        }
        val centerFrac = try {
            rawBitmap?.let { bmp ->
                withContext(Dispatchers.Default) {
                    OrangeButtonDetector.findBlueFollowButtonCenter(
                        bitmap = bmp,
                        minYNormalized = 0.14f,
                        maxYNormalized = maxYNorm
                    )
                }
            }
        } finally {
            if (rawBitmap != null && !rawBitmap.isRecycled) {
                rawBitmap.recycle()
            }
        } ?: return null

        return ScreenBrainAnalyzer.RobotDecision(
            situation = "Clic visuel Suivre Instagram",
            action = ScreenBrainAnalyzer.RobotDecisionAction.TAP,
            targetElementId = null,
            xPermille = (centerFrac.first * 1000f).toInt().coerceIn(20, 980),
            yPermille = (centerFrac.second * 1000f).toInt().coerceIn(20, 980),
            waitSeconds = 2
        )
    }

    private suspend fun escalateAiDecision(
        fastObservation: ScreenBrainAnalyzer.ScreenObservation,
        recentHistory: ArrayDeque<String>,
        current: RecognitionSettings,
        workflowContext: String,
        taskRequiresScreenshot: Boolean,
        consecutiveTransientErrors: Int
    ): AiEscalationOutcome {
        AutoClickLoopCoordinator.updateRunningState(
            running = true,
            message = "Analyse visuelle IA..."
        )

        var rawBitmap: Bitmap? = null
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            overlayController?.setOverlayTemporarilyHiddenForScreenshot(true)
            try {
                delay(60L)
                rawBitmap = withTimeoutOrNull(900L) {
                    captureAccessibilityBitmap()
                }
            } finally {
                overlayController?.setOverlayTemporarilyHiddenForScreenshot(false)
            }
        }

        if (loopJob?.isActive != true) {
            if (rawBitmap != null && !rawBitmap.isRecycled) {
                rawBitmap.recycle()
            }
            return AiEscalationOutcome(null, fastObservation, consecutiveTransientErrors, true)
        }

        val scaledBitmap = rawBitmap?.let { ScreenBrainAnalyzer.scaleForAi(it) }
        val observationForAction = fastObservation.copy(screenshotBitmap = scaledBitmap)

        val decisionResult = try {
            ScreenBrainAnalyzer.analyzeNextStep(
                context = applicationContext,
                observation = observationForAction,
                recentHistory = recentHistory.toList(),
                allowScreenshots = current.smartAutoAllowScreenshots,
                subscriptionOnlyMode = current.smartAutoSubscriptionOnly,
                workflowContext = workflowContext,
                taskRequiresScreenshot = taskRequiresScreenshot
            )
        } finally {
            if (scaledBitmap != null && scaledBitmap !== rawBitmap && !scaledBitmap.isRecycled) {
                scaledBitmap.recycle()
            }
            if (rawBitmap != null && !rawBitmap.isRecycled) {
                rawBitmap.recycle()
            }
        }

        if (loopJob?.isActive != true) {
            return AiEscalationOutcome(null, observationForAction, consecutiveTransientErrors, true)
        }

        if (decisionResult.isFailure) {
            val err = decisionResult.exceptionOrNull()
            val transient = ScreenBrainAnalyzer.isTransientOverloadError(err)
            val maxRetries = if (transient) 15 else 2
            val msgLower = err?.message.orEmpty().lowercase(Locale.ROOT)
            val isAuthConfigError = msgLower.contains("app check") ||
                msgLower.contains("401") ||
                msgLower.contains("403")
            if (!isAuthConfigError && consecutiveTransientErrors < maxRetries) {
                val nextErrCount = consecutiveTransientErrors + 1
                val backoffMs = minOf(7_500L, 1_400L * nextErrCount)
                AutoClickLoopCoordinator.updateError(null)
                AutoClickLoopCoordinator.updateRunningState(
                    running = true,
                    message = "Nouvel essai IA ($nextErrCount/$maxRetries)..."
                )
                delay(backoffMs)
                return AiEscalationOutcome(null, observationForAction, nextErrCount, false)
            } else {
                val errMsg = err?.localizedMessage
                    ?.takeIf { it.isNotBlank() }
                    ?: "Impossible d'analyser l'écran avec l'IA."
                AutoClickLoopCoordinator.updateError(errMsg)
                AutoClickLoopCoordinator.updateRunningState(
                    running = false,
                    message = "Erreur IA"
                )
                return AiEscalationOutcome(null, observationForAction, consecutiveTransientErrors, true)
            }
        }

        return AiEscalationOutcome(decisionResult.getOrThrow(), observationForAction, 0, false)
    }

    private fun findRedirectedVerifyNode(
        nodes: List<ScreenBrainAnalyzer.UiTargetNode>,
        screenH: Int,
        hasUploadedScreenshotOnModal: Boolean,
        currentTaskRequiresScreenshot: Boolean,
        hasCapturedScreenshotForTask: Boolean,
        currentTaskKind: SmartTaskKind
    ): ScreenBrainAnalyzer.UiTargetNode? {
        return when {
            hasUploadedScreenshotOnModal -> {
                nodes
                    .filter { normalizeForMatch(it.label).contains("envoyer pour verification") }
                    .minWithOrNull(
                        compareBy<ScreenBrainAnalyzer.UiTargetNode>(
                            { !it.hasOwnLabel },
                            { !it.clickable },
                            { it.width.toLong() * it.height.toLong() }
                        )
                    )
            }
            currentTaskRequiresScreenshot && hasCapturedScreenshotForTask -> {
                nodes
                    .filter {
                        val n = normalizeForMatch(it.label)
                        n.contains("ajouter une capture") && it.centerY > (screenH * 0.65f)
                    }
                    .minWithOrNull(
                        compareBy<ScreenBrainAnalyzer.UiTargetNode>(
                            { -it.centerY },
                            { !it.clickable },
                            { it.width.toLong() * it.height.toLong() }
                        )
                    )
            }
            !currentTaskRequiresScreenshot -> {
                nodes
                    .filter {
                        val n = normalizeForMatch(it.label)
                        if (currentTaskKind == SmartTaskKind.LIKE) {
                            n.contains("verifier mon j aime") || (n.contains("verifier") && !n.contains("en verification"))
                        } else {
                            n.contains("verifier mon abonnement") || (n.contains("verifier") && !n.contains("en verification"))
                        }
                    }
                    .minWithOrNull(
                        compareBy<ScreenBrainAnalyzer.UiTargetNode>(
                            { !it.hasOwnLabel },
                            { !it.clickable },
                            { it.width.toLong() * it.height.toLong() }
                        )
                    )
            }
            else -> null
        }
    }

    private suspend fun executeNonTapNavigationAction(
        action: ScreenBrainAnalyzer.RobotDecisionAction,
        swipeDistancePercent: Int,
        screenW: Int,
        screenH: Int
    ): Boolean {
        return when (action) {
            ScreenBrainAnalyzer.RobotDecisionAction.SWIPE_UP -> {
                performDirectionalSwipe(
                    direction = SwipeDir.UP,
                    distancePercent = swipeDistancePercent.coerceIn(45, 70),
                    screenW = screenW,
                    screenH = screenH
                )
            }
            ScreenBrainAnalyzer.RobotDecisionAction.SWIPE_DOWN -> {
                performDirectionalSwipe(
                    direction = SwipeDir.DOWN,
                    distancePercent = swipeDistancePercent.coerceIn(45, 70),
                    screenW = screenW,
                    screenH = screenH
                )
            }
            ScreenBrainAnalyzer.RobotDecisionAction.SWIPE_LEFT -> {
                performDirectionalSwipe(
                    direction = SwipeDir.LEFT,
                    distancePercent = swipeDistancePercent.coerceIn(45, 70),
                    screenW = screenW,
                    screenH = screenH
                )
            }
            ScreenBrainAnalyzer.RobotDecisionAction.SWIPE_RIGHT -> {
                performDirectionalSwipe(
                    direction = SwipeDir.RIGHT,
                    distancePercent = swipeDistancePercent.coerceIn(45, 70),
                    screenW = screenW,
                    screenH = screenH
                )
            }
            ScreenBrainAnalyzer.RobotDecisionAction.OPEN_RECENTS -> {
                performGlobalAction(GLOBAL_ACTION_RECENTS)
                delay(500L)
                true
            }
            ScreenBrainAnalyzer.RobotDecisionAction.BACK -> {
                performGlobalAction(GLOBAL_ACTION_BACK)
            }
            else -> true
        }
    }

    private suspend fun executeSmartPostActionDelay(
        tappedSocialLink: Boolean,
        action: ScreenBrainAnalyzer.RobotDecisionAction,
        waitSeconds: Int,
        cadenceSeconds: Int,
        screenSignature: String,
        hasVisitedSocialForTask: Boolean,
        socialOpenAttemptsForTask: Int
    ): Pair<Boolean, Int> {
        if (tappedSocialLink) {
            AutoClickLoopCoordinator.updateRunningState(
                running = true,
                message = "Ouverture Instagram / TikTok..."
            )
            val socialLaunched = waitForSocialAppLaunch(maxWaitSeconds = maxOf(6, waitSeconds))
            return if (socialLaunched) {
                true to 0
            } else {
                hasVisitedSocialForTask to (socialOpenAttemptsForTask + 1)
            }
        } else if (action == ScreenBrainAnalyzer.RobotDecisionAction.CLOSE_SOCIAL_RETURN_BROWSER) {
            delay(kotlin.random.Random.nextLong(900L, 1_900L))
        } else {
            val cadenceSec = cadenceSeconds.coerceIn(0, 15)
            if (cadenceSec == 0) {
                val maxWaitMs = when (action) {
                    ScreenBrainAnalyzer.RobotDecisionAction.WAIT -> (waitSeconds.coerceIn(1, 5) * 1000L)
                    else -> (waitSeconds.coerceIn(1, 4) * 550L).coerceIn(550L, 2000L)
                }
                waitForUiChangeOrElapsed(
                    previousSignature = screenSignature,
                    minDelayMs = 280L,
                    maxDelayMs = maxWaitMs
                )
            } else {
                val waitSec = maxOf(waitSeconds, cadenceSec).coerceIn(1, 15)
                var rem = waitSec
                while (loopJob?.isActive == true && rem > 0) {
                    AutoClickLoopCoordinator.updateBatchState(
                        batchCount = 0,
                        waitSeconds = rem,
                        phase = AutoClickLoopCoordinator.WaitPhase.POST_TARGET2,
                        activeTarget = 1,
                        nextTarget = 1
                    )
                    delay(1000L)
                    rem -= 1
                }
            }
        }
        return hasVisitedSocialForTask to socialOpenAttemptsForTask
    }

    private suspend fun waitForUiChangeOrElapsed(
        previousSignature: String,
        minDelayMs: Long,
        maxDelayMs: Long
    ) {
        delay(minDelayMs)
        val deadlineMs = SystemClock.elapsedRealtime() + (maxDelayMs - minDelayMs).coerceAtLeast(0L)
        val (screenW, screenH) = readScreenDimensions()
        while (loopJob?.isActive == true && SystemClock.elapsedRealtime() < deadlineMs) {
            val roots = collectAccessibleWindowRoots()
            val fgPkg = resolveForegroundPackage(roots)
            val obs = try {
                ScreenBrainAnalyzer.collectObservation(
                    roots = roots,
                    foregroundPackage = fgPkg,
                    ownPackageName = packageName,
                    screenWidth = screenW,
                    screenHeight = screenH,
                    bitmap = null
                )
            } finally {
                roots.forEach { node ->
                    @Suppress("DEPRECATION")
                    runCatching { node?.recycle() }
                }
            }
            val currentSig = buildScreenSignature(fgPkg, obs)
            if (currentSig != previousSignature) {
                return
            }
            delay(160L)
        }
    }

    private fun buildScreenSignature(
        foregroundPkg: String?,
        observation: ScreenBrainAnalyzer.ScreenObservation
    ): String {
        return buildString {
            append(foregroundPkg.orEmpty())
            append('|')
            append(observation.visibleTexts.size)
            append('|')
            append(observation.interactiveNodes.size)
            append('|')
            append(observation.visibleTexts.take(4).joinToString("|"))
            append('|')
            append(observation.visibleTexts.takeLast(8).joinToString("|"))
        }
    }

    private suspend fun waitForSocialAppLaunch(maxWaitSeconds: Int): Boolean {
        val totalMs = (maxWaitSeconds.coerceIn(3, 8) * 1000L)
        val deadlineMs = SystemClock.elapsedRealtime() + totalMs
        while (loopJob?.isActive == true && SystemClock.elapsedRealtime() < deadlineMs) {
            val remainingSec = (((deadlineMs - SystemClock.elapsedRealtime()) + 999L) / 1000L).toInt().coerceAtLeast(1)
            AutoClickLoopCoordinator.updateBatchState(
                batchCount = 0,
                waitSeconds = remainingSec,
                phase = AutoClickLoopCoordinator.WaitPhase.POST_TARGET2,
                activeTarget = 1,
                nextTarget = 1
            )
            delay(250L)
            val currentPkg = currentForegroundPackageQuick()
            if (isSocialAppPackage(currentPkg)) {
                // Laisser un délai humain pour le chargement naturel du profil/vidéo
                delay(HumanBehaviorHelper.socialLaunchSettleDelayMs())
                return true
            }
            val lowPkg = currentPkg?.lowercase(Locale.ROOT).orEmpty()
            if (lowPkg == "android" || lowPkg.contains("intentresolver") || lowPkg.contains("resolver")) {
                return false
            }
        }
        return false
    }

    private suspend fun closeSocialAppAndReturnToBrowser(browserPkg: String) {
        // Temps de présence naturel sur Instagram/TikTok avant de quitter la page
        delay(HumanBehaviorHelper.postActionDwellDelayMs(isLikeTask = false))
        if (loopJob?.isActive != true) return

        var fg = currentForegroundPackageQuick()
        if (isSocialAppPackage(fg)) {
            performGlobalAction(GLOBAL_ACTION_BACK)
            var waited = 0L
            while (loopJob?.isActive == true && waited < 1_300L) {
                delay(150L)
                waited += 150L
                fg = currentForegroundPackageQuick()
                if (!isSocialAppPackage(fg)) break
            }
        }
        if (loopJob?.isActive != true) return

        fg = currentForegroundPackageQuick()
        if (isSocialAppPackage(fg)) {
            performGlobalAction(GLOBAL_ACTION_BACK)
            var waited2 = 0L
            while (loopJob?.isActive == true && waited2 < 900L) {
                delay(150L)
                waited2 += 150L
                fg = currentForegroundPackageQuick()
                if (!isSocialAppPackage(fg)) break
            }
        }
        if (loopJob?.isActive != true) return

        if (!isBrowserPackage(fg)) {
            bringBrowserToFront(browserPkg)
            var waited = 0L
            while (loopJob?.isActive == true && waited < 900L) {
                delay(150L)
                waited += 150L
                fg = currentForegroundPackageQuick()
                if (isBrowserPackage(fg)) break
            }
        }
        if (loopJob?.isActive != true) return

        if (!isBrowserPackage(fg)) {
            performGlobalAction(GLOBAL_ACTION_RECENTS)
            delay(500L)
        }
    }

    private fun bringBrowserToFront(preferredBrowserPkg: String): Boolean {
        val candidates = listOf(
            preferredBrowserPkg,
            "com.android.chrome",
            "com.sec.android.app.sbrowser",
            "org.mozilla.firefox",
            "com.brave.browser",
            "com.opera.browser"
        ).distinct()

        for (pkg in candidates) {
            val launchIntent = packageManager.getLaunchIntentForPackage(pkg) ?: continue
            launchIntent.addFlags(
                Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_REORDER_TO_FRONT
            )
            val started = runCatching {
                startActivity(launchIntent)
                true
            }.getOrDefault(false)
            if (started) return true
        }
        return false
    }

    private fun currentForegroundPackageQuick(): String? {
        val roots = collectAccessibleWindowRoots()
        return try {
            resolveForegroundPackage(roots)
        } finally {
            roots.forEach { node ->
                @Suppress("DEPRECATION")
                runCatching { node?.recycle() }
            }
        }
    }

    private fun resolveForegroundPackage(roots: List<AccessibilityNodeInfo?>): String? {
        val activeRootPkg = runCatching { rootInActiveWindow?.packageName?.toString() }.getOrNull()
        if (!activeRootPkg.isNullOrBlank() &&
            activeRootPkg != packageName &&
            activeRootPkg != "com.android.systemui"
        ) {
            return activeRootPkg
        }
        for (root in roots) {
            val pkg = root?.packageName?.toString() ?: continue
            if (pkg != packageName && pkg != "com.android.systemui") {
                return pkg
            }
        }
        return activeRootPkg
    }

    private fun isBrowserPackage(pkg: String?): Boolean {
        if (pkg.isNullOrBlank()) return false
        return pkg == "com.android.chrome" ||
            pkg.startsWith("com.chrome.") ||
            pkg == "com.sec.android.app.sbrowser" ||
            pkg.startsWith("org.mozilla.") ||
            pkg == "com.brave.browser" ||
            pkg.startsWith("com.opera.") ||
            pkg == "com.microsoft.emmx" ||
            pkg == "com.duckduckgo.mobile.android"
    }

    private fun isSocialAppPackage(pkg: String?): Boolean {
        if (pkg.isNullOrBlank()) return false
        val low = pkg.lowercase(Locale.ROOT)
        return low.contains("instagram") ||
            low.contains("musically") ||
            low.contains("tiktok") ||
            low.contains("ugc.trill") ||
            low.contains("ugc.aweme") ||
            low.contains("twitter")
    }

    private fun extractModalTargetHandle(
        rawVisibleTexts: List<String>,
        modalAnchorIdx: Int
    ): String? {
        val startIdx = if (modalAnchorIdx >= 0) modalAnchorIdx else (rawVisibleTexts.size - 12).coerceAtLeast(0)
        for (i in startIdx until rawVisibleTexts.size) {
            val raw = rawVisibleTexts[i].trim()
            val norm = normalizeForMatch(raw)
            if (norm == "compte" || norm == "recompense" || norm == "places restantes") break
            val match = Regex("@([A-Za-z0-9._]{2,40})").find(raw)
            if (match != null) {
                return match.groupValues[1].lowercase(Locale.ROOT)
            }
        }
        return null
    }

    private fun rememberFollowedHandle(store: LinkedHashSet<String>, handle: String) {
        if (store.size >= 30) {
            val oldest = store.firstOrNull()
            if (oldest != null) store.remove(oldest)
        }
        store.add(handle)
    }

    private fun isFollowButtonLabel(normalized: String): Boolean {
        if (normalized.isEmpty()) return false
        if (normalized.contains("envoyer un message") ||
            normalized.contains("contacter") ||
            normalized.contains("suggestions") ||
            normalized.contains("suivi e par") ||
            normalized.contains("suivi par") ||
            normalized.contains("suivie par") ||
            normalized.contains("suivi e s") ||
            normalized.contains("suivies") ||
            normalized.contains("suivre l activite") ||
            normalized.contains("publications") ||
            normalized.contains("followers")
        ) {
            return false
        }
        if (normalized == "suivi" ||
            normalized == "suivi e" ||
            normalized == "suivie" ||
            normalized == "abonne" ||
            normalized == "abonne e" ||
            normalized == "abonnee" ||
            normalized == "following" ||
            normalized == "requested" ||
            normalized == "demande"
        ) {
            return false
        }
        return normalized == "suivre" ||
            normalized == "bouton suivre" ||
            normalized == "appuyer pour suivre" ||
            normalized == "s abonner" ||
            normalized == "suivre en retour" ||
            normalized == "abonner" ||
            normalized == "follow" ||
            normalized == "follow back" ||
            normalized.startsWith("suivre ") ||
            normalized.startsWith("bouton suivre ") ||
            normalized.startsWith("s abonner ") ||
            normalized.startsWith("follow ")
    }

    private fun hasFollowActionText(normalizedListItems: List<String>): Boolean {
        return normalizedListItems.any { isFollowButtonLabel(it) }
    }

    private fun isStatsFollowingLabel(
        node: ScreenBrainAnalyzer.UiTargetNode,
        allNodes: List<ScreenBrainAnalyzer.UiTargetNode>,
        screenHeight: Int
    ): Boolean {
        val norm = normalizeForMatch(node.label)
        if (norm != "following" && norm != "suivi e" && norm != "suivi e s" && norm != "suivi" && norm != "suivie") {
            return false
        }
        val rowBandPx = (screenHeight * 0.055f).toInt()
        return allNodes.any { other ->
            other.id != node.id &&
                kotlin.math.abs(other.centerY - node.centerY) <= rowBandPx &&
                kotlin.math.abs(other.centerX - node.centerX) > 30 &&
                normalizeForMatch(other.label).let { otherNorm ->
                    otherNorm == "followers" ||
                        otherNorm == "likes" ||
                        otherNorm == "posts" ||
                        otherNorm == "publications" ||
                        otherNorm == "abonnes" ||
                        otherNorm == "j aime" ||
                        otherNorm == "videos"
                }
        }
    }

    private fun hasAlreadyFollowedTextExcludingStats(normalizedListItems: List<String>): Boolean {
        for (i in normalizedListItems.indices) {
            val item = normalizedListItems[i]
            if (item == "following" || item == "suivi e" || item == "suivi") {
                val from = (i - 3).coerceAtLeast(0)
                val to = (i + 3).coerceAtMost(normalizedListItems.lastIndex)
                val nearStats = (from..to).any { j ->
                    j != i && normalizedListItems[j].let { near ->
                        near == "followers" ||
                            near == "likes" ||
                            near == "posts" ||
                            near == "publications" ||
                            near == "abonnes"
                    }
                }
                if (!nearStats) return true
            } else if (hasAlreadyFollowedText(listOf(item))) {
                return true
            }
        }
        return false
    }

    private fun hasAlreadyFollowedText(normalizedListItems: List<String>): Boolean {
        return normalizedListItems.any { item ->
            item == "suivi" ||
                item == "suivi e" ||
                item == "suivie" ||
                item == "abonne" ||
                item == "abonne e" ||
                item == "abonnee" ||
                item == "following" ||
                item == "requested" ||
                item == "demande" ||
                item == "amis" ||
                item == "friends"
        }
    }

    private fun hasAlreadyLikedText(normalizedListItems: List<String>): Boolean {
        return normalizedListItems.any { item ->
            item == "je n aime plus" ||
                item == "unlike" ||
                item == "liked" ||
                item == "aime" ||
                item.contains("je n aime plus") ||
                item.contains("retirer le j aime") ||
                item.contains("supprimer le j aime") ||
                item.contains("vous avez aime")
        }
    }

    private fun isAppChooserScreen(
        pkg: String?,
        normalizedAllTexts: String
    ): Boolean {
        val low = pkg?.lowercase(Locale.ROOT).orEmpty()
        val isResolverPkg = low == "android" ||
            low.contains("intentresolver") ||
            low.contains("resolver")
        if (!isResolverPkg) return false
        return normalizedAllTexts.contains("ouvrir avec") ||
            normalizedAllTexts.contains("open with") ||
            normalizedAllTexts.contains("une seule fois") ||
            normalizedAllTexts.contains("just once")
    }

    private fun hasSocialBrokenPageText(
        normalizedAllTexts: String,
        followWordPresent: Boolean,
        alreadyFollowedWordPresent: Boolean
    ): Boolean {
        if (normalizedAllTexts.contains("cette page n est pas disponible") ||
            normalizedAllTexts.contains("page n est pas disponible") ||
            normalizedAllTexts.contains("page introuvable") ||
            normalizedAllTexts.contains("utilisateur introuvable") ||
            normalizedAllTexts.contains("compte introuvable") ||
            normalizedAllTexts.contains("user not found") ||
            normalizedAllTexts.contains("couldn t find this account") ||
            normalizedAllTexts.contains("video indisponible") ||
            normalizedAllTexts.contains("video unavailable") ||
            normalizedAllTexts.contains("video currently unavailable") ||
            normalizedAllTexts.contains("ce contenu n est pas disponible") ||
            normalizedAllTexts.contains("contenu n est pas disponible") ||
            normalizedAllTexts.contains("lien expire") ||
            normalizedAllTexts.contains("impossible de charger")
        ) {
            return true
        }
        val isPrivateOnly = normalizedAllTexts.contains("ce compte est prive") ||
            normalizedAllTexts.contains("this account is private")
        return isPrivateOnly && !followWordPresent && !alreadyFollowedWordPresent
    }

    private fun isPhotoPickerScreen(
        pkg: String?,
        normalizedListItems: List<String>,
        normalizedAllTexts: String
    ): Boolean {
        if (!pkg.isNullOrBlank()) {
            val low = pkg.lowercase(Locale.ROOT)
            if (low.contains("providers.media.module") ||
                low.contains("photopicker") ||
                low == "com.google.android.apps.photos" ||
                low.contains("documentsui") ||
                low.endsWith(".gallery") ||
                low.contains("gallery3d")
            ) {
                return true
            }
        }
        return normalizedAllTexts.contains("rechercher google photos") ||
            normalizedAllTexts.contains("search google photos") ||
            normalizedAllTexts.contains("previsualiser") ||
            (normalizedListItems.contains("photos") && normalizedListItems.contains("collections"))
    }

    private enum class SmartTaskKind {
        UNKNOWN,
        FOLLOW,
        LIKE,
        OTHER
    }

    private enum class SocialTaskPlatform(val label: String) {
        INSTAGRAM("Instagram"),
        TIKTOK("TikTok")
    }

    private data class PlatformPauseSignal(
        val platform: SocialTaskPlatform,
        val durationMs: Long,
        val explicitTimer: Boolean
    )

    private fun detectCurrentPlatform(
        foregroundPkg: String?,
        rawVisibleTexts: List<String>,
        normalizedListItems: List<String>,
        isModalOpen: Boolean,
        isDashboardPage: Boolean = false
    ): SocialTaskPlatform? {
        if (!foregroundPkg.isNullOrBlank()) {
            val lowPkg = foregroundPkg.lowercase(Locale.ROOT)
            if (lowPkg.contains("instagram")) return SocialTaskPlatform.INSTAGRAM
            if (lowPkg.contains("tiktok") ||
                lowPkg.contains("musically") ||
                lowPkg.contains("ugc.trill") ||
                lowPkg.contains("ugc.aweme")
            ) {
                return SocialTaskPlatform.TIKTOK
            }
        }

        if (isModalOpen) {
            val lastIg = normalizedListItems.indexOfLast {
                it.contains("abonnement sur instagram") ||
                    it.contains("j aime sur instagram") ||
                    it.contains("commenter sur instagram") ||
                    it.contains("partager sur instagram")
            }
            val lastTt = normalizedListItems.indexOfLast {
                it.contains("abonnement sur tiktok") ||
                    it.contains("j aime sur tiktok") ||
                    it.contains("commenter sur tiktok") ||
                    it.contains("partager sur tiktok")
            }
            if (lastIg > lastTt) return SocialTaskPlatform.INSTAGRAM
            if (lastTt > lastIg) return SocialTaskPlatform.TIKTOK
        }

        if (isDashboardPage) return null

        val urlSample = rawVisibleTexts.take(4).joinToString(" ").lowercase(Locale.ROOT)
        if (urlSample.contains("net=instagram")) return SocialTaskPlatform.INSTAGRAM
        if (urlSample.contains("net=tiktok")) return SocialTaskPlatform.TIKTOK

        // Vérifier l'en-tête de section sur pr.social (ex: "Instagram" suivi de "407 tâches")
        for (i in 0 until minOf(normalizedListItems.size - 1, 35)) {
            val item = normalizedListItems[i]
            val next = normalizedListItems[i + 1]
            if (item == "instagram" && next.contains("tache")) return SocialTaskPlatform.INSTAGRAM
            if (item == "tiktok" && next.contains("tache")) return SocialTaskPlatform.TIKTOK
        }
        return null
    }

    private fun detectLocalPlatformPause(
        rawVisibleTexts: List<String>,
        normalizedListItems: List<String>,
        normalizedAllTexts: String,
        inSocialApp: Boolean,
        isModalOpen: Boolean,
        currentPlatform: SocialTaskPlatform?
    ): PlatformPauseSignal? {
        if (inSocialApp && currentPlatform != null) {
            val socialPaused = normalizedAllTexts.contains("reessayez plus tard") ||
                normalizedAllTexts.contains("action bloquee") ||
                normalizedAllTexts.contains("try again later") ||
                normalizedAllTexts.contains("vous suivez trop vite") ||
                normalizedAllTexts.contains("suivez trop vite") ||
                normalizedAllTexts.contains("allez trop vite") ||
                normalizedAllTexts.contains("aimez trop vite") ||
                normalizedAllTexts.contains("following too fast") ||
                normalizedAllTexts.contains("going too fast") ||
                normalizedAllTexts.contains("liking too fast") ||
                normalizedAllTexts.contains("temporairement bloque") ||
                normalizedAllTexts.contains("temporarily blocked")
            if (socialPaused) {
                val (durMs, explicit) = extractPauseDurationMs(rawVisibleTexts)
                return PlatformPauseSignal(currentPlatform, durMs, explicit)
            }
            return null
        }

        val zeroTasksRegex = Regex("""(?:^|\b)0\s+taches?(?:\s+disponibles?)?\b""")
        val pauseMatchLine = normalizedListItems.firstOrNull { line ->
            !line.contains("aucune capture") &&
                !line.contains("en verification") &&
                (line.contains("en pause") ||
                    line.contains("pause pendant") ||
                    line.contains("tache en pause") ||
                    line.contains("taches en pause") ||
                    line.contains("plateforme en pause") ||
                    line.contains("compte en pause") ||
                    line.contains("reessayez dans") ||
                    line.contains("disponible dans") ||
                    line.contains("revenez dans") ||
                    line.contains("limite atteinte") ||
                    line.contains("limite quotidienne") ||
                    line.contains("quota atteint") ||
                    line.contains("aucune tache") ||
                    line.contains("pas de tache") ||
                    line.contains("plus de tache") ||
                    zeroTasksRegex.containsMatchIn(line))
        } ?: return null

        val explicitTarget = when {
            pauseMatchLine.contains("tiktok") -> SocialTaskPlatform.TIKTOK
            pauseMatchLine.contains("instagram") -> SocialTaskPlatform.INSTAGRAM
            else -> currentPlatform
        } ?: return null

        val (durMs, explicit) = extractPauseDurationMs(rawVisibleTexts)
        val fallbackMs = if (!explicit && (zeroTasksRegex.containsMatchIn(pauseMatchLine) || pauseMatchLine.contains("aucune tache") || pauseMatchLine.contains("pas de tache"))) {
            120_000L
        } else {
            durMs
        }
        return PlatformPauseSignal(explicitTarget, fallbackMs, explicit)
    }

    private fun extractPauseDurationMs(rawVisibleTexts: List<String>): Pair<Long, Boolean> {
        // Ignorer la barre d'état / URL tout en haut (indices 0..1)
        val candidates = if (rawVisibleTexts.size > 2) rawVisibleTexts.drop(2) else rawVisibleTexts
        for (raw in candidates) {
            val low = normalizeForMatch(raw)
            if (low.contains("taches") || low.contains("places")) continue

            val minMatch = Regex("""(\d{1,2})\s*(?:min|minute|minutes|mn)\b""").find(low)
            if (minMatch != null) {
                val mins = minMatch.groupValues[1].toLongOrNull() ?: 3L
                return (mins * 60_000L).coerceIn(30_000L, 15 * 60_000L) to true
            }

            val clockMatch = Regex("""\b(\d{1,2}):(\d{2})\b""").find(raw)
            if (clockMatch != null && (low.contains("pause") || low.contains("dans") || low.contains("patientez") || low.contains("reessayez"))) {
                val m = clockMatch.groupValues[1].toLongOrNull() ?: 0L
                val s = clockMatch.groupValues[2].toLongOrNull() ?: 0L
                val totalMs = (m * 60L + s) * 1000L
                if (totalMs > 0L) {
                    return totalMs.coerceIn(30_000L, 15 * 60_000L) to true
                }
            }

            val secMatch = Regex("""(\d{2,3})\s*(?:sec|seconde|secondes)\b""").find(low)
            if (secMatch != null) {
                val secs = secMatch.groupValues[1].toLongOrNull() ?: 60L
                return (secs * 1000L).coerceIn(30_000L, 15 * 60_000L) to true
            }
        }
        return 180_000L to false
    }

    private fun findTousTabNode(
        observation: ScreenBrainAnalyzer.ScreenObservation,
        screenWidth: Int,
        screenHeight: Int
    ): ScreenBrainAnalyzer.UiTargetNode? {
        val topMinY = (screenHeight * 0.11f).toInt()
        val topMaxY = (screenHeight * 0.25f).toInt()
        return observation.interactiveNodes
            .filter { node ->
                node.centerY in topMinY..topMaxY &&
                    node.height < (screenHeight * 0.14f) &&
                    node.centerX < (screenWidth * 0.35f) &&
                    normalizeForMatch(node.label).let { it == "tous" || it.startsWith("tous ") }
            }
            .minWithOrNull(
                compareBy<ScreenBrainAnalyzer.UiTargetNode>(
                    { !it.clickable },
                    { it.centerY },
                    { it.width.toLong() * it.height.toLong() }
                )
            )
    }

    private fun findTousTabCoordinates(
        observation: ScreenBrainAnalyzer.ScreenObservation,
        screenWidth: Int,
        screenHeight: Int
    ): Pair<Float, Float> {
        val matchedNode = findTousTabNode(observation, screenWidth, screenHeight)
        if (matchedNode != null) {
            return matchedNode.centerX.toFloat() to matchedNode.centerY.toFloat()
        }
        val topMinY = (screenHeight * 0.11f).toInt()
        val topMaxY = (screenHeight * 0.25f).toInt()
        val anchorY = observation.interactiveNodes
            .firstOrNull { node ->
                node.centerY in topMinY..topMaxY &&
                    node.height < (screenHeight * 0.14f) &&
                    node.centerX in (screenWidth * 0.24f).toInt()..(screenWidth * 0.60f).toInt()
            }
            ?.centerY?.toFloat() ?: (screenHeight * 0.175f)
        return (screenWidth * 0.18f) to anchorY
    }

    private fun findPlatformTabNode(
        observation: ScreenBrainAnalyzer.ScreenObservation,
        platform: SocialTaskPlatform,
        screenWidth: Int,
        screenHeight: Int
    ): ScreenBrainAnalyzer.UiTargetNode? {
        val topMinY = (screenHeight * 0.11f).toInt()
        val topMaxY = (screenHeight * 0.25f).toInt()
        val topNodes = observation.interactiveNodes.filter {
            it.centerY in topMinY..topMaxY && it.height < (screenHeight * 0.14f)
        }
        val tousAnchor = topNodes.firstOrNull {
            val n = normalizeForMatch(it.label)
            it.centerX < (screenWidth * 0.35f) && (n == "tous" || n.startsWith("tous "))
        }
        val targetKey = if (platform == SocialTaskPlatform.INSTAGRAM) "instagram" else "tiktok"
        val directNode = topNodes.firstOrNull { node ->
            val n = normalizeForMatch(node.label)
            n == targetKey || (n.contains(targetKey) && !n.contains("abonnement") && !n.contains("j aime") && !n.contains("commenter"))
        }
        if (directNode != null) return directNode

        val slotMinX = if (platform == SocialTaskPlatform.INSTAGRAM) (screenWidth * 0.24f).toInt() else (screenWidth * 0.42f).toInt()
        val slotMaxX = if (platform == SocialTaskPlatform.INSTAGRAM) (screenWidth * 0.42f).toInt() else (screenWidth * 0.59f).toInt()
        return topNodes
            .filter { node ->
                node.centerX in slotMinX..slotMaxX &&
                    (tousAnchor == null || kotlin.math.abs(node.centerY - tousAnchor.centerY) <= (screenHeight * 0.055f))
            }
            .minWithOrNull(
                compareBy<ScreenBrainAnalyzer.UiTargetNode>(
                    { !it.clickable },
                    { it.width.toLong() * it.height.toLong() }
                )
            )
    }

    private fun findPlatformTabCoordinates(
        observation: ScreenBrainAnalyzer.ScreenObservation,
        platform: SocialTaskPlatform,
        screenWidth: Int,
        screenHeight: Int
    ): Pair<Float, Float> {
        val matchedNode = findPlatformTabNode(observation, platform, screenWidth, screenHeight)
        if (matchedNode != null) {
            return matchedNode.centerX.toFloat() to matchedNode.centerY.toFloat()
        }

        val topMinY = (screenHeight * 0.11f).toInt()
        val topMaxY = (screenHeight * 0.25f).toInt()
        val tousAnchor = observation.interactiveNodes.firstOrNull { node ->
            node.centerY in topMinY..topMaxY &&
                node.height < (screenHeight * 0.14f) &&
                node.centerX < (screenWidth * 0.35f) &&
                normalizeForMatch(node.label).let { it == "tous" || it.startsWith("tous ") }
        }
        val tabBarY = tousAnchor?.centerY?.toFloat() ?: (screenHeight * 0.175f)
        val tabBarX = if (platform == SocialTaskPlatform.INSTAGRAM) {
            screenWidth * 0.34f
        } else {
            screenWidth * 0.50f
        }
        return tabBarX to tabBarY
    }

    private fun formatCompactWait(seconds: Int): String {
        val s = seconds.coerceAtLeast(0)
        return if (s >= 60) {
            val m = s / 60
            val rem = s % 60
            if (rem == 0) "${m}m" else "${m}m${rem}s"
        } else {
            "${s}s"
        }
    }

    private fun findModalCloseNode(
        observation: ScreenBrainAnalyzer.ScreenObservation,
        screenWidth: Int,
        screenHeight: Int
    ): ScreenBrainAnalyzer.UiTargetNode? {
        val labeledClose = observation.interactiveNodes
            .filter { node ->
                val raw = node.label.trim().lowercase(Locale.ROOT)
                val n = normalizeForMatch(node.label)
                raw == "×" || raw == "✕" || raw == "✖" ||
                    n == "x" || n == "close" || n == "fermer" ||
                    (n.contains("fermer") && !n.contains("tache"))
            }
            .minWithOrNull(
                compareBy<ScreenBrainAnalyzer.UiTargetNode>(
                    { !it.clickable },
                    { -it.centerX },
                    { it.width.toLong() * it.height.toLong() }
                )
            )
        if (labeledClose != null) return labeledClose

        val modalHeader = observation.interactiveNodes.lastOrNull { node ->
            val n = normalizeForMatch(node.label)
            n.contains("abonnement sur") ||
                n.contains("j aime sur") ||
                n.contains("commentaire sur") ||
                n.contains("commenter sur") ||
                n.contains("partage sur") ||
                n.contains("partager sur") ||
                n.contains("type de tache") ||
                n.contains("en verification")
        }
        val headerY = modalHeader?.centerY
        if (headerY != null) {
            val topRightClose = observation.interactiveNodes
                .filter { node ->
                    node.clickable &&
                        node.centerX > (screenWidth * 0.74f) &&
                        kotlin.math.abs(node.centerY - headerY) <= (screenHeight * 0.10f) &&
                        node.width in 20..(screenWidth * 0.22f).toInt() &&
                        node.height in 20..(screenHeight * 0.14f).toInt()
                }
                .minByOrNull { it.width.toLong() * it.height.toLong() }
            if (topRightClose != null) return topRightClose
        }
        return null
    }

    private fun tryBuildLocalSmartDecision(
        observation: ScreenBrainAnalyzer.ScreenObservation,
        normalizedAllTexts: String,
        normalizedListItems: List<String>,
        screenWidth: Int,
        screenHeight: Int,
        subscriptionOnlyMode: Boolean,
        allowScreenshots: Boolean,
        inSocialApp: Boolean,
        inPhotoPicker: Boolean,
        inAppChooser: Boolean,
        isAlreadyTakenModal: Boolean,
        isExpiredOrBrokenModal: Boolean,
        isUnsupportedTaskModal: Boolean,
        isTaskTypeFilterModal: Boolean,
        isDashboardPage: Boolean,
        isTaskListPage: Boolean,
        isMyTasksPage: Boolean,
        isSocialBrokenPage: Boolean,
        shouldCancelTaskOnReturn: Boolean,
        socialOpenAttemptsForTask: Int,
        socialFollowTapAttempts: Int,
        socialLikeTapAttempts: Int,
        pendingScrollAfterSkip: Boolean,
        skippedTaskHandles: Set<String>,
        completedTaskKeys: Set<String>,
        consecutiveSameScreenCount: Int,
        isModalOpen: Boolean,
        currentPlatform: SocialTaskPlatform?,
        preferredPlatform: SocialTaskPlatform?,
        isFullSpotsNow: Boolean,
        isLikeTaskNow: Boolean,
        currentTaskKind: SmartTaskKind,
        taskRequiresScreenshot: Boolean,
        hasCapturedScreenshotForTask: Boolean,
        hasUploadedScreenshotOnModal: Boolean,
        isVerifyDoneScreen: Boolean,
        isInProgressSubScreen: Boolean,
        isPreviewReadyScreen: Boolean,
        hasVisitedSocialForTask: Boolean,
        hasFollowedSocialForTask: Boolean,
        hasLikedSocialForTask: Boolean,
        blockedPlatform: SocialTaskPlatform? = null,
        noSubTaskScrollCount: Int = 0,
        shouldReturnToTousTab: Boolean = false,
        tasksOnSinglePlatformCount: Int = 0
    ): ScreenBrainAnalyzer.RobotDecision? {
        fun findBestNode(
            preferBottom: Boolean = false,
            predicate: (ScreenBrainAnalyzer.UiTargetNode, String) -> Boolean
        ): ScreenBrainAnalyzer.UiTargetNode? {
            val matches = observation.interactiveNodes.filter { node ->
                predicate(node, normalizeForMatch(node.label))
            }
            if (matches.isEmpty()) return null
            return matches.minWithOrNull(
                compareBy<ScreenBrainAnalyzer.UiTargetNode>(
                    { !it.hasOwnLabel },
                    { !it.clickable },
                    { (it.width.toLong() * it.height.toLong()) },
                    { if (preferBottom) -it.centerY else it.centerY },
                    { if (preferBottom) -it.id else it.id }
                )
            )
        }

        fun tapDecision(
            situation: String,
            node: ScreenBrainAnalyzer.UiTargetNode,
            waitSeconds: Int = 2
        ) = ScreenBrainAnalyzer.RobotDecision(
            situation = situation,
            action = ScreenBrainAnalyzer.RobotDecisionAction.TAP,
            targetElementId = node.id,
            xPermille = null,
            yPermille = null,
            waitSeconds = waitSeconds
        )

        fun closeOrCancelModalDecision(situation: String): ScreenBrainAnalyzer.RobotDecision {
            val cancelOrClose = findBestNode(preferBottom = true) { _, n ->
                n.contains("annuler la tache")
            } ?: findModalCloseNode(observation, screenWidth, screenHeight)
            return if (cancelOrClose != null) {
                tapDecision(situation, cancelOrClose, waitSeconds = 1)
            } else {
                ScreenBrainAnalyzer.RobotDecision(
                    situation = situation,
                    action = ScreenBrainAnalyzer.RobotDecisionAction.BACK,
                    targetElementId = null,
                    xPermille = null,
                    yPermille = null,
                    waitSeconds = 1
                )
            }
        }

        if (isAlreadyTakenModal) {
            val closeNode = findModalCloseNode(observation, screenWidth, screenHeight)
            return if (closeNode != null) {
                tapDecision("Déjà prise, fermeture", closeNode, waitSeconds = 1)
            } else {
                ScreenBrainAnalyzer.RobotDecision(
                    situation = "Déjà prise, retour",
                    action = ScreenBrainAnalyzer.RobotDecisionAction.BACK,
                    targetElementId = null,
                    xPermille = null,
                    yPermille = null,
                    waitSeconds = 1
                )
            }
        }

        if (isFullSpotsNow || isExpiredOrBrokenModal) {
            val dismissNode = findBestNode(preferBottom = true) { _, n ->
                n.contains("tache suivante") || n.contains("annuler la tache")
            } ?: findModalCloseNode(observation, screenWidth, screenHeight)
            val label = if (isFullSpotsNow) "Places prises, suite" else "Tâche expirée, fermeture"
            return if (dismissNode != null) {
                tapDecision(label, dismissNode, waitSeconds = 1)
            } else {
                ScreenBrainAnalyzer.RobotDecision(
                    situation = label,
                    action = ScreenBrainAnalyzer.RobotDecisionAction.BACK,
                    targetElementId = null,
                    xPermille = null,
                    yPermille = null,
                    waitSeconds = 1
                )
            }
        }

        if (isTaskTypeFilterModal) {
            if (consecutiveSameScreenCount == 0) {
                val filterChoice = if (subscriptionOnlyMode) {
                    findBestNode(preferBottom = true) { node, n ->
                        node.centerY > (screenHeight * 0.50f) &&
                            (n == "abonnements" || n.startsWith("abonnements "))
                    }
                } else {
                    findBestNode(preferBottom = true) { node, n ->
                        node.centerY > (screenHeight * 0.50f) &&
                            (n == "tous les types" || n.startsWith("tous les types "))
                    }
                }
                if (filterChoice != null) {
                    val label = if (subscriptionOnlyMode) "Filtre Abonnements" else "Filtre Tous les types"
                    return tapDecision(label, filterChoice, waitSeconds = 1)
                }
            }
            val closeNode = findModalCloseNode(observation, screenWidth, screenHeight)
            return if (closeNode != null) {
                tapDecision("Fermeture filtre", closeNode, waitSeconds = 1)
            } else {
                ScreenBrainAnalyzer.RobotDecision(
                    situation = "Fermeture filtre",
                    action = ScreenBrainAnalyzer.RobotDecisionAction.BACK,
                    targetElementId = null,
                    xPermille = null,
                    yPermille = null,
                    waitSeconds = 1
                )
            }
        }

        if (isUnsupportedTaskModal) {
            return closeOrCancelModalDecision("Tâche non supportée")
        }

        if (subscriptionOnlyMode && isLikeTaskNow) {
            return closeOrCancelModalDecision("Annulation tâche J'aime")
        }

        if (isInProgressSubScreen && (shouldCancelTaskOnReturn || socialOpenAttemptsForTask >= 3)) {
            val reason = if (shouldCancelTaskOnReturn) "Lien cassé, annulation" else "Ouverture impossible"
            return closeOrCancelModalDecision(reason)
        }

        if (isModalOpen && consecutiveSameScreenCount >= 6) {
            return closeOrCancelModalDecision("Déblocage fiche")
        }

        if (isDashboardPage) {
            val bottomTasksTab = findBestNode(preferBottom = true) { node, n ->
                node.centerY > (screenHeight * 0.80f) &&
                    (n == "taches" || n == "tasks")
            } ?: findBestNode { node, n ->
                node.centerY in (screenHeight * 0.22f).toInt()..(screenHeight * 0.78f).toInt() &&
                    (n.contains("trouver des taches") || n.contains("toutes les taches"))
            }
            if (bottomTasksTab != null) {
                return tapDecision("Ouverture onglet Tâches", bottomTasksTab, waitSeconds = 2)
            }
            return ScreenBrainAnalyzer.RobotDecision(
                situation = "Onglet Tâches (bas)",
                action = ScreenBrainAnalyzer.RobotDecisionAction.TAP,
                targetElementId = null,
                xPermille = 340,
                yPermille = 935,
                waitSeconds = 2
            )
        }

        if (isMyTasksPage) {
            val tasksTabNode = findBestNode(preferBottom = true) { node, n ->
                node.centerY > (screenHeight * 0.80f) &&
                    (n == "taches" || n == "tasks")
            } ?: findBestNode { node, n ->
                node.centerY < (screenHeight * 0.24f) &&
                    (n == "taches" || n == "tasks" || n == "pr")
            }
            return if (tasksTabNode != null) {
                tapDecision("Retour aux tâches", tasksTabNode, waitSeconds = 2)
            } else {
                ScreenBrainAnalyzer.RobotDecision(
                    situation = "Retour depuis Mes tâches",
                    action = ScreenBrainAnalyzer.RobotDecisionAction.BACK,
                    targetElementId = null,
                    xPermille = null,
                    yPermille = null,
                    waitSeconds = 2
                )
            }
        }

        if (inAppChooser) {
            val preferredKey = when (currentPlatform) {
                SocialTaskPlatform.TIKTOK -> "tiktok"
                SocialTaskPlatform.INSTAGRAM -> "instagram"
                null -> null
            }
            val appOption = if (preferredKey != null) {
                findBestNode { _, n -> n.contains(preferredKey) }
            } else {
                null
            }
            if (appOption != null) {
                return tapDecision("Choix $preferredKey", appOption, waitSeconds = 3)
            }
            val onceBtn = findBestNode(preferBottom = true) { _, n ->
                n == "une seule fois" || n == "just once" || n == "toujours" || n == "always"
            }
            if (onceBtn != null) {
                return tapDecision("Validation app", onceBtn, waitSeconds = 4)
            }
        }

        if (inPhotoPicker) {
            // 1. Si une photo est sélectionnée ("OK" / "Ajouter" / "Terminé" cliquable visible en bas) -> cliquer dessus
            val okNode = findBestNode(preferBottom = true) { node, n ->
                node.clickable &&
                    node.enabled &&
                    node.centerY > (screenHeight * 0.65f) &&
                    !n.endsWith(" 0") &&
                    !n.contains("(0)") &&
                    (n == "ok" || n.startsWith("ok ") || n == "ajouter" || n.startsWith("ajouter ") ||
                        n == "add" || n.startsWith("add ") || n == "termine" || n.startsWith("termine ") ||
                        n == "terminer" || n == "valider" || n == "confirmer" || n == "selectionner" ||
                        n == "done")
            }
            if (okNode != null && consecutiveSameScreenCount < 2) {
                return tapDecision("Validation capture (OK)", okNode, waitSeconds = 2)
            }

            // 2. Sinon sélectionner la photo la plus récente tout en haut à gauche sous l'onglet Photos
            val photosTabNode = observation.interactiveNodes.firstOrNull { node ->
                val n = normalizeForMatch(node.label)
                node.centerY in (screenHeight * 0.08f).toInt()..(screenHeight * 0.50f).toInt() &&
                    (n == "photos" || n == "collections")
            }
            val gridMinY = if (photosTabNode != null) {
                photosTabNode.centerY + (photosTabNode.height / 2) + (screenHeight * 0.012f).toInt()
            } else {
                (screenHeight * 0.20f).toInt()
            }
            val topLeftPhotoNode = observation.interactiveNodes
                .filter { node ->
                    val n = normalizeForMatch(node.label)
                    val isUiChrome = n == "photos" ||
                        n == "collections" ||
                        n.contains("rechercher") ||
                        n.contains("search") ||
                        n.contains("previsualiser") ||
                        n == "ok" ||
                        n.startsWith("ok ") ||
                        n == "ajouter" ||
                        n == "termine" ||
                        n == "terminer" ||
                        n == "x"
                    !isUiChrome &&
                        node.centerY in gridMinY..(screenHeight * 0.72f).toInt() &&
                        node.centerX in (screenWidth * 0.03f).toInt()..(screenWidth * 0.44f).toInt() &&
                        node.width in (screenWidth * 0.14f).toInt()..(screenWidth * 0.46f).toInt() &&
                        node.height in (screenWidth * 0.14f).toInt()..(screenHeight * 0.32f).toInt()
                }
                .minWithOrNull(
                    compareBy<ScreenBrainAnalyzer.UiTargetNode>(
                        { !it.clickable },
                        { it.centerY / 45 },
                        { it.centerX }
                    )
                )
            if (topLeftPhotoNode != null) {
                return tapDecision("Sélection capture récente", topLeftPhotoNode, waitSeconds = 1)
            }
            return null
        }

        if (inSocialApp) {
            if (isSocialBrokenPage) {
                return ScreenBrainAnalyzer.RobotDecision(
                    situation = "Page indisponible → retour",
                    action = ScreenBrainAnalyzer.RobotDecisionAction.CLOSE_SOCIAL_RETURN_BROWSER,
                    targetElementId = null,
                    xPermille = null,
                    yPermille = null,
                    waitSeconds = 1
                )
            }

            if (currentTaskKind == SmartTaskKind.LIKE) {
                val likedDone = hasAlreadyLikedText(normalizedListItems) || hasLikedSocialForTask
                if (likedDone) {
                    if (taskRequiresScreenshot && !hasCapturedScreenshotForTask && allowScreenshots) {
                        return ScreenBrainAnalyzer.RobotDecision(
                            situation = "Capture preuve J'aime",
                            action = ScreenBrainAnalyzer.RobotDecisionAction.SCREENSHOT,
                            targetElementId = null,
                            xPermille = null,
                            yPermille = null,
                            waitSeconds = 1
                        )
                    }
                    return ScreenBrainAnalyzer.RobotDecision(
                        situation = "Like fait, retour Chrome",
                        action = ScreenBrainAnalyzer.RobotDecisionAction.CLOSE_SOCIAL_RETURN_BROWSER,
                        targetElementId = null,
                        xPermille = null,
                        yPermille = null,
                        waitSeconds = 1
                    )
                }
                if (socialLikeTapAttempts >= 4) {
                    return ScreenBrainAnalyzer.RobotDecision(
                        situation = "Retour vers Chrome",
                        action = ScreenBrainAnalyzer.RobotDecisionAction.CLOSE_SOCIAL_RETURN_BROWSER,
                        targetElementId = null,
                        xPermille = null,
                        yPermille = null,
                        waitSeconds = 1
                    )
                }
                val dismissPopup = findBestNode(preferBottom = true) { _, n ->
                    n == "plus tard" || n == "pas maintenant" || n == "not now" ||
                        n == "non merci" || n == "no thanks" || n == "ignorer"
                }
                if (dismissPopup != null && !hasAlreadyLikedText(normalizedListItems)) {
                    return tapDecision("Fermeture popup", dismissPopup, waitSeconds = 1)
                }
                // Laisser Gemini Vision vérifier le '+' sur l'avatar, le cœur blanc -> rouge, puis SCREENSHOT si requis
                return null
            }

            val suggestionsBoundaryY = observation.interactiveNodes
                .filter { node ->
                    val n = normalizeForMatch(node.label)
                    node.centerY > (screenHeight * 0.25f) &&
                        (n.startsWith("suggestions pour vous") ||
                            n.startsWith("suggested for you") ||
                            n.startsWith("decouvrir des personnes") ||
                            n.startsWith("discover people"))
                }
                .minOfOrNull { it.centerY }
            val headerFollowedNode = observation.interactiveNodes.firstOrNull { node ->
                val n = normalizeForMatch(node.label)
                node.centerY in (screenHeight * 0.10f).toInt()..(screenHeight * 0.68f).toInt() &&
                    (suggestionsBoundaryY == null || node.centerY < suggestionsBoundaryY) &&
                    !isStatsFollowingLabel(node, observation.interactiveNodes, screenHeight) &&
                    hasAlreadyFollowedText(listOf(n))
            }

            if ((hasFollowedSocialForTask || headerFollowedNode != null)) {
                if (taskRequiresScreenshot && !hasCapturedScreenshotForTask && allowScreenshots) {
                    return ScreenBrainAnalyzer.RobotDecision(
                        situation = "Capture preuve abonnement",
                        action = ScreenBrainAnalyzer.RobotDecisionAction.SCREENSHOT,
                        targetElementId = null,
                        xPermille = null,
                        yPermille = null,
                        waitSeconds = 1
                    )
                }
                return ScreenBrainAnalyzer.RobotDecision(
                    situation = "Retour vers Chrome",
                    action = ScreenBrainAnalyzer.RobotDecisionAction.CLOSE_SOCIAL_RETURN_BROWSER,
                    targetElementId = null,
                    xPermille = null,
                    yPermille = null,
                    waitSeconds = 1
                )
            }
            val dismissPopup = findBestNode(preferBottom = true) { _, n ->
                n == "plus tard" || n == "pas maintenant" || n == "not now" ||
                    n == "non merci" || n == "no thanks" || n == "ignorer"
            }
            if (dismissPopup != null) {
                return tapDecision("Fermeture popup", dismissPopup, waitSeconds = 1)
            }
            val hasMessageBtn = normalizedListItems.any {
                it.contains("envoyer un message") || it == "message" || it == "contacter"
            }
            val followNode = observation.interactiveNodes
                .filter { node ->
                    val n = normalizeForMatch(node.label)
                    val widthOk = !hasMessageBtn || node.width <= (screenWidth * 0.68f).toInt()
                    val boundsOk = node.centerY in (screenHeight * 0.12f).toInt()..(screenHeight * 0.68f).toInt() &&
                        (suggestionsBoundaryY == null || node.centerY < suggestionsBoundaryY) &&
                        node.height in 20..(screenHeight * 0.15f).toInt() &&
                        widthOk
                    boundsOk && isFollowButtonLabel(n)
                }
                .minWithOrNull(
                    compareBy<ScreenBrainAnalyzer.UiTargetNode>(
                        { !it.clickable },
                        { !it.hasOwnLabel },
                        { it.width.toLong() * it.height.toLong() },
                        { it.centerY }
                    )
                )
            if (followNode != null && socialFollowTapAttempts == 0) {
                return tapDecision("Clic sur Suivre", followNode, waitSeconds = 2)
            }
            // Si un premier clic local n'a pas changé Suivre -> Suivi(e), escalader à détection visuelle / Gemini Vision !
            if (socialFollowTapAttempts in 1..3 && headerFollowedNode == null) {
                return null
            }
            if (socialFollowTapAttempts >= 4) {
                return ScreenBrainAnalyzer.RobotDecision(
                    situation = "Suivre bloqué → retour",
                    action = ScreenBrainAnalyzer.RobotDecisionAction.CLOSE_SOCIAL_RETURN_BROWSER,
                    targetElementId = null,
                    xPermille = null,
                    yPermille = null,
                    waitSeconds = 1
                )
            }
            return null
        }

        // Si Chrome affiche "Utiliser l'application" / "Ouvrir dans l'application" pour ouvrir Instagram/TikTok
        val hasExternalPromptContext = normalizedAllTexts.contains("quitter") ||
            normalizedAllTexts.contains("application") ||
            normalizedAllTexts.contains("external")
        val openAppNode = findBestNode(preferBottom = true) { _, n ->
            n == "utiliser l application" ||
                n == "ouvrir dans l application" ||
                n == "ouvrir dans l app" ||
                n == "continuer dans l application" ||
                n == "ouvrir tiktok" ||
                n == "ouvrir instagram" ||
                n == "open app" ||
                n == "open in app" ||
                ((n == "ouvrir" || n == "open") &&
                    hasExternalPromptContext &&
                    !normalizedAllTexts.contains("mes taches") &&
                    !isPreviewReadyScreen &&
                    !isVerifyDoneScreen)
        }
        if (openAppNode != null) {
            return tapDecision("Ouverture application", openAppNode, waitSeconds = 4)
        }

        if (isVerifyDoneScreen) {
            val nextNode = findBestNode(preferBottom = true) { _, n ->
                n.contains("tache suivante") && !n.contains("mes taches")
            }
            if (nextNode != null) {
                return tapDecision("Tâche suivante", nextNode, waitSeconds = 2)
            }
        }

        if (isInProgressSubScreen) {
            if (hasUploadedScreenshotOnModal) {
                val sendNode = findBestNode(preferBottom = true) { _, n ->
                    n.contains("envoyer pour verification")
                }
                if (sendNode != null) {
                    return tapDecision("Envoyer vérification", sendNode, waitSeconds = 4)
                }
            }
            if (taskRequiresScreenshot && hasCapturedScreenshotForTask) {
                val addShotNode = findBestNode(preferBottom = true) { node, n ->
                    n.contains("ajouter une capture") && node.centerY > (screenHeight * 0.65f)
                } ?: findBestNode(preferBottom = true) { _, n ->
                    n.contains("ajouter une capture")
                }
                if (addShotNode != null) {
                    return tapDecision("Ajouter capture d'écran", addShotNode, waitSeconds = 3)
                }
            }
            if (taskRequiresScreenshot && !allowScreenshots) {
                return closeOrCancelModalDecision("Capture bloquée, annulation")
            }
            if (hasVisitedSocialForTask && !taskRequiresScreenshot) {
                val verifyNode = if (currentTaskKind == SmartTaskKind.LIKE) {
                    findBestNode(preferBottom = true) { _, n ->
                        n.contains("verifier mon j aime") || (n.contains("verifier") && !n.contains("en verification"))
                    }
                } else {
                    findBestNode(preferBottom = true) { _, n ->
                        n.contains("verifier mon abonnement") || (n.contains("verifier") && !n.contains("en verification"))
                    }
                }
                if (verifyNode != null) {
                    val label = if (currentTaskKind == SmartTaskKind.LIKE) "Vérifier J'aime" else "Vérifier abonnement"
                    return tapDecision(label, verifyNode, waitSeconds = 3)
                }
                if (consecutiveSameScreenCount < 2) {
                    return ScreenBrainAnalyzer.RobotDecision(
                        situation = "Vérification en cours...",
                        action = ScreenBrainAnalyzer.RobotDecisionAction.WAIT,
                        targetElementId = null,
                        xPermille = null,
                        yPermille = null,
                        waitSeconds = 2
                    )
                }
            } else {
                val linkNode = findBestNode(preferBottom = true) { node, n ->
                    (n.contains("instagram co") || n.contains("instagr am") ||
                        n.contains("tiktok com") || n.contains("vt tiktok") || n.contains("vm tiktok") ||
                        n.contains("www instagram") || n.contains("www tiktok")) &&
                        !n.contains("copier") &&
                        node.centerX < (screenWidth * 0.85f)
                }
                if (linkNode != null) {
                    return tapDecision("Ouverture du lien", linkNode, waitSeconds = 5)
                }
            }
        }

        if (isPreviewReadyScreen && (!subscriptionOnlyMode || !isLikeTaskNow)) {
            val startNode = findBestNode(preferBottom = true) { _, n ->
                (n.startsWith("commencer") || n.contains("commencer")) &&
                    !n.contains("le lien apparait") &&
                    !n.contains("commencee")
            }
            if (startNode != null) {
                val msg = if (isLikeTaskNow) "Démarrer J'aime" else "Démarrer tâche"
                return tapDecision(msg, startNode, waitSeconds = 2)
            }
        }

        // Si la tâche précédente vient d'être fermée/ignorée (déjà prise, expirée, etc.), défiler vers le bas
        if (pendingScrollAfterSkip && !isModalOpen) {
            return ScreenBrainAnalyzer.RobotDecision(
                situation = "Passage tâche suivante",
                action = ScreenBrainAnalyzer.RobotDecisionAction.SWIPE_UP,
                targetElementId = null,
                xPermille = null,
                yPermille = null,
                waitSeconds = 1
            )
        }

        // Gestion intelligente des onglets (Tous / Instagram / TikTok) :
        // - Rester sur "Tous les réseaux" tant qu'aucune plateforme n'est en pause pour exécuter Instagram ET TikTok.
        // - Si on est sur un onglet unique (ex: TikTok seul) sans pause active et qu'une pause vient d'expirer ou après 2 tâches, revenir sur "Tous" (ou basculer vers l'autre réseau).
        val isOnTousTab = normalizedAllTexts.contains("tous les reseaux")
        if (isTaskListPage &&
            !isModalOpen &&
            !pendingScrollAfterSkip &&
            consecutiveSameScreenCount < 2
        ) {
            if (!isOnTousTab && blockedPlatform == null && currentPlatform != null &&
                (shouldReturnToTousTab || tasksOnSinglePlatformCount >= 2)
            ) {
                if (consecutiveSameScreenCount == 0) {
                    val tousNode = findTousTabNode(observation, screenWidth, screenHeight)
                    if (tousNode != null) {
                        return tapDecision("Retour Tous les réseaux", tousNode, waitSeconds = 2)
                    }
                    val tousPt = findTousTabCoordinates(observation, screenWidth, screenHeight)
                    val xPerm = ((tousPt.first / screenWidth.toFloat()) * 1000f).toInt().coerceIn(20, 980)
                    val yPerm = ((tousPt.second / screenHeight.toFloat()) * 1000f).toInt().coerceIn(20, 980)
                    return ScreenBrainAnalyzer.RobotDecision(
                        situation = "Retour Tous les réseaux",
                        action = ScreenBrainAnalyzer.RobotDecisionAction.TAP,
                        targetElementId = null,
                        xPermille = xPerm,
                        yPermille = yPerm,
                        waitSeconds = 2
                    )
                } else {
                    val otherPlatform = if (currentPlatform == SocialTaskPlatform.TIKTOK) {
                        SocialTaskPlatform.INSTAGRAM
                    } else {
                        SocialTaskPlatform.TIKTOK
                    }
                    val tabNode = findPlatformTabNode(observation, otherPlatform, screenWidth, screenHeight)
                    if (tabNode != null) {
                        return tapDecision("Basculer vers ${otherPlatform.label}", tabNode, waitSeconds = 2)
                    }
                    val tabPt = findPlatformTabCoordinates(observation, otherPlatform, screenWidth, screenHeight)
                    val xPerm = ((tabPt.first / screenWidth.toFloat()) * 1000f).toInt().coerceIn(20, 980)
                    val yPerm = ((tabPt.second / screenHeight.toFloat()) * 1000f).toInt().coerceIn(20, 980)
                    return ScreenBrainAnalyzer.RobotDecision(
                        situation = "Basculer vers ${otherPlatform.label}",
                        action = ScreenBrainAnalyzer.RobotDecisionAction.TAP,
                        targetElementId = null,
                        xPermille = xPerm,
                        yPermille = yPerm,
                        waitSeconds = 2
                    )
                }
            } else if (isOnTousTab && currentPlatform == null && (blockedPlatform != null || noSubTaskScrollCount >= 2)) {
                val targetPlatform = when (blockedPlatform) {
                    SocialTaskPlatform.INSTAGRAM -> SocialTaskPlatform.TIKTOK
                    SocialTaskPlatform.TIKTOK -> SocialTaskPlatform.INSTAGRAM
                    null -> if (preferredPlatform == SocialTaskPlatform.INSTAGRAM) {
                        SocialTaskPlatform.TIKTOK
                    } else {
                        SocialTaskPlatform.INSTAGRAM
                    }
                }
                val tabNode = findPlatformTabNode(observation, targetPlatform, screenWidth, screenHeight)
                if (tabNode != null) {
                    return tapDecision("Sélection ${targetPlatform.label}", tabNode, waitSeconds = 2)
                }
                val tabPt = findPlatformTabCoordinates(observation, targetPlatform, screenWidth, screenHeight)
                val xPerm = ((tabPt.first / screenWidth.toFloat()) * 1000f).toInt().coerceIn(20, 980)
                val yPerm = ((tabPt.second / screenHeight.toFloat()) * 1000f).toInt().coerceIn(20, 980)
                return ScreenBrainAnalyzer.RobotDecision(
                    situation = "Sélection ${targetPlatform.label}",
                    action = ScreenBrainAnalyzer.RobotDecisionAction.TAP,
                    targetElementId = null,
                    xPermille = xPerm,
                    yPermille = yPerm,
                    waitSeconds = 2
                )
            }
        }

        // Sur la liste des tâches : choisir la tâche la plus haute (Instagram ou TikTok, Abonnement ou J'aime selon le filtre)
        // tout en ignorant la plateforme éventuellement en pause, les autres réseaux, Commenter/Partager, et les comptes déjà ignorés/faits.
        val rowBandTolerancePx = (screenHeight * 0.036f).toInt()
        val taskNode = observation.interactiveNodes
            .filter { node ->
                val n = normalizeForMatch(node.label)
                val isIgRow = n.contains("instagram")
                val isTtRow = n.contains("tiktok")
                val platformAllowed = when (blockedPlatform) {
                    SocialTaskPlatform.INSTAGRAM -> isTtRow
                    SocialTaskPlatform.TIKTOK -> isIgRow
                    null -> isIgRow || isTtRow
                }
                val isUnsupportedRow = n.contains("commenter sur") ||
                    n.contains("commentaire sur") ||
                    n.contains("partager sur") ||
                    n.contains("partage sur")
                val taskAllowed = !isUnsupportedRow && (
                    n.contains("abonnement sur") ||
                        (!subscriptionOnlyMode && n.contains("j aime sur"))
                    )
                val rowKindPrefix = if (n.contains("j aime sur")) SmartTaskKind.LIKE.name else SmartTaskKind.FOLLOW.name
                val rowTextsNorm = observation.interactiveNodes
                    .filter { other -> kotlin.math.abs(other.centerY - node.centerY) <= rowBandTolerancePx }
                    .joinToString(" ") { normalizeForMatch(it.label) }
                val combinedRowNorm = "$n $rowTextsNorm"
                val notSkippedHandle = skippedTaskHandles.none { handle ->
                    val normHandle = normalizeForMatch(handle)
                    normHandle.length >= 4 && combinedRowNorm.contains(normHandle)
                }
                val notCompletedTask = completedTaskKeys.none { key ->
                    val parts = key.split(":", limit = 2)
                    parts.size == 2 &&
                        parts[0] == rowKindPrefix &&
                        normalizeForMatch(parts[1]).let { it.length >= 4 && combinedRowNorm.contains(it) }
                }
                platformAllowed &&
                    taskAllowed &&
                    notSkippedHandle &&
                    notCompletedTask &&
                    node.height <= (screenHeight * 0.16f).toInt() &&
                    node.centerX in (screenWidth * 0.16f).toInt()..(screenWidth * 0.88f).toInt() &&
                    node.centerY in (screenHeight * 0.22f).toInt()..(screenHeight * 0.86f).toInt()
            }
            .minWithOrNull(
                compareBy<ScreenBrainAnalyzer.UiTargetNode>(
                    { it.centerY / 40 },
                    { !it.hasOwnLabel },
                    { !it.clickable },
                    { it.width.toLong() * it.height.toLong() }
                )
            )
        if (taskNode != null) {
            val isLikeSelection = normalizeForMatch(taskNode.label).contains("j aime sur")
            return tapDecision(
                if (isLikeSelection) "Sélection J'aime" else "Sélection abonnement",
                taskNode,
                waitSeconds = 2
            )
        }

        // Si le filtre "Type" est bloqué sur Commentaires (ou J'aime en mode Abonnements seuls) sans tâche valide visible
        if (isTaskListPage) {
            val commentsFilterChip = findBestNode { node, n ->
                node.centerY in (screenHeight * 0.22f).toInt()..(screenHeight * 0.44f).toInt() &&
                    node.centerX < (screenWidth * 0.55f) &&
                    (n == "commentaires" || n.contains("type commentaires") ||
                        (subscriptionOnlyMode && (n == "j aime" || n.contains("type j aime"))))
            }
            if (commentsFilterChip != null) {
                return tapDecision("Réglage filtre Type", commentsFilterChip, waitSeconds = 1)
            }
        }

        if (isTaskListPage && (normalizedAllTexts.contains("j aime sur") ||
                normalizedAllTexts.contains("commenter sur") ||
                normalizedAllTexts.contains("commentaire sur") ||
                normalizedAllTexts.contains("partager sur") ||
                normalizedAllTexts.contains("partage") ||
                isOnTousTab ||
                completedTaskKeys.isNotEmpty() ||
                skippedTaskHandles.isNotEmpty())
        ) {
            return ScreenBrainAnalyzer.RobotDecision(
                situation = "Défilement liste tâches",
                action = ScreenBrainAnalyzer.RobotDecisionAction.SWIPE_UP,
                targetElementId = null,
                xPermille = null,
                yPermille = null,
                waitSeconds = 1
            )
        }

        return null
    }

    private fun normalizeForMatch(input: String): String {
        if (input.isBlank()) return ""
        val decomposed = Normalizer.normalize(input, Normalizer.Form.NFD)
        val noDiacritics = StringBuilder(decomposed.length)
        for (ch in decomposed) {
            if (Character.getType(ch) != Character.NON_SPACING_MARK.toInt()) {
                noDiacritics.append(ch)
            }
        }
        return noDiacritics.toString()
            .lowercase(Locale.FRANCE)
            .replace(Regex("[^a-z0-9]+"), " ")
            .trim()
    }

    private suspend fun runMicroTaskAutomation(initialStepCount: Int) {
        AutoClickLoopCoordinator.updateRunningState(
            running = true,
            message = "Robot micro-tâche ($initialStepCount étapes)"
        )
        delay(350L)

        var taskRun = 0
        while (loopJob?.isActive == true) {
            settingsRepository.ensureTodayDate()
            val current = settingsRepository.settings.first()
            val stepCount = current.microTaskStepCount.coerceIn(1, RecognitionSettings.MAX_TARGETS)
            val (screenW, screenH) = readScreenDimensions()
            taskRun += 1

            for (idx in 0 until stepCount) {
                if (loopJob?.isActive != true) return
                val step = current.microTaskSteps.getOrNull(idx) ?: MicroTaskStep()
                val stepNum = idx + 1

                AutoClickLoopCoordinator.updateBatchState(
                    batchCount = taskRun,
                    waitSeconds = 0,
                    activeTarget = stepNum,
                    nextTarget = stepNum
                )
                AutoClickLoopCoordinator.updateRunningState(
                    running = true,
                    message = "Tâche #$taskRun • Étape $stepNum/$stepCount : ${step.action.shortLabel}"
                )

                val stepOk = when (step.action) {
                    MicroTaskAction.TAP -> {
                        val (tapX, tapY) = resolveTargetCoordinates(current, idx, screenW, screenH)
                        val tapped = dispatchTap(tapX, tapY)
                        if (tapped) {
                            settingsRepository.incrementDailyClickCount()
                        }
                        tapped
                    }
                    MicroTaskAction.SCREENSHOT -> {
                        performCleanScreenshot()
                        true
                    }
                    MicroTaskAction.SWIPE_UP -> {
                        performDirectionalSwipe(
                            direction = SwipeDir.UP,
                            distancePercent = current.swipeDistancePercent,
                            screenW = screenW,
                            screenH = screenH
                        )
                    }
                    MicroTaskAction.SWIPE_DOWN -> {
                        performDirectionalSwipe(
                            direction = SwipeDir.DOWN,
                            distancePercent = current.swipeDistancePercent,
                            screenW = screenW,
                            screenH = screenH
                        )
                    }
                    MicroTaskAction.SWIPE_LEFT -> {
                        performDirectionalSwipe(
                            direction = SwipeDir.LEFT,
                            distancePercent = current.swipeDistancePercent,
                            screenW = screenW,
                            screenH = screenH
                        )
                    }
                    MicroTaskAction.SWIPE_RIGHT -> {
                        performDirectionalSwipe(
                            direction = SwipeDir.RIGHT,
                            distancePercent = current.swipeDistancePercent,
                            screenW = screenW,
                            screenH = screenH
                        )
                    }
                    MicroTaskAction.RECENTS -> {
                        performGlobalAction(GLOBAL_ACTION_RECENTS)
                        delay(700L)
                        true
                    }
                    MicroTaskAction.BACK -> {
                        performGlobalAction(GLOBAL_ACTION_BACK)
                        true
                    }
                    MicroTaskAction.WAIT_ONLY -> true
                }

                if (!stepOk) {
                    AutoClickLoopCoordinator.updateError("L'étape $stepNum (${step.action.shortLabel}) a été annulée.")
                    AutoClickLoopCoordinator.updateRunningState(
                        running = false,
                        message = "Interrompu à l'étape $stepNum"
                    )
                    return
                }
                if (loopJob?.isActive != true) return

                val waitSec = step.delaySeconds.coerceIn(0, 600)
                val nextNum = if (idx < stepCount - 1) stepNum + 1 else 1
                if (waitSec > 0) {
                    var rem = waitSec
                    while (loopJob?.isActive == true && rem > 0) {
                        AutoClickLoopCoordinator.updateBatchState(
                            batchCount = taskRun,
                            waitSeconds = rem,
                            phase = AutoClickLoopCoordinator.WaitPhase.POST_TARGET2,
                            activeTarget = stepNum,
                            nextTarget = nextNum
                        )
                        AutoClickLoopCoordinator.updateRunningState(
                            running = true,
                            message = "Étape $stepNum/$stepCount → $nextNum (${rem}s)"
                        )
                        delay(1000L)
                        rem -= 1
                    }
                } else {
                    delay(280L)
                }
            }

            if (loopJob?.isActive != true) return

            if (!current.microTaskLoopForever) {
                AutoClickLoopCoordinator.updateBatchState(0, 0)
                AutoClickLoopCoordinator.updateRunningState(
                    running = false,
                    message = "Micro-tâche terminée"
                )
                return
            }

            val cycleDelay = current.microTaskCycleDelaySeconds.coerceIn(0, 600)
            if (cycleDelay > 0) {
                var rem = cycleDelay
                while (loopJob?.isActive == true && rem > 0) {
                    AutoClickLoopCoordinator.updateBatchState(
                        batchCount = taskRun,
                        waitSeconds = rem,
                        phase = AutoClickLoopCoordinator.WaitPhase.POST_TARGET2,
                        activeTarget = stepCount,
                        nextTarget = 1
                    )
                    AutoClickLoopCoordinator.updateRunningState(
                        running = true,
                        message = "Prochaine tâche #${taskRun + 1} dans ${rem}s"
                    )
                    delay(1000L)
                    rem -= 1
                }
            }
        }
    }

    private suspend fun performCleanScreenshot(): Boolean {
        overlayController?.setOverlayTemporarilyHiddenForScreenshot(true)
        return try {
            delay(140L)
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
                val bitmap = withTimeoutOrNull(1400L) {
                    captureAccessibilityBitmap()
                }
                if (bitmap != null) {
                    try {
                        withContext(Dispatchers.IO) {
                            ScreenshotSaver.saveToGallery(applicationContext, bitmap)
                        }
                    } finally {
                        bitmap.recycle()
                    }
                } else {
                    performGlobalAction(GLOBAL_ACTION_TAKE_SCREENSHOT)
                }
            } else if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
                performGlobalAction(GLOBAL_ACTION_TAKE_SCREENSHOT).also { ok ->
                    if (ok) delay(350L)
                }
            } else {
                false
            }
        } finally {
            overlayController?.setOverlayTemporarilyHiddenForScreenshot(false)
        }
    }

    private suspend fun checkFullSpotsSince(
        sinceElapsedMs: Long,
        runOcrIfNeeded: Boolean
    ): Boolean {
        if (lastFullSpotsEventElapsedMs >= sinceElapsedMs) {
            return true
        }

        // Scan direct de toutes les fenêtres actives (dialogs, popups, bannières)
        val roots = collectAccessibleWindowRoots()
        val foundInTree = try {
            FullSpotsDetector.scanWindows(roots, packageName)
        } finally {
            roots.forEach { node ->
                @Suppress("DEPRECATION")
                runCatching { node?.recycle() }
            }
        }
        if (foundInTree) {
            return true
        }

        // Fallback OCR hors-ligne ML Kit sur Android 11+ (pour WebView / Canvas / image)
        if (runOcrIfNeeded && Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            val bitmap = withTimeoutOrNull(1100L) {
                captureAccessibilityBitmap()
            } ?: return false
            return try {
                FullSpotsDetector.scanBitmapWithOcr(bitmap)
            } finally {
                bitmap.recycle()
            }
        }

        return false
    }

    private fun collectAccessibleWindowRoots(): List<AccessibilityNodeInfo?> {
        val result = mutableListOf<AccessibilityNodeInfo?>()
        val activeRoot = runCatching { rootInActiveWindow }.getOrNull()
        val activePkg = activeRoot?.packageName?.toString()
        val filterToActivePkg = !activePkg.isNullOrBlank() &&
            activePkg != packageName &&
            activePkg != "com.android.systemui"

        runCatching {
            windows?.forEach { win ->
                if (win.type == AccessibilityWindowInfo.TYPE_APPLICATION) {
                    val root = win.root
                    val pkg = root?.packageName?.toString()
                    val allowed = root != null &&
                        pkg != packageName &&
                        pkg != "com.android.systemui" &&
                        (!filterToActivePkg || pkg == activePkg)
                    if (allowed) {
                        result.add(root)
                    } else {
                        @Suppress("DEPRECATION")
                        runCatching { root?.recycle() }
                    }
                }
            }
        }
        if (result.isEmpty()) {
            if (activeRoot != null && activePkg != packageName && activePkg != "com.android.systemui") {
                result.add(activeRoot)
            } else {
                @Suppress("DEPRECATION")
                runCatching { activeRoot?.recycle() }
            }
        } else {
            @Suppress("DEPRECATION")
            runCatching { activeRoot?.recycle() }
        }
        return result
    }

    /**
     * Exécute la chaîne : Intervalle 1→2 -> Cible 2 -> ... -> Cible N -> Intervalle N→1 (reprise Cible 1).
     */
    private suspend fun runMultiTargetSequence(
        batchProgressToShow: Int,
        triggeredByOrange: Boolean,
        customFirstReason: String? = null
    ): Boolean {
        val initialSnapshot = settingsRepository.settings.first()
        val count = initialSnapshot.targetCount.coerceIn(2, RecognitionSettings.MAX_TARGETS)

        // Intervalle 1 → 2
        val firstInterval = initialSnapshot.forwardIntervals.getOrNull(0) ?: TargetIntervalConfig()
        val firstIntervalOk = executeTransitionInterval(
            batchProgressToShow = batchProgressToShow,
            fromTarget = 1,
            toTarget = 2,
            intervalConfig = firstInterval,
            forcedPreWaitSeconds = if (triggeredByOrange) ORANGE_PRE_CLICK_SECONDS else null,
            phase = if (triggeredByOrange) {
                AutoClickLoopCoordinator.WaitPhase.ORANGE_PRE_CLICK
            } else {
                AutoClickLoopCoordinator.WaitPhase.POST_TARGET2
            },
            customReason = customFirstReason
        )
        if (!firstIntervalOk) return false

        // Parcours des cibles 2 à N
        for (targetIndex in 1 until count) {
            if (loopJob?.isActive != true) return false
            val latest = settingsRepository.settings.first()
            val (screenW, screenH) = readScreenDimensions()
            val (tapX, tapY) = resolveTargetCoordinates(latest, targetIndex, screenW, screenH)
            val targetNumber = targetIndex + 1

            AutoClickLoopCoordinator.updateBatchState(
                batchCount = batchProgressToShow,
                waitSeconds = 0,
                activeTarget = targetNumber,
                nextTarget = targetNumber
            )
            AutoClickLoopCoordinator.updateRunningState(
                running = true,
                message = "Clic Cible $targetNumber/$count"
            )

            val tapOk = dispatchTap(tapX, tapY)
            if (!tapOk) {
                AutoClickLoopCoordinator.updateError("Le clic sur la cible $targetNumber a été annulé.")
                AutoClickLoopCoordinator.updateRunningState(
                    running = false,
                    message = "Interrompu sur cible $targetNumber"
                )
                return false
            }

            if (targetIndex < count - 1) {
                val nextInterval = latest.forwardIntervals.getOrNull(targetIndex) ?: TargetIntervalConfig()
                val nextOk = executeTransitionInterval(
                    batchProgressToShow = batchProgressToShow,
                    fromTarget = targetNumber,
                    toTarget = targetNumber + 1,
                    intervalConfig = nextInterval,
                    forcedPreWaitSeconds = null,
                    phase = AutoClickLoopCoordinator.WaitPhase.POST_TARGET2
                )
                if (!nextOk) return false
            } else {
                // Dernier intervalle : Dernière cible → reprise Cible 1
                val returnOk = executeTransitionInterval(
                    batchProgressToShow = batchProgressToShow,
                    fromTarget = targetNumber,
                    toTarget = 1,
                    intervalConfig = latest.returnInterval,
                    forcedPreWaitSeconds = null,
                    phase = AutoClickLoopCoordinator.WaitPhase.POST_TARGET2
                )
                if (!returnOk) return false
            }
        }

        return loopJob?.isActive == true
    }

    private suspend fun executeTransitionInterval(
        batchProgressToShow: Int,
        fromTarget: Int,
        toTarget: Int,
        intervalConfig: TargetIntervalConfig,
        forcedPreWaitSeconds: Int?,
        phase: AutoClickLoopCoordinator.WaitPhase,
        customReason: String? = null
    ): Boolean {
        val waitSec = forcedPreWaitSeconds ?: intervalConfig.delaySeconds.coerceIn(0, 600)

        if (forcedPreWaitSeconds != null) {
            var remaining = waitSec
            while (loopJob?.isActive == true && remaining > 0) {
                AutoClickLoopCoordinator.updateBatchState(
                    batchCount = batchProgressToShow,
                    waitSeconds = remaining,
                    phase = phase,
                    activeTarget = fromTarget,
                    nextTarget = toTarget,
                    recentsActive = false
                )
                AutoClickLoopCoordinator.updateRunningState(
                    running = true,
                    message = "Bouton orange → ${remaining}s avant Cible $toTarget"
                )
                delay(1000L)
                remaining -= 1
            }
            if (loopJob?.isActive != true) return false

            if (intervalConfig.openRecents) {
                AutoClickLoopCoordinator.updateRunningState(
                    running = true,
                    message = "Onglets ouverts → Cible $toTarget"
                )
                performGlobalAction(GLOBAL_ACTION_RECENTS)
                delay(750L)
            }
            return loopJob?.isActive == true
        }

        if (intervalConfig.openRecents) {
            performGlobalAction(GLOBAL_ACTION_RECENTS)
            if (waitSec == 0) {
                AutoClickLoopCoordinator.updateBatchState(
                    batchCount = batchProgressToShow,
                    waitSeconds = 1,
                    phase = phase,
                    activeTarget = fromTarget,
                    nextTarget = toTarget,
                    recentsActive = true
                )
                AutoClickLoopCoordinator.updateRunningState(
                    running = true,
                    message = "Onglets ouverts → Cible $toTarget"
                )
                delay(750L)
                return loopJob?.isActive == true
            }
        }

        if (waitSec > 0) {
            var remaining = waitSec
            while (loopJob?.isActive == true && remaining > 0) {
                AutoClickLoopCoordinator.updateBatchState(
                    batchCount = batchProgressToShow,
                    waitSeconds = remaining,
                    phase = phase,
                    activeTarget = fromTarget,
                    nextTarget = toTarget,
                    recentsActive = intervalConfig.openRecents
                )
                val targetLabel = if (toTarget == 1) "reprise Cible 1" else "Cible $toTarget"
                val prefix = when {
                    !customReason.isNullOrBlank() -> "$customReason • "
                    intervalConfig.openRecents -> "Onglets • "
                    else -> ""
                }
                AutoClickLoopCoordinator.updateRunningState(
                    running = true,
                    message = "${prefix}$fromTarget → $targetLabel (${remaining}s)"
                )
                delay(1000L)
                remaining -= 1
            }
        } else {
            delay(350L)
        }

        return loopJob?.isActive == true
    }

    private fun resolveTargetCoordinates(
        settings: RecognitionSettings,
        index: Int,
        screenW: Int,
        screenH: Int
    ): Pair<Float, Float> {
        val pt = settings.targetPositions.getOrNull(index)
        val (defaultXF, defaultYF) = FloatingOverlayController.DEFAULT_TARGET_FRACTIONS[index]
        val tapX = if (pt != null && pt.x in 1 until screenW) {
            pt.x.toFloat()
        } else {
            (screenW * defaultXF).coerceIn(20f, (screenW - 20).toFloat())
        }
        val tapY = if (pt != null && pt.y in 1 until screenH) {
            pt.y.toFloat()
        } else {
            (screenH * defaultYF).coerceIn(20f, (screenH - 20).toFloat())
        }
        return tapX to tapY
    }

    @RequiresApi(Build.VERSION_CODES.R)
    private suspend fun detectOrangeWhiteAtTarget(targetX: Int, targetY: Int): Boolean {
        val density = resources.displayMetrics.density
        val bitmap = withTimeoutOrNull(1100L) {
            captureAccessibilityBitmap()
        } ?: return false

        return try {
            withContext(Dispatchers.Default) {
                OrangeButtonDetector.hasOrangeWhiteButton(
                    bitmap = bitmap,
                    centerX = targetX,
                    centerY = targetY,
                    density = density
                )
            }
        } finally {
            bitmap.recycle()
        }
    }

    @RequiresApi(Build.VERSION_CODES.R)
    private suspend fun captureAccessibilityBitmap(): Bitmap? =
        suspendCancellableCoroutine { continuation ->
            try {
                takeScreenshot(
                    Display.DEFAULT_DISPLAY,
                    Dispatchers.Default.asExecutor(),
                    object : TakeScreenshotCallback {
                        override fun onSuccess(screenshot: ScreenshotResult) {
                            val buffer = screenshot.hardwareBuffer
                            val softBitmap = try {
                                val hwBitmap = Bitmap.wrapHardwareBuffer(buffer, screenshot.colorSpace)
                                val copy = hwBitmap?.copy(Bitmap.Config.ARGB_8888, false)
                                hwBitmap?.recycle()
                                copy
                            } catch (_: Throwable) {
                                null
                            } finally {
                                runCatching { buffer.close() }
                            }
                            if (continuation.isActive) {
                                continuation.resume(softBitmap)
                            } else {
                                softBitmap?.recycle()
                            }
                        }

                        override fun onFailure(errorCode: Int) {
                            if (continuation.isActive) {
                                continuation.resume(null)
                            }
                        }
                    }
                )
            } catch (_: Throwable) {
                if (continuation.isActive) {
                    continuation.resume(null)
                }
            }
        }

    private fun stopAutomationLoop(reason: String) {
        loopJob?.cancel()
        loopJob = null
        AutoClickLoopCoordinator.updateBatchState(0, 0)
        AutoClickLoopCoordinator.updateRunningState(
            running = false,
            message = reason
        )
    }

    private fun performAccessibilityClickNear(
        targetX: Int,
        targetY: Int,
        normalizedHint: String
    ): Boolean {
        val roots = collectAccessibleWindowRoots()
        val rect = android.graphics.Rect()
        var bestNode: AccessibilityNodeInfo? = null
        var bestScore = Long.MAX_VALUE

        fun visit(node: AccessibilityNodeInfo?, depth: Int) {
            if (node == null || depth > 32) return
            if (node.packageName?.toString() == packageName) return
            if (node.isVisibleToUser && node.isClickable) {
                node.getBoundsInScreen(rect)
                if (rect.contains(targetX, targetY)) {
                    val area = rect.width().toLong() * rect.height().toLong()
                    val text = normalizeForMatch(
                        (node.text?.toString().orEmpty() + " " + node.contentDescription?.toString().orEmpty())
                    )
                    val hintBonus = if (normalizedHint.isNotEmpty() && text.contains(normalizedHint)) 0L else 1_000_000L
                    val score = hintBonus + area
                    if (score < bestScore) {
                        @Suppress("DEPRECATION")
                        runCatching { bestNode?.recycle() }
                        bestNode = AccessibilityNodeInfo.obtain(node)
                        bestScore = score
                    }
                }
            }
            for (i in 0 until node.childCount) {
                var child: AccessibilityNodeInfo? = null
                try {
                    child = node.getChild(i)
                    visit(child, depth + 1)
                } finally {
                    @Suppress("DEPRECATION")
                    runCatching { child?.recycle() }
                }
            }
        }

        return try {
            for (root in roots) {
                visit(root, 0)
            }
            bestNode?.performAction(AccessibilityNodeInfo.ACTION_CLICK) == true
        } finally {
            @Suppress("DEPRECATION")
            runCatching { bestNode?.recycle() }
            roots.forEach { node ->
                @Suppress("DEPRECATION")
                runCatching { node?.recycle() }
            }
        }
    }

    private suspend fun dispatchTap(x: Float, y: Float): Boolean {
        val (screenW, screenH) = readScreenDimensions()
        val tapSpec = HumanBehaviorHelper.buildHumanTap(
            x = x,
            y = y,
            screenW = screenW,
            screenH = screenH
        )
        return suspendCancellableCoroutine { continuation ->
            val stroke = GestureDescription.StrokeDescription(tapSpec.path, 0L, tapSpec.durationMs)
            val gesture = GestureDescription.Builder().addStroke(stroke).build()

            val dispatched = dispatchGesture(
                gesture,
                object : GestureResultCallback() {
                    override fun onCompleted(gestureDescription: GestureDescription?) {
                        if (continuation.isActive) continuation.resume(true)
                    }

                    override fun onCancelled(gestureDescription: GestureDescription?) {
                        if (continuation.isActive) continuation.resume(false)
                    }
                },
                null
            )
            if (!dispatched && continuation.isActive) {
                continuation.resume(false)
            }
        }
    }

    private enum class SwipeDir { UP, DOWN, LEFT, RIGHT }

    private suspend fun performConfiguredSwipe(
        settings: RecognitionSettings,
        screenW: Int,
        screenH: Int
    ): Boolean {
        val dir = when (settings.swipeDirection) {
            ScrollDirection.UP -> SwipeDir.UP
            ScrollDirection.LEFT -> SwipeDir.LEFT
            ScrollDirection.RIGHT -> SwipeDir.RIGHT
        }
        return performDirectionalSwipe(dir, settings.swipeDistancePercent, screenW, screenH)
    }

    private suspend fun performDirectionalSwipe(
        direction: SwipeDir,
        distancePercent: Int,
        screenW: Int,
        screenH: Int
    ): Boolean {
        val fraction = distancePercent.coerceIn(25, 80) / 100f
        val minX = 40f
        val maxX = (screenW - 40).toFloat().coerceAtLeast(minX + 10f)
        val minY = 40f
        val maxY = (screenH - 40).toFloat().coerceAtLeast(minY + 10f)
        val centerX = (screenW * 0.50f).coerceIn(minX, maxX)
        val centerY = (screenH * 0.50f).coerceIn(minY, maxY)

        val (startX, startY, endX, endY) = when (direction) {
            SwipeDir.UP -> {
                val halfSpanY = screenH * (fraction * 0.5f)
                val sy = (centerY + halfSpanY).coerceIn(minY, maxY)
                val ey = (centerY - halfSpanY).coerceIn(minY, maxY)
                arrayOf(centerX, sy, centerX, ey)
            }
            SwipeDir.DOWN -> {
                val halfSpanY = screenH * (fraction * 0.5f)
                val sy = (centerY - halfSpanY).coerceIn(minY, maxY)
                val ey = (centerY + halfSpanY).coerceIn(minY, maxY)
                arrayOf(centerX, sy, centerX, ey)
            }
            SwipeDir.LEFT -> {
                val halfSpanX = screenW * (fraction * 0.5f)
                val sx = (centerX + halfSpanX).coerceIn(minX, maxX)
                val ex = (centerX - halfSpanX).coerceIn(minX, maxX)
                arrayOf(sx, centerY, ex, centerY)
            }
            SwipeDir.RIGHT -> {
                val halfSpanX = screenW * (fraction * 0.5f)
                val sx = (centerX - halfSpanX).coerceIn(minX, maxX)
                val ex = (centerX + halfSpanX).coerceIn(minX, maxX)
                arrayOf(sx, centerY, ex, centerY)
            }
        }

        return dispatchSwipe(
            startX = startX,
            startY = startY,
            endX = endX,
            endY = endY,
            durationMs = 300L
        )
    }

    private suspend fun dispatchSwipe(
        startX: Float,
        startY: Float,
        endX: Float,
        endY: Float,
        durationMs: Long
    ): Boolean {
        val (screenW, screenH) = readScreenDimensions()
        val swipeSpec = HumanBehaviorHelper.buildHumanSwipe(
            startX = startX,
            startY = startY,
            endX = endX,
            endY = endY,
            baseDurationMs = durationMs,
            screenW = screenW,
            screenH = screenH
        )
        return suspendCancellableCoroutine { continuation ->
            val stroke = GestureDescription.StrokeDescription(swipeSpec.path, 0L, swipeSpec.durationMs)
            val gesture = GestureDescription.Builder().addStroke(stroke).build()

        val dispatched = dispatchGesture(
            gesture,
            object : GestureResultCallback() {
                override fun onCompleted(gestureDescription: GestureDescription?) {
                    if (continuation.isActive) continuation.resume(true)
                }

                override fun onCancelled(gestureDescription: GestureDescription?) {
                    if (continuation.isActive) continuation.resume(false)
                }
            },
            null
        )
            if (!dispatched && continuation.isActive) {
                continuation.resume(false)
            }
        }
    }

    private fun readScreenDimensions(): Pair<Int, Int> {
        val wm = getSystemService(Context.WINDOW_SERVICE) as WindowManager
        return if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            val bounds = wm.currentWindowMetrics.bounds
            bounds.width().coerceAtLeast(360) to bounds.height().coerceAtLeast(640)
        } else {
            @Suppress("DEPRECATION")
            val metrics = DisplayMetrics()
            @Suppress("DEPRECATION")
            wm.defaultDisplay.getRealMetrics(metrics)
            metrics.widthPixels.coerceAtLeast(360) to metrics.heightPixels.coerceAtLeast(640)
        }
    }

    companion object {
        // Base active de ~4h10/jour (15 000 s) : 10 000/j = 1,5 s/clic, 7 500/j = 2,0 s/clic, 5 000/j = 3,0 s/clic
        const val ACTIVE_DAY_DURATION_MS = 15_000_000L
        const val ORANGE_PRE_CLICK_SECONDS = 5 // 5 secondes avant de cliquer Cible 2
    }
}
