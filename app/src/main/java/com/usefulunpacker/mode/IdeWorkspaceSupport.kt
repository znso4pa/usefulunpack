package com.usefulunpacker

import org.json.JSONArray
import java.io.File

internal const val IDE_RECENT_WORKSPACES_MAX = 6
internal const val IDE_NEW_FILE_NAME_MAX = 120

/** Upserts [added] at the front of the recent-workspace list and bounds its size. */
internal fun updateRecentWorkspaces(
    current: List<String>,
    added: String,
    max: Int = IDE_RECENT_WORKSPACES_MAX,
): List<String> {
    require(max > 0)
    val normalized = added.trim()
    if (normalized.isEmpty()) return current.map { it.trim() }.filter { it.isNotEmpty() }.distinct().take(max)
    return (listOf(normalized) + current.map { it.trim() }.filter { it.isNotEmpty() && it != normalized })
        .distinct()
        .take(max)
}

internal fun parseRecentWorkspaces(raw: String?): List<String> {
    if (raw.isNullOrBlank()) return emptyList()
    return try {
        val array = JSONArray(raw)
        buildList {
            for (index in 0 until minOf(array.length(), IDE_RECENT_WORKSPACES_MAX)) {
                if (array.isNull(index)) continue
                val raw = array.opt(index) as? String ?: continue
                val value = raw.trim()
                if (value.isNotEmpty() && value !in this) add(value)
            }
        }
    } catch (_: Exception) {
        emptyList()
    }
}

internal fun encodeRecentWorkspaces(list: List<String>): String {
    val array = JSONArray()
    for (value in list.map { it.trim() }.filter { it.isNotEmpty() }.distinct().take(IDE_RECENT_WORKSPACES_MAX)) {
        array.put(value)
    }
    return array.toString()
}

internal fun ideEntryNameMatches(name: String, query: String): Boolean {
    val q = query.trim().lowercase()
    return q.isEmpty() || name.lowercase().contains(q)
}

/** Trimmed file name, or null when blank, too long or containing a path separator/control char. */
internal fun validIdeNewFileName(raw: String): String? {
    val name = raw.trim()
    if (name.isEmpty() || name.length > IDE_NEW_FILE_NAME_MAX) return null
    if (name == "." || name == "..") return null
    if (name.any { it == '/' || it == '\\' || it == '\u0000' || it.code < 0x20 }) return null
    return name
}

internal data class IdeWorkspaceSearchHit(val path: String, val line: Int, val text: String)

/**
 * Bounded case-insensitive text search inside [root]. Skips hidden entries,
 * binary/non-text files, files over [maxFileBytes], and follows no symlinks.
 */
internal fun searchIdeWorkspace(
    root: File,
    query: String,
    maxFiles: Int = 500,
    maxHits: Int = 200,
    maxFileBytes: Long = 256L * 1024,
    maxLineChars: Int = 200,
): List<IdeWorkspaceSearchHit> {
    val needle = query.trim()
    if (needle.isEmpty() || !root.isDirectory) return emptyList()
    val canonicalRoot = try { root.canonicalFile } catch (_: Exception) { return emptyList() }
    val rootPath = canonicalRoot.toPath()
    val stack = ArrayDeque<File>()
    stack.add(canonicalRoot)
    var visited = 0
    var truncated = false
    val hits = ArrayList<IdeWorkspaceSearchHit>()
    while (stack.isNotEmpty() && !truncated) {
        val dir = stack.removeLast()
        val children = try { dir.listFiles()?.sortedBy { it.name.lowercase() }.orEmpty() } catch (_: Exception) { emptyList() }
        for (child in children.asReversed()) {
            if (child.name.startsWith(".")) continue
            val canonical = try { child.canonicalFile } catch (_: Exception) { continue }
            if (!canonical.toPath().startsWith(rootPath)) continue
            if (canonical.isDirectory) { stack.add(canonical); continue }
            if (!canonical.isFile) continue
            if (visited++ >= maxFiles) { truncated = true; break }
            if (canonical.length() <= 0L || canonical.length() > maxFileBytes) continue
            val bytes = try {
                canonical.inputStream().use { input ->
                    val limit = maxFileBytes.coerceAtMost(Int.MAX_VALUE.toLong()).toInt().coerceAtLeast(1)
                    val buffer = ByteArray(limit)
                    var count = 0
                    while (count < limit) {
                        val n = input.read(buffer, count, limit - count)
                        if (n < 0) break
                        count += n
                    }
                    buffer.copyOf(count)
                }
            } catch (_: Exception) { continue }
            if (isTjsBytecode(bytes)) continue
            val encoding = detectBestEncoding(bytes) ?: continue
            val text = decodeTextStrict(bytes, encoding)
            if (text.indexOf('\u0000') >= 0) continue
            var lineNumber = 1
            var start = 0
            while (start <= text.length) {
                val end = text.indexOf('\n', start).let { if (it < 0) text.length else it }
                val line = text.substring(start, end).trimEnd('\r')
                if (line.contains(needle, ignoreCase = true)) {
                    val preview = line.trim().let { if (it.length > maxLineChars) it.take(maxLineChars) + "…" else it }
                    hits.add(IdeWorkspaceSearchHit(canonical.absolutePath, lineNumber, preview))
                    if (hits.size >= maxHits) return hits.sortedWith(compareBy({ it.path.lowercase() }, { it.line }))
                }
                if (end == text.length) break
                start = end + 1
                lineNumber++
            }
        }
    }
    return hits.sortedWith(compareBy({ it.path.lowercase() }, { it.line }))
}
