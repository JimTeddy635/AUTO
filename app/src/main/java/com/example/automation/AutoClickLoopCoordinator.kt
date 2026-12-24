package com.example.automation

import android.content.ComponentName
import android.content.Context
import android.provider.Settings
import com.example.capture.LiveCaptureStatus
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow

/**
 * Coordonne la boucle automatique Clic précis -> Balayage vidéo suivante -> Répétition
 * et exige une confirmation de la position de clic avant chaque démarrage.
 */
object AutoClickLoopCoordinator {

    private val _status = MutableStateFlow(LiveCaptureStatus.WAITING)
    val status: StateFlow<LiveCaptureStatus> = _status.asStateFlow()

    private val _isAccessibilityConnected = MutableStateFlow(false)
    val isAccessibilityConnected: StateFlow<Boolean> = _isAccessibilityConnected.asStateFlow()

    private val _awaitingPositionConfirmation = MutableStateFlow(false)
    val awaitingPositionConfirmation: StateFlow<Boolean> = _awaitingPositionConfirmation.asStateFlow()

    private val _statusMessage = MutableStateFlow("Prêt • Appuyez sur DÉMARRER pour choisir la position")
    val statusMessage: StateFlow<String> = _statusMessage.asStateFlow()

    private val _lastError = MutableStateFlow<String?>(null)
    val lastError: StateFlow<String?> = _lastError.asStateFlow()

    private val _prSocialLimitsSummary = MutableStateFlow("")
    val prSocialLimitsSummary: StateFlow<String> = _prSocialLimitsSummary.asStateFlow()

    private val _isTargetLocked = MutableStateFlow(false)
    val isTargetLocked: StateFlow<Boolean> = _isTargetLocked.asStateFlow()

    enum class WaitPhase {
        NONE,
        ORANGE_PRE_CLICK,
        POST_TARGET2
    }

    private val _batchProgress = MutableStateFlow(0)
    val batchProgress: StateFlow<Int> = _batchProgress.asStateFlow()

    private val _waitRemainingSeconds = MutableStateFlow(0)
    val waitRemainingSeconds: StateFlow<Int> = _waitRemainingSeconds.asStateFlow()

    private val _waitPhase = MutableStateFlow(WaitPhase.NONE)
    val waitPhase: StateFlow<WaitPhase> = _waitPhase.asStateFlow()

    private val _activeTargetNumber = MutableStateFlow(1)
    val activeTargetNumber: StateFlow<Int> = _activeTargetNumber.asStateFlow()

    private val _nextTargetNumber = MutableStateFlow(1)
    val nextTargetNumber: StateFlow<Int> = _nextTargetNumber.asStateFlow()

    private val _intervalRecentsActive = MutableStateFlow(false)
    val intervalRecentsActive: StateFlow<Boolean> = _intervalRecentsActive.asStateFlow()

    @Volatile
    private var panelClosedByUser: Boolean = false

    private var onStartRequestedListener: (() -> Unit)? = null
    private var onStopRequestedListener: (() -> Unit)? = null
    private var onShowOverlayRequestedListener: ((Boolean) -> Unit)? = null
    private var onHideOverlayRequestedListener: (() -> Unit)? = null

    fun registerServiceCallbacks(
        onStart: () -> Unit,
        onStop: () -> Unit,
        onShowOverlay: (Boolean) -> Unit,
        onHideOverlay: (() -> Unit)? = null
    ) {
        onStartRequestedListener = onStart
        onStopRequestedListener = onStop
        onShowOverlayRequestedListener = onShowOverlay
        onHideOverlayRequestedListener = onHideOverlay
    }

    fun clearServiceCallbacks() {
        onStartRequestedListener = null
        onStopRequestedListener = null
        onShowOverlayRequestedListener = null
        onHideOverlayRequestedListener = null
    }

    fun requestHideOverlay() {
        onHideOverlayRequestedListener?.invoke()
    }

    fun setPanelClosedByUser(closed: Boolean) {
        panelClosedByUser = closed
    }

    fun isPanelClosedByUser(): Boolean = panelClosedByUser

    fun requestShowOverlay(fromUserLaunch: Boolean = false): Boolean {
        if (fromUserLaunch) {
            panelClosedByUser = false
        } else if (panelClosedByUser) {
            return false
        }
        val listener = onShowOverlayRequestedListener ?: return false
        listener.invoke(fromUserLaunch)
        return true
    }

    fun setAccessibilityConnected(connected: Boolean) {
        _isAccessibilityConnected.value = connected
        if (!connected && _status.value == LiveCaptureStatus.RUNNING) {
            _status.value = LiveCaptureStatus.STOPPED
            _isTargetLocked.value = false
            _awaitingPositionConfirmation.value = false
            _statusMessage.value = "Service d'accessibilité désactivé"
        }
    }

    fun isAccessibilityEnabledInSystem(context: Context): Boolean {
        if (_isAccessibilityConnected.value) return true
        val expected = ComponentName(context, AutoGestureAccessibilityService::class.java)
        val enabledServices = Settings.Secure.getString(
            context.contentResolver,
            Settings.Secure.ENABLED_ACCESSIBILITY_SERVICES
        ) ?: return false
        return enabledServices.split(':').any { entry ->
            ComponentName.unflattenFromString(entry) == expected
        }
    }

    /**
     * Étape 1 avant tout démarrage : demande toujours à l'utilisateur de placer/confirmer
     * la position du clic avec la cible flottante.
     */
    fun beginPositionPrompt(context: Context): Boolean {
        if (_status.value == LiveCaptureStatus.RUNNING) return false
        AppUpdateChecker.getPendingUpdate(context)?.let { pending ->
            _lastError.value = "Mise à jour obligatoire requise (v${pending.latestVersion})."
            requestHideOverlay()
            return false
        }
        if (!isAccessibilityEnabledInSystem(context)) {
            _lastError.value = "Activez d'abord le service d'accessibilité AutoClick Video."
            return false
        }
        _lastError.value = null
        _isTargetLocked.value = false
        _awaitingPositionConfirmation.value = true
        _statusMessage.value = "Placez la cible sur l'endroit à cliquer puis confirmez"
        return true
    }

    fun cancelPositionPrompt() {
        _awaitingPositionConfirmation.value = false
        if (_status.value != LiveCaptureStatus.RUNNING) {
            _statusMessage.value = "Prêt • Appuyez sur DÉMARRER pour choisir la position"
        }
    }

    /**
     * Étape 2 : une fois la position confirmée par l'utilisateur, démarre la boucle.
     */
    fun confirmPositionAndStart(context: Context): Boolean {
        AppUpdateChecker.getPendingUpdate(context)?.let { pending ->
            _lastError.value = "Mise à jour obligatoire requise (v${pending.latestVersion})."
            requestHideOverlay()
            return false
        }
        if (!isAccessibilityEnabledInSystem(context)) {
            _lastError.value = "Activez d'abord le service d'accessibilité AutoClick Video dans les paramètres Android."
            return false
        }
        val listener = onStartRequestedListener
        if (listener == null) {
            _lastError.value = "Service d'accessibilité non connecté. Désactivez puis réactivez AutoClick Video."
            return false
        }
        _lastError.value = null
        _awaitingPositionConfirmation.value = false
        listener.invoke()
        return true
    }

    fun requestStop(closedByUser: Boolean = false) {
        if (closedByUser) {
            panelClosedByUser = true
        }
        _awaitingPositionConfirmation.value = false
        onStopRequestedListener?.invoke()
        _status.value = LiveCaptureStatus.STOPPED
        _isTargetLocked.value = false
        _batchProgress.value = 0
        _waitRemainingSeconds.value = 0
        _waitPhase.value = WaitPhase.NONE
        _activeTargetNumber.value = 1
        _nextTargetNumber.value = 1
        _intervalRecentsActive.value = false
        _statusMessage.value = "Arrêté • Position à reconfirmer au prochain démarrage"
    }

    fun updateRunningState(running: Boolean, message: String) {
        _status.value = if (running) LiveCaptureStatus.RUNNING else LiveCaptureStatus.STOPPED
        _isTargetLocked.value = running
        if (running) {
            _awaitingPositionConfirmation.value = false
        } else {
            _waitRemainingSeconds.value = 0
            _waitPhase.value = WaitPhase.NONE
            _intervalRecentsActive.value = false
        }
        _statusMessage.value = message
    }

    fun updateBatchState(
        batchCount: Int,
        waitSeconds: Int,
        phase: WaitPhase = if (waitSeconds > 0) WaitPhase.POST_TARGET2 else WaitPhase.NONE,
        activeTarget: Int = 1,
        nextTarget: Int = 1,
        recentsActive: Boolean = false
    ) {
        _batchProgress.value = batchCount.coerceAtLeast(0)
        val clampedWait = waitSeconds.coerceAtLeast(0)
        _waitRemainingSeconds.value = clampedWait
        _waitPhase.value = if (clampedWait > 0) phase else WaitPhase.NONE
        _activeTargetNumber.value = activeTarget.coerceIn(1, 8)
        _nextTargetNumber.value = nextTarget.coerceIn(1, 8)
        _intervalRecentsActive.value = recentsActive
    }

    fun updateWaitingMessage(message: String) {
        if (_status.value != LiveCaptureStatus.RUNNING) {
            _statusMessage.value = message
        }
    }

    fun updateError(error: String?) {
        _lastError.value = error
    }

    fun updatePrSocialLimitsSummary(summary: String) {
        _prSocialLimitsSummary.value = summary
    }
}
