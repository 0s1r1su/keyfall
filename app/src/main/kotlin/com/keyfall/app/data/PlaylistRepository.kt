package com.keyfall.app.data

import android.content.Context
import com.keyfall.app.game.Track
import java.io.File
import java.util.UUID

data class CustomPlaylist(
    val id: String,
    val name: String,
    val trackIds: List<String>,
    val createdAtMs: Long = System.currentTimeMillis(),
)

/**
 * Pure-Kotlin JSON persistence for custom track playlists.
 * Uses zero Android (`android.*`) or `org.json` dependencies so JVM unit tests run directly.
 */
class PlaylistStore(private val storageFile: File) {

    private val lock = Any()

    fun loadAll(): List<CustomPlaylist> = synchronized(lock) {
        if (!storageFile.exists()) return emptyList()
        return try {
            val raw = storageFile.readText()
            if (raw.isBlank()) emptyList() else PlaylistJsonCodec.decodeList(raw)
        } catch (_: Exception) {
            emptyList()
        }
    }

    fun create(name: String, trackIds: List<String>): CustomPlaylist = synchronized(lock) {
        val cleanName = name.trim().ifBlank { "Плейлист" }
        val cleanTrackIds = trackIds.filter { it.isNotBlank() }
        val playlist = CustomPlaylist(
            id = "pl_${UUID.randomUUID().toString().take(8)}",
            name = cleanName,
            trackIds = cleanTrackIds,
            createdAtMs = System.currentTimeMillis(),
        )
        val current = loadAll().toMutableList()
        current.add(playlist)
        saveAllLocked(current)
        playlist
    }

    fun update(playlist: CustomPlaylist) = synchronized(lock) {
        val current = loadAll().toMutableList()
        val idx = current.indexOfFirst { it.id == playlist.id }
        val sanitized = playlist.copy(
            name = playlist.name.trim().ifBlank { "Плейлист" },
            trackIds = playlist.trackIds.filter { it.isNotBlank() },
        )
        if (idx >= 0) {
            current[idx] = sanitized
            saveAllLocked(current)
        }
    }

    fun delete(playlistId: String) = synchronized(lock) {
        val current = loadAll()
        val filtered = current.filterNot { it.id == playlistId }
        if (filtered.size != current.size) {
            saveAllLocked(filtered)
        }
    }

    /**
     * Removes deleted track IDs from all playlists and drops playlists that become empty.
     */
    fun pruneDeletedTracks(validTrackIds: Set<String>): List<CustomPlaylist> = synchronized(lock) {
        val current = loadAll()
        val pruned = current.mapNotNull { playlist ->
            val remainingIds = playlist.trackIds.filter { it in validTrackIds }
            if (remainingIds.isEmpty()) null else playlist.copy(trackIds = remainingIds)
        }
        if (pruned != current) {
            saveAllLocked(pruned)
        }
        pruned
    }

    fun resolveTracks(playlist: CustomPlaylist, allCustomTracks: List<Track>): List<Track> {
        if (playlist.trackIds.isEmpty() || allCustomTracks.isEmpty()) return emptyList()
        val tracksById = allCustomTracks.associateBy { it.id }
        return playlist.trackIds.mapNotNull { tracksById[it] }
    }

    private fun saveAllLocked(playlists: List<CustomPlaylist>) {
        storageFile.parentFile?.mkdirs()
        storageFile.writeText(PlaylistJsonCodec.encodeList(playlists))
    }
}

class PlaylistRepository(context: Context) {

    private val store = PlaylistStore(File(context.filesDir, "custom_tracks/playlists.json"))

    fun loadAll(): List<CustomPlaylist> = store.loadAll()

    fun create(name: String, trackIds: List<String>): CustomPlaylist = store.create(name, trackIds)

    fun update(playlist: CustomPlaylist) = store.update(playlist)

    fun delete(playlistId: String) = store.delete(playlistId)

    fun pruneDeletedTracks(validTrackIds: Set<String>): List<CustomPlaylist> =
        store.pruneDeletedTracks(validTrackIds)

    fun resolveTracks(playlist: CustomPlaylist, allCustomTracks: List<Track>): List<Track> =
        store.resolveTracks(playlist, allCustomTracks)
}

private object PlaylistJsonCodec {

    fun encodeList(playlists: List<CustomPlaylist>): String {
        val sb = StringBuilder(playlists.size * 128 + 8)
        sb.append('[')
        playlists.forEachIndexed { idx, playlist ->
            if (idx > 0) sb.append(',')
            sb.append('{')
            sb.append("\"id\":").append(escapeString(playlist.id)).append(',')
            sb.append("\"name\":").append(escapeString(playlist.name)).append(',')
            sb.append("\"trackIds\":[")
            playlist.trackIds.forEachIndexed { tIdx, trackId ->
                if (tIdx > 0) sb.append(',')
                sb.append(escapeString(trackId))
            }
            sb.append("],")
            sb.append("\"createdAtMs\":").append(playlist.createdAtMs)
            sb.append('}')
        }
        sb.append(']')
        return sb.toString()
    }

    fun decodeList(json: String): List<CustomPlaylist> {
        val parser = JsonParser(json)
        val root = parser.parseValue() as? List<*> ?: return emptyList()
        parser.skipWhitespace()
        if (!parser.isAtEnd()) {
            // Ignore trailing whitespace only; malformed trailing tokens return emptyList
            return emptyList()
        }
        val result = ArrayList<CustomPlaylist>(root.size)
        for (item in root) {
            val obj = item as? Map<*, *> ?: continue
            val id = (obj["id"] as? String)?.takeIf { it.isNotBlank() } ?: continue
            val name = (obj["name"] as? String)?.takeIf { it.isNotBlank() } ?: "Плейлист"
            val rawTrackIds = obj["trackIds"] as? List<*> ?: emptyList<Any?>()
            val trackIds = rawTrackIds.mapNotNull { (it as? String)?.takeIf { s -> s.isNotBlank() } }
            val createdAtMs = (obj["createdAtMs"] as? Number)?.toLong() ?: 0L
            result.add(
                CustomPlaylist(
                    id = id,
                    name = name,
                    trackIds = trackIds,
                    createdAtMs = createdAtMs,
                )
            )
        }
        return result
    }

    private fun escapeString(value: String): String {
        val sb = StringBuilder(value.length + 8)
        sb.append('"')
        for (ch in value) {
            when (ch) {
                '"' -> sb.append("\\\"")
                '\\' -> sb.append("\\\\")
                '\b' -> sb.append("\\b")
                '\u000C' -> sb.append("\\f")
                '\n' -> sb.append("\\n")
                '\r' -> sb.append("\\r")
                '\t' -> sb.append("\\t")
                else -> if (ch.code < 0x20) {
                    sb.append("\\u")
                    sb.append(ch.code.toString(16).padStart(4, '0'))
                } else {
                    sb.append(ch)
                }
            }
        }
        sb.append('"')
        return sb.toString()
    }

    private class JsonParser(private val input: String) {
        private var pos = 0

        fun isAtEnd(): Boolean = pos >= input.length

        fun skipWhitespace() {
            while (pos < input.length) {
                val c = input[pos]
                if (c == ' ' || c == '\t' || c == '\n' || c == '\r') {
                    pos++
                } else {
                    break
                }
            }
        }

        fun parseValue(): Any? {
            skipWhitespace()
            if (pos >= input.length) throw IllegalArgumentException("Unexpected end of JSON")
            return when (val ch = input[pos]) {
                '{' -> parseObject()
                '[' -> parseArray()
                '"' -> parseString()
                't' -> parseLiteral("true", true)
                'f' -> parseLiteral("false", false)
                'n' -> parseLiteral("null", null)
                '-', in '0'..'9' -> parseNumber()
                else -> throw IllegalArgumentException("Unexpected char '$ch' at $pos")
            }
        }

        private fun parseObject(): Map<String, Any?> {
            expect('{')
            skipWhitespace()
            val map = LinkedHashMap<String, Any?>()
            if (peek('}')) {
                pos++
                return map
            }
            while (true) {
                skipWhitespace()
                if (!peek('"')) throw IllegalArgumentException("Expected object key at $pos")
                val key = parseString()
                skipWhitespace()
                expect(':')
                val value = parseValue()
                map[key] = value
                skipWhitespace()
                when {
                    peek(',') -> pos++
                    peek('}') -> {
                        pos++
                        return map
                    }
                    else -> throw IllegalArgumentException("Expected ',' or '}' at $pos")
                }
            }
        }

        private fun parseArray(): List<Any?> {
            expect('[')
            skipWhitespace()
            val list = ArrayList<Any?>()
            if (peek(']')) {
                pos++
                return list
            }
            while (true) {
                list.add(parseValue())
                skipWhitespace()
                when {
                    peek(',') -> pos++
                    peek(']') -> {
                        pos++
                        return list
                    }
                    else -> throw IllegalArgumentException("Expected ',' or ']' at $pos")
                }
            }
        }

        private fun parseString(): String {
            expect('"')
            val sb = StringBuilder()
            while (pos < input.length) {
                val ch = input[pos++]
                when (ch) {
                    '"' -> return sb.toString()
                    '\\' -> {
                        if (pos >= input.length) throw IllegalArgumentException("Unterminated escape")
                        when (val esc = input[pos++]) {
                            '"' -> sb.append('"')
                            '\\' -> sb.append('\\')
                            '/' -> sb.append('/')
                            'b' -> sb.append('\b')
                            'f' -> sb.append('\u000C')
                            'n' -> sb.append('\n')
                            'r' -> sb.append('\r')
                            't' -> sb.append('\t')
                            'u' -> {
                                if (pos + 4 > input.length) {
                                    throw IllegalArgumentException("Invalid unicode escape")
                                }
                                val hex = input.substring(pos, pos + 4)
                                pos += 4
                                sb.append(hex.toInt(16).toChar())
                            }
                            else -> throw IllegalArgumentException("Unknown escape \\$esc")
                        }
                    }
                    else -> sb.append(ch)
                }
            }
            throw IllegalArgumentException("Unterminated string")
        }

        private fun parseNumber(): Number {
            val start = pos
            if (peek('-')) pos++
            while (pos < input.length && input[pos] in '0'..'9') pos++
            var isFloat = false
            if (pos < input.length && input[pos] == '.') {
                isFloat = true
                pos++
                while (pos < input.length && input[pos] in '0'..'9') pos++
            }
            if (pos < input.length && (input[pos] == 'e' || input[pos] == 'E')) {
                isFloat = true
                pos++
                if (pos < input.length && (input[pos] == '+' || input[pos] == '-')) pos++
                while (pos < input.length && input[pos] in '0'..'9') pos++
            }
            val token = input.substring(start, pos)
            return if (isFloat) token.toDouble() else token.toLong()
        }

        private fun parseLiteral(expected: String, result: Any?): Any? {
            if (!input.startsWith(expected, pos)) {
                throw IllegalArgumentException("Expected '$expected' at $pos")
            }
            pos += expected.length
            return result
        }

        private fun peek(ch: Char): Boolean = pos < input.length && input[pos] == ch

        private fun expect(ch: Char) {
            if (pos >= input.length || input[pos] != ch) {
                throw IllegalArgumentException("Expected '$ch' at $pos")
            }
            pos++
        }
    }
}
