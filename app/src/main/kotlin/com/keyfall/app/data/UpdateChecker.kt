package com.keyfall.app.data

import org.json.JSONObject
import java.net.HttpURLConnection
import java.net.URL

data class AppUpdateInfo(
    val latestVersion: String,
    val downloadUrl: String,
)

/**
 * Lightweight, zero-dependency GitHub Releases update checker for Keyfall.
 * Fails silently when offline or rate-limited.
 */
object UpdateChecker {

    private const val RELEASES_API_URL = "https://api.github.com/repos/0s1r1su/keyfall/releases/latest"

    fun checkLatestRelease(currentVersion: String): AppUpdateInfo? {
        var conn: HttpURLConnection? = null
        return try {
            conn = (URL(RELEASES_API_URL).openConnection() as HttpURLConnection).apply {
                requestMethod = "GET"
                connectTimeout = 4000
                readTimeout = 4000
                setRequestProperty("Accept", "application/vnd.github+json")
                setRequestProperty("User-Agent", "Keyfall-Android/$currentVersion")
            }
            if (conn.responseCode != HttpURLConnection.HTTP_OK) return null

            val body = conn.inputStream.bufferedReader().use { it.readText() }
            val json = JSONObject(body)
            val tagName = json.optString("tag_name", "").trim()
            if (tagName.isEmpty()) return null

            if (!isNewerVersion(remoteTag = tagName, currentVersion = currentVersion)) {
                return null
            }

            val htmlUrl = json.optString("html_url", "https://github.com/0s1r1su/keyfall/releases/latest")
            var apkUrl: String? = null
            val assets = json.optJSONArray("assets")
            if (assets != null) {
                for (i in 0 until assets.length()) {
                    val asset = assets.optJSONObject(i) ?: continue
                    val name = asset.optString("name", "")
                    if (name.endsWith(".apk", ignoreCase = true)) {
                        apkUrl = asset.optString("browser_download_url").takeIf { it.isNotBlank() }
                        break
                    }
                }
            }

            val displayVersion = if (tagName.startsWith("v", ignoreCase = true)) tagName else "v$tagName"
            AppUpdateInfo(
                latestVersion = displayVersion,
                downloadUrl = apkUrl ?: htmlUrl,
            )
        } catch (_: Exception) {
            null
        } finally {
            conn?.disconnect()
        }
    }

    internal fun isNewerVersion(remoteTag: String, currentVersion: String): Boolean {
        val remoteParts = parseVersionParts(remoteTag)
        val currentParts = parseVersionParts(currentVersion)
        if (remoteParts.isEmpty() || currentParts.isEmpty()) return false
        val maxLen = maxOf(remoteParts.size, currentParts.size)
        for (i in 0 until maxLen) {
            val r = remoteParts.getOrElse(i) { 0 }
            val c = currentParts.getOrElse(i) { 0 }
            if (r != c) return r > c
        }
        return false
    }

    private fun parseVersionParts(raw: String): List<Int> {
        val cleaned = raw.trim().removePrefix("v").removePrefix("V").substringBefore('-')
        return cleaned.split('.').mapNotNull { it.toIntOrNull() }
    }
}
