package com.keyfall.app.data

import androidx.compose.runtime.Immutable
import com.keyfall.app.util.AppLog
import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import java.io.ByteArrayOutputStream
import java.io.InputStream
import java.net.HttpURLConnection
import java.net.URI
import java.net.URL
import java.util.Locale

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
    internal const val MAX_RESPONSE_BYTES = 256 * 1024

    private val TRUSTED_UPDATE_HOSTS = setOf(
        "github.com",
        "api.github.com",
        "objects.githubusercontent.com",
        "release-assets.githubusercontent.com",
    )

    private val json = Json {
        ignoreUnknownKeys = true
    }

    fun isTrustedUpdateUrl(url: String): Boolean {
        val trimmed = url.trim()
        if (trimmed.isEmpty() || trimmed.contains('\\')) return false
        return try {
            val uri = URI(trimmed)
            val scheme = uri.scheme ?: return false
            if (!scheme.equals("https", ignoreCase = true)) return false
            if (uri.rawUserInfo != null) return false
            val port = uri.port
            if (port != -1 && port != 443) return false
            val host = uri.host?.lowercase(Locale.ROOT) ?: return false
            host in TRUSTED_UPDATE_HOSTS
        } catch (_: Exception) {
            false
        }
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
            val finalUrl = conn.url?.toString()
            if (finalUrl == null || !isTrustedUpdateUrl(finalUrl)) {
                AppLog.w(TAG, "Blocked untrusted update API redirect: $finalUrl")
                return null
            }
            if (conn.contentLengthLong > MAX_RESPONSE_BYTES) {
                AppLog.w(TAG, "Rejected oversized update response: contentLength=${conn.contentLengthLong}")
                return null
            }

            val body = conn.inputStream.use { readUtf8Bounded(it, MAX_RESPONSE_BYTES) }
            if (body == null) {
                AppLog.w(TAG, "Rejected update response exceeding $MAX_RESPONSE_BYTES bytes")
                return null
            }
            parseReleaseResponse(body = body, currentVersion = currentVersion)
        } catch (e: Exception) {
            AppLog.w(TAG, "Update check failed for currentVersion=$currentVersion", e)
            null
        } finally {
            conn?.disconnect()
        }
    }

    internal fun readUtf8Bounded(input: InputStream, maxBytes: Int = MAX_RESPONSE_BYTES): String? {
        val buffer = ByteArray(8 * 1024)
        val output = ByteArrayOutputStream(minOf(maxBytes, buffer.size))
        var totalRead = 0
        while (true) {
            val remaining = maxBytes - totalRead
            val toRead = minOf(buffer.size, remaining + 1)
            val count = input.read(buffer, 0, toRead)
            if (count < 0) break
            totalRead += count
            if (totalRead > maxBytes) {
                return null
            }
            output.write(buffer, 0, count)
        }
        return output.toString(Charsets.UTF_8.name())
    }

    internal fun parseReleaseResponse(body: String, currentVersion: String): AppUpdateInfo? {
        val release = json.decodeFromString(GitHubReleaseDto.serializer(), body)
        val tagName = release.tagName.trim()
        if (tagName.isEmpty()) return null

        if (!isNewerVersion(remoteTag = tagName, currentVersion = currentVersion)) {
            return null
        }

        val htmlUrl = release.htmlUrl.trim().takeIf(::isTrustedUpdateUrl) ?: FALLBACK_RELEASES_URL
        val apkUrl = release.assets
            .firstOrNull { asset ->
                asset.name.endsWith(".apk", ignoreCase = true) &&
                    isTrustedUpdateUrl(asset.browserDownloadUrl)
            }
            ?.browserDownloadUrl
            ?.trim()

        val displayVersion = if (tagName.startsWith("v", ignoreCase = true)) tagName else "v$tagName"
        return AppUpdateInfo(
            latestVersion = displayVersion,
            downloadUrl = apkUrl ?: htmlUrl,
        )
    }

    internal fun isNewerVersion(remoteTag: String, currentVersion: String): Boolean {
        val remote = parseVersion(remoteTag) ?: return false
        val current = parseVersion(currentVersion) ?: return false
        val maxLen = maxOf(remote.core.size, current.core.size)
        for (i in 0 until maxLen) {
            val r = remote.core.getOrElse(i) { 0 }
            val c = current.core.getOrElse(i) { 0 }
            if (r != c) return r > c
        }
        return comparePreRelease(remote.preRelease, current.preRelease) > 0
    }

    private data class ParsedVersion(
        val core: List<Int>,
        val preRelease: List<String>,
    )

    private fun parseVersion(raw: String): ParsedVersion? {
        val withoutBuild = raw.trim().removePrefix("v").removePrefix("V").substringBefore('+')
        if (withoutBuild.isEmpty()) return null
        val hasPreRelease = withoutBuild.contains('-')
        val corePart = withoutBuild.substringBefore('-')
        val prePart = if (hasPreRelease) withoutBuild.substringAfter('-') else ""
        if (corePart.isEmpty()) return null
        val core = corePart.split('.').map { segment ->
            segment.toIntOrNull()?.takeIf { it >= 0 } ?: return null
        }
        if (hasPreRelease && prePart.isBlank()) return null
        val preTokens = if (hasPreRelease) tokenizePreRelease(prePart) else emptyList()
        if (hasPreRelease && preTokens.isEmpty()) return null
        return ParsedVersion(core = core, preRelease = preTokens)
    }

    private fun tokenizePreRelease(rawPre: String): List<String> {
        val tokens = mutableListOf<String>()
        for (part in rawPre.split('.', '-')) {
            val lower = part.trim().lowercase(Locale.ROOT)
            if (lower.isEmpty()) continue
            var i = 0
            while (i < lower.length) {
                val isDigit = lower[i] in '0'..'9'
                var j = i + 1
                while (j < lower.length && (lower[j] in '0'..'9') == isDigit) {
                    j++
                }
                tokens += lower.substring(i, j)
                i = j
            }
        }
        return tokens
    }

    private fun comparePreRelease(remote: List<String>, current: List<String>): Int {
        if (remote.isEmpty() && current.isEmpty()) return 0
        if (remote.isEmpty()) return 1
        if (current.isEmpty()) return -1

        val minLen = minOf(remote.size, current.size)
        for (i in 0 until minLen) {
            val r = remote[i]
            val c = current[i]
            if (r == c) continue
            val rNum = r.toLongOrNull()
            val cNum = c.toLongOrNull()
            return when {
                rNum != null && cNum != null -> rNum.compareTo(cNum)
                rNum != null -> -1
                cNum != null -> 1
                else -> r.compareTo(c)
            }
        }
        return remote.size.compareTo(current.size)
    }
}
