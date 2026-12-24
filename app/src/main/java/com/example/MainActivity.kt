package com.example

import android.content.Intent
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.provider.Settings
import androidx.activity.ComponentActivity
import androidx.activity.SystemBarStyle
import androidx.activity.compose.BackHandler
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.Image
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.AccessibilityNew
import androidx.compose.material.icons.rounded.Api
import androidx.compose.material.icons.rounded.CheckCircle
import androidx.compose.material.icons.rounded.LockOpen
import androidx.compose.material.icons.rounded.SystemUpdate
import androidx.compose.material.icons.rounded.Visibility
import androidx.compose.material.icons.rounded.VisibilityOff
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Surface
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.text.input.VisualTransformation
import androidx.compose.ui.unit.dp
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.lifecycle.lifecycleScope
import com.example.automation.AppUpdateChecker
import com.example.automation.AutoClickLoopCoordinator
import com.example.automation.PrSocialApiClient
import com.example.automation.configureAppCheck
import com.example.storage.PrTaskFilterMode
import com.example.storage.RecognitionSettings
import com.example.storage.SettingsRepository
import com.example.ui.components.MandatoryUpdateScreen
import com.example.ui.theme.AutoClickVideoTheme
import kotlinx.coroutines.launch

/**
 * Lanceur + Écran de configuration API PR.social :
 * - Lorsque l'accessibilité est connectée sans demande de configuration API, affiche directement le panneau flottant et se ferme.
 * - Lorsque EXTRA_CONFIGURE_PR_API est actif, ouvre l'écran de saisie du jeton API PR.social (prsa_...) et test de connexion.
 */
class MainActivity : ComponentActivity() {

    private var contentRendered = false
    private val configurePrApiState = mutableStateOf(false)

    override fun onCreate(savedInstanceState: Bundle?) {
        enableEdgeToEdge(
            statusBarStyle = SystemBarStyle.light(
                android.graphics.Color.TRANSPARENT,
                android.graphics.Color.TRANSPARENT
            ),
            navigationBarStyle = SystemBarStyle.light(
                android.graphics.Color.TRANSPARENT,
                android.graphics.Color.TRANSPARENT
            )
        )
        super.onCreate(savedInstanceState)
        configureAppCheck(this, intent)

        configurePrApiState.value = intent.getBooleanExtra(EXTRA_CONFIGURE_PR_API, false)
        val forceUpdateRequested = intent.getBooleanExtra(EXTRA_FORCE_UPDATE, false)
        val cachedPendingUpdate = AppUpdateChecker.getPendingUpdate(this)

        AutoClickLoopCoordinator.setPanelClosedByUser(false)
        val settingsRepo = SettingsRepository(applicationContext)
        lifecycleScope.launch {
            settingsRepo.updatePanelClosedByUser(false)
        }

        if (cachedPendingUpdate != null) {
            AutoClickLoopCoordinator.requestStop(closedByUser = false)
            AutoClickLoopCoordinator.requestHideOverlay()
        } else if (!configurePrApiState.value && !forceUpdateRequested && tryShowFloatingPanelAndClose()) {
            return
        }

        contentRendered = true
        setContent {
            AutoClickVideoTheme {
                val isConnected by AutoClickLoopCoordinator.isAccessibilityConnected.collectAsStateWithLifecycle()
                val showPrApiConfig by configurePrApiState
                val pendingUpdate by AppUpdateChecker.pendingUpdate.collectAsStateWithLifecycle()
                val lifecycleOwner = LocalLifecycleOwner.current
                val savedSettings by settingsRepo.settings.collectAsStateWithLifecycle(
                    initialValue = RecognitionSettings()
                )

                LaunchedEffect(Unit) {
                    val res = AppUpdateChecker.checkLatestRelease(applicationContext, force = true)
                    if (res is AppUpdateChecker.UpdateCheckResult.UpdateAvailable) {
                        AutoClickLoopCoordinator.requestStop(closedByUser = false)
                        AutoClickLoopCoordinator.requestHideOverlay()
                    }
                }

                DisposableEffect(lifecycleOwner) {
                    val observer = LifecycleEventObserver { _, event ->
                        if (event == Lifecycle.Event.ON_RESUME) {
                            lifecycleScope.launch {
                                val res = AppUpdateChecker.checkLatestRelease(applicationContext, force = false)
                                if (res is AppUpdateChecker.UpdateCheckResult.UpdateAvailable) {
                                    AutoClickLoopCoordinator.requestStop(closedByUser = false)
                                    AutoClickLoopCoordinator.requestHideOverlay()
                                }
                            }
                        }
                    }
                    lifecycleOwner.lifecycle.addObserver(observer)
                    onDispose { lifecycleOwner.lifecycle.removeObserver(observer) }
                }

                LaunchedEffect(isConnected, showPrApiConfig, pendingUpdate) {
                    if (pendingUpdate == null && isConnected && !showPrApiConfig) {
                        scheduleOverlayShowAndClose()
                    }
                }

                val activePendingUpdate = pendingUpdate
                if (activePendingUpdate != null) {
                    MandatoryUpdateScreen(pendingUpdate = activePendingUpdate)
                } else if (showPrApiConfig) {
                    PrSocialApiConfigScreen(
                        initialSettings = savedSettings,
                        onSaveAndReturn = { token, igAccount, ttAccount, xAccount, dailyCap, taskFilterMode ->
                            lifecycleScope.launch {
                                settingsRepo.updatePrSocialApiEnabled(true)
                                settingsRepo.updatePrSocialApiToken(token)
                                settingsRepo.updatePrSocialInstagramAccount(igAccount)
                                settingsRepo.updatePrSocialTikTokAccount(ttAccount)
                                settingsRepo.updatePrSocialXAccount(xAccount)
                                settingsRepo.updatePrSocialDailyCap(dailyCap)
                                settingsRepo.updatePrSocialTaskFilterMode(taskFilterMode)
                                configurePrApiState.value = false
                                if (AutoClickLoopCoordinator.isAccessibilityConnected.value) {
                                    scheduleOverlayShowAndClose()
                                } else {
                                    finish()
                                }
                            }
                        },
                        onClose = {
                            configurePrApiState.value = false
                            finish()
                        }
                    )
                } else {
                    SinglePermissionDialog(
                        onOpenAppInfoForRestrictedSettings = {
                            val infoIntent = Intent(
                                Settings.ACTION_APPLICATION_DETAILS_SETTINGS,
                                Uri.parse("package:$packageName")
                            )
                            startActivity(infoIntent)
                        },
                        onOpenAccessibilitySettings = {
                            startActivity(Intent(Settings.ACTION_ACCESSIBILITY_SETTINGS))
                        },
                        onClose = { finish() }
                    )
                }
            }
        }
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        setIntent(intent)
        configurePrApiState.value = intent.getBooleanExtra(EXTRA_CONFIGURE_PR_API, false)
        AutoClickLoopCoordinator.setPanelClosedByUser(false)
        lifecycleScope.launch {
            SettingsRepository(applicationContext).updatePanelClosedByUser(false)
        }
        if (!configurePrApiState.value &&
            !intent.getBooleanExtra(EXTRA_FORCE_UPDATE, false) &&
            AppUpdateChecker.getPendingUpdate(this) == null
        ) {
            if (contentRendered) {
                scheduleOverlayShowAndClose()
            } else {
                tryShowFloatingPanelAndClose()
            }
        }
    }

    override fun onResume() {
        super.onResume()
        val hasPendingUpdate = AppUpdateChecker.getPendingUpdate(this) != null
        if (hasPendingUpdate) {
            AutoClickLoopCoordinator.requestStop(closedByUser = false)
            AutoClickLoopCoordinator.requestHideOverlay()
            return
        }
        if (!isFinishing && !configurePrApiState.value && !intent.getBooleanExtra(EXTRA_FORCE_UPDATE, false)) {
            if (contentRendered) {
                scheduleOverlayShowAndClose()
            } else {
                tryShowFloatingPanelAndClose()
            }
        }
    }

    private fun scheduleOverlayShowAndClose() {
        window?.decorView?.post {
            if (!isFinishing && !isDestroyed) {
                tryShowFloatingPanelAndClose()
            }
        }
    }

    private fun tryShowFloatingPanelAndClose(): Boolean {
        if (AppUpdateChecker.getPendingUpdate(this) != null) {
            AutoClickLoopCoordinator.requestStop(closedByUser = false)
            AutoClickLoopCoordinator.requestHideOverlay()
            return false
        }
        if (!AutoClickLoopCoordinator.isAccessibilityConnected.value) {
            return false
        }
        val shown = AutoClickLoopCoordinator.requestShowOverlay(fromUserLaunch = true)
        if (shown) {
            finish()
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
                overrideActivityTransition(OVERRIDE_TRANSITION_CLOSE, 0, 0)
            } else {
                @Suppress("DEPRECATION")
                overridePendingTransition(0, 0)
            }
        }
        return shown
    }

    companion object {
        const val EXTRA_CONFIGURE_PR_API = "configure_pr_api"
        const val EXTRA_FORCE_UPDATE = "force_update"
    }
}

@Composable
private fun PrSocialApiConfigScreen(
    initialSettings: RecognitionSettings,
    onSaveAndReturn: (String, String, String, String, Int, PrTaskFilterMode) -> Unit,
    onClose: () -> Unit
) {
    BackHandler(onBack = onClose)
    val scope = rememberCoroutineScope()
    var initializedFromPrefs by remember { mutableStateOf(false) }
    var apiToken by remember { mutableStateOf(initialSettings.prSocialApiToken) }
    var igAccount by remember { mutableStateOf(initialSettings.prSocialInstagramAccount) }
    var ttAccount by remember { mutableStateOf(initialSettings.prSocialTikTokAccount) }
    var xAccount by remember { mutableStateOf(initialSettings.prSocialXAccount) }
    var dailyCapText by remember { mutableStateOf(initialSettings.prSocialDailyCap.toString()) }
    var taskFilterMode by remember { mutableStateOf(initialSettings.prSocialTaskFilterMode) }
    var tokenVisible by remember { mutableStateOf(false) }
    val context = LocalContext.current
    var isTesting by remember { mutableStateOf(false) }
    var testSummary by remember { mutableStateOf<PrSocialApiClient.ConnectionSummary?>(null) }
    var isCheckingUpdate by remember { mutableStateOf(false) }
    var updateResult by remember { mutableStateOf<AppUpdateChecker.UpdateCheckResult?>(null) }

    LaunchedEffect(
        initialSettings.prSocialApiToken,
        initialSettings.prSocialInstagramAccount,
        initialSettings.prSocialTikTokAccount,
        initialSettings.prSocialXAccount,
        initialSettings.prSocialDailyCap,
        initialSettings.prSocialTaskFilterMode
    ) {
        if (!initializedFromPrefs &&
            (initialSettings.prSocialApiToken.isNotBlank() ||
                initialSettings.prSocialInstagramAccount.isNotBlank() ||
                initialSettings.prSocialTikTokAccount.isNotBlank() ||
                initialSettings.prSocialXAccount.isNotBlank() ||
                initialSettings.prSocialDailyCap != 100 ||
                initialSettings.prSocialTaskFilterMode != PrTaskFilterMode.ALL)
        ) {
            apiToken = initialSettings.prSocialApiToken
            igAccount = initialSettings.prSocialInstagramAccount
            ttAccount = initialSettings.prSocialTikTokAccount
            xAccount = initialSettings.prSocialXAccount
            dailyCapText = initialSettings.prSocialDailyCap.toString()
            taskFilterMode = initialSettings.prSocialTaskFilterMode
            initializedFromPrefs = true
        }
    }

    Scaffold(
        modifier = Modifier.fillMaxSize(),
        containerColor = MaterialTheme.colorScheme.background
    ) { innerPadding ->
        Box(
            modifier = Modifier
                .fillMaxSize()
                .padding(innerPadding)
                .verticalScroll(rememberScrollState())
                .padding(20.dp),
            contentAlignment = Alignment.Center
        ) {
            Surface(
                shape = RoundedCornerShape(20.dp),
                color = MaterialTheme.colorScheme.surface,
                border = BorderStroke(1.dp, MaterialTheme.colorScheme.outline),
                shadowElevation = 6.dp,
                modifier = Modifier
                    .fillMaxWidth()
                    .widthIn(max = 460.dp)
            ) {
                Column(
                    modifier = Modifier.padding(20.dp),
                    verticalArrangement = Arrangement.spacedBy(12.dp)
                ) {
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        Surface(
                            shape = RoundedCornerShape(12.dp),
                            color = MaterialTheme.colorScheme.primaryContainer,
                            modifier = Modifier.size(44.dp)
                        ) {
                            Box(contentAlignment = Alignment.Center) {
                                Icon(
                                    imageVector = Icons.Rounded.Api,
                                    contentDescription = stringResource(id = R.string.pr_api_title),
                                    tint = MaterialTheme.colorScheme.onPrimaryContainer,
                                    modifier = Modifier.size(24.dp)
                                )
                            }
                        }
                        Spacer(modifier = Modifier.width(12.dp))
                        Column(modifier = Modifier.weight(1f)) {
                            Text(
                                text = stringResource(id = R.string.pr_api_title),
                                style = MaterialTheme.typography.titleMedium,
                                color = MaterialTheme.colorScheme.onSurface
                            )
                            Text(
                                text = stringResource(id = R.string.pr_api_subtitle),
                                style = MaterialTheme.typography.bodySmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant
                            )
                        }
                    }

                    OutlinedTextField(
                        value = apiToken,
                        onValueChange = { apiToken = it },
                        label = { Text(stringResource(id = R.string.pr_api_token_label)) },
                        placeholder = { Text(stringResource(id = R.string.pr_api_token_placeholder)) },
                        singleLine = true,
                        visualTransformation = if (tokenVisible) {
                            VisualTransformation.None
                        } else {
                            PasswordVisualTransformation()
                        },
                        keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Ascii),
                        trailingIcon = {
                            IconButton(
                                onClick = { tokenVisible = !tokenVisible },
                                modifier = Modifier.testTag("pr_api_toggle_token_visibility")
                            ) {
                                Icon(
                                    imageVector = if (tokenVisible) Icons.Rounded.VisibilityOff else Icons.Rounded.Visibility,
                                    contentDescription = if (tokenVisible) "Masquer" else "Afficher",
                                    modifier = Modifier.size(20.dp)
                                )
                            }
                        },
                        modifier = Modifier
                            .fillMaxWidth()
                            .testTag("pr_api_token_input")
                    )

                    OutlinedTextField(
                        value = igAccount,
                        onValueChange = { igAccount = it },
                        label = { Text(stringResource(id = R.string.pr_api_ig_account_label)) },
                        placeholder = { Text("mon_compte_ig") },
                        singleLine = true,
                        modifier = Modifier
                            .fillMaxWidth()
                            .testTag("pr_api_ig_input")
                    )

                    OutlinedTextField(
                        value = ttAccount,
                        onValueChange = { ttAccount = it },
                        label = { Text(stringResource(id = R.string.pr_api_tt_account_label)) },
                        placeholder = { Text("mon_compte_tiktok") },
                        singleLine = true,
                        modifier = Modifier
                            .fillMaxWidth()
                            .testTag("pr_api_tt_input")
                    )

                    OutlinedTextField(
                        value = xAccount,
                        onValueChange = { xAccount = it },
                        label = { Text(stringResource(id = R.string.pr_api_x_account_label)) },
                        placeholder = { Text("mon_compte_x") },
                        singleLine = true,
                        supportingText = {
                            Text(stringResource(id = R.string.pr_api_account_hint))
                        },
                        modifier = Modifier
                            .fillMaxWidth()
                            .testTag("pr_api_x_input")
                    )

                    OutlinedTextField(
                        value = dailyCapText,
                        onValueChange = { raw -> dailyCapText = raw.filter { it.isDigit() }.take(4) },
                        label = { Text(stringResource(id = R.string.pr_api_daily_cap_label)) },
                        placeholder = { Text("100") },
                        singleLine = true,
                        keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Number),
                        supportingText = {
                            Text(stringResource(id = R.string.pr_api_daily_cap_hint))
                        },
                        modifier = Modifier
                            .fillMaxWidth()
                            .testTag("pr_api_daily_cap_input")
                    )

                    Column(
                        verticalArrangement = Arrangement.spacedBy(6.dp),
                        modifier = Modifier.fillMaxWidth()
                    ) {
                        Text(
                            text = stringResource(id = R.string.pr_api_task_filter_label),
                            style = MaterialTheme.typography.labelLarge,
                            color = MaterialTheme.colorScheme.onSurface
                        )
                        Row(
                            horizontalArrangement = Arrangement.spacedBy(6.dp),
                            modifier = Modifier.fillMaxWidth()
                        ) {
                            val options = listOf(
                                Triple(PrTaskFilterMode.ALL, R.string.pr_api_filter_all, "pr_api_filter_all"),
                                Triple(PrTaskFilterMode.FOLLOW_ONLY, R.string.pr_api_filter_follow, "pr_api_filter_follow"),
                                Triple(PrTaskFilterMode.LIKE_ONLY, R.string.pr_api_filter_like, "pr_api_filter_like")
                            )
                            options.forEach { (mode, labelRes, tag) ->
                                val selected = taskFilterMode == mode
                                Surface(
                                    onClick = { taskFilterMode = mode },
                                    shape = RoundedCornerShape(10.dp),
                                    color = if (selected) {
                                        MaterialTheme.colorScheme.primaryContainer
                                    } else {
                                        MaterialTheme.colorScheme.surfaceVariant
                                    },
                                    border = BorderStroke(
                                        1.dp,
                                        if (selected) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.outline
                                    ),
                                    modifier = Modifier
                                        .weight(1f)
                                        .height(48.dp)
                                        .testTag(tag)
                                ) {
                                    Box(contentAlignment = Alignment.Center, modifier = Modifier.padding(horizontal = 4.dp)) {
                                        Text(
                                            text = stringResource(id = labelRes),
                                            style = MaterialTheme.typography.labelMedium,
                                            maxLines = 1,
                                            color = if (selected) {
                                                MaterialTheme.colorScheme.onPrimaryContainer
                                            } else {
                                                MaterialTheme.colorScheme.onSurfaceVariant
                                            }
                                        )
                                    }
                                }
                            }
                        }
                        if (taskFilterMode == PrTaskFilterMode.LIKE_ONLY) {
                            Text(
                                text = stringResource(id = R.string.pr_api_filter_like_hint),
                                style = MaterialTheme.typography.bodySmall,
                                color = MaterialTheme.colorScheme.primary
                            )
                        }
                    }

                    OutlinedButton(
                        onClick = {
                            if (!isTesting) {
                                isTesting = true
                                testSummary = null
                                scope.launch {
                                    val summary = PrSocialApiClient.testConnection(apiToken)
                                    testSummary = summary
                                    if (summary.errorMessage == null) {
                                        val normIg = PrSocialApiClient.normalizeAccountIdentity(igAccount)
                                        if (summary.instagramAccounts.isNotEmpty() &&
                                            (normIg.isBlank() || normIg !in summary.instagramAccounts)
                                        ) {
                                            igAccount = summary.instagramAccounts.first()
                                        }
                                        val normTt = PrSocialApiClient.normalizeAccountIdentity(ttAccount)
                                        if (summary.tiktokAccounts.isNotEmpty() &&
                                            (normTt.isBlank() || normTt !in summary.tiktokAccounts)
                                        ) {
                                            ttAccount = summary.tiktokAccounts.first()
                                        }
                                        val normX = PrSocialApiClient.normalizeAccountIdentity(xAccount)
                                        if (summary.twitterAccounts.isNotEmpty() &&
                                            (normX.isBlank() || normX !in summary.twitterAccounts)
                                        ) {
                                            xAccount = summary.twitterAccounts.first()
                                        }
                                    }
                                    isTesting = false
                                }
                            }
                        },
                        shape = RoundedCornerShape(12.dp),
                        modifier = Modifier
                            .fillMaxWidth()
                            .height(48.dp)
                            .testTag("pr_api_test_button")
                    ) {
                        if (isTesting) {
                            CircularProgressIndicator(
                                strokeWidth = 2.dp,
                                modifier = Modifier.size(18.dp)
                            )
                            Spacer(modifier = Modifier.width(8.dp))
                            Text("Test en cours...")
                        } else {
                            Icon(
                                imageVector = Icons.Rounded.CheckCircle,
                                contentDescription = null,
                                modifier = Modifier.size(18.dp)
                            )
                            Spacer(modifier = Modifier.width(8.dp))
                            Text(stringResource(id = R.string.pr_api_test_button))
                        }
                    }

                    testSummary?.let { summary ->
                        val isOk = summary.healthy && summary.errorMessage == null
                        Surface(
                            shape = RoundedCornerShape(12.dp),
                            color = if (isOk) {
                                MaterialTheme.colorScheme.primaryContainer
                            } else {
                                MaterialTheme.colorScheme.errorContainer
                            },
                            modifier = Modifier.fillMaxWidth()
                        ) {
                            Column(
                                modifier = Modifier.padding(12.dp),
                                verticalArrangement = Arrangement.spacedBy(4.dp)
                            ) {
                                Text(
                                    text = if (isOk) {
                                        "Connexion PR.social réussie"
                                    } else {
                                        summary.errorMessage ?: "Échec de connexion PR.social"
                                    },
                                    style = MaterialTheme.typography.labelLarge,
                                    color = if (isOk) {
                                        MaterialTheme.colorScheme.onPrimaryContainer
                                    } else {
                                        MaterialTheme.colorScheme.onErrorContainer
                                    }
                                )
                                if (isOk) {
                                    Text(
                                        text = "${summary.supportedServicesCount} services IG/TikTok/X actifs • ${summary.accountsCount} compte(s) liés",
                                        style = MaterialTheme.typography.bodySmall,
                                        color = MaterialTheme.colorScheme.onPrimaryContainer
                                    )
                                    if (summary.instagramAccounts.isNotEmpty()) {
                                        Text(
                                            text = "Instagram : ${summary.instagramAccounts.joinToString(", ")}",
                                            style = MaterialTheme.typography.bodySmall,
                                            color = MaterialTheme.colorScheme.onPrimaryContainer
                                        )
                                    }
                                    if (summary.tiktokAccounts.isNotEmpty()) {
                                        Text(
                                            text = "TikTok : ${summary.tiktokAccounts.joinToString(", ")}",
                                            style = MaterialTheme.typography.bodySmall,
                                            color = MaterialTheme.colorScheme.onPrimaryContainer
                                        )
                                    }
                                    if (summary.twitterAccounts.isNotEmpty()) {
                                        Text(
                                            text = "X (Twitter) : ${summary.twitterAccounts.joinToString(", ")}",
                                            style = MaterialTheme.typography.bodySmall,
                                            color = MaterialTheme.colorScheme.onPrimaryContainer
                                        )
                                    }
                                    summary.accountsWarning?.let { warning ->
                                        Text(
                                            text = warning,
                                            style = MaterialTheme.typography.bodySmall,
                                            color = MaterialTheme.colorScheme.error
                                        )
                                    }
                                }
                            }
                        }
                    }

                    Button(
                        onClick = {
                            val parsedCap = dailyCapText.toIntOrNull()?.coerceIn(0, 2000) ?: 100
                            onSaveAndReturn(apiToken, igAccount, ttAccount, xAccount, parsedCap, taskFilterMode)
                        },
                        shape = RoundedCornerShape(12.dp),
                        colors = ButtonDefaults.buttonColors(
                            containerColor = MaterialTheme.colorScheme.primary,
                            contentColor = MaterialTheme.colorScheme.onPrimary
                        ),
                        modifier = Modifier
                            .fillMaxWidth()
                            .height(48.dp)
                            .testTag("pr_api_save_button")
                    ) {
                        Text(stringResource(id = R.string.pr_api_save_button))
                    }

                    OutlinedButton(
                        onClick = {
                            if (!isCheckingUpdate) {
                                isCheckingUpdate = true
                                updateResult = null
                                scope.launch {
                                    updateResult = AppUpdateChecker.checkLatestRelease(context, force = true)
                                    isCheckingUpdate = false
                                }
                            }
                        },
                        shape = RoundedCornerShape(12.dp),
                        modifier = Modifier
                            .fillMaxWidth()
                            .height(48.dp)
                            .testTag("app_update_check_button")
                    ) {
                        if (isCheckingUpdate) {
                            CircularProgressIndicator(
                                strokeWidth = 2.dp,
                                modifier = Modifier.size(18.dp)
                            )
                            Spacer(modifier = Modifier.width(8.dp))
                            Text(stringResource(id = R.string.app_update_checking))
                        } else {
                            Icon(
                                imageVector = Icons.Rounded.SystemUpdate,
                                contentDescription = stringResource(id = R.string.app_update_check_button),
                                modifier = Modifier.size(18.dp)
                            )
                            Spacer(modifier = Modifier.width(8.dp))
                            Text(stringResource(id = R.string.app_update_check_button))
                        }
                    }

                    Text(
                        text = stringResource(id = R.string.app_update_version_label, BuildConfig.VERSION_NAME),
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        modifier = Modifier.align(Alignment.CenterHorizontally)
                    )

                    updateResult?.let { result ->
                        when (result) {
                            is AppUpdateChecker.UpdateCheckResult.UpdateAvailable -> {
                                Surface(
                                    shape = RoundedCornerShape(12.dp),
                                    color = MaterialTheme.colorScheme.primaryContainer,
                                    border = BorderStroke(1.dp, MaterialTheme.colorScheme.primary),
                                    modifier = Modifier.fillMaxWidth()
                                ) {
                                    Column(
                                        modifier = Modifier.padding(12.dp),
                                        verticalArrangement = Arrangement.spacedBy(8.dp)
                                    ) {
                                        val titleText = stringResource(
                                            id = R.string.app_update_available_title,
                                            result.latestVersion
                                        ) + (result.apkSizeMb?.let { " ($it)" } ?: "")
                                        Text(
                                            text = titleText,
                                            style = MaterialTheme.typography.labelLarge,
                                            color = MaterialTheme.colorScheme.onPrimaryContainer
                                        )
                                        Text(
                                            text = stringResource(id = R.string.app_update_conflict_hint),
                                            style = MaterialTheme.typography.bodySmall,
                                            color = MaterialTheme.colorScheme.onPrimaryContainer
                                        )
                                        Button(
                                            onClick = {
                                                val intent = Intent(Intent.ACTION_VIEW, Uri.parse(result.downloadUrl)).apply {
                                                    addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                                                }
                                                runCatching { context.startActivity(intent) }
                                            },
                                            shape = RoundedCornerShape(10.dp),
                                            modifier = Modifier
                                                .fillMaxWidth()
                                                .height(48.dp)
                                                .testTag("app_update_download_button")
                                        ) {
                                            Text(stringResource(id = R.string.app_update_download_button))
                                        }
                                    }
                                }
                            }
                            is AppUpdateChecker.UpdateCheckResult.UpToDate -> {
                                Surface(
                                    shape = RoundedCornerShape(12.dp),
                                    color = MaterialTheme.colorScheme.surfaceVariant,
                                    modifier = Modifier.fillMaxWidth()
                                ) {
                                    Text(
                                        text = stringResource(id = R.string.app_update_up_to_date, result.latestVersion),
                                        style = MaterialTheme.typography.bodySmall,
                                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                                        modifier = Modifier.padding(12.dp)
                                    )
                                }
                            }
                            is AppUpdateChecker.UpdateCheckResult.Error -> {
                                Surface(
                                    shape = RoundedCornerShape(12.dp),
                                    color = MaterialTheme.colorScheme.errorContainer,
                                    modifier = Modifier.fillMaxWidth()
                                ) {
                                    Text(
                                        text = result.message,
                                        style = MaterialTheme.typography.bodySmall,
                                        color = MaterialTheme.colorScheme.onErrorContainer,
                                        modifier = Modifier.padding(12.dp)
                                    )
                                }
                            }
                        }
                    }

                    TextButton(
                        onClick = onClose,
                        modifier = Modifier
                            .align(Alignment.End)
                            .height(48.dp)
                            .testTag("pr_api_close_button")
                    ) {
                        Text(stringResource(id = R.string.pr_api_close_button))
                    }
                }
            }
        }
    }
}

@Composable
private fun SinglePermissionDialog(
    onOpenAppInfoForRestrictedSettings: () -> Unit,
    onOpenAccessibilitySettings: () -> Unit,
    onClose: () -> Unit
) {
    val context = LocalContext.current
    val lifecycleOwner = LocalLifecycleOwner.current

    var enabledInSettings by remember {
        mutableStateOf(AutoClickLoopCoordinator.isAccessibilityEnabledInSystem(context))
    }

    DisposableEffect(lifecycleOwner) {
        val observer = LifecycleEventObserver { _, event ->
            if (event == Lifecycle.Event.ON_RESUME) {
                enabledInSettings = AutoClickLoopCoordinator.isAccessibilityEnabledInSystem(context)
            }
        }
        lifecycleOwner.lifecycle.addObserver(observer)
        onDispose { lifecycleOwner.lifecycle.removeObserver(observer) }
    }

    Scaffold(
        modifier = Modifier.fillMaxSize(),
        containerColor = MaterialTheme.colorScheme.background
    ) { innerPadding ->
        Box(
            modifier = Modifier
                .fillMaxSize()
                .padding(innerPadding)
                .verticalScroll(rememberScrollState())
                .padding(24.dp),
            contentAlignment = Alignment.Center
        ) {
            Surface(
                shape = RoundedCornerShape(20.dp),
                color = MaterialTheme.colorScheme.surface,
                border = BorderStroke(1.dp, MaterialTheme.colorScheme.outline),
                shadowElevation = 6.dp,
                modifier = Modifier
                    .fillMaxWidth()
                    .widthIn(max = 390.dp)
            ) {
            Column(
                modifier = Modifier.padding(20.dp),
                verticalArrangement = Arrangement.spacedBy(12.dp)
            ) {
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Image(
                        painter = painterResource(id = R.drawable.img_app_logo),
                        contentDescription = stringResource(id = R.string.app_name),
                        contentScale = ContentScale.Crop,
                        modifier = Modifier
                            .size(44.dp)
                            .clip(RoundedCornerShape(10.dp))
                    )
                    Spacer(modifier = Modifier.width(12.dp))
                    Column {
                        Text(
                            text = stringResource(id = R.string.app_name),
                            style = MaterialTheme.typography.titleLarge,
                            color = MaterialTheme.colorScheme.onSurface
                        )
                        Text(
                            text = "1 seule autorisation requise",
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.primary
                        )
                    }
                }

                Text(
                    text = if (enabledInSettings) {
                        "Le service est activé dans les paramètres mais en veille système : désactivez puis réactivez AutoClick Video."
                    } else {
                        "Activez AutoClick Video dans Accessibilité pour afficher le panneau flottant et lancer les clics."
                    },
                    style = MaterialTheme.typography.bodyMedium,
                    color = MaterialTheme.colorScheme.onSurfaceVariant
                )

                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                    Surface(
                        shape = RoundedCornerShape(12.dp),
                        color = MaterialTheme.colorScheme.surfaceVariant,
                        modifier = Modifier.fillMaxWidth()
                    ) {
                        Column(
                            modifier = Modifier.padding(12.dp),
                            verticalArrangement = Arrangement.spacedBy(8.dp)
                        ) {
                            Text(
                                text = "APK partagé (bouton grisé sur Android 13+) ?",
                                style = MaterialTheme.typography.labelLarge,
                                color = MaterialTheme.colorScheme.onSurface
                            )
                            Text(
                                text = "Ouvrez Infos appli → menu ⋮ en haut à droite → « Autoriser les paramètres restreints ».",
                                style = MaterialTheme.typography.bodySmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant
                            )
                            OutlinedButton(
                                onClick = onOpenAppInfoForRestrictedSettings,
                                shape = RoundedCornerShape(10.dp),
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .height(48.dp)
                                    .testTag("dialog_app_info_button")
                            ) {
                                Icon(
                                    imageVector = Icons.Rounded.LockOpen,
                                    contentDescription = null,
                                    modifier = Modifier.size(16.dp)
                                )
                                Spacer(modifier = Modifier.width(6.dp))
                                Text("1. Débloquer (Infos appli)")
                            }
                        }
                    }
                }

                Button(
                    onClick = onOpenAccessibilitySettings,
                    shape = RoundedCornerShape(12.dp),
                    colors = ButtonDefaults.buttonColors(
                        containerColor = MaterialTheme.colorScheme.primary,
                        contentColor = MaterialTheme.colorScheme.onPrimary
                    ),
                    modifier = Modifier
                        .fillMaxWidth()
                        .height(48.dp)
                        .testTag("dialog_accessibility_button")
                ) {
                    Icon(
                        imageVector = Icons.Rounded.AccessibilityNew,
                        contentDescription = null,
                        modifier = Modifier.size(18.dp)
                    )
                    Spacer(modifier = Modifier.width(8.dp))
                    Text(
                        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                            "2. Activer dans Accessibilité"
                        } else {
                            "Activer dans Accessibilité"
                        }
                    )
                }

                TextButton(
                    onClick = onClose,
                    modifier = Modifier
                        .align(Alignment.End)
                        .height(48.dp)
                        .testTag("dialog_close_button")
                ) {
                    Text("Fermer")
                }
            }
        }
        }
    }
}
