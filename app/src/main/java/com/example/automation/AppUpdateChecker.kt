package com.example.automation

import android.content.Context
import com.example.BuildConfig
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.withContext
import org.json.JSONObject
import java.net.HttpURLConnection
import java.net.URL

/**
 * Vérifie automatiquement la dernière release publique sur GitHub (JimTeddy635/AUTO)
 * et conserve l'état d'une mise à jour obligatoire tant que la version installée est inférieure.
 */
object AppUpdateChecker {

    private const val RELEASES_API_URL = "https://api.github.com/repos/JimTeddy635/AUTO/releases/latest"
    const val RELEASES_PAGE_URL = "https://github.com/JimTeddy635/AUTO/releases"

    private const val PREFS_NAME = "app_update_gate"
    private const val KEY_PENDING_VERSION = "pending_latest_version"
    private const val KEY_PENDING_URL = "pending_download_url"
    private const val KEY_PENDING_SIZE = "pending_apk_size_mb"
    private const val KEY_LAST_CHECK_WALL_MS = "last_check_wall_ms"
    private const val CHECK_CACHE_WINDOW_MS = 20_000L

    data class PendingUpdate(
        val currentVersion: String,
        val latestVersion: String,
        val downloadUrl: String,
        val apkSizeMb: String?
    )

    sealed interface UpdateCheckResult {
        data class UpdateAvailable(
            val currentVersion: String,
            val latestVersion: String,
            val downloadUrl: String,
            val apkSizeMb: String?
        ) : UpdateCheckResult

        data class UpToDate(
            val currentVersion: String,
            val latestVersion: String
        ) : UpdateCheckResult

        data class Error(val message: String) : UpdateCheckResult
    }

    private val _pendingUpdate = MutableStateFlow<PendingUpdate?>(null)
    val pendingUpdate: StateFlow<PendingUpdate?> = _pendingUpdate.asStateFlow()

    /**
     * Retourne la mise à jour obligatoire en cache si elle est encore plus récente que
     * la version actuellement installée, sinon nettoie le cache automatiquement.
     */
    fun getPendingUpdate(context: Context): PendingUpdate? {
        val currentVersion = normalizeVersion(BuildConfig.VERSION_NAME)
        val prefs = context.applicationContext.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
        val storedVersion = prefs.getString(KEY_PENDING_VERSION, null)?.let(::normalizeVersion).orEmpty()
        val storedUrl = prefs.getString(KEY_PENDING_URL, null).orEmpty()
        val storedSize = prefs.getString(KEY_PENDING_SIZE, null)?.takeIf { it.isNotBlank() }

        if (storedVersion.isNotBlank() && isNewerVersion(storedVersion, currentVersion)) {
            val resolved = PendingUpdate(
                currentVersion = currentVersion,
                latestVersion = storedVersion,
                downloadUrl = storedUrl.ifBlank { RELEASES_PAGE_URL },
                apkSizeMb = storedSize
            )
            _pendingUpdate.value = resolved
            return resolved
        }

        if (storedVersion.isNotBlank()) {
            prefs.edit()
                .remove(KEY_PENDING_VERSION)
                .remove(KEY_PENDING_URL)
                .remove(KEY_PENDING_SIZE)
                .apply()
        }
        _pendingUpdate.value = null
        return null
    }

    private fun savePendingUpdate(context: Context?, update: PendingUpdate) {
        _pendingUpdate.value = update
        if (context == null) return
        context.applicationContext.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
            .edit()
            .putString(KEY_PENDING_VERSION, update.latestVersion)
            .putString(KEY_PENDING_URL, update.downloadUrl)
            .putString(KEY_PENDING_SIZE, update.apkSizeMb ?: "")
            .putLong(KEY_LAST_CHECK_WALL_MS, System.currentTimeMillis())
            .apply()
    }

    private fun clearPendingUpdate(context: Context?) {
        _pendingUpdate.value = null
        if (context == null) return
        context.applicationContext.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
            .edit()
            .remove(KEY_PENDING_VERSION)
            .remove(KEY_PENDING_URL)
            .remove(KEY_PENDING_SIZE)
            .putLong(KEY_LAST_CHECK_WALL_MS, System.currentTimeMillis())
            .apply()
    }

    suspend fun checkLatestRelease(
        context: Context? = null,
        force: Boolean = true
    ): UpdateCheckResult = withContext(Dispatchers.IO) {
        val currentVersion = normalizeVersion(BuildConfig.VERSION_NAME)
        val cached = if (context != null) getPendingUpdate(context) else _pendingUpdate.value

        if (!force && context != null) {
            val prefs = context.applicationContext.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
            val lastCheckMs = prefs.getLong(KEY_LAST_CHECK_WALL_MS, 0L)
            val elapsedMs = System.currentTimeMillis() - lastCheckMs
            if (elapsedMs in 0 until CHECK_CACHE_WINDOW_MS) {
                return@withContext if (cached != null) {
                    UpdateCheckResult.UpdateAvailable(
                        currentVersion = cached.currentVersion,
                        latestVersion = cached.latestVersion,
                        downloadUrl = cached.downloadUrl,
                        apkSizeMb = cached.apkSizeMb
                    )
                } else {
                    UpdateCheckResult.UpToDate(
                        currentVersion = currentVersion,
                        latestVersion = currentVersion
                    )
                }
            }
        }

        var conn: HttpURLConnection? = null
        try {
            val url = URL(RELEASES_API_URL)
            conn = (url.openConnection() as HttpURLConnection).apply {
                requestMethod = "GET"
                connectTimeout = 7000
                readTimeout = 7000
                setRequestProperty("Accept", "application/vnd.github+json")
                setRequestProperty("User-Agent", "AutoClickVideo-Android")
            }

            val code = conn.responseCode
            if (code !in 200..299) {
                return@withContext if (code == 404) {
                    UpdateCheckResult.Error("Aucune release publique trouvée pour le moment.")
                } else {
                    UpdateCheckResult.Error("Impossible de vérifier la mise à jour (code $code).")
                }
            }

            val body = conn.inputStream.bufferedReader().use { it.readText() }
            val json = JSONObject(body)
            val tag = json.optString("tag_name").ifBlank { json.optString("name") }
            val latestVersion = normalizeVersion(tag)
            val htmlUrl = json.optString("html_url").ifBlank { RELEASES_PAGE_URL }

            val assets = json.optJSONArray("assets")
            var apkUrl: String? = null
            var apkSizeBytes = 0L
            if (assets != null) {
                for (i in 0 until assets.length()) {
                    val asset = assets.optJSONObject(i) ?: continue
                    val name = asset.optString("name").lowercase()
                    if (name.endsWith(".apk")) {
                        apkUrl = asset.optString("browser_download_url").takeIf { it.isNotBlank() }
                        apkSizeBytes = asset.optLong("size", 0L)
                        break
                    }
                }
            }

            if (isNewerVersion(latestVersion, currentVersion)) {
                val sizeLabel = if (apkSizeBytes > 0L) {
                    String.format(java.util.Locale.FRANCE, "%.1f Mo", apkSizeBytes / (1024.0 * 1024.0))
                } else {
                    null
                }
                val resolvedUrl = apkUrl ?: htmlUrl
                savePendingUpdate(
                    context = context,
                    update = PendingUpdate(
                        currentVersion = currentVersion,
                        latestVersion = latestVersion,
                        downloadUrl = resolvedUrl,
                        apkSizeMb = sizeLabel
                    )
                )
                UpdateCheckResult.UpdateAvailable(
                    currentVersion = currentVersion,
                    latestVersion = latestVersion,
                    downloadUrl = resolvedUrl,
                    apkSizeMb = sizeLabel
                )
            } else {
                clearPendingUpdate(context)
                UpdateCheckResult.UpToDate(
                    currentVersion = currentVersion,
                    latestVersion = latestVersion.ifBlank { currentVersion }
                )
            }
        } catch (_: Exception) {
            UpdateCheckResult.Error("Connexion impossible pour vérifier les mises à jour.")
        } finally {
            conn?.disconnect()
        }
    }

    private fun normalizeVersion(raw: String): String =
        raw.trim().removePrefix("v").removePrefix("V").trim()

    internal fun isNewerVersion(latest: String, current: String): Boolean {
        val latestParts = latest.split(".").mapNotNull { it.filter(Char::isDigit).toIntOrNull() }
        val currentParts = current.split(".").mapNotNull { it.filter(Char::isDigit).toIntOrNull() }
        if (latestParts.isEmpty()) return false
        val maxLen = maxOf(latestParts.size, currentParts.size)
        for (i in 0 until maxLen) {
            val l = latestParts.getOrElse(i) { 0 }
            val c = currentParts.getOrElse(i) { 0 }
            if (l != c) return l > c
        }
        return false
    }
}
