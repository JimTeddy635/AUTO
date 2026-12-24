package com.example.automation

import android.accessibilityservice.AccessibilityService
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.graphics.Bitmap
import android.net.ConnectivityManager
import android.net.NetworkCapabilities
import android.net.Uri
import android.os.Build
import android.os.SystemClock
import android.view.accessibility.AccessibilityNodeInfo
import com.example.storage.PrTaskFilterMode
import com.example.storage.RecognitionSettings
import com.example.storage.SettingsRepository
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.firstOrNull
import java.util.Calendar
import java.util.Locale

/**
 * Pont léger entre [PrSocialBackgroundExecutor] et les capteurs / gestes d'accessibilité du service.
 */
interface PrSocialServiceBridge {
    val applicationContext: Context
    fun isLoopActive(): Boolean
    fun readScreenDimensions(): Pair<Int, Int>
    fun collectAccessibleWindowRoots(): List<AccessibilityNodeInfo?>
    fun resolveForegroundPackage(roots: List<AccessibilityNodeInfo?>): String?
    fun currentForegroundPackageQuick(): String?
    fun isSocialAppPackage(pkg: String?): Boolean
    fun isFollowButtonLabel(normalized: String): Boolean
    fun isStatsFollowingLabel(
        node: ScreenBrainAnalyzer.UiTargetNode,
        allNodes: List<ScreenBrainAnalyzer.UiTargetNode>,
        screenHeight: Int
    ): Boolean
    fun hasFollowActionText(normalizedListItems: List<String>): Boolean
    fun hasAlreadyFollowedText(normalizedListItems: List<String>): Boolean
    fun hasAlreadyFollowedTextExcludingStats(normalizedListItems: List<String>): Boolean
    fun hasAlreadyLikedText(normalizedListItems: List<String>): Boolean
    fun hasSocialBrokenPageText(
        normalizedAllTexts: String,
        followWordPresent: Boolean,
        alreadyFollowedWordPresent: Boolean
    ): Boolean
    fun normalizeForMatch(raw: String): String
    suspend fun detectInstagramBlueFollowDecision(
        screenH: Int,
        suggestionsBoundaryY: Int?
    ): ScreenBrainAnalyzer.RobotDecision?
    suspend fun captureScaledObservationBitmap(): Bitmap?
    suspend fun dispatchTap(x: Float, y: Float): Boolean
    fun performAccessibilityClickNear(targetX: Int, targetY: Int, normalizedHint: String): Boolean
    fun performGlobalActionBack(): Boolean
    fun performGlobalActionHome(): Boolean
    suspend fun performNaturalFeedGlance(): Boolean
    fun setOverlayHiddenForAction(hidden: Boolean)
    suspend fun waitForSocialAppLaunch(maxWaitSeconds: Int): Boolean
}

/**
 * Exécuteur hybride utilisant l'API publique officielle PR.social (/services, /accounts, /getOrder, /check, /ignore) :
 * - Récupère et valide les tâches entièrement en arrière-plan via HTTPS sans ouvrir Chrome.
 * - Ouvre uniquement l'application cible (Instagram ou TikTok) via son URL directe pour exécuter le Suivre / J'aime réel.
 */
object PrSocialBackgroundExecutor {

    private const val SERVICES_REFRESH_INTERVAL_MS = 40_000L
    private const val LIMITS_REFRESH_INTERVAL_MS = 30_000L

    private data class ApiTaskTarget(
        val platform: PrSocialApiClient.ApiPlatform,
        val taskKind: PrSocialApiClient.ApiTaskKind,
        val serviceId: Int,
        val accountIdentity: String,
        val rewardUsd: Double,
        val available: Int = -1,
        val delaySec: Int = 15,
        val isFallback: Boolean = false
    ) {
        val label: String
            get() {
                val p = when (platform) {
                    PrSocialApiClient.ApiPlatform.INSTAGRAM -> "IG"
                    PrSocialApiClient.ApiPlatform.TIKTOK -> "TikTok"
                    PrSocialApiClient.ApiPlatform.TWITTER -> "X"
                    PrSocialApiClient.ApiPlatform.OTHER -> "Compte"
                }
                val k = if (taskKind == PrSocialApiClient.ApiTaskKind.LIKE) "J'aime" else "Abo"
                return "$p $k"
            }
    }

    private sealed class SocialExecutionOutcome {
        data object Completed : SocialExecutionOutcome()
        data class Ignorable(val reason: String) : SocialExecutionOutcome()
        data class PlatformRateLimited(val durationMs: Long) : SocialExecutionOutcome()
        data object Cancelled : SocialExecutionOutcome()
    }

    suspend fun runLoop(
        bridge: PrSocialServiceBridge,
        settingsRepository: SettingsRepository
    ) {
        val initial = settingsRepository.settings.firstOrNull() ?: return
        var activeToken = initial.prSocialApiToken.trim()
        if (activeToken.isBlank()) {
            AutoClickLoopCoordinator.updateError("Configurez votre clé API PR.social (prsa_...) via Tâches API → bouton Config.")
            AutoClickLoopCoordinator.updateRunningState(
                running = false,
                message = "Jeton API manquant"
            )
            return
        }

        AutoClickLoopCoordinator.updateRunningState(
            running = true,
            message = "Connexion à l'API PR.social..."
        )

        var initAttempt = 0
        var services = emptyList<PrSocialApiClient.PrServiceInfo>()
        var accounts = emptyList<PrSocialApiClient.PrAccountInfo>()
        var accountsRes: Result<List<PrSocialApiClient.PrAccountInfo>> = Result.success(emptyList())
        var targets = emptyList<ApiTaskTarget>()

        while (bridge.isLoopActive()) {
            val latestSettings = settingsRepository.settings.firstOrNull() ?: return
            activeToken = latestSettings.prSocialApiToken.trim()
            if (activeToken.isBlank()) {
                AutoClickLoopCoordinator.updateError("Configurez votre clé API PR.social (prsa_...) via Tâches API → bouton Config.")
                AutoClickLoopCoordinator.updateRunningState(running = false, message = "Jeton API manquant")
                return
            }

            if (!isDeviceOnline(bridge.applicationContext)) {
                AutoClickLoopCoordinator.updateError("Hors connexion : reconnectez Internet pour relancer.")
                AutoClickLoopCoordinator.updateRunningState(running = false, message = "Hors connexion")
                return
            }

            val servicesRes = PrSocialApiClient.fetchServices(activeToken)
            if (!bridge.isLoopActive()) return
            if (servicesRes.isFailure) {
                if (!isDeviceOnline(bridge.applicationContext)) {
                    AutoClickLoopCoordinator.updateError("Hors connexion : reconnectez Internet pour relancer.")
                    AutoClickLoopCoordinator.updateRunningState(running = false, message = "Hors connexion")
                    return
                }
                val errMsg = servicesRes.exceptionOrNull()?.message ?: "Impossible de joindre l'API PR.social."
                if (isAuthErrorMessage(errMsg)) {
                    AutoClickLoopCoordinator.updateError(errMsg)
                    AutoClickLoopCoordinator.updateRunningState(running = false, message = "Clé API refusée")
                    return
                }
                initAttempt += 1
                val waitSec = (15 * (1 shl (initAttempt - 1).coerceAtMost(3))).coerceAtMost(120)
                countdownWait(bridge, waitSec, "Connexion API impossible • reprise")
                continue
            }

            accountsRes = PrSocialApiClient.fetchAccounts(activeToken)
            if (!bridge.isLoopActive()) return
            services = servicesRes.getOrDefault(emptyList())
            accounts = accountsRes.getOrDefault(emptyList())
            targets = buildAlternatingTargets(
                services = services,
                accounts = accounts,
                settings = latestSettings
            )
            if (targets.isNotEmpty()) {
                initAttempt = 0
                break
            }

            initAttempt += 1
            val waitSec = (30 * initAttempt.coerceAtMost(2)).coerceAtMost(60)
            countdownWait(bridge, waitSec, "Attente compte/service actif")
        }
        if (!bridge.isLoopActive() || targets.isEmpty()) return

        var lastServicesRefreshMs = SystemClock.elapsedRealtime()
        var lastLimitsRefreshMs = 0L

        // Identifie les comptes déjà signalés comme non confirmés par /accounts
        val unconfirmedAccountKeys = accounts
            .filter { !it.isConfirmed }
            .map { accountKey(it.platform, it.identity) }
            .toMutableSet()
        val blockedAccountKeys = mutableSetOf<String>()
        val disabledServiceIds = mutableSetOf<Int>()
        val disabledPlatforms = mutableSetOf<PrSocialApiClient.ApiPlatform>()
        val serviceAccountCooldownUntilMs = mutableMapOf<String, Long>()
        val accountActionCooldownUntilMs = mutableMapOf<String, Long>()
        val accountCooldownUntilMs = mutableMapOf<String, Long>()
        val platformCooldownUntilMs = mutableMapOf<PrSocialApiClient.ApiPlatform, Long>()
        val serviceAccountReasonByKey = mutableMapOf<String, String>()
        val accountActionReasonByKey = mutableMapOf<String, String>()
        val accountReasonByKey = mutableMapOf<String, String>()
        val platformReasonByKey = mutableMapOf<PrSocialApiClient.ApiPlatform, String>()
        var globalApiCooldownUntilMs = 0L

        val lastConfirmReasonByKey = mutableMapOf<String, String>()
        val confirmAttemptCountByKey = mutableMapOf<String, Int>()
        val serviceFailureStreaks = mutableMapOf<String, Int>()
        val accountRejectStreaks = mutableMapOf<String, Int>()
        val lastActiveKindByAcc = mutableMapOf<String, PrSocialApiClient.ApiTaskKind>()
        var lastActivePlatform: PrSocialApiClient.ApiPlatform? = null
        var lastWaitReason = "Attente créneau PR.social"
        var wasFallbackActive = false

        var lastSubscriptionOnly = initial.smartAutoSubscriptionOnly
        var lastTaskFilterMode = initial.prSocialTaskFilterMode
        var lastIgAccount = PrSocialApiClient.normalizeAccountIdentity(initial.prSocialInstagramAccount)
        var lastTtAccount = PrSocialApiClient.normalizeAccountIdentity(initial.prSocialTikTokAccount)
        var lastXAccount = PrSocialApiClient.normalizeAccountIdentity(initial.prSocialXAccount)
        var targetIndex = 0
        var consecutiveNetworkFailures = 0
        var completedSinceBreak = 0
        var nextBreakThreshold = HumanBehaviorHelper.nextMicroBreakThreshold()

        while (bridge.isLoopActive()) {
            try {
            if (!isDeviceOnline(bridge.applicationContext)) {
                AutoClickLoopCoordinator.updateError("Hors connexion : reconnectez Internet pour relancer.")
                AutoClickLoopCoordinator.updateRunningState(running = false, message = "Hors connexion")
                return
            }
            settingsRepository.ensureTodayDate()
            val current = settingsRepository.settings.firstOrNull() ?: break
            val apiToken = current.prSocialApiToken.trim()

            if (apiToken.isBlank()) {
                AutoClickLoopCoordinator.updateError("Configurez votre clé API PR.social (prsa_...) via Tâches API → bouton Config.")
                AutoClickLoopCoordinator.updateRunningState(running = false, message = "Jeton API manquant")
                return
            }

            if (current.prSocialDailyCap > 0 && current.prSocialDailyCount >= current.prSocialDailyCap) {
                val secToMidnight = secondsUntilNextMidnight()
                val remH = secToMidnight / 3600
                val remM = (secToMidnight % 3600) / 60
                val eta = if (remH > 0) "${remH}h${remM.toString().padStart(2, '0')}" else "${remM.coerceAtLeast(1)} min"
                val waitChunkSec = secToMidnight.coerceAtMost(30)
                AutoClickLoopCoordinator.updateError(null)
                countdownWait(
                    bridge = bridge,
                    seconds = waitChunkSec,
                    label = "Plafond jour (${current.prSocialDailyCount}/${current.prSocialDailyCap}) • reprise $eta"
                )
                continue
            }

            // Rechargement à chaud si l'utilisateur remplace sa clé API dans Config pendant la boucle
            if (apiToken != activeToken) {
                activeToken = apiToken
                blockedAccountKeys.clear()
                disabledServiceIds.clear()
                disabledPlatforms.clear()
                serviceAccountCooldownUntilMs.clear()
                accountActionCooldownUntilMs.clear()
                accountCooldownUntilMs.clear()
                platformCooldownUntilMs.clear()
                serviceAccountReasonByKey.clear()
                accountActionReasonByKey.clear()
                accountReasonByKey.clear()
                platformReasonByKey.clear()
                lastConfirmReasonByKey.clear()
                unconfirmedAccountKeys.clear()
                globalApiCooldownUntilMs = 0L
                consecutiveNetworkFailures = 0
                lastLimitsRefreshMs = 0L
                lastServicesRefreshMs = 0L
                AutoClickLoopCoordinator.updatePrSocialLimitsSummary("")
                AutoClickLoopCoordinator.updateError(null)
                AutoClickLoopCoordinator.updateRunningState(running = true, message = "Nouvelle clé API détectée...")
                val freshSvc = PrSocialApiClient.fetchServices(activeToken)
                if (freshSvc.isSuccess) {
                    val freshAcc = PrSocialApiClient.fetchAccounts(activeToken)
                    services = freshSvc.getOrDefault(services)
                    accounts = freshAcc.getOrDefault(emptyList())
                    unconfirmedAccountKeys.addAll(
                        accounts.filter { !it.isConfirmed }.map { accountKey(it.platform, it.identity) }
                    )
                    val rebuilt = buildAlternatingTargets(services, accounts, current)
                    if (rebuilt.isNotEmpty()) {
                        targets = rebuilt
                        targetIndex = 0
                    }
                    lastServicesRefreshMs = SystemClock.elapsedRealtime()
                }
            }

            val normCurIg = PrSocialApiClient.normalizeAccountIdentity(current.prSocialInstagramAccount)
            val normCurTt = PrSocialApiClient.normalizeAccountIdentity(current.prSocialTikTokAccount)
            val normCurX = PrSocialApiClient.normalizeAccountIdentity(current.prSocialXAccount)
            if (current.smartAutoSubscriptionOnly != lastSubscriptionOnly ||
                current.prSocialTaskFilterMode != lastTaskFilterMode ||
                normCurIg != lastIgAccount ||
                normCurTt != lastTtAccount ||
                normCurX != lastXAccount
            ) {
                val filterChanged = current.prSocialTaskFilterMode != lastTaskFilterMode ||
                    current.smartAutoSubscriptionOnly != lastSubscriptionOnly
                val accountChanged = normCurIg != lastIgAccount || normCurTt != lastTtAccount || normCurX != lastXAccount
                lastSubscriptionOnly = current.smartAutoSubscriptionOnly
                lastTaskFilterMode = current.prSocialTaskFilterMode
                lastIgAccount = normCurIg
                lastTtAccount = normCurTt
                lastXAccount = normCurX
                if (accountChanged) {
                    val freshSvc = PrSocialApiClient.fetchServices(apiToken)
                    val freshAcc = PrSocialApiClient.fetchAccounts(apiToken)
                    freshSvc.getOrNull()?.takeIf { it.isNotEmpty() }?.let { services = it }
                    freshAcc.getOrNull()?.takeIf { it.isNotEmpty() }?.let { accs ->
                        accounts = accs
                        unconfirmedAccountKeys.clear()
                        unconfirmedAccountKeys.addAll(
                            accounts.filter { !it.isConfirmed }.map { accountKey(it.platform, it.identity) }
                        )
                    }
                    lastServicesRefreshMs = SystemClock.elapsedRealtime()
                }
                val refreshed = buildAlternatingTargets(
                    services = services,
                    accounts = accounts,
                    settings = current
                )
                if (refreshed.isNotEmpty() || filterChanged) {
                    targets = refreshed
                    targetIndex = 0
                    if (filterChanged && !accountChanged) {
                        val label = when (current.prSocialTaskFilterMode) {
                            PrTaskFilterMode.LIKE_ONLY -> "J'aime seuls"
                            PrTaskFilterMode.FOLLOW_ONLY -> "Abonnements"
                            PrTaskFilterMode.ALL -> "Abo + J'aime"
                        }
                        AutoClickLoopCoordinator.updateRunningState(
                            running = true,
                            message = "Filtre mis à jour : $label"
                        )
                    }
                    if (accountChanged) {
                        val igC = targets.count { it.platform == PrSocialApiClient.ApiPlatform.INSTAGRAM }
                        val ttC = targets.count { it.platform == PrSocialApiClient.ApiPlatform.TIKTOK }
                        val xC = targets.count { it.platform == PrSocialApiClient.ApiPlatform.TWITTER }
                        AutoClickLoopCoordinator.updateRunningState(
                            running = true,
                            message = when {
                                xC == 0 && normCurX.isNotBlank() ->
                                    "0 service X/Twitter ouvert ($igC IG, $ttC TikTok)"
                                ttC == 0 && normCurTt.isNotBlank() ->
                                    "0 service TikTok ouvert ($igC IG, $xC X)"
                                else -> "Comptes actualisés : $igC IG, $ttC TikTok, $xC X"
                            }
                        )
                    }
                }
            }

            val usableTargets = targets.filter {
                val accKey = accountKey(it.platform, it.accountIdentity)
                accKey !in blockedAccountKeys &&
                    it.serviceId !in disabledServiceIds &&
                    it.platform !in disabledPlatforms
            }
            if (usableTargets.isEmpty()) {
                val reason = lastConfirmReasonByKey.values.lastOrNull()
                    ?: "Comptes/services temporairement indisponibles."
                AutoClickLoopCoordinator.updateError(null)
                countdownWait(bridge, 60, "Reprise auto ($reason)")
                if (!bridge.isLoopActive()) return
                val freshSvc = PrSocialApiClient.fetchServices(activeToken)
                val freshAcc = PrSocialApiClient.fetchAccounts(activeToken)
                freshSvc.getOrNull()?.takeIf { it.isNotEmpty() }?.let { services = it }
                freshAcc.getOrNull()?.let { accounts = it }
                val rebuilt = buildAlternatingTargets(services, accounts, current)
                if (rebuilt.isNotEmpty()) {
                    targets = rebuilt
                    targetIndex = 0
                }
                blockedAccountKeys.clear()
                disabledServiceIds.clear()
                disabledPlatforms.clear()
                lastConfirmReasonByKey.clear()
                lastServicesRefreshMs = SystemClock.elapsedRealtime()
                continue
            }

            val nowMs = SystemClock.elapsedRealtime()
            if (globalApiCooldownUntilMs > 0L && nowMs >= globalApiCooldownUntilMs) {
                globalApiCooldownUntilMs = 0L
            }
            cleanupExpiredCooldowns(serviceAccountCooldownUntilMs, nowMs, serviceAccountReasonByKey)
            cleanupExpiredCooldowns(accountActionCooldownUntilMs, nowMs, accountActionReasonByKey)
            cleanupExpiredCooldowns(accountCooldownUntilMs, nowMs, accountReasonByKey)
            cleanupExpiredPlatformCooldowns(platformCooldownUntilMs, nowMs, platformReasonByKey)

            // Planifie la cadence Instagram via GET /accounts/limits (cache 30s) avant d'interroger /getOrder
            val hasEligibleIg = usableTargets.any {
                it.platform == PrSocialApiClient.ApiPlatform.INSTAGRAM &&
                    accountKey(it.platform, it.accountIdentity) !in unconfirmedAccountKeys
            }
            if (hasEligibleIg &&
                globalApiCooldownUntilMs <= nowMs &&
                nowMs - lastLimitsRefreshMs >= LIMITS_REFRESH_INTERVAL_MS
            ) {
                val igUsernames = usableTargets
                    .filter { it.platform == PrSocialApiClient.ApiPlatform.INSTAGRAM }
                    .map { it.accountIdentity }
                    .distinct()
                lastLimitsRefreshMs = nowMs
                val limitsRes = PrSocialApiClient.fetchAccountLimits(apiToken, igUsernames)
                limitsRes.getOrNull()?.let { limitsList ->
                    if (limitsList.isNotEmpty()) {
                        val first = limitsList.first()
                        val aboPart = formatCompactLimitMetric("IG Abo", first.follow)
                        val likePart = formatCompactLimitMetric("J'aime", first.like)
                        val warmTag = if (first.warmup) " • Chauffe" else ""
                        AutoClickLoopCoordinator.updatePrSocialLimitsSummary("$aboPart  |  $likePart$warmTag")
                    }
                    limitsList.forEach { lim ->
                        val igKey = accountKey(PrSocialApiClient.ApiPlatform.INSTAGRAM, lim.identity)
                        val likeKey = actionKey(igKey, PrSocialApiClient.ApiTaskKind.LIKE)
                        if (lim.like.waitSec > 0) {
                            accountActionCooldownUntilMs[likeKey] = nowMs + lim.like.waitSec * 1000L
                            val reason = formatPaceLimitReason("IG J'aime", lim.like, lim.restUntil)
                            accountActionReasonByKey[likeKey] = reason
                            lastWaitReason = reason
                        } else {
                            // Purge tout cooldown local obsolète si PR.social confirme que l'action est prête
                            accountActionCooldownUntilMs.remove(likeKey)
                            accountActionReasonByKey.remove(likeKey)
                        }
                        val followKey = actionKey(igKey, PrSocialApiClient.ApiTaskKind.FOLLOW)
                        if (lim.follow.waitSec > 0) {
                            accountActionCooldownUntilMs[followKey] = nowMs + lim.follow.waitSec * 1000L
                            val reason = formatPaceLimitReason("IG Abo", lim.follow, lim.restUntil)
                            accountActionReasonByKey[followKey] = reason
                            lastWaitReason = reason
                        } else {
                            accountActionCooldownUntilMs.remove(followKey)
                            accountActionReasonByKey.remove(followKey)
                        }
                    }
                }
            }

            var selectedTarget = if (globalApiCooldownUntilMs > nowMs) {
                null
            } else {
                pickNextAvailableTarget(
                    targets = usableTargets,
                    startIndex = targetIndex % usableTargets.size,
                    nowMs = nowMs,
                    unconfirmedKeys = unconfirmedAccountKeys,
                    serviceAccountCooldowns = serviceAccountCooldownUntilMs,
                    accountActionCooldowns = accountActionCooldownUntilMs,
                    accountCooldowns = accountCooldownUntilMs,
                    platformCooldowns = platformCooldownUntilMs
                )
            }

            // Si aucun service n'est dispo mais que le cache est ancien, rafraîchir /services et /accounts
            // (détecte aussi un compte TikTok nouvellement lié sur PR.social)
            if (selectedTarget == null &&
                globalApiCooldownUntilMs <= nowMs &&
                nowMs - lastServicesRefreshMs >= SERVICES_REFRESH_INTERVAL_MS
            ) {
                lastServicesRefreshMs = nowMs
                val prevSig = targets.joinToString("|") { "${it.platform}:${it.taskKind}:${it.serviceId}:${it.accountIdentity}" }
                val freshServicesRes = PrSocialApiClient.fetchServices(apiToken)
                val freshAccountsRes = PrSocialApiClient.fetchAccounts(apiToken)
                if (!bridge.isLoopActive()) return
                freshServicesRes.getOrNull()?.takeIf { it.isNotEmpty() }?.let { services = it }
                freshAccountsRes.getOrNull()?.takeIf { it.isNotEmpty() }?.let { accs ->
                    accounts = accs
                    unconfirmedAccountKeys.clear()
                    unconfirmedAccountKeys.addAll(
                        accounts.filter { !it.isConfirmed }.map { accountKey(it.platform, it.identity) }
                    )
                }
                val rebuilt = buildAlternatingTargets(
                    services = services,
                    accounts = accounts,
                    settings = current
                )
                if (rebuilt.isNotEmpty()) {
                    targets = rebuilt
                    val nextSig = targets.joinToString("|") { "${it.platform}:${it.taskKind}:${it.serviceId}:${it.accountIdentity}" }
                    if (nextSig != prevSig) {
                        targetIndex = 0
                    }
                }
                val refreshedUsable = targets.filter {
                    val accKey = accountKey(it.platform, it.accountIdentity)
                    accKey !in blockedAccountKeys &&
                        it.serviceId !in disabledServiceIds &&
                        it.platform !in disabledPlatforms
                }
                selectedTarget = pickNextAvailableTarget(
                    targets = refreshedUsable,
                    startIndex = targetIndex % refreshedUsable.size.coerceAtLeast(1),
                    nowMs = SystemClock.elapsedRealtime(),
                    unconfirmedKeys = unconfirmedAccountKeys,
                    serviceAccountCooldowns = serviceAccountCooldownUntilMs,
                    accountActionCooldowns = accountActionCooldownUntilMs,
                    accountCooldowns = accountCooldownUntilMs,
                    platformCooldowns = platformCooldownUntilMs
                )
            }

            if (selectedTarget == null) {
                val allZeroAvailable = usableTargets.all { it.available == 0 }
                val nextServicesRefresh = lastServicesRefreshMs + SERVICES_REFRESH_INTERVAL_MS
                val earliestCooldown = buildList<Long> {
                    if (globalApiCooldownUntilMs > nowMs) add(globalApiCooldownUntilMs)
                    if (allZeroAvailable) {
                        add(maxOf(nowMs + 10_000L, nextServicesRefresh))
                    } else {
                        usableTargets.forEach { t ->
                            val accKey = accountKey(t.platform, t.accountIdentity)
                            val blockers = listOfNotNull(
                                platformCooldownUntilMs[t.platform]?.takeIf { it > nowMs },
                                accountCooldownUntilMs[accKey]?.takeIf { it > nowMs },
                                accountActionCooldownUntilMs[actionKey(accKey, t.taskKind)]?.takeIf { it > nowMs },
                                serviceAccountCooldownUntilMs[serviceAccountKey(t.serviceId, accKey)]?.takeIf { it > nowMs },
                                if (t.available == 0) maxOf(nowMs + 10_000L, nextServicesRefresh) else null
                            )
                            blockers.maxOrNull()?.let { add(it) }
                        }
                    }
                }.minOrNull() ?: maxOf(nowMs + 15_000L, nextServicesRefresh)

                val sleepUntil = minOf(earliestCooldown, nextServicesRefresh, nowMs + SERVICES_REFRESH_INTERVAL_MS)
                    .coerceAtLeast(nowMs + 3_000L)
                val waitHint = describeActiveWaitReason(
                    targets = usableTargets,
                    nowMs = nowMs,
                    globalApiCooldownUntilMs = globalApiCooldownUntilMs,
                    unconfirmedKeys = unconfirmedAccountKeys,
                    hasConfirmReason = lastConfirmReasonByKey.isNotEmpty(),
                    allZeroAvailable = allZeroAvailable,
                    platformCooldowns = platformCooldownUntilMs,
                    platformReasons = platformReasonByKey,
                    accountCooldowns = accountCooldownUntilMs,
                    accountReasons = accountReasonByKey,
                    accountActionCooldowns = accountActionCooldownUntilMs,
                    accountActionReasons = accountActionReasonByKey,
                    serviceAccountCooldowns = serviceAccountCooldownUntilMs,
                    serviceAccountReasons = serviceAccountReasonByKey,
                    fallbackReason = lastWaitReason
                )
                while (bridge.isLoopActive() && SystemClock.elapsedRealtime() < sleepUntil) {
                    val latest = settingsRepository.settings.firstOrNull()
                    if (latest != null && (
                            PrSocialApiClient.normalizeAccountIdentity(latest.prSocialInstagramAccount) != lastIgAccount ||
                                PrSocialApiClient.normalizeAccountIdentity(latest.prSocialTikTokAccount) != lastTtAccount ||
                                PrSocialApiClient.normalizeAccountIdentity(latest.prSocialXAccount) != lastXAccount ||
                                latest.smartAutoSubscriptionOnly != lastSubscriptionOnly ||
                                latest.prSocialTaskFilterMode != lastTaskFilterMode ||
                                latest.prSocialApiToken.trim() != activeToken
                            )
                    ) {
                        break
                    }
                    val realRemSec = ((earliestCooldown - SystemClock.elapsedRealtime() + 999L) / 1000L)
                        .toInt()
                        .coerceAtLeast(1)
                    AutoClickLoopCoordinator.updateBatchState(
                        batchCount = 0,
                        waitSeconds = realRemSec,
                        phase = AutoClickLoopCoordinator.WaitPhase.POST_TARGET2,
                        activeTarget = 1,
                        nextTarget = 1
                    )
                    val statusMsg = if (realRemSec >= 60) {
                        "$waitHint • ${formatDurationCompact(realRemSec)} (vers ${formatClockEta(realRemSec)})"
                    } else {
                        "$waitHint • ${formatDurationCompact(realRemSec)}"
                    }
                    AutoClickLoopCoordinator.updateRunningState(
                        running = true,
                        message = statusMsg
                    )
                    delay(1000L)
                }
                AutoClickLoopCoordinator.updateBatchState(0, 0)
                continue
            }

            val (pickedIdx, target) = selectedTarget
            val targetAccKey = accountKey(target.platform, target.accountIdentity)
            val switchedPlatform = lastActivePlatform != null && lastActivePlatform != target.platform
            lastActivePlatform = target.platform
            val prevKind = lastActiveKindByAcc[targetAccKey]
            val switchedFromLimitedOther = prevKind != null &&
                prevKind != target.taskKind &&
                (accountActionCooldownUntilMs[actionKey(targetAccKey, prevKind)] ?: 0L) > SystemClock.elapsedRealtime()
            lastActiveKindByAcc[targetAccKey] = target.taskKind
            if (switchedPlatform) {
                AutoClickLoopCoordinator.updateRunningState(
                    running = true,
                    message = "Bascule réseau → ${target.label} (@${target.accountIdentity})"
                )
            } else if (switchedFromLimitedOther) {
                val prevLabel = if (prevKind == PrSocialApiClient.ApiTaskKind.FOLLOW) "Abo" else "J'aime"
                AutoClickLoopCoordinator.updateRunningState(
                    running = true,
                    message = "Bascule auto → ${target.label} ($prevLabel en limite)"
                )
            } else if (target.isFallback != wasFallbackActive) {
                wasFallbackActive = target.isFallback
                AutoClickLoopCoordinator.updateRunningState(
                    running = true,
                    message = if (wasFallbackActive) {
                        "Bascule auto → ${target.label} (limite Abo)"
                    } else {
                        "Retour auto → ${target.label}"
                    }
                )
            }
            val svcAccKey = serviceAccountKey(target.serviceId, targetAccKey)
            val accActKey = actionKey(targetAccKey, target.taskKind)
            targetIndex = (pickedIdx + 1) % usableTargets.size

            // Si ce compte est connu non confirmé sur Instagram, exécute l'examen (1er J'aime / /accounts/confirm?post=1)
            // avant de redemander un Abonnement.
            if (targetAccKey in unconfirmedAccountKeys &&
                target.platform == PrSocialApiClient.ApiPlatform.INSTAGRAM &&
                target.taskKind != PrSocialApiClient.ApiTaskKind.LIKE
            ) {
                val examResult = attemptInstagramAccountConfirmation(
                    bridge = bridge,
                    settingsRepository = settingsRepository,
                    apiToken = apiToken,
                    services = services,
                    disabledServiceIds = disabledServiceIds,
                    accountIdentity = target.accountIdentity,
                    initialConfirmInfo = null
                )
                handleConfirmationOutcome(
                    outcome = examResult,
                    accountKeyStr = targetAccKey,
                    accountIdentity = target.accountIdentity,
                    unconfirmedAccountKeys = unconfirmedAccountKeys,
                    confirmAttemptCountByKey = confirmAttemptCountByKey,
                    lastConfirmReasonByKey = lastConfirmReasonByKey,
                    onAccountCooldown = { ms ->
                        accountCooldownUntilMs[targetAccKey] = maxOf(
                            accountCooldownUntilMs[targetAccKey] ?: 0L,
                            SystemClock.elapsedRealtime() + ms
                        )
                    }
                )
                delay(450L)
                continue
            }

            AutoClickLoopCoordinator.updateError(null)
            AutoClickLoopCoordinator.updateRunningState(
                running = true,
                message = "API /getOrder (${target.label})..."
            )

            when (val orderRes = PrSocialApiClient.getOrder(apiToken, target.serviceId, target.accountIdentity)) {
                is PrSocialApiClient.PrOrderResult.AuthError -> {
                    AutoClickLoopCoordinator.updateError(orderRes.message)
                    AutoClickLoopCoordinator.updateRunningState(running = false, message = "Jeton API refusé")
                    return
                }
                is PrSocialApiClient.PrOrderResult.PlatformNotAllowed -> {
                    consecutiveNetworkFailures = 0
                    disabledPlatforms.add(target.platform)
                    lastWaitReason = orderRes.message
                    AutoClickLoopCoordinator.updateRunningState(
                        running = true,
                        message = "${target.label} non autorisé → autre réseau"
                    )
                    delay(350L)
                    continue
                }
                is PrSocialApiClient.PrOrderResult.ServiceDisabled -> {
                    consecutiveNetworkFailures = 0
                    disabledServiceIds.add(target.serviceId)
                    AutoClickLoopCoordinator.updateRunningState(
                        running = true,
                        message = "Service #${target.serviceId} désactivé (non auto)"
                    )
                    delay(300L)
                    continue
                }
                is PrSocialApiClient.PrOrderResult.AccountCheckPending -> {
                    consecutiveNetworkFailures = 0
                    val reason = "Contrôle qualité ${target.label}"
                    lastWaitReason = reason
                    accountReasonByKey[targetAccKey] = reason
                    val cooldownMs = orderRes.retryAfterSec.coerceIn(45, 600) * 1000L
                    accountCooldownUntilMs[targetAccKey] = maxOf(
                        accountCooldownUntilMs[targetAccKey] ?: 0L,
                        SystemClock.elapsedRealtime() + cooldownMs
                    )
                    AutoClickLoopCoordinator.updateRunningState(
                        running = true,
                        message = "${target.label} en contrôle qualité → autre compte"
                    )
                    delay(450L)
                    continue
                }
                is PrSocialApiClient.PrOrderResult.AccountNotConfirmed -> {
                    consecutiveNetworkFailures = 0
                    unconfirmedAccountKeys.add(targetAccKey)
                    val examResult = if (target.platform == PrSocialApiClient.ApiPlatform.INSTAGRAM) {
                        attemptInstagramAccountConfirmation(
                            bridge = bridge,
                            settingsRepository = settingsRepository,
                            apiToken = apiToken,
                            services = services,
                            disabledServiceIds = disabledServiceIds,
                            accountIdentity = target.accountIdentity,
                            initialConfirmInfo = orderRes.confirmInfo
                        )
                    } else {
                        ConfirmExamOutcome.WaitingForCheck(
                            retryAfterSec = (orderRes.confirmInfo?.retryAfterSec ?: 90).coerceIn(30, 300),
                            message = orderRes.message
                        )
                    }
                    handleConfirmationOutcome(
                        outcome = examResult,
                        accountKeyStr = targetAccKey,
                        accountIdentity = target.accountIdentity,
                        unconfirmedAccountKeys = unconfirmedAccountKeys,
                        confirmAttemptCountByKey = confirmAttemptCountByKey,
                        lastConfirmReasonByKey = lastConfirmReasonByKey,
                        onAccountCooldown = { ms ->
                            accountCooldownUntilMs[targetAccKey] = maxOf(
                                accountCooldownUntilMs[targetAccKey] ?: 0L,
                                SystemClock.elapsedRealtime() + ms
                            )
                        }
                    )
                    delay(450L)
                    continue
                }
                is PrSocialApiClient.PrOrderResult.AccountBlocked -> {
                    consecutiveNetworkFailures = 0
                    blockedAccountKeys.add(targetAccKey)
                    lastConfirmReasonByKey[targetAccKey] = orderRes.message
                    val otherPlatformAvailable = targets.any {
                        accountKey(it.platform, it.accountIdentity) !in blockedAccountKeys &&
                            it.serviceId !in disabledServiceIds &&
                            it.platform !in disabledPlatforms
                    }
                    if (otherPlatformAvailable) {
                        AutoClickLoopCoordinator.updateRunningState(
                            running = true,
                            message = "${target.label} indisponible → autre réseau"
                        )
                        delay(500L)
                        continue
                    } else {
                        AutoClickLoopCoordinator.updateError(orderRes.message)
                        AutoClickLoopCoordinator.updateRunningState(
                            running = false,
                            message = "Compte à vérifier sur PR.social"
                        )
                        return
                    }
                }
                is PrSocialApiClient.PrOrderResult.AccountLimit -> {
                    consecutiveNetworkFailures = 0
                    val cooldownMs = orderRes.retryAfterSec.coerceIn(10, 86_400) * 1000L
                    val resumeAt = SystemClock.elapsedRealtime() + cooldownMs
                    if (orderRes.limitType == "rest" || orderRes.code == "account_paused") {
                        val reason = "Repos ${target.label} (${orderRes.retryAfterSec}s)"
                        accountCooldownUntilMs[targetAccKey] = maxOf(accountCooldownUntilMs[targetAccKey] ?: 0L, resumeAt)
                        accountReasonByKey[targetAccKey] = reason
                        lastWaitReason = reason
                    } else {
                        val reason = "Limite ${target.label} (${orderRes.limitType})"
                        accountActionCooldownUntilMs[accActKey] = maxOf(accountActionCooldownUntilMs[accActKey] ?: 0L, resumeAt)
                        accountActionReasonByKey[accActKey] = reason
                        lastWaitReason = reason
                    }
                    AutoClickLoopCoordinator.updateRunningState(
                        running = true,
                        message = "${target.label} : limite ${orderRes.limitType} (${orderRes.retryAfterSec}s) → bascule"
                    )
                    delay(400L)
                    continue
                }
                is PrSocialApiClient.PrOrderResult.EmptyQueue -> {
                    consecutiveNetworkFailures = 0
                    // Ne met en pause que ce couple (service_id, compte) — les autres services et réseaux continuent !
                    val cooldownMs = orderRes.retryAfterSec.coerceIn(15, 300) * 1000L
                    val reason = "File ${target.label} vide"
                    serviceAccountCooldownUntilMs[svcAccKey] = maxOf(
                        serviceAccountCooldownUntilMs[svcAccKey] ?: 0L,
                        SystemClock.elapsedRealtime() + cooldownMs
                    )
                    serviceAccountReasonByKey[svcAccKey] = reason
                    lastWaitReason = reason
                    AutoClickLoopCoordinator.updateRunningState(
                        running = true,
                        message = "File ${target.label} vide (${orderRes.retryAfterSec}s) → autre service"
                    )
                    delay(350L)
                    continue
                }
                is PrSocialApiClient.PrOrderResult.PlatformPaused -> {
                    consecutiveNetworkFailures = 0
                    val cooldownMs = orderRes.retryAfterSec.coerceIn(15, 3600) * 1000L
                    val resumeAt = SystemClock.elapsedRealtime() + cooldownMs
                    if (orderRes.isGlobalRateLimit) {
                        globalApiCooldownUntilMs = maxOf(globalApiCooldownUntilMs, resumeAt)
                        lastWaitReason = "Pause API globale (429/maint.)"
                    } else {
                        val isFlood = orderRes.message.contains("flood", ignoreCase = true)
                        val reason = if (isFlood) {
                            "Flood ${target.label} (${orderRes.retryAfterSec}s)"
                        } else {
                            "Cooldown ${target.label} (${orderRes.retryAfterSec}s)"
                        }
                        serviceAccountCooldownUntilMs[svcAccKey] = maxOf(
                            serviceAccountCooldownUntilMs[svcAccKey] ?: 0L,
                            resumeAt
                        )
                        serviceAccountReasonByKey[svcAccKey] = reason
                        lastWaitReason = reason
                    }
                    AutoClickLoopCoordinator.updateRunningState(
                        running = true,
                        message = "${orderRes.message} → bascule"
                    )
                    delay(450L)
                    continue
                }
                is PrSocialApiClient.PrOrderResult.Failure -> {
                    if (!isDeviceOnline(bridge.applicationContext)) {
                        AutoClickLoopCoordinator.updateError("Hors connexion : reconnectez Internet pour relancer.")
                        AutoClickLoopCoordinator.updateRunningState(running = false, message = "Hors connexion")
                        return
                    }
                    consecutiveNetworkFailures += 1
                    val svcFails = (serviceFailureStreaks[svcAccKey] ?: 0) + 1
                    serviceFailureStreaks[svcAccKey] = svcFails
                    if (svcFails >= 2) {
                        val avoidSec = avoidanceCooldownSeconds(svcFails)
                        serviceAccountCooldownUntilMs[svcAccKey] = maxOf(
                            serviceAccountCooldownUntilMs[svcAccKey] ?: 0L,
                            SystemClock.elapsedRealtime() + avoidSec * 1000L
                        )
                        serviceAccountReasonByKey[svcAccKey] = "Évitement ${target.label} (${avoidSec / 60} min)"
                    }
                    if (consecutiveNetworkFailures >= 5) {
                        val shift = ((consecutiveNetworkFailures / 5) - 1).coerceIn(0, 2)
                        val pauseSec = (20 * (1 shl shift)).coerceAtMost(120)
                        countdownWait(bridge, pauseSec, "Erreur API • reprise auto")
                        if (consecutiveNetworkFailures >= 15) consecutiveNetworkFailures = 0
                        continue
                    }
                    AutoClickLoopCoordinator.updateRunningState(
                        running = true,
                        message = "Nouvel essai API ($consecutiveNetworkFailures/5)..."
                    )
                    delay(1500L * consecutiveNetworkFailures)
                    continue
                }
                is PrSocialApiClient.PrOrderResult.Success -> {
                    consecutiveNetworkFailures = 0
                    val order = orderRes.order
                    AutoClickLoopCoordinator.updateRunningState(
                        running = true,
                        message = "Ouverture directe ${target.label} (#${order.orderId})"
                    )

                    val accountForOrder = order.accountIdentity.ifBlank { target.accountIdentity }
                    val launched = launchOrderUrlDirectly(
                        context = bridge.applicationContext,
                        url = order.url,
                        platform = order.platform
                    )
                    if (!launched || !bridge.waitForSocialAppLaunch(maxWaitSeconds = 6)) {
                        PrSocialApiClient.ignoreOrder(apiToken, order.orderId, accountForOrder)
                        AutoClickLoopCoordinator.updateRunningState(
                            running = true,
                            message = "Lien ignoré (/ignore) • suite"
                        )
                        delay(500L)
                        continue
                    }

                    val outcome = executeSocialOrderInForeground(
                        bridge = bridge,
                        settingsRepository = settingsRepository,
                        order = order
                    )
                    exitSocialAppCleanly(bridge)

                    if (!bridge.isLoopActive()) return

                    when (outcome) {
                        SocialExecutionOutcome.Cancelled -> return
                        is SocialExecutionOutcome.PlatformRateLimited -> {
                            PrSocialApiClient.ignoreOrder(apiToken, order.orderId, accountForOrder)
                            platformCooldownUntilMs[order.platform] = SystemClock.elapsedRealtime() + outcome.durationMs
                            val reason = "Limite app ${target.label}"
                            platformReasonByKey[order.platform] = reason
                            lastWaitReason = reason
                            AutoClickLoopCoordinator.updateRunningState(
                                running = true,
                                message = "Limite ${target.label} → autre réseau"
                            )
                        }
                        is SocialExecutionOutcome.Ignorable -> {
                            if (outcome.reason == "broken_social_page") {
                                // Signale officiellement les liens morts/privés à PR.social via /cancel
                                PrSocialApiClient.cancelOrder(apiToken, order.orderId, accountForOrder)
                                AutoClickLoopCoordinator.updateRunningState(
                                    running = true,
                                    message = "Lien mort signalé (/cancel #${order.orderId})"
                                )
                            } else {
                                PrSocialApiClient.ignoreOrder(apiToken, order.orderId, accountForOrder)
                                val svcFails = (serviceFailureStreaks[svcAccKey] ?: 0) + 1
                                serviceFailureStreaks[svcAccKey] = svcFails
                                if (svcFails >= 2) {
                                    val avoidSec = avoidanceCooldownSeconds(svcFails)
                                    serviceAccountCooldownUntilMs[svcAccKey] = maxOf(
                                        serviceAccountCooldownUntilMs[svcAccKey] ?: 0L,
                                        SystemClock.elapsedRealtime() + avoidSec * 1000L
                                    )
                                    serviceAccountReasonByKey[svcAccKey] = "Évitement ${target.label} (${avoidSec / 60} min)"
                                    AutoClickLoopCoordinator.updateRunningState(
                                        running = true,
                                        message = "Évitement #${target.serviceId} (${avoidSec / 60} min) → autre service"
                                    )
                                } else {
                                    AutoClickLoopCoordinator.updateRunningState(
                                        running = true,
                                        message = "Tâche #${order.orderId} ignorée (/ignore)"
                                    )
                                }
                            }
                        }
                        SocialExecutionOutcome.Completed -> {
                            AutoClickLoopCoordinator.updateRunningState(
                                running = true,
                                message = "Validation API /check (#${order.orderId})..."
                            )
                            delay(650L)
                            var checkRes = PrSocialApiClient.checkOrder(apiToken, order.orderId, accountForOrder)
                            if (checkRes is PrSocialApiClient.PrCheckResult.PendingOrRetryable && bridge.isLoopActive()) {
                                delay(2500L)
                                checkRes = PrSocialApiClient.checkOrder(apiToken, order.orderId, accountForOrder)
                            }
                            when (checkRes) {
                                is PrSocialApiClient.PrCheckResult.Verified -> {
                                    unconfirmedAccountKeys.remove(targetAccKey)
                                    lastConfirmReasonByKey.remove(targetAccKey)
                                    serviceFailureStreaks.remove(svcAccKey)
                                    accountRejectStreaks.remove(targetAccKey)
                                    settingsRepository.incrementDailyClickCount()
                                    settingsRepository.incrementPrSocialDailyCount()
                                    completedSinceBreak += 1
                                    AutoClickLoopCoordinator.updateRunningState(
                                        running = true,
                                        message = "Validée en arrière-plan (#${order.orderId})"
                                    )
                                }
                                is PrSocialApiClient.PrCheckResult.PendingOrRetryable -> {
                                    serviceFailureStreaks.remove(svcAccKey)
                                    accountRejectStreaks.remove(targetAccKey)
                                    settingsRepository.incrementDailyClickCount()
                                    settingsRepository.incrementPrSocialDailyCount()
                                    completedSinceBreak += 1
                                    AutoClickLoopCoordinator.updateRunningState(
                                        running = true,
                                        message = "En vérification PR.social (#${order.orderId})"
                                    )
                                }
                                is PrSocialApiClient.PrCheckResult.Rejected -> {
                                    PrSocialApiClient.ignoreOrder(apiToken, order.orderId, accountForOrder)
                                    val rejStreak = (accountRejectStreaks[targetAccKey] ?: 0) + 1
                                    accountRejectStreaks[targetAccKey] = rejStreak
                                    val svcFails = (serviceFailureStreaks[svcAccKey] ?: 0) + 1
                                    serviceFailureStreaks[svcAccKey] = svcFails
                                    if (svcFails >= 2) {
                                        val avoidSec = avoidanceCooldownSeconds(svcFails)
                                        serviceAccountCooldownUntilMs[svcAccKey] = maxOf(
                                            serviceAccountCooldownUntilMs[svcAccKey] ?: 0L,
                                            SystemClock.elapsedRealtime() + avoidSec * 1000L
                                        )
                                        serviceAccountReasonByKey[svcAccKey] = "Évitement ${target.label} (${avoidSec / 60} min)"
                                    }
                                    if (rejStreak >= 3) {
                                        accountCooldownUntilMs[targetAccKey] = maxOf(
                                            accountCooldownUntilMs[targetAccKey] ?: 0L,
                                            SystemClock.elapsedRealtime() + 180_000L
                                        )
                                        accountReasonByKey[targetAccKey] = "Protection anti-rejet ${target.label}"
                                        accountRejectStreaks.remove(targetAccKey)
                                        AutoClickLoopCoordinator.updateRunningState(
                                            running = true,
                                            message = "Protection anti-rejet ${target.label} (3 min)"
                                        )
                                    } else {
                                        AutoClickLoopCoordinator.updateRunningState(
                                            running = true,
                                            message = checkRes.message
                                        )
                                    }
                                }
                                is PrSocialApiClient.PrCheckResult.NetworkFailure -> {
                                    AutoClickLoopCoordinator.updateRunningState(
                                        running = true,
                                        message = checkRes.message
                                    )
                                }
                            }
                        }
                    }

                    // N'applique la cadence complète du compte que si une action a réellement été effectuée.
                    // Pour une tâche ignorée/annulée, une courte pause suffit afin d'éviter la mise en veille inutile.
                    val actionPerformed = outcome is SocialExecutionOutcome.Completed
                    val requiredAccountDelaySec = if (actionPerformed) {
                        maxOf(
                            order.retryAfterSec,
                            target.delaySec,
                            HumanBehaviorHelper.interTaskPauseSeconds(current.smartAutoCadenceSeconds)
                        ).coerceIn(5, 180)
                    } else {
                        order.retryAfterSec.coerceIn(2, 10)
                    }
                    if (actionPerformed) {
                        accountCooldownUntilMs[targetAccKey] = maxOf(
                            accountCooldownUntilMs[targetAccKey] ?: 0L,
                            SystemClock.elapsedRealtime() + requiredAccountDelaySec * 1000L
                        )
                        accountReasonByKey[targetAccKey] = "Cadence ${target.label} (${requiredAccountDelaySec}s)"
                    } else {
                        serviceAccountCooldownUntilMs[svcAccKey] = maxOf(
                            serviceAccountCooldownUntilMs[svcAccKey] ?: 0L,
                            SystemClock.elapsedRealtime() + maxOf(4, requiredAccountDelaySec) * 1000L
                        )
                        serviceAccountReasonByKey[svcAccKey] = "Reprise ${target.label}"
                    }

                    if (completedSinceBreak >= nextBreakThreshold) {
                        completedSinceBreak = 0
                        nextBreakThreshold = HumanBehaviorHelper.nextMicroBreakThreshold()
                        var rem = HumanBehaviorHelper.microBreakSeconds()
                        while (bridge.isLoopActive() && rem > 0) {
                            AutoClickLoopCoordinator.updateBatchState(
                                batchCount = 0,
                                waitSeconds = rem,
                                phase = AutoClickLoopCoordinator.WaitPhase.POST_TARGET2,
                                activeTarget = 1,
                                nextTarget = 1
                            )
                            AutoClickLoopCoordinator.updateRunningState(
                                running = true,
                                message = "Pause naturelle (${rem}s)..."
                            )
                            delay(1000L)
                            rem -= 1
                        }
                        AutoClickLoopCoordinator.updateBatchState(0, 0)
                    } else {
                        // Si un autre réseau est libre, on bascule immédiatement sans bloquer la boucle
                        val nowAfter = SystemClock.elapsedRealtime()
                        val otherReady = usableTargets.any {
                            accountKey(it.platform, it.accountIdentity) != targetAccKey &&
                                it.available != 0 &&
                                (platformCooldownUntilMs[it.platform] ?: 0L) <= nowAfter &&
                                (accountCooldownUntilMs[accountKey(it.platform, it.accountIdentity)] ?: 0L) <= nowAfter &&
                                (accountActionCooldownUntilMs[actionKey(accountKey(it.platform, it.accountIdentity), it.taskKind)] ?: 0L) <= nowAfter &&
                                (serviceAccountCooldownUntilMs[serviceAccountKey(it.serviceId, accountKey(it.platform, it.accountIdentity))] ?: 0L) <= nowAfter
                        }
                        if (otherReady) {
                            delay(HumanBehaviorHelper.interTaskPauseSeconds(1).coerceIn(1, 3) * 1000L)
                        } else {
                            var rem = requiredAccountDelaySec
                            while (bridge.isLoopActive() && rem > 0) {
                                AutoClickLoopCoordinator.updateBatchState(
                                    batchCount = 0,
                                    waitSeconds = rem,
                                    phase = AutoClickLoopCoordinator.WaitPhase.POST_TARGET2,
                                    activeTarget = 1,
                                    nextTarget = 1
                                )
                                AutoClickLoopCoordinator.updateRunningState(
                                    running = true,
                                    message = "Cadence compte (${rem}s)..."
                                )
                                delay(1000L)
                                rem -= 1
                            }
                            AutoClickLoopCoordinator.updateBatchState(0, 0)
                        }
                    }
                }
            }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                if (!isDeviceOnline(bridge.applicationContext)) {
                    AutoClickLoopCoordinator.updateError("Hors connexion : reconnectez Internet pour relancer.")
                    AutoClickLoopCoordinator.updateRunningState(running = false, message = "Hors connexion")
                    return
                }
                consecutiveNetworkFailures += 1
                val waitSec = (15 * consecutiveNetworkFailures.coerceAtMost(4)).coerceAtMost(60)
                val msg = e.message?.take(48)?.ifBlank { null } ?: "erreur interne"
                countdownWait(bridge, waitSec, "Reprise auto ($msg)")
            }
        }
    }

    private fun isDeviceOnline(context: Context): Boolean {
        val cm = context.getSystemService(Context.CONNECTIVITY_SERVICE) as? ConnectivityManager ?: return true
        val activeNetwork = cm.activeNetwork ?: return false
        val caps = cm.getNetworkCapabilities(activeNetwork) ?: return false
        return caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET) &&
            (caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_VALIDATED) ||
                caps.hasTransport(NetworkCapabilities.TRANSPORT_WIFI) ||
                caps.hasTransport(NetworkCapabilities.TRANSPORT_CELLULAR) ||
                caps.hasTransport(NetworkCapabilities.TRANSPORT_ETHERNET))
    }

    private fun avoidanceCooldownSeconds(streak: Int): Int = when {
        streak <= 2 -> 120
        streak == 3 -> 300
        streak == 4 -> 900
        else -> 1800
    }

    private fun secondsUntilNextMidnight(): Int {
        val now = Calendar.getInstance()
        val next = Calendar.getInstance().apply {
            add(Calendar.DAY_OF_YEAR, 1)
            set(Calendar.HOUR_OF_DAY, 0)
            set(Calendar.MINUTE, 0)
            set(Calendar.SECOND, 5)
            set(Calendar.MILLISECOND, 0)
        }
        return ((next.timeInMillis - now.timeInMillis) / 1000L).toInt().coerceAtLeast(5)
    }

    private fun isAuthErrorMessage(msg: String): Boolean {
        val low = msg.lowercase(Locale.ROOT)
        return low.contains("invalide") ||
            low.contains("refusé") ||
            low.contains("api_token_invalid") ||
            low.contains("invalid_key") ||
            low.contains("unauthorized") ||
            low.contains("401") ||
            low.contains("403")
    }

    private suspend fun countdownWait(
        bridge: PrSocialServiceBridge,
        seconds: Int,
        label: String
    ) {
        var rem = seconds.coerceAtLeast(1)
        while (bridge.isLoopActive() && rem > 0) {
            AutoClickLoopCoordinator.updateBatchState(
                batchCount = 0,
                waitSeconds = rem,
                phase = AutoClickLoopCoordinator.WaitPhase.POST_TARGET2,
                activeTarget = 1,
                nextTarget = 1
            )
            AutoClickLoopCoordinator.updateRunningState(
                running = true,
                message = "$label (${rem}s)..."
            )
            delay(1000L)
            rem -= 1
        }
        AutoClickLoopCoordinator.updateBatchState(0, 0)
    }

    private sealed class ConfirmExamOutcome {
        data object ConfirmedNow : ConfirmExamOutcome()
        data class WaitingForCheck(val retryAfterSec: Int, val message: String) : ConfirmExamOutcome()
        data class ExamExecuted(val retryAfterSec: Int, val message: String) : ConfirmExamOutcome()
        data class Unavailable(val retryAfterSec: Int, val message: String) : ConfirmExamOutcome()
    }

    private fun accountKey(platform: PrSocialApiClient.ApiPlatform, identity: String): String =
        "${platform.name}:${PrSocialApiClient.normalizeAccountIdentity(identity)}"

    private fun actionKey(accountKeyStr: String, taskKind: PrSocialApiClient.ApiTaskKind): String =
        "$accountKeyStr:${taskKind.name}"

    private fun serviceAccountKey(serviceId: Int, accountKeyStr: String): String =
        "$serviceId:$accountKeyStr"

    private fun cleanupExpiredCooldowns(
        map: MutableMap<String, Long>,
        nowMs: Long,
        reasons: MutableMap<String, String>? = null
    ) {
        val it = map.entries.iterator()
        while (it.hasNext()) {
            val entry = it.next()
            if (entry.value <= nowMs) {
                reasons?.remove(entry.key)
                it.remove()
            }
        }
    }

    private fun cleanupExpiredPlatformCooldowns(
        map: MutableMap<PrSocialApiClient.ApiPlatform, Long>,
        nowMs: Long,
        reasons: MutableMap<PrSocialApiClient.ApiPlatform, String>? = null
    ) {
        val it = map.entries.iterator()
        while (it.hasNext()) {
            val entry = it.next()
            if (entry.value <= nowMs) {
                reasons?.remove(entry.key)
                it.remove()
            }
        }
    }

    private fun formatDurationCompact(totalSec: Int): String {
        val s = totalSec.coerceAtLeast(0)
        return when {
            s >= 3600 -> {
                val h = s / 3600
                val m = (s % 3600) / 60
                if (m > 0) "${h}h${m.toString().padStart(2, '0')}" else "${h}h"
            }
            s >= 60 -> {
                val m = s / 60
                val rem = s % 60
                if (rem > 0 && m < 10) "${m}m${rem.toString().padStart(2, '0')}" else "${m} min"
            }
            else -> "${s}s"
        }
    }

    private fun formatCompactLimitMetric(label: String, pace: PrSocialApiClient.ActionPaceLimit): String {
        val parts = buildList {
            if (pace.hourCap > 0) add("${pace.hourUsed}/${pace.hourCap}h")
            if (pace.dayCap > 0) add("${pace.dayUsed}/${pace.dayCap}j")
        }
        val base = if (parts.isNotEmpty()) parts.joinToString("·") else if (pace.waitSec > 0) "pause" else "OK"
        val waitSuffix = if (pace.waitSec >= 60) " (${formatDurationCompact(pace.waitSec)})" else ""
        return "$label $base$waitSuffix"
    }

    private fun formatClockEta(totalSec: Int): String {
        val cal = Calendar.getInstance().apply {
            add(Calendar.SECOND, totalSec.coerceAtLeast(0))
        }
        val h = cal.get(Calendar.HOUR_OF_DAY).toString().padStart(2, '0')
        val m = cal.get(Calendar.MINUTE).toString().padStart(2, '0')
        return "$h:$m"
    }

    private fun formatPaceLimitReason(
        label: String,
        pace: PrSocialApiClient.ActionPaceLimit,
        restUntil: String
    ): String {
        return when {
            pace.limit == "rest" || restUntil.isNotBlank() ->
                "$label : repos compte"
            pace.limit == "day" ->
                if (pace.dayCap > 0) "$label : plafond jour (${pace.dayUsed}/${pace.dayCap})" else "$label : plafond jour"
            pace.limit == "hour" ->
                if (pace.hourCap > 0) "$label : plafond heure (${pace.hourUsed}/${pace.hourCap})" else "$label : plafond heure"
            else -> "$label : cadence"
        }
    }

    private fun describeActiveWaitReason(
        targets: List<ApiTaskTarget>,
        nowMs: Long,
        globalApiCooldownUntilMs: Long,
        unconfirmedKeys: Set<String>,
        hasConfirmReason: Boolean,
        allZeroAvailable: Boolean,
        platformCooldowns: Map<PrSocialApiClient.ApiPlatform, Long>,
        platformReasons: Map<PrSocialApiClient.ApiPlatform, String>,
        accountCooldowns: Map<String, Long>,
        accountReasons: Map<String, String>,
        accountActionCooldowns: Map<String, Long>,
        accountActionReasons: Map<String, String>,
        serviceAccountCooldowns: Map<String, Long>,
        serviceAccountReasons: Map<String, String>,
        fallbackReason: String
    ): String {
        if (globalApiCooldownUntilMs > nowMs) return "Pause API globale (429/maint.)"
        if (hasConfirmReason && targets.all { accountKey(it.platform, it.accountIdentity) in unconfirmedKeys }) {
            return "Confirmation IG en attente"
        }
        if (allZeroAvailable) return "0 tâche ouverte sur PR.social"
        var bestUntil = Long.MAX_VALUE
        var bestReason: String? = null
        targets.forEach { t ->
            if (t.available == 0) return@forEach
            val accKey = accountKey(t.platform, t.accountIdentity)
            val actKey = actionKey(accKey, t.taskKind)
            val svcKey = serviceAccountKey(t.serviceId, accKey)
            val candidates = listOfNotNull(
                platformCooldowns[t.platform]?.takeIf { it > nowMs }?.let {
                    it to (platformReasons[t.platform] ?: "Limite app ${t.label}")
                },
                accountCooldowns[accKey]?.takeIf { it > nowMs }?.let {
                    it to (accountReasons[accKey] ?: "Cadence ${t.label}")
                },
                accountActionCooldowns[actKey]?.takeIf { it > nowMs }?.let {
                    it to (accountActionReasons[actKey] ?: "Limite ${t.label}")
                },
                serviceAccountCooldowns[svcKey]?.takeIf { it > nowMs }?.let {
                    it to (serviceAccountReasons[svcKey] ?: "File ${t.label} vide")
                }
            )
            val dominant = candidates.maxByOrNull { it.first }
            if (dominant != null && dominant.first < bestUntil) {
                bestUntil = dominant.first
                bestReason = dominant.second
            }
        }
        return bestReason ?: fallbackReason
    }

    private fun handleConfirmationOutcome(
        outcome: ConfirmExamOutcome,
        accountKeyStr: String,
        accountIdentity: String,
        unconfirmedAccountKeys: MutableSet<String>,
        confirmAttemptCountByKey: MutableMap<String, Int>,
        lastConfirmReasonByKey: MutableMap<String, String>,
        onAccountCooldown: (Long) -> Unit
    ) {
        when (outcome) {
            ConfirmExamOutcome.ConfirmedNow -> {
                unconfirmedAccountKeys.remove(accountKeyStr)
                confirmAttemptCountByKey.remove(accountKeyStr)
                lastConfirmReasonByKey.remove(accountKeyStr)
                AutoClickLoopCoordinator.updateRunningState(
                    running = true,
                    message = "Compte @$accountIdentity confirmé !"
                )
            }
            is ConfirmExamOutcome.ExamExecuted -> {
                val sec = outcome.retryAfterSec.coerceIn(30, 180)
                lastConfirmReasonByKey[accountKeyStr] = outcome.message
                onAccountCooldown(sec * 1000L)
                AutoClickLoopCoordinator.updateRunningState(
                    running = true,
                    message = "Confirmation @$accountIdentity envoyée (${sec}s)"
                )
            }
            is ConfirmExamOutcome.WaitingForCheck -> {
                val sec = outcome.retryAfterSec.coerceIn(25, 300)
                lastConfirmReasonByKey[accountKeyStr] = outcome.message
                onAccountCooldown(sec * 1000L)
                AutoClickLoopCoordinator.updateRunningState(
                    running = true,
                    message = "Confirm. @$accountIdentity en attente → bascule"
                )
            }
            is ConfirmExamOutcome.Unavailable -> {
                val attempts = (confirmAttemptCountByKey[accountKeyStr] ?: 0) + 1
                confirmAttemptCountByKey[accountKeyStr] = attempts
                val sec = outcome.retryAfterSec.coerceIn(45, 300)
                lastConfirmReasonByKey[accountKeyStr] = outcome.message
                onAccountCooldown(sec * 1000L)
                AutoClickLoopCoordinator.updateRunningState(
                    running = true,
                    message = "IG @$accountIdentity non confirmé → autre réseau"
                )
            }
        }
    }

    /**
     * Implémente la procédure officielle PR.social Public API v1 de confirmation Instagram :
     * 1. Vérifie GET /accounts/confirm (si déjà 'confirmed' ou en cours 'checking').
     * 2. Tente d'exécuter un 1er J'aime payé via /getOrder sur un service LIKE Instagram.
     * 3. Si aucun ordre LIKE n'est dispo, appelle GET /accounts/confirm?post=1 et aime le post système PR.social.
     */
    private suspend fun attemptInstagramAccountConfirmation(
        bridge: PrSocialServiceBridge,
        settingsRepository: SettingsRepository,
        apiToken: String,
        services: List<PrSocialApiClient.PrServiceInfo>,
        disabledServiceIds: MutableSet<Int>,
        accountIdentity: String,
        initialConfirmInfo: PrSocialApiClient.PrConfirmInfo?
    ): ConfirmExamOutcome {
        val normAccount = PrSocialApiClient.normalizeAccountIdentity(accountIdentity)

        // 1. Si /getOrder a déjà précisé un état 'checking'/'waiting' avec cooldown, ne pas spammer
        if (initialConfirmInfo != null) {
            if (initialConfirmInfo.state == "confirmed") {
                return ConfirmExamOutcome.ConfirmedNow
            }
            if ((initialConfirmInfo.state == "checking" || initialConfirmInfo.state == "waiting") &&
                initialConfirmInfo.retryAfterSec > 0 &&
                initialConfirmInfo.postUrl.isBlank()
            ) {
                return ConfirmExamOutcome.WaitingForCheck(
                    retryAfterSec = initialConfirmInfo.retryAfterSec,
                    message = "Vérification du compte Instagram @$normAccount en cours sur PR.social."
                )
            }
            if (initialConfirmInfo.postUrl.isNotBlank()) {
                return executeConfirmationPostLike(
                    bridge = bridge,
                    settingsRepository = settingsRepository,
                    accountIdentity = normAccount,
                    postUrl = initialConfirmInfo.postUrl,
                    retryAfterSec = initialConfirmInfo.retryAfterSec.takeIf { it > 0 } ?: 45
                )
            }
        }

        // 2. Interroge l'état actuel sur GET /accounts/confirm (sans post=1 d'abord)
        val statusRes = PrSocialApiClient.fetchAccountsConfirm(apiToken, requestSystemPost = false)
        if (!bridge.isLoopActive()) {
            return ConfirmExamOutcome.WaitingForCheck(30, "Confirmation interrompue.")
        }
        val statusList = statusRes.getOrDefault(emptyList())
        val match = statusList.firstOrNull {
            it.identity == normAccount || (it.identity.isBlank() && it.platform == PrSocialApiClient.ApiPlatform.INSTAGRAM)
        }
        if (match != null) {
            if (match.isConfirmed) {
                return ConfirmExamOutcome.ConfirmedNow
            }
            if (match.state == "checking" && match.postUrl.isBlank()) {
                return ConfirmExamOutcome.WaitingForCheck(
                    retryAfterSec = match.retryAfterSec.takeIf { it > 0 } ?: 45,
                    message = "Examen Instagram @$normAccount en cours de vérification sur PR.social."
                )
            }
            if (match.postUrl.isNotBlank()) {
                return executeConfirmationPostLike(
                    bridge = bridge,
                    settingsRepository = settingsRepository,
                    accountIdentity = normAccount,
                    postUrl = match.postUrl,
                    retryAfterSec = match.retryAfterSec.takeIf { it > 0 } ?: 45
                )
            }
        }

        // 3. Essaie le 1er ordre LIKE Instagram disponible (évite les services à 0)
        val likeServices = services
            .filter {
                it.platform == PrSocialApiClient.ApiPlatform.INSTAGRAM &&
                    it.taskKind == PrSocialApiClient.ApiTaskKind.LIKE &&
                    it.serviceId !in disabledServiceIds &&
                    it.available != 0
            }
            .sortedWith(compareByDescending<PrSocialApiClient.PrServiceInfo> { it.available > 0 }.thenByDescending { it.rewardUsd })

        for (likeSvc in likeServices) {
            if (!bridge.isLoopActive()) return ConfirmExamOutcome.WaitingForCheck(30, "Interrompu.")
            AutoClickLoopCoordinator.updateRunningState(
                running = true,
                message = "Examen 1er J'aime IG (@$normAccount)..."
            )
            when (val res = PrSocialApiClient.getOrder(apiToken, likeSvc.serviceId, normAccount)) {
                is PrSocialApiClient.PrOrderResult.Success -> {
                    val order = res.order
                    val launched = launchOrderUrlDirectly(
                        context = bridge.applicationContext,
                        url = order.url,
                        platform = PrSocialApiClient.ApiPlatform.INSTAGRAM
                    )
                    if (!launched || !bridge.waitForSocialAppLaunch(maxWaitSeconds = 6)) {
                        PrSocialApiClient.ignoreOrder(apiToken, order.orderId, normAccount)
                        continue
                    }
                    val outcome = executeSocialOrderInForeground(bridge, settingsRepository, order)
                    exitSocialAppCleanly(bridge)
                    if (!bridge.isLoopActive()) return ConfirmExamOutcome.WaitingForCheck(30, "Interrompu.")
                    return when (outcome) {
                        SocialExecutionOutcome.Completed -> {
                            delay(700L)
                            var checkRes = PrSocialApiClient.checkOrder(apiToken, order.orderId, normAccount)
                            if (checkRes is PrSocialApiClient.PrCheckResult.PendingOrRetryable && bridge.isLoopActive()) {
                                delay(2500L)
                                checkRes = PrSocialApiClient.checkOrder(apiToken, order.orderId, normAccount)
                            }
                            if (checkRes is PrSocialApiClient.PrCheckResult.Verified) {
                                settingsRepository.incrementDailyClickCount()
                                settingsRepository.incrementPrSocialDailyCount()
                                ConfirmExamOutcome.ConfirmedNow
                            } else {
                                ConfirmExamOutcome.ExamExecuted(
                                    retryAfterSec = 45,
                                    message = "1er J'aime envoyé sur @$normAccount (vérification PR.social en cours)."
                                )
                            }
                        }
                        is SocialExecutionOutcome.PlatformRateLimited -> {
                            PrSocialApiClient.ignoreOrder(apiToken, order.orderId, normAccount)
                            ConfirmExamOutcome.WaitingForCheck(180, "Limite temporaire Instagram sur @$normAccount.")
                        }
                        is SocialExecutionOutcome.Ignorable -> {
                            if (outcome.reason == "broken_social_page") {
                                PrSocialApiClient.cancelOrder(apiToken, order.orderId, normAccount)
                            } else {
                                PrSocialApiClient.ignoreOrder(apiToken, order.orderId, normAccount)
                            }
                            continue
                        }
                        SocialExecutionOutcome.Cancelled ->
                            ConfirmExamOutcome.WaitingForCheck(30, "Interrompu.")
                    }
                }
                is PrSocialApiClient.PrOrderResult.ServiceDisabled -> {
                    disabledServiceIds.add(likeSvc.serviceId)
                }
                is PrSocialApiClient.PrOrderResult.AccountNotConfirmed -> {
                    val info = res.confirmInfo
                    if (info?.state == "checking" && info.retryAfterSec > 0) {
                        return ConfirmExamOutcome.WaitingForCheck(
                            retryAfterSec = info.retryAfterSec,
                            message = "Vérification du compte Instagram @$normAccount en cours."
                        )
                    }
                    if (!info?.postUrl.isNullOrBlank()) {
                        return executeConfirmationPostLike(
                            bridge = bridge,
                            settingsRepository = settingsRepository,
                            accountIdentity = normAccount,
                            postUrl = info!!.postUrl,
                            retryAfterSec = info.retryAfterSec.takeIf { it > 0 } ?: 45
                        )
                    }
                }
                else -> Unit
            }
        }

        // 4. Fallback officiel : GET /api/v1/accounts/confirm?post=1 (post système PR.social)
        val postReqRes = PrSocialApiClient.fetchAccountsConfirm(apiToken, requestSystemPost = true)
        if (!bridge.isLoopActive()) return ConfirmExamOutcome.WaitingForCheck(30, "Interrompu.")
        val postCandidates = postReqRes.getOrDefault(emptyList())
        val postMatch = postCandidates.firstOrNull {
            (it.identity == normAccount || it.identity.isBlank()) && it.postUrl.isNotBlank()
        } ?: postCandidates.firstOrNull { it.postUrl.isNotBlank() }

        if (postMatch != null) {
            return executeConfirmationPostLike(
                bridge = bridge,
                settingsRepository = settingsRepository,
                accountIdentity = normAccount,
                postUrl = postMatch.postUrl,
                retryAfterSec = postMatch.retryAfterSec.takeIf { it > 0 } ?: 45
            )
        }

        val retryFromStatus = match?.retryAfterSec?.takeIf { it > 0 }
            ?: postCandidates.firstOrNull()?.retryAfterSec?.takeIf { it > 0 }
            ?: 90

        return ConfirmExamOutcome.Unavailable(
            retryAfterSec = retryFromStatus,
            message = "Compte Instagram @$normAccount non confirmé sur PR.social : effectuez 1 J'aime sur pr.social ou patientez (${retryFromStatus}s)."
        )
    }

    private suspend fun executeConfirmationPostLike(
        bridge: PrSocialServiceBridge,
        settingsRepository: SettingsRepository,
        accountIdentity: String,
        postUrl: String,
        retryAfterSec: Int
    ): ConfirmExamOutcome {
        AutoClickLoopCoordinator.updateRunningState(
            running = true,
            message = "J'aime de confirmation IG (@$accountIdentity)..."
        )
        val launched = launchOrderUrlDirectly(
            context = bridge.applicationContext,
            url = postUrl,
            platform = PrSocialApiClient.ApiPlatform.INSTAGRAM
        )
        if (!launched || !bridge.waitForSocialAppLaunch(maxWaitSeconds = 6)) {
            return ConfirmExamOutcome.Unavailable(
                retryAfterSec = retryAfterSec.coerceAtLeast(60),
                message = "Impossible d'ouvrir le post de confirmation Instagram pour @$accountIdentity."
            )
        }
        val syntheticOrder = PrSocialApiClient.PrOrder(
            orderId = "confirm",
            url = postUrl,
            platform = PrSocialApiClient.ApiPlatform.INSTAGRAM,
            taskKind = PrSocialApiClient.ApiTaskKind.LIKE,
            accountIdentity = accountIdentity,
            serviceId = null,
            rewardUsd = 0.0
        )
        val outcome = executeSocialOrderInForeground(bridge, settingsRepository, syntheticOrder)
        exitSocialAppCleanly(bridge)
        return when (outcome) {
            SocialExecutionOutcome.Completed -> ConfirmExamOutcome.ExamExecuted(
                retryAfterSec = retryAfterSec.coerceIn(35, 120),
                message = "J'aime de confirmation effectué pour @$accountIdentity (vérification PR.social)."
            )
            is SocialExecutionOutcome.PlatformRateLimited -> ConfirmExamOutcome.WaitingForCheck(
                retryAfterSec = 180,
                message = "Limite temporaire Instagram sur @$accountIdentity."
            )
            else -> ConfirmExamOutcome.Unavailable(
                retryAfterSec = retryAfterSec.coerceAtLeast(60),
                message = "Échec du J'aime de confirmation pour @$accountIdentity."
            )
        }
    }

    private fun buildAlternatingTargets(
        services: List<PrSocialApiClient.PrServiceInfo>,
        accounts: List<PrSocialApiClient.PrAccountInfo>,
        settings: RecognitionSettings
    ): List<ApiTaskTarget> {
        // Mode LIKE_ONLY : strictement J'aime uniquement (aucun Follow exécuté)
        val isLikeOnly = settings.prSocialTaskFilterMode == PrTaskFilterMode.LIKE_ONLY
        val isFollowMode = settings.prSocialTaskFilterMode == PrTaskFilterMode.FOLLOW_ONLY
        val allowedKinds = if (isLikeOnly) {
            setOf(PrSocialApiClient.ApiTaskKind.LIKE)
        } else {
            setOf(PrSocialApiClient.ApiTaskKind.FOLLOW, PrSocialApiClient.ApiTaskKind.LIKE)
        }

        val igAccount = PrSocialApiClient.normalizeAccountIdentity(settings.prSocialInstagramAccount).ifBlank {
            accounts.firstOrNull {
                it.platform == PrSocialApiClient.ApiPlatform.INSTAGRAM && it.available && it.isConfirmed
            }?.identity ?: accounts.firstOrNull {
                it.platform == PrSocialApiClient.ApiPlatform.INSTAGRAM && it.available
            }?.identity.orEmpty()
        }
        val ttAccount = PrSocialApiClient.normalizeAccountIdentity(settings.prSocialTikTokAccount).ifBlank {
            accounts.firstOrNull {
                it.platform == PrSocialApiClient.ApiPlatform.TIKTOK && it.available && it.isConfirmed
            }?.identity ?: accounts.firstOrNull {
                it.platform == PrSocialApiClient.ApiPlatform.TIKTOK && it.available
            }?.identity.orEmpty()
        }
        val xAccount = PrSocialApiClient.normalizeAccountIdentity(settings.prSocialXAccount).ifBlank {
            accounts.firstOrNull {
                it.platform == PrSocialApiClient.ApiPlatform.TWITTER && it.available && it.isConfirmed
            }?.identity ?: accounts.firstOrNull {
                it.platform == PrSocialApiClient.ApiPlatform.TWITTER && it.available
            }?.identity.orEmpty()
        }

        val igAccountConfirmed = accounts.firstOrNull {
            it.platform == PrSocialApiClient.ApiPlatform.INSTAGRAM && it.identity == igAccount
        }?.isConfirmed ?: true

        val igTargets = if (igAccount.isNotBlank()) {
            services.filter {
                it.platform == PrSocialApiClient.ApiPlatform.INSTAGRAM && it.taskKind in allowedKinds
            }.sortedWith(
                compareBy<PrSocialApiClient.PrServiceInfo>(
                    // Si le compte IG n'est pas encore confirmé, prioriser LIKE (examen officiel)
                    {
                        if (!igAccountConfirmed) {
                            it.taskKind != PrSocialApiClient.ApiTaskKind.LIKE
                        } else {
                            it.taskKind != PrSocialApiClient.ApiTaskKind.FOLLOW
                        }
                    },
                    { it.available == 0 },
                    { -it.rewardUsd }
                )
            ).map {
                ApiTaskTarget(
                    platform = PrSocialApiClient.ApiPlatform.INSTAGRAM,
                    taskKind = it.taskKind,
                    serviceId = it.serviceId,
                    accountIdentity = igAccount,
                    rewardUsd = it.rewardUsd,
                    available = it.available,
                    delaySec = it.delaySec,
                    isFallback = isFollowMode && it.taskKind == PrSocialApiClient.ApiTaskKind.LIKE
                )
            }
        } else emptyList()

        val ttTargets = if (ttAccount.isNotBlank()) {
            services.filter {
                it.platform == PrSocialApiClient.ApiPlatform.TIKTOK && it.taskKind in allowedKinds
            }.sortedWith(
                compareBy<PrSocialApiClient.PrServiceInfo>(
                    { it.taskKind != PrSocialApiClient.ApiTaskKind.FOLLOW },
                    { it.available == 0 },
                    { -it.rewardUsd }
                )
            ).map {
                ApiTaskTarget(
                    platform = PrSocialApiClient.ApiPlatform.TIKTOK,
                    taskKind = it.taskKind,
                    serviceId = it.serviceId,
                    accountIdentity = ttAccount,
                    rewardUsd = it.rewardUsd,
                    available = it.available,
                    delaySec = it.delaySec,
                    isFallback = isFollowMode && it.taskKind == PrSocialApiClient.ApiTaskKind.LIKE
                )
            }
        } else emptyList()

        val xTargets = if (xAccount.isNotBlank()) {
            services.filter {
                it.platform == PrSocialApiClient.ApiPlatform.TWITTER && it.taskKind in allowedKinds
            }.sortedWith(
                compareBy<PrSocialApiClient.PrServiceInfo>(
                    { it.taskKind != PrSocialApiClient.ApiTaskKind.FOLLOW },
                    { it.available == 0 },
                    { -it.rewardUsd }
                )
            ).map {
                ApiTaskTarget(
                    platform = PrSocialApiClient.ApiPlatform.TWITTER,
                    taskKind = it.taskKind,
                    serviceId = it.serviceId,
                    accountIdentity = xAccount,
                    rewardUsd = it.rewardUsd,
                    available = it.available,
                    delaySec = it.delaySec,
                    isFallback = isFollowMode && it.taskKind == PrSocialApiClient.ApiTaskKind.LIKE
                )
            }
        } else emptyList()

        val combined = mutableListOf<ApiTaskTarget>()
        val maxLen = maxOf(igTargets.size, ttTargets.size, xTargets.size)
        for (i in 0 until maxLen) {
            if (i < igTargets.size) combined.add(igTargets[i])
            if (i < ttTargets.size) combined.add(ttTargets[i])
            if (i < xTargets.size) combined.add(xTargets[i])
        }
        return combined
    }

    private fun pickNextAvailableTarget(
        targets: List<ApiTaskTarget>,
        startIndex: Int,
        nowMs: Long,
        unconfirmedKeys: Set<String>,
        serviceAccountCooldowns: Map<String, Long>,
        accountActionCooldowns: Map<String, Long>,
        accountCooldowns: Map<String, Long>,
        platformCooldowns: Map<PrSocialApiClient.ApiPlatform, Long>
    ): Pair<Int, ApiTaskTarget>? {
        if (targets.isEmpty()) return null
        fun isBlocked(item: ApiTaskTarget): Boolean {
            if (item.available == 0) return true
            val accKey = accountKey(item.platform, item.accountIdentity)
            if ((platformCooldowns[item.platform] ?: 0L) > nowMs) return true
            if ((accountCooldowns[accKey] ?: 0L) > nowMs) return true
            if ((accountActionCooldowns[actionKey(accKey, item.taskKind)] ?: 0L) > nowMs) return true
            if ((serviceAccountCooldowns[serviceAccountKey(item.serviceId, accKey)] ?: 0L) > nowMs) return true
            return false
        }
        // 1ère passe : cibles principales confirmées
        for (offset in targets.indices) {
            val idx = (startIndex + offset) % targets.size
            val item = targets[idx]
            val confirmed = accountKey(item.platform, item.accountIdentity) !in unconfirmedKeys
            if (!isBlocked(item) && !item.isFallback && confirmed) return idx to item
        }
        // 2e passe : cibles principales non confirmées (pour examen)
        for (offset in targets.indices) {
            val idx = (startIndex + offset) % targets.size
            val item = targets[idx]
            if (!isBlocked(item) && !item.isFallback) return idx to item
        }
        // 3e passe : bascule automatique vers l'action de secours (ex. J'aime si Abo bloqué)
        for (offset in targets.indices) {
            val idx = (startIndex + offset) % targets.size
            val item = targets[idx]
            if (!isBlocked(item) && item.isFallback) return idx to item
        }
        return null
    }

    private fun launchOrderUrlDirectly(
        context: Context,
        url: String,
        platform: PrSocialApiClient.ApiPlatform
    ): Boolean {
        val uri = runCatching { Uri.parse(url) }.getOrNull() ?: return false
        val candidatePackages = when (platform) {
            PrSocialApiClient.ApiPlatform.INSTAGRAM -> listOf("com.instagram.android", "com.instagram.lite")
            PrSocialApiClient.ApiPlatform.TIKTOK -> listOf(
                "com.zhiliaoapp.musically",
                "com.ss.android.ugc.trill",
                "com.ss.android.ugc.aweme"
            )
            PrSocialApiClient.ApiPlatform.TWITTER -> listOf(
                "com.twitter.android",
                "com.twitter.android.lite"
            )
            PrSocialApiClient.ApiPlatform.OTHER -> emptyList()
        }

        val pm = context.packageManager
        for (pkg in candidatePackages) {
            val installed = isPackageInstalled(pm, pkg)
            if (!installed) continue
            val directIntent = Intent(Intent.ACTION_VIEW, uri).apply {
                setPackage(pkg)
                addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TOP)
            }
            val started = runCatching {
                context.startActivity(directIntent)
                true
            }.getOrDefault(false)
            if (started) return true
        }

        val fallbackIntent = Intent(Intent.ACTION_VIEW, uri).apply {
            addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        }
        return runCatching {
            context.startActivity(fallbackIntent)
            true
        }.getOrDefault(false)
    }

    private fun isPackageInstalled(pm: PackageManager, pkg: String): Boolean {
        return runCatching {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                pm.getPackageInfo(pkg, PackageManager.PackageInfoFlags.of(0L))
            } else {
                @Suppress("DEPRECATION")
                pm.getPackageInfo(pkg, 0)
            }
            true
        }.getOrDefault(false)
    }

    private suspend fun executeSocialOrderInForeground(
        bridge: PrSocialServiceBridge,
        settingsRepository: SettingsRepository,
        order: PrSocialApiClient.PrOrder
    ): SocialExecutionOutcome {
        val recentHistory = ArrayDeque<String>(6)
        var followTapAttempts = 0
        var likeTapAttempts = 0
        var loadingWaits = 0
        var hasCompletedInitialObservation = false

        for (step in 0 until 9) {
            if (!bridge.isLoopActive()) return SocialExecutionOutcome.Cancelled

            val (screenW, screenH) = bridge.readScreenDimensions()
            val roots = bridge.collectAccessibleWindowRoots()
            val fgPkg = bridge.resolveForegroundPackage(roots)
            if (!bridge.isSocialAppPackage(fgPkg)) {
                roots.forEach {
                    @Suppress("DEPRECATION")
                    runCatching { it?.recycle() }
                }
                if (step == 0) {
                    delay(500L)
                    continue
                }
                return SocialExecutionOutcome.Ignorable("left_social_app")
            }

            val observation = try {
                ScreenBrainAnalyzer.collectObservation(
                    roots = roots,
                    foregroundPackage = fgPkg,
                    ownPackageName = bridge.applicationContext.packageName,
                    screenWidth = screenW,
                    screenHeight = screenH,
                    bitmap = null
                )
            } finally {
                roots.forEach {
                    @Suppress("DEPRECATION")
                    runCatching { it?.recycle() }
                }
            }

            val normList = observation.visibleTexts.map { bridge.normalizeForMatch(it) }
            val normAll = bridge.normalizeForMatch(observation.visibleTexts.joinToString(" | "))

            if (normAll.contains("reessayez plus tard") ||
                normAll.contains("action bloquee") ||
                normAll.contains("vous suivez trop vite") ||
                normAll.contains("allez trop vite") ||
                normAll.contains("aimez trop vite") ||
                normAll.contains("temporairement bloque")
            ) {
                return SocialExecutionOutcome.PlatformRateLimited(HumanBehaviorHelper.rateLimitCooldownMs())
            }

            val suggestionsBoundaryY = observation.interactiveNodes
                .filter { node ->
                    val n = bridge.normalizeForMatch(node.label)
                    node.centerY > (screenH * 0.25f) &&
                        (n.startsWith("suggestions pour vous") ||
                            n.startsWith("suggested for you") ||
                            n.startsWith("decouvrir des personnes") ||
                            n.startsWith("discover people"))
                }
                .minOfOrNull { it.centerY }

            val headerFollowedNode = observation.interactiveNodes.firstOrNull { node ->
                val n = bridge.normalizeForMatch(node.label)
                node.centerY in (screenH * 0.10f).toInt()..(screenH * 0.68f).toInt() &&
                    (suggestionsBoundaryY == null || node.centerY < suggestionsBoundaryY) &&
                    !bridge.isStatsFollowingLabel(node, observation.interactiveNodes, screenH) &&
                    bridge.hasAlreadyFollowedText(listOf(n))
            }

            val headerFollowNode = observation.interactiveNodes.firstOrNull { node ->
                val n = bridge.normalizeForMatch(node.label)
                node.centerY in (screenH * 0.10f).toInt()..(screenH * 0.68f).toInt() &&
                    (suggestionsBoundaryY == null || node.centerY < suggestionsBoundaryY) &&
                    (headerFollowedNode == null || node.centerY <= headerFollowedNode.centerY + 25) &&
                    bridge.isFollowButtonLabel(n)
            }

            val listBeforeSuggestions = run {
                val sugIdx = normList.indexOfFirst { line ->
                    line.startsWith("suggestions pour vous") ||
                        line.startsWith("suggested for you") ||
                        line.startsWith("decouvrir des personnes") ||
                        line.startsWith("discover people")
                }
                if (sugIdx >= 0) normList.take(sugIdx) else normList
            }

            val followWordPresent = headerFollowNode != null ||
                (headerFollowedNode == null && bridge.hasFollowActionText(listBeforeSuggestions))
            val alreadyFollowedWordPresent = headerFollowedNode != null ||
                (headerFollowNode == null && bridge.hasAlreadyFollowedTextExcludingStats(listBeforeSuggestions))

            if (bridge.hasSocialBrokenPageText(normAll, followWordPresent, alreadyFollowedWordPresent)) {
                return SocialExecutionOutcome.Ignorable("broken_social_page")
            }

            if (order.taskKind == PrSocialApiClient.ApiTaskKind.FOLLOW) {
                if (alreadyFollowedWordPresent && !followWordPresent) {
                    humanizeSocialExitDwell(bridge, isLike = false)
                    return SocialExecutionOutcome.Completed
                }
            } else if (order.taskKind == PrSocialApiClient.ApiTaskKind.LIKE) {
                if (bridge.hasAlreadyLikedText(normList) || likeTapAttempts >= 1) {
                    humanizeSocialExitDwell(bridge, isLike = true)
                    return SocialExecutionOutcome.Completed
                }
            }

            if (!hasCompletedInitialObservation && bridge.isLoopActive()) {
                hasCompletedInitialObservation = true
                val isLike = order.taskKind == PrSocialApiClient.ApiTaskKind.LIKE
                AutoClickLoopCoordinator.updateRunningState(
                    running = true,
                    message = if (isLike) "Visionnage naturel..." else "Lecture du profil..."
                )
                val obsDelay = if (isLike) {
                    HumanBehaviorHelper.preLikeWatchDelayMs()
                } else {
                    HumanBehaviorHelper.preFollowObservationDelayMs()
                }
                delay(obsDelay)
                if (!bridge.isLoopActive()) return SocialExecutionOutcome.Cancelled
            }

            val dismissPopup = observation.interactiveNodes.firstOrNull { node ->
                val n = bridge.normalizeForMatch(node.label)
                n == "plus tard" || n == "pas maintenant" || n == "not now" ||
                    n == "non merci" || n == "no thanks" || n == "ignorer"
            }

            val profileRendered = normAll.contains("followers") ||
                normAll.contains("publications") ||
                normAll.contains("suivi e s") ||
                normAll.contains("envoyer un message")
            if (loadingWaits < 2 &&
                !profileRendered &&
                !followWordPresent &&
                !alreadyFollowedWordPresent &&
                dismissPopup == null &&
                order.taskKind != PrSocialApiClient.ApiTaskKind.LIKE
            ) {
                loadingWaits += 1
                delay(550L)
                continue
            }

            var decision: ScreenBrainAnalyzer.RobotDecision? = when {
                dismissPopup != null -> ScreenBrainAnalyzer.RobotDecision(
                    situation = "Fermeture popup",
                    action = ScreenBrainAnalyzer.RobotDecisionAction.TAP,
                    targetElementId = dismissPopup.id,
                    xPermille = null,
                    yPermille = null,
                    waitSeconds = 1
                )
                order.taskKind == PrSocialApiClient.ApiTaskKind.FOLLOW &&
                    followTapAttempts == 0 &&
                    headerFollowNode != null -> ScreenBrainAnalyzer.RobotDecision(
                    situation = "Clic sur Suivre",
                    action = ScreenBrainAnalyzer.RobotDecisionAction.TAP,
                    targetElementId = headerFollowNode.id,
                    xPermille = null,
                    yPermille = null,
                    waitSeconds = 2
                )
                order.taskKind == PrSocialApiClient.ApiTaskKind.FOLLOW &&
                    order.platform == PrSocialApiClient.ApiPlatform.INSTAGRAM &&
                    followTapAttempts < 2 -> {
                    bridge.detectInstagramBlueFollowDecision(screenH, suggestionsBoundaryY)
                }
                else -> null
            }

            if (decision == null) {
                val bmp = bridge.captureScaledObservationBitmap()
                val aiObs = observation.copy(screenshotBitmap = bmp)
                val workflowCtx = if (order.taskKind == PrSocialApiClient.ApiTaskKind.LIKE) {
                    "Mode API directe sans capture : tu es dans l'app sociale (${fgPkg}). Clique sur le '+' de l'avatar si présent puis sur le cœur blanc J'aime. Dès que le cœur est rouge/aimé, choisis CLOSE_SOCIAL_RETURN_BROWSER (jamais SCREENSHOT)."
                } else {
                    "Mode API directe sans capture : tu es dans l'app sociale (${fgPkg}), $followTapAttempts clic(s) déjà tenté(s). Trouve et clique le bouton BLEU 'Suivre' ou ROUGE 'S'abonner' (jamais 'Envoyer un message'). Si déjà Suivi(e)/Abonné, choisis CLOSE_SOCIAL_RETURN_BROWSER."
                }
                val aiRes = try {
                    ScreenBrainAnalyzer.analyzeNextStep(
                        context = bridge.applicationContext,
                        observation = aiObs,
                        recentHistory = recentHistory.toList(),
                        allowScreenshots = false,
                        subscriptionOnlyMode = (order.taskKind == PrSocialApiClient.ApiTaskKind.FOLLOW),
                        workflowContext = workflowCtx,
                        taskRequiresScreenshot = false
                    )
                } finally {
                    if (bmp != null && !bmp.isRecycled) bmp.recycle()
                }
                if (aiRes.isFailure) {
                    delay(800L)
                    continue
                }
                decision = aiRes.getOrThrow()
            }

            when (decision.action) {
                ScreenBrainAnalyzer.RobotDecisionAction.CLOSE_SOCIAL_RETURN_BROWSER -> {
                    return if (order.taskKind == PrSocialApiClient.ApiTaskKind.LIKE) {
                        if (likeTapAttempts > 0 || bridge.hasAlreadyLikedText(normList)) {
                            humanizeSocialExitDwell(bridge, isLike = true)
                            SocialExecutionOutcome.Completed
                        } else {
                            SocialExecutionOutcome.Ignorable("could_not_like")
                        }
                    } else {
                        if (alreadyFollowedWordPresent || followTapAttempts > 0) {
                            humanizeSocialExitDwell(bridge, isLike = false)
                            SocialExecutionOutcome.Completed
                        } else {
                            SocialExecutionOutcome.Ignorable("could_not_follow")
                        }
                    }
                }
                ScreenBrainAnalyzer.RobotDecisionAction.WAIT -> {
                    delay((decision.waitSeconds.coerceIn(1, 3)) * 1000L)
                }
                ScreenBrainAnalyzer.RobotDecisionAction.TAP -> {
                    val node = decision.targetElementId?.let { id ->
                        observation.interactiveNodes.firstOrNull { it.id == id }
                    }
                    val targetPair: Pair<Float, Float>? = when {
                        node != null -> node.centerX.toFloat() to node.centerY.toFloat()
                        decision.xPermille != null && decision.yPermille != null -> {
                            val tx = ((decision.xPermille / 1000f) * screenW).coerceIn(20f, (screenW - 20).toFloat())
                            val ty = ((decision.yPermille / 1000f) * screenH).coerceIn(20f, (screenH - 20).toFloat())
                            tx to ty
                        }
                        else -> null
                    }
                    if (targetPair != null) {
                        bridge.setOverlayHiddenForAction(true)
                        delay(35L)
                        var ok = try {
                            bridge.dispatchTap(targetPair.first, targetPair.second)
                        } finally {
                            bridge.setOverlayHiddenForAction(false)
                        }
                        if (!ok) {
                            ok = bridge.performAccessibilityClickNear(
                                targetPair.first.toInt(),
                                targetPair.second.toInt(),
                                bridge.normalizeForMatch(node?.label.orEmpty())
                            )
                        }
                        if (ok) {
                            settingsRepository.incrementDailyClickCount()
                            val sitNorm = bridge.normalizeForMatch(decision.situation)
                            if (order.taskKind == PrSocialApiClient.ApiTaskKind.FOLLOW && dismissPopup == null) {
                                followTapAttempts += 1
                            } else if (order.taskKind == PrSocialApiClient.ApiTaskKind.LIKE &&
                                !sitNorm.contains("plus") &&
                                !sitNorm.contains("avatar") &&
                                dismissPopup == null
                            ) {
                                likeTapAttempts += 1
                            }
                        }
                    }
                    delay(900L)
                }
                ScreenBrainAnalyzer.RobotDecisionAction.BACK -> {
                    bridge.performGlobalActionBack()
                    delay(600L)
                }
                else -> delay(500L)
            }

            if (recentHistory.size >= 6) recentHistory.removeFirst()
            recentHistory.addLast("${decision.action.name}: ${decision.situation}")
        }

        return SocialExecutionOutcome.Ignorable("max_steps_reached")
    }

    private suspend fun humanizeSocialExitDwell(
        bridge: PrSocialServiceBridge,
        isLike: Boolean
    ) {
        if (!bridge.isLoopActive()) return
        AutoClickLoopCoordinator.updateRunningState(
            running = true,
            message = "Consultation naturelle..."
        )
        delay(HumanBehaviorHelper.postActionDwellDelayMs(isLikeTask = isLike))
        if (!bridge.isLoopActive()) return
        if (!isLike && HumanBehaviorHelper.shouldBrowseFeedAfterAction()) {
            bridge.performNaturalFeedGlance()
            delay(HumanBehaviorHelper.postBrowsePauseDelayMs())
        }
    }

    private suspend fun exitSocialAppCleanly(bridge: PrSocialServiceBridge) {
        delay(350L)
        repeat(2) {
            if (!bridge.isLoopActive()) return
            val fg = bridge.currentForegroundPackageQuick()
            if (!bridge.isSocialAppPackage(fg)) return
            bridge.performGlobalActionBack()
            delay(450L)
        }
        val stillSocial = bridge.isSocialAppPackage(bridge.currentForegroundPackageQuick())
        if (stillSocial && bridge.isLoopActive()) {
            bridge.performGlobalActionHome()
            delay(450L)
        }
    }
}
