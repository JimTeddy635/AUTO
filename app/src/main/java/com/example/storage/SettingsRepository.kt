package com.example.storage

import android.content.Context
import androidx.datastore.core.DataStore
import androidx.datastore.preferences.core.Preferences
import androidx.datastore.preferences.core.booleanPreferencesKey
import androidx.datastore.preferences.core.edit
import androidx.datastore.preferences.core.floatPreferencesKey
import androidx.datastore.preferences.core.intPreferencesKey
import androidx.datastore.preferences.core.longPreferencesKey
import androidx.datastore.preferences.core.stringPreferencesKey
import androidx.datastore.preferences.preferencesDataStore
import com.example.BuildConfig
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.map
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

private val Context.settingsDataStore: DataStore<Preferences> by preferencesDataStore(
    name = "autoclick_video_settings"
)

data class TargetPoint(
    val x: Int = -1,
    val y: Int = -1
)

data class TargetIntervalConfig(
    val delaySeconds: Int = 0,
    val openRecents: Boolean = false
)

enum class ScrollDirection {
    UP,
    LEFT,
    RIGHT
}

enum class RobotMode {
    SMART_AUTO,
    VIDEO_LOOP
}

enum class PrTaskFilterMode(val label: String) {
    ALL("Toutes"),
    FOLLOW_ONLY("Abonnements"),
    LIKE_ONLY("J'aime");

    fun next(): PrTaskFilterMode = when (this) {
        ALL -> FOLLOW_ONLY
        FOLLOW_ONLY -> LIKE_ONLY
        LIKE_ONLY -> ALL
    }
}

enum class MicroTaskAction(val shortLabel: String) {
    TAP("Clic cible"),
    SCREENSHOT("Capture"),
    SWIPE_UP("Haut"),
    SWIPE_DOWN("Bas"),
    SWIPE_LEFT("Gauche"),
    SWIPE_RIGHT("Droite"),
    RECENTS("Onglets"),
    BACK("Retour"),
    WAIT_ONLY("Pause");

    fun next(): MicroTaskAction {
        val values = entries
        return values[(ordinal + 1) % values.size]
    }
}

data class MicroTaskStep(
    val action: MicroTaskAction = MicroTaskAction.TAP,
    val delaySeconds: Int = 2
)

data class RecognitionSettings(
    val confidenceThreshold: Float = 0.75f,
    val multiScaleEnabled: Boolean = true,
    val brightnessToleranceEnabled: Boolean = true,
    val captureDelaySeconds: Int = 0,
    val robotMode: RobotMode = RobotMode.SMART_AUTO,
    val targetCount: Int = 2,
    val targetPositions: List<TargetPoint> = List(MAX_TARGETS) { TargetPoint() },
    val forwardIntervals: List<TargetIntervalConfig> = defaultForwardIntervals(),
    val returnInterval: TargetIntervalConfig = TargetIntervalConfig(delaySeconds = 8, openRecents = false),
    val orangeTriggerEnabled: Boolean = true,
    val fullSpotsTriggerEnabled: Boolean = true,
    val panelClosedByUser: Boolean = false,
    val target1BatchCount: Int = 100,
    val swipeEnabled: Boolean = true,
    val swipeDirection: ScrollDirection = ScrollDirection.UP,
    val swipeDistancePercent: Int = 55,
    val microTaskStepCount: Int = 7,
    val microTaskSteps: List<MicroTaskStep> = defaultMicroTaskSteps(),
    val microTaskLoopForever: Boolean = true,
    val microTaskCycleDelaySeconds: Int = 5,
    val smartAutoCadenceSeconds: Int = 0,
    val smartAutoAllowScreenshots: Boolean = true,
    val smartAutoSubscriptionOnly: Boolean = false,
    val prSocialTaskFilterMode: PrTaskFilterMode = PrTaskFilterMode.ALL,
    val prSocialApiEnabled: Boolean = false,
    val prSocialApiToken: String = "",
    val prSocialInstagramAccount: String = "",
    val prSocialTikTokAccount: String = "",
    val prSocialXAccount: String = "",
    val prSocialDailyCap: Int = 100,
    val prSocialDailyCount: Int = 0,
    val prSocialDailyDate: String = "",
    val dailyClickLimit: Int = 7500,
    val dailyClickCount: Int = 0,
    val dailyClickDate: String = "",
    val tapToSwipeDelayMs: Long = 800L,
    val swipeToTapDelayMs: Long = 1200L
) {
    val twoTargetsEnabled: Boolean
        get() = targetCount >= 2

    val targetX: Int
        get() = targetPositions.getOrNull(0)?.x ?: -1

    val targetY: Int
        get() = targetPositions.getOrNull(0)?.y ?: -1

    val target2X: Int
        get() = targetPositions.getOrNull(1)?.x ?: -1

    val target2Y: Int
        get() = targetPositions.getOrNull(1)?.y ?: -1

    val target2WaitSeconds: Int
        get() = returnInterval.delaySeconds

    companion object {
        const val MAX_TARGETS = 8

        fun defaultForwardIntervals(): List<TargetIntervalConfig> = List(MAX_TARGETS - 1) { index ->
            TargetIntervalConfig(
                delaySeconds = if (index == 0) 0 else 2,
                openRecents = false
            )
        }

        fun defaultMicroTaskSteps(): List<MicroTaskStep> = listOf(
            MicroTaskStep(MicroTaskAction.TAP, 2),
            MicroTaskStep(MicroTaskAction.SWIPE_UP, 2),
            MicroTaskStep(MicroTaskAction.SCREENSHOT, 2),
            MicroTaskStep(MicroTaskAction.RECENTS, 2),
            MicroTaskStep(MicroTaskAction.TAP, 2),
            MicroTaskStep(MicroTaskAction.TAP, 2),
            MicroTaskStep(MicroTaskAction.TAP, 3),
            MicroTaskStep(MicroTaskAction.TAP, 2)
        )
    }
}

/**
 * Persiste les paramètres de cibles (1 à 6 cibles), les intervalles personnalisés
 * (temps d'attente et ouverture des onglets récents) et la cadence journalière via DataStore.
 */
class SettingsRepository(private val context: Context) {

    private object Keys {
        val CONFIDENCE_THRESHOLD = floatPreferencesKey("confidence_threshold")
        val MULTI_SCALE_ENABLED = booleanPreferencesKey("multi_scale_enabled")
        val BRIGHTNESS_TOLERANCE_ENABLED = booleanPreferencesKey("brightness_tolerance_enabled")
        val CAPTURE_DELAY_SECONDS = intPreferencesKey("capture_delay_seconds")

        val TARGET_COUNT = intPreferencesKey("target_count")
        val TWO_TARGETS_ENABLED = booleanPreferencesKey("two_targets_enabled")
        val ORANGE_TRIGGER_ENABLED = booleanPreferencesKey("orange_trigger_enabled")
        val FULL_SPOTS_TRIGGER_ENABLED = booleanPreferencesKey("full_spots_trigger_enabled")
        val PANEL_CLOSED_BY_USER = booleanPreferencesKey("panel_closed_by_user")
        val TARGET1_BATCH_COUNT = intPreferencesKey("target1_batch_count")
        val TARGET2_WAIT_SECONDS = intPreferencesKey("target2_wait_seconds")

        val TARGET_X = intPreferencesKey("target_x")
        val TARGET_Y = intPreferencesKey("target_y")
        val TARGET2_X = intPreferencesKey("target2_x")
        val TARGET2_Y = intPreferencesKey("target2_y")

        fun targetXKey(index: Int): Preferences.Key<Int> = when (index) {
            0 -> TARGET_X
            1 -> TARGET2_X
            else -> intPreferencesKey("target${index + 1}_x")
        }

        fun targetYKey(index: Int): Preferences.Key<Int> = when (index) {
            0 -> TARGET_Y
            1 -> TARGET2_Y
            else -> intPreferencesKey("target${index + 1}_y")
        }

        fun intervalDelayKey(index: Int): Preferences.Key<Int> =
            intPreferencesKey("interval_${index + 1}_delay_sec")

        fun intervalRecentsKey(index: Int): Preferences.Key<Boolean> =
            booleanPreferencesKey("interval_${index + 1}_recents")

        val RETURN_DELAY_SECONDS = intPreferencesKey("return_interval_delay_sec")
        val RETURN_RECENTS = booleanPreferencesKey("return_interval_recents")

        val ROBOT_MODE = stringPreferencesKey("robot_mode")
        val SWIPE_ENABLED = booleanPreferencesKey("swipe_enabled")
        val SWIPE_DIRECTION = stringPreferencesKey("swipe_direction")
        val SWIPE_DISTANCE_PERCENT = intPreferencesKey("swipe_distance_percent")

        val MICRO_STEP_COUNT = intPreferencesKey("micro_step_count")
        val MICRO_LOOP_FOREVER = booleanPreferencesKey("micro_loop_forever")
        val MICRO_CYCLE_DELAY_SECONDS = intPreferencesKey("micro_cycle_delay_sec")

        val SMART_AUTO_CADENCE_SECONDS = intPreferencesKey("smart_auto_cadence_sec")
        val SMART_AUTO_ALLOW_SCREENSHOTS = booleanPreferencesKey("smart_auto_allow_screenshots")
        val SMART_AUTO_SUBSCRIPTION_ONLY = booleanPreferencesKey("smart_auto_sub_only_v3")
        val PR_SOCIAL_TASK_FILTER_MODE = stringPreferencesKey("pr_social_task_filter_mode")
        val PR_SOCIAL_API_ENABLED = booleanPreferencesKey("pr_social_api_enabled")
        val PR_SOCIAL_API_TOKEN = stringPreferencesKey("pr_social_api_token")
        val PR_SOCIAL_INSTAGRAM_ACCOUNT = stringPreferencesKey("pr_social_instagram_account")
        val PR_SOCIAL_TIKTOK_ACCOUNT = stringPreferencesKey("pr_social_tiktok_account")
        val PR_SOCIAL_X_ACCOUNT = stringPreferencesKey("pr_social_x_account")
        val PR_SOCIAL_DAILY_CAP = intPreferencesKey("pr_social_daily_cap")
        val PR_SOCIAL_DAILY_COUNT = intPreferencesKey("pr_social_daily_count")
        val PR_SOCIAL_DAILY_DATE = stringPreferencesKey("pr_social_daily_date")

        fun microStepActionKey(index: Int): Preferences.Key<String> =
            stringPreferencesKey("micro_step_${index + 1}_action")

        fun microStepDelayKey(index: Int): Preferences.Key<Int> =
            intPreferencesKey("micro_step_${index + 1}_delay_sec")

        val DAILY_CLICK_LIMIT = intPreferencesKey("daily_click_limit")
        val DAILY_CLICK_COUNT = intPreferencesKey("daily_click_count")
        val DAILY_CLICK_DATE = stringPreferencesKey("daily_click_date")
        val TAP_TO_SWIPE_DELAY_MS = longPreferencesKey("tap_to_swipe_delay_ms")
        val SWIPE_TO_TAP_DELAY_MS = longPreferencesKey("swipe_to_tap_delay_ms")
    }

    val settings: Flow<RecognitionSettings> = context.settingsDataStore.data.map { prefs ->
        val today = todayDateKey()
        val storedDate = prefs[Keys.DAILY_CLICK_DATE] ?: today
        val storedCount = if (storedDate == today) (prefs[Keys.DAILY_CLICK_COUNT] ?: 0) else 0
        val storedPrDate = prefs[Keys.PR_SOCIAL_DAILY_DATE] ?: today
        val storedPrCount = if (storedPrDate == today) (prefs[Keys.PR_SOCIAL_DAILY_COUNT] ?: 0) else 0

        val legacyTwoTargets = prefs[Keys.TWO_TARGETS_ENABLED] ?: true
        val resolvedTargetCount = (prefs[Keys.TARGET_COUNT] ?: if (legacyTwoTargets) 2 else 1)
            .coerceIn(1, RecognitionSettings.MAX_TARGETS)

        val positions = List(RecognitionSettings.MAX_TARGETS) { idx ->
            TargetPoint(
                x = prefs[Keys.targetXKey(idx)] ?: -1,
                y = prefs[Keys.targetYKey(idx)] ?: -1
            )
        }

        val forwards = List(RecognitionSettings.MAX_TARGETS - 1) { idx ->
            val defaultDelay = if (idx == 0) 0 else 2
            TargetIntervalConfig(
                delaySeconds = (prefs[Keys.intervalDelayKey(idx)] ?: defaultDelay).coerceIn(0, 600),
                openRecents = prefs[Keys.intervalRecentsKey(idx)] ?: false
            )
        }

        val legacyReturnWait = (prefs[Keys.TARGET2_WAIT_SECONDS] ?: 8).coerceIn(0, 600)
        val returnInterval = TargetIntervalConfig(
            delaySeconds = (prefs[Keys.RETURN_DELAY_SECONDS] ?: legacyReturnWait).coerceIn(0, 600),
            openRecents = prefs[Keys.RETURN_RECENTS] ?: false
        )

        val defaultSteps = RecognitionSettings.defaultMicroTaskSteps()
        val microSteps = List(RecognitionSettings.MAX_TARGETS) { idx ->
            val fallback = defaultSteps.getOrElse(idx) { MicroTaskStep() }
            val action = runCatching {
                MicroTaskAction.valueOf(prefs[Keys.microStepActionKey(idx)] ?: fallback.action.name)
            }.getOrDefault(fallback.action)
            val delaySec = (prefs[Keys.microStepDelayKey(idx)] ?: fallback.delaySeconds).coerceIn(0, 600)
            MicroTaskStep(action = action, delaySeconds = delaySec)
        }

            val defaultToken = defaultBuildConfigPrSocialToken()
            val legacySubOnly = prefs[Keys.SMART_AUTO_SUBSCRIPTION_ONLY] ?: false
            val resolvedTaskFilter = prefs[Keys.PR_SOCIAL_TASK_FILTER_MODE]?.let { raw ->
                runCatching { PrTaskFilterMode.valueOf(raw) }.getOrNull()
            } ?: if (legacySubOnly) PrTaskFilterMode.FOLLOW_ONLY else PrTaskFilterMode.ALL
            RecognitionSettings(
                confidenceThreshold = (prefs[Keys.CONFIDENCE_THRESHOLD] ?: 0.75f).coerceIn(0.50f, 0.95f),
                multiScaleEnabled = prefs[Keys.MULTI_SCALE_ENABLED] ?: true,
                brightnessToleranceEnabled = prefs[Keys.BRIGHTNESS_TOLERANCE_ENABLED] ?: true,
                captureDelaySeconds = prefs[Keys.CAPTURE_DELAY_SECONDS] ?: 0,
                robotMode = runCatching {
                    RobotMode.valueOf(prefs[Keys.ROBOT_MODE] ?: RobotMode.SMART_AUTO.name)
                }.getOrDefault(RobotMode.SMART_AUTO),
                targetCount = resolvedTargetCount,
                targetPositions = positions,
                forwardIntervals = forwards,
                returnInterval = returnInterval,
                orangeTriggerEnabled = prefs[Keys.ORANGE_TRIGGER_ENABLED] ?: true,
                fullSpotsTriggerEnabled = prefs[Keys.FULL_SPOTS_TRIGGER_ENABLED] ?: true,
                panelClosedByUser = prefs[Keys.PANEL_CLOSED_BY_USER] ?: false,
                target1BatchCount = (prefs[Keys.TARGET1_BATCH_COUNT] ?: 100).coerceIn(1, 500),
                swipeEnabled = prefs[Keys.SWIPE_ENABLED] ?: true,
                swipeDirection = runCatching {
                    ScrollDirection.valueOf(prefs[Keys.SWIPE_DIRECTION] ?: ScrollDirection.UP.name)
                }.getOrDefault(ScrollDirection.UP),
                swipeDistancePercent = (prefs[Keys.SWIPE_DISTANCE_PERCENT] ?: 55).coerceIn(25, 80),
                microTaskStepCount = (prefs[Keys.MICRO_STEP_COUNT] ?: 7).coerceIn(1, RecognitionSettings.MAX_TARGETS),
                microTaskSteps = microSteps,
                microTaskLoopForever = prefs[Keys.MICRO_LOOP_FOREVER] ?: true,
                microTaskCycleDelaySeconds = (prefs[Keys.MICRO_CYCLE_DELAY_SECONDS] ?: 5).coerceIn(0, 600),
                smartAutoCadenceSeconds = (prefs[Keys.SMART_AUTO_CADENCE_SECONDS] ?: 0).coerceIn(0, 15),
                smartAutoAllowScreenshots = prefs[Keys.SMART_AUTO_ALLOW_SCREENSHOTS] ?: true,
                smartAutoSubscriptionOnly = (resolvedTaskFilter == PrTaskFilterMode.FOLLOW_ONLY),
                prSocialTaskFilterMode = resolvedTaskFilter,
                prSocialApiEnabled = true,
                prSocialApiToken = (prefs[Keys.PR_SOCIAL_API_TOKEN]?.takeIf { it.isNotBlank() } ?: defaultToken),
            prSocialInstagramAccount = prefs[Keys.PR_SOCIAL_INSTAGRAM_ACCOUNT] ?: "",
            prSocialTikTokAccount = prefs[Keys.PR_SOCIAL_TIKTOK_ACCOUNT] ?: "",
            prSocialXAccount = prefs[Keys.PR_SOCIAL_X_ACCOUNT] ?: "",
            prSocialDailyCap = (prefs[Keys.PR_SOCIAL_DAILY_CAP] ?: 100).coerceIn(0, 2000),
            prSocialDailyCount = storedPrCount.coerceAtLeast(0),
            prSocialDailyDate = storedPrDate,
            dailyClickLimit = (prefs[Keys.DAILY_CLICK_LIMIT] ?: 7500).coerceIn(500, 10000),
            dailyClickCount = storedCount.coerceAtLeast(0),
            dailyClickDate = storedDate,
            tapToSwipeDelayMs = (prefs[Keys.TAP_TO_SWIPE_DELAY_MS] ?: 800L).coerceIn(250L, 5000L),
            swipeToTapDelayMs = (prefs[Keys.SWIPE_TO_TAP_DELAY_MS] ?: 1200L).coerceIn(350L, 8000L)
        )
    }

    suspend fun updateTargetCount(count: Int) {
        val clamped = count.coerceIn(1, RecognitionSettings.MAX_TARGETS)
        context.settingsDataStore.edit { prefs ->
            prefs[Keys.TARGET_COUNT] = clamped
            prefs[Keys.TWO_TARGETS_ENABLED] = clamped >= 2
        }
    }

    suspend fun updateTargetPosition(index: Int, x: Int, y: Int) {
        if (index !in 0 until RecognitionSettings.MAX_TARGETS) return
        context.settingsDataStore.edit { prefs ->
            prefs[Keys.targetXKey(index)] = x.coerceAtLeast(1)
            prefs[Keys.targetYKey(index)] = y.coerceAtLeast(1)
        }
    }

    suspend fun updateForwardIntervalDelay(index: Int, seconds: Int) {
        if (index !in 0 until (RecognitionSettings.MAX_TARGETS - 1)) return
        context.settingsDataStore.edit { prefs ->
            prefs[Keys.intervalDelayKey(index)] = seconds.coerceIn(0, 600)
        }
    }

    suspend fun updateForwardIntervalRecents(index: Int, enabled: Boolean) {
        if (index !in 0 until (RecognitionSettings.MAX_TARGETS - 1)) return
        context.settingsDataStore.edit { prefs ->
            prefs[Keys.intervalRecentsKey(index)] = enabled
        }
    }

    suspend fun updateReturnIntervalDelay(seconds: Int) {
        val clamped = seconds.coerceIn(0, 600)
        context.settingsDataStore.edit { prefs ->
            prefs[Keys.RETURN_DELAY_SECONDS] = clamped
            prefs[Keys.TARGET2_WAIT_SECONDS] = clamped
        }
    }

    suspend fun updateReturnIntervalRecents(enabled: Boolean) {
        context.settingsDataStore.edit { prefs ->
            prefs[Keys.RETURN_RECENTS] = enabled
        }
    }

    suspend fun updateOrangeTriggerEnabled(enabled: Boolean) {
        context.settingsDataStore.edit { prefs ->
            prefs[Keys.ORANGE_TRIGGER_ENABLED] = enabled
        }
    }

    suspend fun updateFullSpotsTriggerEnabled(enabled: Boolean) {
        context.settingsDataStore.edit { prefs ->
            prefs[Keys.FULL_SPOTS_TRIGGER_ENABLED] = enabled
        }
    }

    suspend fun updatePanelClosedByUser(closed: Boolean) {
        context.settingsDataStore.edit { prefs ->
            prefs[Keys.PANEL_CLOSED_BY_USER] = closed
        }
    }

    suspend fun updateTarget1BatchCount(count: Int) {
        context.settingsDataStore.edit { prefs ->
            prefs[Keys.TARGET1_BATCH_COUNT] = count.coerceIn(1, 500)
        }
    }

    suspend fun updateSwipeEnabled(enabled: Boolean) {
        context.settingsDataStore.edit { prefs ->
            prefs[Keys.SWIPE_ENABLED] = enabled
        }
    }

    suspend fun updateSwipeDirection(direction: ScrollDirection) {
        context.settingsDataStore.edit { prefs ->
            prefs[Keys.SWIPE_DIRECTION] = direction.name
        }
    }

    suspend fun updateSwipeDistancePercent(percent: Int) {
        context.settingsDataStore.edit { prefs ->
            prefs[Keys.SWIPE_DISTANCE_PERCENT] = percent.coerceIn(25, 80)
        }
    }

    suspend fun updateRobotMode(mode: RobotMode) {
        context.settingsDataStore.edit { prefs ->
            prefs[Keys.ROBOT_MODE] = mode.name
        }
    }

    suspend fun updateMicroTaskStepCount(count: Int) {
        context.settingsDataStore.edit { prefs ->
            prefs[Keys.MICRO_STEP_COUNT] = count.coerceIn(1, RecognitionSettings.MAX_TARGETS)
        }
    }

    suspend fun updateMicroTaskStepAction(index: Int, action: MicroTaskAction) {
        if (index !in 0 until RecognitionSettings.MAX_TARGETS) return
        context.settingsDataStore.edit { prefs ->
            prefs[Keys.microStepActionKey(index)] = action.name
        }
    }

    suspend fun updateMicroTaskStepDelay(index: Int, seconds: Int) {
        if (index !in 0 until RecognitionSettings.MAX_TARGETS) return
        context.settingsDataStore.edit { prefs ->
            prefs[Keys.microStepDelayKey(index)] = seconds.coerceIn(0, 600)
        }
    }

    suspend fun updateMicroTaskLoopForever(loopForever: Boolean) {
        context.settingsDataStore.edit { prefs ->
            prefs[Keys.MICRO_LOOP_FOREVER] = loopForever
        }
    }

    suspend fun updateMicroTaskCycleDelay(seconds: Int) {
        context.settingsDataStore.edit { prefs ->
            prefs[Keys.MICRO_CYCLE_DELAY_SECONDS] = seconds.coerceIn(0, 600)
        }
    }

    suspend fun updateSmartAutoCadenceSeconds(seconds: Int) {
        context.settingsDataStore.edit { prefs ->
            prefs[Keys.SMART_AUTO_CADENCE_SECONDS] = seconds.coerceIn(0, 15)
        }
    }

    suspend fun updateSmartAutoAllowScreenshots(allow: Boolean) {
        context.settingsDataStore.edit { prefs ->
            prefs[Keys.SMART_AUTO_ALLOW_SCREENSHOTS] = allow
        }
    }

    suspend fun updateSmartAutoSubscriptionOnly(subscriptionOnly: Boolean) {
        context.settingsDataStore.edit { prefs ->
            prefs[Keys.SMART_AUTO_SUBSCRIPTION_ONLY] = subscriptionOnly
            prefs[Keys.PR_SOCIAL_TASK_FILTER_MODE] = if (subscriptionOnly) {
                PrTaskFilterMode.FOLLOW_ONLY.name
            } else {
                PrTaskFilterMode.ALL.name
            }
        }
    }

    suspend fun updatePrSocialTaskFilterMode(mode: PrTaskFilterMode) {
        context.settingsDataStore.edit { prefs ->
            prefs[Keys.PR_SOCIAL_TASK_FILTER_MODE] = mode.name
            prefs[Keys.SMART_AUTO_SUBSCRIPTION_ONLY] = (mode == PrTaskFilterMode.FOLLOW_ONLY)
        }
    }

    suspend fun updatePrSocialApiEnabled(enabled: Boolean) {
        context.settingsDataStore.edit { prefs ->
            prefs[Keys.PR_SOCIAL_API_ENABLED] = enabled
        }
    }

    suspend fun updatePrSocialApiToken(token: String) {
        val sanitized = token.trim().trim('"', '\'', ' ')
        context.settingsDataStore.edit { prefs ->
            prefs[Keys.PR_SOCIAL_API_TOKEN] = sanitized
        }
    }

    private fun defaultBuildConfigPrSocialToken(): String {
        val raw = BuildConfig.PR_SOCIAL_API_TOKEN.trim().trim('"', '\'', ' ')
        return if (raw.isNotBlank() && raw != "PR_SOCIAL_API_TOKEN_DEFAULT_VALUE") raw else ""
    }

    suspend fun updatePrSocialInstagramAccount(account: String) {
        context.settingsDataStore.edit { prefs ->
            prefs[Keys.PR_SOCIAL_INSTAGRAM_ACCOUNT] =
                com.example.automation.PrSocialApiClient.normalizeAccountIdentity(account)
        }
    }

    suspend fun updatePrSocialTikTokAccount(account: String) {
        context.settingsDataStore.edit { prefs ->
            prefs[Keys.PR_SOCIAL_TIKTOK_ACCOUNT] =
                com.example.automation.PrSocialApiClient.normalizeAccountIdentity(account)
        }
    }

    suspend fun updatePrSocialXAccount(account: String) {
        context.settingsDataStore.edit { prefs ->
            prefs[Keys.PR_SOCIAL_X_ACCOUNT] =
                com.example.automation.PrSocialApiClient.normalizeAccountIdentity(account)
        }
    }

    suspend fun updateDailyClickLimit(limit: Int) {
        context.settingsDataStore.edit { prefs ->
            prefs[Keys.DAILY_CLICK_LIMIT] = limit.coerceIn(500, 10000)
        }
    }

    suspend fun updatePrSocialDailyCap(cap: Int) {
        context.settingsDataStore.edit { prefs ->
            prefs[Keys.PR_SOCIAL_DAILY_CAP] = cap.coerceIn(0, 2000)
        }
    }

    suspend fun incrementPrSocialDailyCount(): Int {
        val today = todayDateKey()
        var newCount = 1
        context.settingsDataStore.edit { prefs ->
            val storedDate = prefs[Keys.PR_SOCIAL_DAILY_DATE]
            val current = if (storedDate == today) (prefs[Keys.PR_SOCIAL_DAILY_COUNT] ?: 0) else 0
            newCount = current + 1
            prefs[Keys.PR_SOCIAL_DAILY_DATE] = today
            prefs[Keys.PR_SOCIAL_DAILY_COUNT] = newCount
        }
        return newCount
    }

    suspend fun resetPrSocialDailyCount() {
        val today = todayDateKey()
        context.settingsDataStore.edit { prefs ->
            prefs[Keys.PR_SOCIAL_DAILY_DATE] = today
            prefs[Keys.PR_SOCIAL_DAILY_COUNT] = 0
        }
    }

    suspend fun ensureTodayDate() {
        val today = todayDateKey()
        context.settingsDataStore.edit { prefs ->
            val storedDate = prefs[Keys.DAILY_CLICK_DATE]
            if (storedDate != today) {
                prefs[Keys.DAILY_CLICK_DATE] = today
                prefs[Keys.DAILY_CLICK_COUNT] = 0
            }
            val storedPrDate = prefs[Keys.PR_SOCIAL_DAILY_DATE]
            if (storedPrDate != today) {
                prefs[Keys.PR_SOCIAL_DAILY_DATE] = today
                prefs[Keys.PR_SOCIAL_DAILY_COUNT] = 0
            }
        }
    }

    suspend fun incrementDailyClickCount(): Int {
        val today = todayDateKey()
        var newCount = 1
        context.settingsDataStore.edit { prefs ->
            val storedDate = prefs[Keys.DAILY_CLICK_DATE]
            val current = if (storedDate == today) (prefs[Keys.DAILY_CLICK_COUNT] ?: 0) else 0
            newCount = current + 1
            prefs[Keys.DAILY_CLICK_DATE] = today
            prefs[Keys.DAILY_CLICK_COUNT] = newCount
        }
        return newCount
    }

    suspend fun resetDailyClickCount() {
        val today = todayDateKey()
        context.settingsDataStore.edit { prefs ->
            prefs[Keys.DAILY_CLICK_DATE] = today
            prefs[Keys.DAILY_CLICK_COUNT] = 0
        }
    }

    private fun todayDateKey(): String =
        SimpleDateFormat("yyyy-MM-dd", Locale.US).format(Date())
}
