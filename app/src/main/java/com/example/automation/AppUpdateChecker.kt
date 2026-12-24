package com.example.automation

import com.example.BuildConfig
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import org.json.JSONObject
import java.net.HttpURLConnection
import java.net.URL

/**
 * Vérifie la dernière release publique sur GitHub (JimTeddy635/AUTO)
 * pour proposer un lien direct de téléchargement de mise à jour sans permission spéciale.
 */
object AppUpdateChecker {

    private const val RELEASES_API_URL = "https://api.github.com/repos/JimTeddy635/AUTO/releases/latest"
    const val RELEASES_PAGE_URL = "https://github.com/JimTeddy635/AUTO/releases"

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

    suspend fun checkLatestRelease(): UpdateCheckResult = withContext(Dispatchers.IO) {
        val currentVersion = normalizeVersion(BuildConfig.VERSION_NAME)
        var conn: HttpURLConnection? = null
        try {
            val url = URL(RELEASES_API_URL)
            conn = (url.openConnection() as HttpURLConnection).apply {
                requestMethod = "GET"
                connectTimeout = 8000
                readTimeout = 8000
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
                UpdateCheckResult.UpdateAvailable(
                    currentVersion = currentVersion,
                    latestVersion = latestVersion,
                    downloadUrl = apkUrl ?: htmlUrl,
                    apkSizeMb = sizeLabel
                )
            } else {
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
