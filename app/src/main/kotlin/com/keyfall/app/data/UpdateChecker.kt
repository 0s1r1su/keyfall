package com.keyfall.app.data

import androidx.compose.runtime.Immutable
import com.keyfall.app.util.AppLog
import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import java.net.HttpURLConnection
import java.net.URL

@Immutable
data class AppUpdateInfo(
    val latestVersion: String,
    val downloadUrl: String,
)

@Serializable
private data class GitHubAssetDto(
    val name: String = "",
    @SerialName("browser_download_url") val browserDownloadUrl: String = "",
)

@Serializable
private data class GitHubReleaseDto(
    @SerialName("tag_name") val tagName: String = "",
    @SerialName("html_url") val htmlUrl: String = "",
    val assets: List<GitHubAssetDto> = emptyList(),
)

/**
 * Lightweight, zero-dependency GitHub Releases update checker for Keyfall.
 * Fails cleanly via [AppLog.w] when offline or rate-limited.
 */
object UpdateChecker {

    private const val TAG = "UpdateChecker"
    private const val RELEASES_API_URL = "https://api.github.com/repos/0s1r1su/keyfall/releases/latest"
    private const val FALLBACK_RELEASES_URL = "https://github.com/0s1r1su/keyfall/releases/latest"

    private val json = Json {
        ignoreUnknownKeys = true
    }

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
            parseReleaseResponse(body = body, currentVersion = currentVersion)
        } catch (e: Exception) {
            AppLog.w(TAG, "Update check failed for currentVersion=$currentVersion", e)
            null
        } finally {
            conn?.disconnect()
        }
    }

    internal fun parseReleaseResponse(body: String, currentVersion: String): AppUpdateInfo? {
        val release = json.decodeFromString(GitHubReleaseDto.serializer(), body)
        val tagName = release.tagName.trim()
        if (tagName.isEmpty()) return null

        if (!isNewerVersion(remoteTag = tagName, currentVersion = currentVersion)) {
            return null
        }

        val htmlUrl = release.htmlUrl.ifBlank { FALLBACK_RELEASES_URL }
        val apkUrl = release.assets
            .firstOrNull { asset ->
                asset.name.endsWith(".apk", ignoreCase = true) && asset.browserDownloadUrl.isNotBlank()
            }
            ?.browserDownloadUrl

        val displayVersion = if (tagName.startsWith("v", ignoreCase = true)) tagName else "v$tagName"
        return AppUpdateInfo(
            latestVersion = displayVersion,
            downloadUrl = apkUrl ?: htmlUrl,
        )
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
