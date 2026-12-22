package com.example.automation

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import org.json.JSONArray
import org.json.JSONObject
import java.io.BufferedReader
import java.io.InputStreamReader
import java.io.OutputStreamWriter
import java.net.HttpURLConnection
import java.net.URL
import java.net.URLEncoder
import java.nio.charset.StandardCharsets
import java.util.Locale

/**
 * Client HTTP officiel pour la PR.SOCIAL Public API v1 (https://api.pr.social/api/v1) :
 * - /health : état du serveur
 * - /services : services disponibles (available, delay, récompense)
 * - /accounts : comptes sociaux liés au token opérateur (prsa_..., check_status)
 * - /accounts/limits : limites de cadence Instagram (like/follow hour/day/wait)
 * - /getOrder : récupération d'une tâche en arrière-plan
 * - /check : vérification et validation de la tâche (on_check accepté immédiatement)
 * - /ignore : libération propre d'une tâche non effectuée
 * - /cancel : libération d'un lien mort/supprimé/privé
 */
object PrSocialApiClient {

    private const val BASE_URL = "https://api.pr.social/api/v1"
    private const val CONNECT_TIMEOUT_MS = 12_000
    private const val READ_TIMEOUT_MS = 15_000

    enum class ApiPlatform {
        INSTAGRAM,
        TIKTOK,
        TWITTER,
        OTHER
    }

    enum class ApiTaskKind {
        FOLLOW,
        LIKE,
        OTHER
    }

    data class PrServiceInfo(
        val serviceId: Int,
        val name: String,
        val platform: ApiPlatform,
        val taskKind: ApiTaskKind,
        val rewardUsd: Double,
        val available: Int = -1,
        val delaySec: Int = 15
    )

    data class PrConfirmInfo(
        val state: String = "",
        val how: String = "",
        val postUrl: String = "",
        val retryAfterSec: Int = 0,
        val until: String = ""
    )

    data class PrAccountConfirmStatus(
        val identity: String,
        val platform: ApiPlatform,
        val state: String,
        val postUrl: String,
        val retryAfterSec: Int,
        val how: String,
        val rawStatus: String
    ) {
        val isConfirmed: Boolean
            get() = state.equals("confirmed", ignoreCase = true) ||
                rawStatus.equals("confirmed", ignoreCase = true)
    }

    data class ActionPaceLimit(
        val waitSec: Int = 0,
        val limit: String = "",
        val hourUsed: Int = 0,
        val hourCap: Int = 0,
        val dayUsed: Int = 0,
        val dayCap: Int = 0
    )

    data class PrAccountLimits(
        val identity: String,
        val like: ActionPaceLimit,
        val follow: ActionPaceLimit,
        val warmup: Boolean = false,
        val restUntil: String = ""
    )

    data class PrAccountInfo(
        val identity: String,
        val platform: ApiPlatform,
        val available: Boolean,
        val isConfirmed: Boolean = true,
        val rawStatus: String = "",
        val verdict: String = "",
        val checkStatus: String = "",
        val checkReason: String = "",
        val confirmState: String = ""
    )

    data class PrOrder(
        val orderId: String,
        val url: String,
        val platform: ApiPlatform,
        val taskKind: ApiTaskKind,
        val accountIdentity: String,
        val serviceId: Int?,
        val rewardUsd: Double,
        val retryAfterSec: Int = 0
    )

    sealed class PrOrderResult {
        data class Success(val order: PrOrder) : PrOrderResult()
        data class EmptyQueue(val message: String, val retryAfterSec: Int = 60) : PrOrderResult()
        data class AccountLimit(
            val code: String,
            val limitType: String,
            val message: String,
            val retryAfterSec: Int = 60
        ) : PrOrderResult()
        data class PlatformPaused(
            val message: String,
            val retryAfterSec: Int = 60,
            val isGlobalRateLimit: Boolean = false
        ) : PrOrderResult()
        data class ServiceDisabled(
            val code: String,
            val message: String
        ) : PrOrderResult()
        data class PlatformNotAllowed(
            val message: String
        ) : PrOrderResult()
        data class AccountCheckPending(
            val message: String,
            val retryAfterSec: Int = 120
        ) : PrOrderResult()
        data class AccountNotConfirmed(
            val message: String,
            val confirmInfo: PrConfirmInfo? = null
        ) : PrOrderResult()
        data class AccountBlocked(
            val code: String,
            val message: String,
            val retryAfterSec: Int = 300
        ) : PrOrderResult()
        data class AuthError(val message: String) : PrOrderResult()
        data class Failure(val message: String) : PrOrderResult()
    }

    sealed class PrCheckResult {
        data class Verified(val message: String, val rewardUsd: Double?) : PrCheckResult()
        data class PendingOrRetryable(val message: String) : PrCheckResult()
        data class Rejected(val code: String, val message: String) : PrCheckResult()
        data class NetworkFailure(val message: String) : PrCheckResult()
    }

    data class ConnectionSummary(
        val healthy: Boolean,
        val servicesCount: Int,
        val supportedServicesCount: Int,
        val accountsCount: Int,
        val instagramAccounts: List<String>,
        val tiktokAccounts: List<String>,
        val twitterAccounts: List<String> = emptyList(),
        val unconfirmedAccounts: List<String> = emptyList(),
        val accountsWarning: String? = null,
        val errorMessage: String? = null
    )

    suspend fun testConnection(apiToken: String): ConnectionSummary = withContext(Dispatchers.IO) {
        val cleanToken = sanitizeToken(apiToken)
        val healthOk = checkHealth().getOrDefault(false)
        if (!healthOk) {
            return@withContext ConnectionSummary(
                healthy = false,
                servicesCount = 0,
                supportedServicesCount = 0,
                accountsCount = 0,
                instagramAccounts = emptyList(),
                tiktokAccounts = emptyList(),
                errorMessage = "Serveur PR.social injoignable."
            )
        }
        if (cleanToken.isBlank()) {
            return@withContext ConnectionSummary(
                healthy = true,
                servicesCount = 0,
                supportedServicesCount = 0,
                accountsCount = 0,
                instagramAccounts = emptyList(),
                tiktokAccounts = emptyList(),
                errorMessage = "Renseignez votre api_token (prsa_...)."
            )
        }

        val servicesRes = fetchServices(cleanToken)
        if (servicesRes.isFailure) {
            return@withContext ConnectionSummary(
                healthy = true,
                servicesCount = 0,
                supportedServicesCount = 0,
                accountsCount = 0,
                instagramAccounts = emptyList(),
                tiktokAccounts = emptyList(),
                errorMessage = servicesRes.exceptionOrNull()?.message ?: "Jeton API invalide."
            )
        }
        val services = servicesRes.getOrDefault(emptyList())
        val supported = services.filter {
            (it.platform == ApiPlatform.INSTAGRAM || it.platform == ApiPlatform.TIKTOK || it.platform == ApiPlatform.TWITTER) &&
                (it.taskKind == ApiTaskKind.FOLLOW || it.taskKind == ApiTaskKind.LIKE)
        }

        val accountsRes = fetchAccounts(cleanToken)
        val accounts = accountsRes.getOrDefault(emptyList())
        val igAccounts = accounts
            .filter { it.platform == ApiPlatform.INSTAGRAM }
            .sortedByDescending { it.available && it.isConfirmed }
            .map { it.identity }
        val ttAccounts = accounts
            .filter { it.platform == ApiPlatform.TIKTOK }
            .sortedByDescending { it.available && it.isConfirmed }
            .map { it.identity }
        val xAccounts = accounts
            .filter { it.platform == ApiPlatform.TWITTER }
            .sortedByDescending { it.available && it.isConfirmed }
            .map { it.identity }
        val unconfirmed = accounts
            .filter {
                (it.platform == ApiPlatform.INSTAGRAM || it.platform == ApiPlatform.TIKTOK || it.platform == ApiPlatform.TWITTER) &&
                    !it.isConfirmed
            }
            .map { acc ->
                val p = when (acc.platform) {
                    ApiPlatform.INSTAGRAM -> "IG"
                    ApiPlatform.TIKTOK -> "TikTok"
                    ApiPlatform.TWITTER -> "X"
                    ApiPlatform.OTHER -> "Compte"
                }
                "$p @${acc.identity}"
            }

        val accountsWarning = when {
            accountsRes.isFailure -> accountsRes.exceptionOrNull()?.message
            unconfirmed.isNotEmpty() -> "Confirmation requise (1er J'aime) : ${unconfirmed.joinToString(", ")}"
            else -> null
        }

        ConnectionSummary(
            healthy = true,
            servicesCount = services.size,
            supportedServicesCount = supported.size,
            accountsCount = accounts.size,
            instagramAccounts = igAccounts,
            tiktokAccounts = ttAccounts,
            twitterAccounts = xAccounts,
            unconfirmedAccounts = unconfirmed,
            accountsWarning = accountsWarning,
            errorMessage = null
        )
    }

    suspend fun checkHealth(): Result<Boolean> = withContext(Dispatchers.IO) {
        val resp = executeHttp(method = "GET", url = "$BASE_URL/health", jsonBody = null)
        resp.map { it.httpCode in 200..299 && it.businessError == null }
    }

    suspend fun fetchServices(apiToken: String): Result<List<PrServiceInfo>> = withContext(Dispatchers.IO) {
        val url = "$BASE_URL/services?api_token=${encode(sanitizeToken(apiToken))}"
        val resp = executeHttp(method = "GET", url = url, jsonBody = null)
        resp.fold(
            onFailure = { Result.failure(it) },
            onSuccess = { raw ->
                raw.businessError?.let { err ->
                    return@withContext Result.failure(IllegalStateException(translateApiError(err)))
                }
                if (raw.httpCode !in 200..299) {
                    return@withContext Result.failure(IllegalStateException("HTTP ${raw.httpCode}"))
                }
                val arr = extractArray(raw.body, "services", "data", "items")
                val list = ArrayList<PrServiceInfo>(arr.length())
                for (i in 0 until arr.length()) {
                    val obj = arr.optJSONObject(i) ?: continue
                    val id = obj.optInt("service_id", obj.optInt("id", -1))
                    if (id <= 0) continue
                    val name = firstNonBlank(obj, "name", "title", "service", "description")
                    val socialHint = firstNonBlank(obj, "platform", "social", "network", "social_network", "platform_slug", "category")
                    val typeHint = firstNonBlank(obj, "type", "action", "task_type", "kind")
                    val platform = inferPlatform("$socialHint $name")
                    val taskKind = inferTaskKind("$typeHint $name")
                    val reward = obj.optDouble("reward", obj.optDouble("price", obj.optDouble("rate", 0.0)))
                        .takeIf { !it.isNaN() } ?: 0.0
                    val available = if (obj.has("available") && !obj.isNull("available")) {
                        obj.optInt("available", -1)
                    } else {
                        -1
                    }
                    val delaySec = obj.optInt("delay", 15).coerceIn(5, 300)
                    list.add(
                        PrServiceInfo(
                            serviceId = id,
                            name = name,
                            platform = platform,
                            taskKind = taskKind,
                            rewardUsd = reward,
                            available = available,
                            delaySec = delaySec
                        )
                    )
                }
                Result.success(list)
            }
        )
    }

    suspend fun fetchAccounts(apiToken: String): Result<List<PrAccountInfo>> = withContext(Dispatchers.IO) {
        val url = "$BASE_URL/accounts?api_token=${encode(sanitizeToken(apiToken))}"
        val resp = executeHttp(method = "GET", url = url, jsonBody = null)
        resp.fold(
            onFailure = { Result.failure(it) },
            onSuccess = { raw ->
                raw.businessError?.let { err ->
                    return@withContext Result.failure(IllegalStateException(translateApiError(err)))
                }
                if (raw.httpCode !in 200..299) {
                    return@withContext Result.failure(IllegalStateException("HTTP ${raw.httpCode}"))
                }
                val arr = extractArray(raw.body, "accounts", "data", "items")
                val list = ArrayList<PrAccountInfo>(arr.length())
                for (i in 0 until arr.length()) {
                    val obj = arr.optJSONObject(i) ?: continue
                    val rawIdentity = firstNonBlank(
                        obj,
                        "account_identity",
                        "identity",
                        "username",
                        "login",
                        "handle",
                        "account",
                        "id"
                    )
                    val identity = normalizeAccountIdentity(rawIdentity)
                    if (identity.isBlank()) continue
                    val platformHint = firstNonBlank(obj, "platform", "social", "network", "social_network", "platform_slug", "site", "url", "profile_url")
                    val statusHint = firstNonBlank(obj, "status", "state", "account_status").lowercase(Locale.ROOT)
                    val checkStatus = firstNonBlank(obj, "check_status").lowercase(Locale.ROOT)
                    val checkReason = firstNonBlank(obj, "check_reason")
                    val verdictHint = checkStatus.ifBlank {
                        firstNonBlank(obj, "verdict", "check_verdict").lowercase(Locale.ROOT)
                    }
                    val confirmObj = obj.optJSONObject("confirm")
                    val confirmState = confirmObj?.let { firstNonBlank(it, "state", "status") }
                        ?.ifBlank { firstNonBlank(obj, "confirm_state", "confirmation_state") }
                        ?.lowercase(Locale.ROOT)
                        .orEmpty()

                    val statusBlocked = statusHint.contains("pause") ||
                        statusHint.contains("ban") ||
                        statusHint.contains("block") ||
                        statusHint.contains("unlink") ||
                        statusHint.contains("disab") ||
                        statusHint.contains("inactive") ||
                        statusHint.contains("deleted") ||
                        obj.optBoolean("paused", false)
                    val verdictFailed = checkStatus == "failed" ||
                        (verdictHint.isNotBlank() &&
                            verdictHint != "passed" &&
                            verdictHint != "skipped" &&
                            verdictHint != "ok" &&
                            verdictHint != "pending" &&
                            verdictHint != "none" &&
                            (verdictHint.contains("fail") ||
                                verdictHint.contains("reject") ||
                                verdictHint.contains("ban") ||
                                verdictHint.contains("block")))

                    val explicitConfirmed = when {
                        obj.has("confirmed") && !obj.isNull("confirmed") -> obj.optBoolean("confirmed", true)
                        obj.has("is_confirmed") && !obj.isNull("is_confirmed") -> obj.optBoolean("is_confirmed", true)
                        confirmState.isNotBlank() -> confirmState == "confirmed" || confirmState == "passed" || confirmState == "ok"
                        statusHint.contains("not_confirmed") || statusHint.contains("unconfirmed") -> false
                        else -> true
                    }

                    list.add(
                        PrAccountInfo(
                            identity = identity,
                            platform = inferPlatform(platformHint),
                            available = !statusBlocked && !verdictFailed,
                            isConfirmed = explicitConfirmed,
                            rawStatus = statusHint,
                            verdict = verdictHint,
                            checkStatus = checkStatus,
                            checkReason = checkReason,
                            confirmState = confirmState
                        )
                    )
                }
                Result.success(list)
            }
        )
    }

    /**
     * Appelle l'endpoint officiel GET /api/v1/accounts/confirm (optionnellement avec post=1)
     * pour obtenir l'état de confirmation d'un compte Instagram et, si nécessaire,
     * l'URL d'une publication système PR.social à aimer pour passer l'examen.
     */
    suspend fun fetchAccountsConfirm(
        apiToken: String,
        requestSystemPost: Boolean = false
    ): Result<List<PrAccountConfirmStatus>> = withContext(Dispatchers.IO) {
        val sb = StringBuilder("$BASE_URL/accounts/confirm?api_token=${encode(sanitizeToken(apiToken))}")
        if (requestSystemPost) {
            sb.append("&post=1")
        }
        val resp = executeHttp(method = "GET", url = sb.toString(), jsonBody = null)
        resp.fold(
            onFailure = { Result.failure(it) },
            onSuccess = { raw ->
                raw.businessError?.let { err ->
                    return@withContext Result.failure(IllegalStateException(translateApiError(err)))
                }
                if (raw.httpCode !in 200..299) {
                    return@withContext Result.failure(IllegalStateException("HTTP ${raw.httpCode}"))
                }
                val root = runCatching { JSONObject(raw.body) }.getOrNull()
                val items = extractArray(raw.body, "accounts", "items", "data", "confirm")
                val list = ArrayList<PrAccountConfirmStatus>()

                fun parseEntry(obj: JSONObject) {
                    val rawId = firstNonBlank(obj, "account_identity", "identity", "username", "account", "login")
                    val identity = normalizeAccountIdentity(rawId)
                    val platformHint = firstNonBlank(obj, "platform", "social", "network")
                    val confirmObj = obj.optJSONObject("confirm") ?: obj
                    val state = firstNonBlank(confirmObj, "state", "confirm_state", "status")
                        .ifBlank { firstNonBlank(obj, "state", "confirm_state", "status") }
                        .lowercase(Locale.ROOT)
                    val rawStatus = firstNonBlank(obj, "status").lowercase(Locale.ROOT)
                    val postUrl = normalizeSocialUrl(
                        firstNonBlank(confirmObj, "post_url", "url", "link")
                            .ifBlank { firstNonBlank(obj, "post_url", "url", "link") }
                    )
                    val retryAfter = confirmObj.optInt("retry_after", obj.optInt("retry_after", 0))
                        .coerceAtLeast(0)
                    val how = firstNonBlank(confirmObj, "how", "message", "hint")
                    if (identity.isNotBlank() || postUrl.isNotBlank()) {
                        list.add(
                            PrAccountConfirmStatus(
                                identity = identity,
                                platform = inferPlatform(platformHint.ifBlank { postUrl }),
                                state = state,
                                postUrl = postUrl,
                                retryAfterSec = retryAfter,
                                how = how,
                                rawStatus = rawStatus
                            )
                        )
                    }
                }

                if (items.length() > 0) {
                    for (i in 0 until items.length()) {
                        items.optJSONObject(i)?.let { parseEntry(it) }
                    }
                } else if (root != null) {
                    val single = root.optJSONObject("confirm")
                        ?: root.optJSONObject("account")
                        ?: root.optJSONObject("response")
                        ?: root.optJSONObject("data")
                        ?: root
                    parseEntry(single)
                }

                Result.success(list)
            }
        )
    }

    /**
     * Appelle GET /api/v1/accounts/limits pour planifier la cadence Instagram
     * (like/follow : wait en secondes, hour/day used/cap, warmup, rest_until)
     * sans déclencher d'erreurs account_limit ou flood à répétition.
     */
    suspend fun fetchAccountLimits(
        apiToken: String,
        usernames: List<String> = emptyList()
    ): Result<List<PrAccountLimits>> = withContext(Dispatchers.IO) {
        val sb = StringBuilder("$BASE_URL/accounts/limits?api_token=${encode(sanitizeToken(apiToken))}")
        val normalized = usernames.map { normalizeAccountIdentity(it) }.filter { it.isNotBlank() }.distinct()
        if (normalized.isNotEmpty()) {
            sb.append("&usernames=").append(encode(normalized.joinToString(",")))
        }
        val resp = executeHttp(method = "GET", url = sb.toString(), jsonBody = null)
        resp.fold(
            onFailure = { Result.failure(it) },
            onSuccess = { raw ->
                raw.businessError?.let { err ->
                    return@withContext Result.failure(IllegalStateException(translateApiError(err)))
                }
                if (raw.httpCode !in 200..299) {
                    return@withContext Result.failure(IllegalStateException("HTTP ${raw.httpCode}"))
                }
                val root = runCatching { JSONObject(raw.body) }.getOrNull()
                if (root != null && root.has("limited") && !root.optBoolean("limited", true)) {
                    return@withContext Result.success(emptyList())
                }
                val arr = extractArray(raw.body, "accounts", "data", "items")
                val list = ArrayList<PrAccountLimits>(arr.length())
                for (i in 0 until arr.length()) {
                    val obj = arr.optJSONObject(i) ?: continue
                    val id = normalizeAccountIdentity(firstNonBlank(obj, "username", "account_identity", "identity"))
                    if (id.isBlank()) continue
                    list.add(
                        PrAccountLimits(
                            identity = id,
                            like = parseActionPaceLimit(obj.optJSONObject("like")),
                            follow = parseActionPaceLimit(obj.optJSONObject("follow")),
                            warmup = obj.optBoolean("warmup", false),
                            restUntil = firstNonBlank(obj, "rest_until")
                        )
                    )
                }
                Result.success(list)
            }
        )
    }

    private fun parseActionPaceLimit(obj: JSONObject?): ActionPaceLimit {
        if (obj == null) return ActionPaceLimit()
        val hour = obj.optJSONObject("hour")
        val day = obj.optJSONObject("day")
        return ActionPaceLimit(
            waitSec = obj.optInt("wait", 0).coerceAtLeast(0),
            limit = firstNonBlank(obj, "limit").lowercase(Locale.ROOT),
            hourUsed = hour?.optInt("used", 0) ?: 0,
            hourCap = hour?.optInt("cap", 0) ?: 0,
            dayUsed = day?.optInt("used", 0) ?: 0,
            dayCap = day?.optInt("cap", 0) ?: 0
        )
    }

    suspend fun getOrder(
        apiToken: String,
        serviceId: Int?,
        accountIdentity: String?
    ): PrOrderResult = withContext(Dispatchers.IO) {
        val sb = StringBuilder("$BASE_URL/getOrder?api_token=${encode(sanitizeToken(apiToken))}")
        if (serviceId != null && serviceId > 0) {
            sb.append("&service_id=").append(serviceId)
        }
        val cleanAccount = normalizeAccountIdentity(accountIdentity.orEmpty())
        if (cleanAccount.isNotEmpty()) {
            sb.append("&account_identity=").append(encode(cleanAccount))
        }

        val resp = executeHttp(method = "GET", url = sb.toString(), jsonBody = null)
        val raw = resp.getOrElse {
            return@withContext PrOrderResult.Failure(it.message ?: "Erreur réseau PR.social")
        }

        if (raw.httpCode == 401 || raw.httpCode == 403) {
            return@withContext PrOrderResult.AuthError("Jeton API PR.social refusé (${raw.httpCode}).")
        }
        if (raw.httpCode == 429) {
            val sec = (raw.retryAfterSeconds ?: 30).coerceIn(10, 3600)
            return@withContext PrOrderResult.PlatformPaused(
                message = "Limite IP API (429), pause ${sec}s",
                retryAfterSec = sec,
                isGlobalRateLimit = true
            )
        }

        raw.businessError?.let { err ->
            val low = err.lowercase(Locale.ROOT)
            val rootObj = runCatching { JSONObject(raw.body) }.getOrNull()
            val confirmInfo = parseConfirmInfo(raw.body, raw.retryAfterSeconds)
            val bodyRetry = extractRetryAfter(raw.body, raw.retryAfterSeconds)
            val limitType = rootObj?.optString("limit", "")?.lowercase(Locale.ROOT).orEmpty()
            return@withContext when {
                low.contains("api_token_invalid") || low.contains("token") || low.contains("auth") || low.contains("unauthorized") || low.contains("invalid_key") ->
                    PrOrderResult.AuthError(translateApiError(err))
                low == "platform_not_allowed" ->
                    PrOrderResult.PlatformNotAllowed(translateApiError(err))
                low == "service_not_for_software" || low == "service_id_invalid" ->
                    PrOrderResult.ServiceDisabled(err, translateApiError(err))
                low == "service_unavailable" ->
                    PrOrderResult.PlatformPaused(
                        message = translateApiError(err),
                        retryAfterSec = (bodyRetry ?: 45).coerceIn(15, 300),
                        isGlobalRateLimit = true
                    )
                low.contains("not_confirmed") || low.contains("unconfirmed") || low.contains("account_confirm") ->
                    PrOrderResult.AccountNotConfirmed(
                        message = translateApiError(err),
                        confirmInfo = confirmInfo
                    )
                low == "account_check_pending" ->
                    PrOrderResult.AccountCheckPending(
                        message = translateApiError(err),
                        retryAfterSec = (bodyRetry ?: 120).coerceIn(45, 600)
                    )
                low.contains("check_failed") ||
                    low.contains("not_found") ||
                    low.contains("unlinked") ||
                    low.contains("banned") ||
                    low.contains("blocked") ||
                    low.contains("private") ||
                    low.contains("account_disabled") ->
                    PrOrderResult.AccountBlocked(
                        code = err,
                        message = translateApiError(err),
                        retryAfterSec = (bodyRetry ?: 300).coerceAtLeast(60)
                    )
                low == "account_limit" || low == "account_paused" ->
                    PrOrderResult.AccountLimit(
                        code = err,
                        limitType = limitType.ifBlank { if (low == "account_paused") "rest" else "pace" },
                        message = translateApiError(if (limitType.isNotBlank()) "$err ($limitType)" else err),
                        retryAfterSec = (bodyRetry ?: 60).coerceIn(10, 86_400)
                    )
                low.contains("no_order") || low.contains("no order") || low.contains("empty") || low.contains("no_task") ->
                    PrOrderResult.EmptyQueue(
                        message = "Aucune tâche sur ce service",
                        retryAfterSec = (bodyRetry ?: 60).coerceIn(15, 300)
                    )
                low.contains("flood") ->
                    PrOrderResult.PlatformPaused(
                        message = translateApiError(err),
                        retryAfterSec = (bodyRetry ?: 60).coerceIn(10, 3600),
                        isGlobalRateLimit = false
                    )
                low.contains("limit") || low.contains("cooldown") || low.contains("pause") || low.contains("wait") || low.contains("pacing") ->
                    PrOrderResult.PlatformPaused(
                        message = translateApiError(err),
                        retryAfterSec = (bodyRetry ?: 60).coerceIn(10, 3600),
                        isGlobalRateLimit = false
                    )
                else -> PrOrderResult.Failure(translateApiError(err))
            }
        }

        if (raw.httpCode !in 200..299) {
            return@withContext PrOrderResult.Failure("Erreur HTTP ${raw.httpCode}")
        }

        val root = runCatching { JSONObject(raw.body) }.getOrNull()
            ?: return@withContext PrOrderResult.EmptyQueue("Réponse API vide")
        val orderObj = root.optJSONObject("response")
            ?: root.optJSONObject("order")
            ?: root.optJSONObject("data")
            ?: root.optJSONObject("result")
            ?: root

        val orderId = firstNonBlank(orderObj, "order_id", "id", "task_id", "assignment_id")
        val rawTargetUrl = firstNonBlank(
            orderObj,
            "url",
            "target_url",
            "link",
            "target",
            "target_link",
            "object_url"
        )
        val targetUrl = normalizeSocialUrl(rawTargetUrl)
        if (orderId.isBlank() || targetUrl.isBlank()) {
            return@withContext PrOrderResult.EmptyQueue("File API vide")
        }

        val socialHint = firstNonBlank(orderObj, "social", "platform", "network", "site")
        val typeHint = firstNonBlank(orderObj, "type", "action", "task_type", "service_name", "name")
        val platform = inferPlatform("$socialHint $targetUrl")
        val taskKind = inferTaskKind("$typeHint $targetUrl")
        val usedAccount = normalizeAccountIdentity(
            firstNonBlank(orderObj, "account_identity", "account", "username")
        ).ifBlank { cleanAccount }
        val resolvedServiceId = orderObj.optInt("service_id", serviceId ?: -1).takeIf { it > 0 }
        val reward = orderObj.optDouble("reward", orderObj.optDouble("price", 0.0))
            .takeIf { !it.isNaN() } ?: 0.0
        val retryAfterSec = orderObj.optInt("retry_after", root.optInt("retry_after", 0))
            .coerceIn(0, 300)

        PrOrderResult.Success(
            PrOrder(
                orderId = orderId,
                url = targetUrl,
                platform = platform,
                taskKind = taskKind,
                accountIdentity = usedAccount,
                serviceId = resolvedServiceId,
                rewardUsd = reward,
                retryAfterSec = retryAfterSec
            )
        )
    }

    suspend fun checkOrder(
        apiToken: String,
        orderId: String,
        accountIdentity: String? = null
    ): PrCheckResult = withContext(Dispatchers.IO) {
        val sb = StringBuilder("$BASE_URL/check?api_token=${encode(sanitizeToken(apiToken))}")
        sb.append("&order_id=").append(encode(orderId))
        val cleanAccount = normalizeAccountIdentity(accountIdentity.orEmpty())
        if (cleanAccount.isNotEmpty()) {
            sb.append("&account_identity=").append(encode(cleanAccount))
        }

        val resp = executeHttp(method = "GET", url = sb.toString(), jsonBody = null)
        val raw = resp.getOrElse {
            return@withContext PrCheckResult.NetworkFailure(it.message ?: "Erreur réseau /check")
        }

        raw.businessError?.let { err ->
            val low = err.lowercase(Locale.ROOT)
            return@withContext if (low.contains("wait") || low.contains("pending") || low.contains("retry") || low.contains("try_again")) {
                PrCheckResult.PendingOrRetryable(translateApiError(err))
            } else {
                PrCheckResult.Rejected(err, translateApiError(err))
            }
        }

        if (raw.httpCode !in 200..299) {
            return@withContext PrCheckResult.NetworkFailure("HTTP ${raw.httpCode} lors de la vérification")
        }

        val root = runCatching { JSONObject(raw.body) }.getOrNull()
        val payload = root?.optJSONObject("response") ?: root
        val status = payload?.optString("status", "")?.lowercase(Locale.ROOT).orEmpty()
        val okFlag = payload?.optBoolean("ok", true) ?: true
        val verifiedFlag = payload?.optBoolean("verified", okFlag) ?: okFlag
        val reward = payload?.let {
            val r = it.optDouble("reward", Double.NaN)
            if (!r.isNaN()) r else null
        }

        if (status == "on_check") {
            return@withContext PrCheckResult.Verified("Acceptée (vérification PR.social en cours)", reward)
        }
        if (status.contains("pending") || status.contains("wait") || status.contains("processing")) {
            return@withContext PrCheckResult.PendingOrRetryable("Vérification en cours sur PR.social")
        }
        if (!okFlag || !verifiedFlag || status.contains("fail") || status.contains("reject")) {
            return@withContext PrCheckResult.Rejected(status.ifBlank { "rejected" }, "Action non validée par PR.social")
        }
        PrCheckResult.Verified("Tâche validée par API PR.social", reward)
    }

    suspend fun ignoreOrder(
        apiToken: String,
        orderId: String,
        accountIdentity: String? = null
    ): Result<Boolean> = withContext(Dispatchers.IO) {
        val sb = StringBuilder("$BASE_URL/ignore?api_token=${encode(sanitizeToken(apiToken))}")
        sb.append("&order_id=").append(encode(orderId))
        val cleanAccount = normalizeAccountIdentity(accountIdentity.orEmpty())
        if (cleanAccount.isNotEmpty()) {
            sb.append("&account_identity=").append(encode(cleanAccount))
        }
        val resp = executeHttp(method = "GET", url = sb.toString(), jsonBody = null)
        resp.map { it.httpCode in 200..299 && it.businessError == null }
    }

    /**
     * Appelle GET /api/v1/cancel pour un lien cassé, supprimé ou privé.
     * Contrairement à /ignore, /cancel signale le lien mort à PR.social.
     */
    suspend fun cancelOrder(
        apiToken: String,
        orderId: String,
        accountIdentity: String? = null
    ): Result<Boolean> = withContext(Dispatchers.IO) {
        val sb = StringBuilder("$BASE_URL/cancel?api_token=${encode(sanitizeToken(apiToken))}")
        sb.append("&order_id=").append(encode(orderId))
        val cleanAccount = normalizeAccountIdentity(accountIdentity.orEmpty())
        if (cleanAccount.isNotEmpty()) {
            sb.append("&account_identity=").append(encode(cleanAccount))
        }
        val resp = executeHttp(method = "GET", url = sb.toString(), jsonBody = null)
        resp.map { it.httpCode in 200..299 && it.businessError == null }
    }

    private data class RawHttpResponse(
        val httpCode: Int,
        val body: String,
        val retryAfterSeconds: Int?,
        val businessError: String?
    )

    private fun executeHttp(method: String, url: String, jsonBody: String?): Result<RawHttpResponse> {
        var conn: HttpURLConnection? = null
        return try {
            conn = (URL(url).openConnection() as HttpURLConnection).apply {
                requestMethod = method
                connectTimeout = CONNECT_TIMEOUT_MS
                readTimeout = READ_TIMEOUT_MS
                setRequestProperty("Accept", "application/json")
                setRequestProperty("User-Agent", "AutoClickPRSocialAndroid/1.0")
                if (jsonBody != null) {
                    doOutput = true
                    setRequestProperty("Content-Type", "application/json; charset=UTF-8")
                }
            }
            if (jsonBody != null) {
                OutputStreamWriter(conn.outputStream, StandardCharsets.UTF_8).use { writer ->
                    writer.write(jsonBody)
                    writer.flush()
                }
            }
            val code = conn.responseCode
            val retryAfter = conn.getHeaderField("Retry-After")?.trim()?.toIntOrNull()
            val stream = if (code in 200..299) conn.inputStream else (conn.errorStream ?: conn.inputStream)
            val body = stream?.let { input ->
                BufferedReader(InputStreamReader(input, StandardCharsets.UTF_8)).use { it.readText() }
            }.orEmpty()
            val businessErr = runCatching {
                val obj = JSONObject(body)
                if (obj.has("error") && !obj.isNull("error")) {
                    obj.optString("error").takeIf { it.isNotBlank() }
                } else {
                    null
                }
            }.getOrNull()

            Result.success(
                RawHttpResponse(
                    httpCode = code,
                    body = body,
                    retryAfterSeconds = retryAfter,
                    businessError = businessErr
                )
            )
        } catch (e: Exception) {
            Result.failure(e)
        } finally {
            conn?.disconnect()
        }
    }

    private fun extractArray(body: String, vararg keys: String): JSONArray {
        val trimmed = body.trim()
        if (trimmed.startsWith("[")) {
            return runCatching { JSONArray(trimmed) }.getOrElse { JSONArray() }
        }
        val obj = runCatching { JSONObject(trimmed) }.getOrNull() ?: return JSONArray()
        val allKeys = listOf(*keys, "response", "result")
        for (key in allKeys) {
            obj.optJSONArray(key)?.let { return it }
        }
        val nested = obj.optJSONObject("response") ?: obj.optJSONObject("data") ?: obj.optJSONObject("result")
        if (nested != null) {
            for (key in keys) {
                nested.optJSONArray(key)?.let { return it }
            }
        }
        return JSONArray()
    }

    private fun normalizeSocialUrl(raw: String): String {
        val trimmed = raw.trim()
        if (trimmed.isEmpty()) return ""
        return if (trimmed.startsWith("http://", ignoreCase = true) ||
            trimmed.startsWith("https://", ignoreCase = true)
        ) {
            trimmed
        } else {
            "https://$trimmed"
        }
    }

    /**
     * Normalise un identifiant social selon les règles PR.social API v1 :
     * - accepte un pseudo brut, @pseudo ou URL de profil Instagram/TikTok
     * - retourne en minuscules sans '@' initial
     */
    fun normalizeAccountIdentity(raw: String): String {
        val trimmed = raw.trim().trim('"', '\'', ' ')
        if (trimmed.isEmpty()) return ""
        val extracted = if (trimmed.contains("instagram.com/", ignoreCase = true) ||
            trimmed.contains("tiktok.com/", ignoreCase = true) ||
            trimmed.contains("x.com/", ignoreCase = true) ||
            trimmed.contains("twitter.com/", ignoreCase = true)
        ) {
            trimmed
                .substringBefore('?')
                .substringBefore('#')
                .trimEnd('/')
                .substringAfterLast('/')
        } else {
            trimmed
        }
        return extracted.trim().removePrefix("@").lowercase(Locale.ROOT)
    }

    private fun extractRetryAfter(body: String, headerRetrySec: Int?): Int? {
        val obj = runCatching { JSONObject(body) }.getOrNull()
        val fromRoot = obj?.optInt("retry_after", -1)?.takeIf { it > 0 }
        val fromConfirm = obj?.optJSONObject("confirm")?.optInt("retry_after", -1)?.takeIf { it > 0 }
        return fromRoot ?: fromConfirm ?: headerRetrySec?.takeIf { it > 0 }
    }

    private fun parseConfirmInfo(body: String, headerRetrySec: Int?): PrConfirmInfo? {
        val obj = runCatching { JSONObject(body) }.getOrNull() ?: return null
        val c = obj.optJSONObject("confirm")
            ?: obj.optJSONObject("response")?.optJSONObject("confirm")
            ?: obj.optJSONObject("data")?.optJSONObject("confirm")
        val source = c ?: return null
        val state = firstNonBlank(source, "state", "status").lowercase(Locale.ROOT)
        val how = firstNonBlank(source, "how", "message", "hint")
        val postUrl = normalizeSocialUrl(firstNonBlank(source, "post_url", "url", "link"))
        val retryAfter = source.optInt("retry_after", headerRetrySec ?: 0).coerceAtLeast(0)
        val until = firstNonBlank(source, "until")
        return PrConfirmInfo(
            state = state,
            how = how,
            postUrl = postUrl,
            retryAfterSec = retryAfter,
            until = until
        )
    }

    private fun sanitizeToken(token: String): String =
        token.trim().trim('"', '\'', ' ')

    private fun firstNonBlank(obj: JSONObject, vararg keys: String): String {
        for (key in keys) {
            if (obj.has(key) && !obj.isNull(key)) {
                val v = obj.optString(key, "").trim()
                if (v.isNotEmpty() && !v.equals("null", ignoreCase = true)) {
                    return v
                }
            }
        }
        return ""
    }

    private val IG_TOKEN_REGEX = Regex("""(?:^|[\s_\-/])ig(?:$|[\s_\-/])""")
    private val TT_TOKEN_REGEX = Regex("""(?:^|[\s_\-/])tt(?:$|[\s_\-/])""")
    private val X_ACTION_REGEX = Regex("""^x\s+(?:follow|like|abonn|suivre|j'aime|repost|retweet)""", RegexOption.IGNORE_CASE)

    private fun inferPlatform(hint: String): ApiPlatform {
        val low = hint.lowercase(Locale.ROOT)
        val trimmedLow = low.trim()
        return when {
            low.contains("instagram") || low.contains("instagr.am") || IG_TOKEN_REGEX.containsMatchIn(low) -> ApiPlatform.INSTAGRAM
            low.contains("tiktok") || low.contains("tik_tok") || low.contains("tik tok") || TT_TOKEN_REGEX.containsMatchIn(low) -> ApiPlatform.TIKTOK
            low.contains("twitter") ||
                low.contains("x.com") ||
                low.contains("x/twitter") ||
                low.contains("twitter/x") ||
                trimmedLow == "x" ||
                X_ACTION_REGEX.containsMatchIn(trimmedLow) -> ApiPlatform.TWITTER
            else -> ApiPlatform.OTHER
        }
    }

    private fun inferTaskKind(hint: String): ApiTaskKind {
        val low = hint.lowercase(Locale.ROOT)
        return when {
            low.contains("comment") || low.contains("share") || low.contains("repost") -> ApiTaskKind.OTHER
            low.contains("like") || low.contains("j'aime") || low.contains("aime") -> ApiTaskKind.LIKE
            low.contains("follow") || low.contains("subscrib") || low.contains("abonn") || low.contains("suivre") ->
                ApiTaskKind.FOLLOW
            else -> ApiTaskKind.OTHER
        }
    }

    private fun translateApiError(rawCode: String): String {
        val low = rawCode.lowercase(Locale.ROOT)
        return when {
            low.contains("invalid") && low.contains("token") -> "Jeton API PR.social (prsa_...) invalide."
            low.contains("not_confirmed") || low.contains("unconfirmed") ->
                "Compte non confirmé : PR.social exige 1 premier J'aime pour activer ce compte."
            low.contains("account_check_pending") ->
                "Vérification qualité du profil en cours sur PR.social."
            low.contains("check_failed") ->
                "Vérification qualité du compte refusée par PR.social (profil privé ou incomplet)."
            low.contains("service_not_for_software") ->
                "Service non ouvert à l'API automatique."
            low.contains("service_id_invalid") ->
                "Service inactif ou invalide."
            low.contains("platform_not_allowed") ->
                "Ce réseau n'est pas autorisé sur votre clé API."
            low.contains("account_limit") ->
                "Cadence atteinte pour ce compte ($rawCode)."
            low.contains("account_paused") ->
                "Repos temporaire du compte Instagram après actions non détectées."
            low.contains("confirm_unavailable") ->
                "Aucun post de confirmation disponible pour le moment."
            low.contains("order_not_taken") ->
                "Assignation expirée (TTL 600s) ou déjà libérée."
            low.contains("completion_not_registered") ->
                "Tâche déjà terminée ou annulée par le client."
            low.contains("unlinked") ->
                "Compte dissocié de votre clé API PR.social."
            low.contains("banned") || low.contains("blocked") ->
                "Compte bloqué ou suspendu sur PR.social."
            low.contains("on_site") ->
                "Ce compte est déjà lié à votre profil principal pr.social."
            low.contains("taken") ->
                "Ce compte est déjà lié à une autre clé API PR.social."
            low.contains("no_order") || low.contains("no order") || low.contains("empty") ->
                "Aucune tâche disponible sur ce service."
            low.contains("account") && low.contains("not_found") ->
                "Compte social introuvable dans votre flotte PR.social."
            low.contains("flood") ->
                "Cadence API atteinte (flood) — respect de retry_after."
            low.contains("pause") || low.contains("limit") || low.contains("cooldown") || low.contains("pacing") ->
                "Pause/limite temporaire PR.social ($rawCode)."
            low.contains("not_done") || low.contains("not_follow") || low.contains("not_like") ->
                "Action sociale non détectée par PR.social."
            low.contains("service_unavailable") || low.contains("maintenance") ->
                "API PR.social temporairement indisponible / en maintenance."
            else -> "PR.social API : $rawCode"
        }
    }

    private fun encode(value: String): String =
        URLEncoder.encode(value, StandardCharsets.UTF_8.name())
}
