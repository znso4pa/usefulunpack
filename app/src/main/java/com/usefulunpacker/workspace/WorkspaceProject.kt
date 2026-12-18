package com.usefulunpacker

import android.content.SharedPreferences
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.io.IOException
import java.nio.file.Files
import java.nio.file.StandardCopyOption

internal object WorkspaceContext {
    private val current = ThreadLocal<File?>()
    fun current(): File? = current.get()
    fun <T> with(root: File?, block: () -> T): T {
        val previous = current.get()
        val canonical = try { root?.canonicalFile } catch (_: Exception) { root }
        current.set(canonical)
        try { return block() } finally { current.set(previous) }
    }
}

internal data class WorkspaceProjectConfig(
    val encoding: String = "UTF-8",
    val dictionary: String = "",
    val parallel: Int = 0,
    val pluginWhitelist: List<String> = emptyList(),
) {
    fun toJson(): JSONObject = JSONObject()
        .put("encoding", encoding)
        .put("dictionary", dictionary)
        .put("parallel", parallel)
        .put("pluginWhitelist", JSONArray(pluginWhitelist))

    companion object {
        private val PLUGIN_ID = Regex("[a-z0-9][a-z0-9._-]{0,63}")

        fun fromJson(obj: JSONObject?): WorkspaceProjectConfig {
            if (obj == null) return WorkspaceProjectConfig()
            val encoding = obj.optString("encoding", "UTF-8").takeIf { it in TEXT_ENCODINGS } ?: "UTF-8"
            val dictionary = obj.optString("dictionary", "").takeIf { safeRelativePath(it) } ?: ""
            val parallel = obj.optInt("parallel", 0).coerceIn(0, 8)
            val whitelist = obj.optJSONArray("pluginWhitelist")?.let { array ->
                (0 until minOf(array.length(), 32)).mapNotNull { index ->
                    val value = array.opt(index) as? String ?: return@mapNotNull null
                    value.trim().takeIf { PLUGIN_ID.matches(it) }
                }.distinct()
            }.orEmpty()
            return WorkspaceProjectConfig(encoding, dictionary, parallel, whitelist)
        }

        private fun safeRelativePath(raw: String): Boolean {
            if (raw.isEmpty()) return true
            if (raw.length > 240 || raw.startsWith('/') || raw.contains('\\')) return false
            val file = File(raw)
            return !file.isAbsolute && raw.split('/').none { it == ".." || it.isEmpty() } && raw != "."
        }

        fun validate(raw: String): WorkspaceProjectConfig {
            val json = try { JSONObject(raw) } catch (_: Exception) { throw IllegalArgumentException("Config is not valid JSON") }
            val schema = json.optInt("schema", 1)
            if (schema != 1) throw IllegalArgumentException("Unsupported config schema: $schema")
            val obj = json.optJSONObject("config") ?: json
            if (obj.keys().asSequence().any { it !in setOf("encoding", "dictionary", "parallel", "pluginWhitelist") }) {
                throw IllegalArgumentException("Unknown workspace config key")
            }
            val encoding = obj.optString("encoding", "UTF-8")
            if (encoding !in TEXT_ENCODINGS) throw IllegalArgumentException("Unsupported text encoding: $encoding")
            val dictionary = obj.optString("dictionary", "").trim()
            if (!safeRelativePath(dictionary)) throw IllegalArgumentException("Dictionary must be a safe workspace-relative path")
            val parallel = obj.opt("parallel")?.let { value ->
                val number = (value as? Number)?.toInt()
                if (number == null || number.toDouble() != (value as Number).toDouble() || number !in 0..8) {
                    throw IllegalArgumentException("Parallel must be an integer in 0..8")
                }
                number
            } ?: 0
            val whitelist = obj.optJSONArray("pluginWhitelist")?.let { array ->
                if (array.length() > 32) throw IllegalArgumentException("At most 32 plugin ids")
                (0 until array.length()).map { index ->
                    val id = (array.opt(index) as? String)?.trim()
                        ?: throw IllegalArgumentException("Invalid plugin id in whitelist")
                    if (!PLUGIN_ID.matches(id)) throw IllegalArgumentException("Invalid plugin id in whitelist")
                    id
                }.distinct()
            }.orEmpty()
            return WorkspaceProjectConfig(encoding, dictionary, parallel, whitelist)
        }
    }
}

internal class WorkspaceProject private constructor(
    val root: File,
    val manifest: File,
    val name: String,
    val id: String,
    val createdAt: Long,
    @Volatile var config: WorkspaceProjectConfig,
    @Volatile var schema: Int = SCHEMA,
) {
    val sourcesDir: File get() = File(root, "sources")
    val editsDir: File get() = File(root, "edits")
    val toolsDir: File get() = File(root, "tools")
    val artifactsDir: File get() = File(root, "artifacts")
    val chainsDir: File get() = File(root, "chains")

    fun pluginAllowed(id: String): Boolean =
        config.pluginWhitelist.isEmpty() || id in config.pluginWhitelist

    fun updateConfig(key: String, value: String): WorkspaceProjectConfig {
        val current = config
        val next = when (key.lowercase()) {
            "encoding" -> {
                if (value !in TEXT_ENCODINGS) throw IllegalArgumentException("Unsupported text encoding: $value")
                current.copy(encoding = value)
            }
            "dictionary" -> {
                val trimmed = value.trim()
                if (trimmed.isNotEmpty()) {
                    if (trimmed.startsWith('/') || trimmed.contains('\\') || trimmed == "." ||
                        trimmed.split('/').any { it == ".." || it.isEmpty() }) {
                        throw IllegalArgumentException("Dictionary must be a safe workspace-relative path")
                    }
                    File(root, trimmed).canonicalFile.toPath().let { path ->
                        if (!path.startsWith(root.canonicalFile.toPath())) throw IllegalArgumentException("Dictionary is outside workspace")
                    }
                }
                current.copy(dictionary = trimmed)
            }
            "parallel" -> {
                val number = value.toIntOrNull() ?: throw IllegalArgumentException("Parallel must be 0..8")
                if (number !in 0..8) throw IllegalArgumentException("Parallel must be 0..8")
                current.copy(parallel = number)
            }
            "plugin-whitelist", "plugins" -> {
                val ids = value.split(',').map { it.trim() }.filter { it.isNotEmpty() }.distinct()
                if (ids.size > 32 || ids.any { !Regex("[a-z0-9][a-z0-9._-]{0,63}").matches(it) }) {
                    throw IllegalArgumentException("Invalid plugin id in whitelist")
                }
                current.copy(pluginWhitelist = ids)
            }
            else -> throw IllegalArgumentException("Unknown workspace config key: $key")
        }
        replaceConfig(next)
        return next
    }

    @Synchronized
    fun replaceConfig(next: WorkspaceProjectConfig): WorkspaceProjectConfig {
        if (next.encoding !in TEXT_ENCODINGS) throw IllegalArgumentException("Unsupported text encoding: ${next.encoding}")
        if (next.parallel !in 0..8) throw IllegalArgumentException("Parallel must be 0..8")
        if (next.dictionary.isNotEmpty()) {
            val path = File(root, next.dictionary).canonicalFile.toPath()
            if (next.dictionary.startsWith('/') || next.dictionary.contains('\\') || next.dictionary == "." ||
                next.dictionary.split('/').any { it == ".." || it.isEmpty() } ||
                !path.startsWith(root.canonicalFile.toPath())) {
                throw IllegalArgumentException("Dictionary must be a safe workspace-relative path")
            }
        }
        if (next.pluginWhitelist.size > 32 ||
            next.pluginWhitelist.any { !Regex("[a-z0-9][a-z0-9._-]{0,63}").matches(it) }) {
            throw IllegalArgumentException("Invalid plugin id in whitelist")
        }
        writeManifestLocked(root, manifest, id, name, createdAt, next)
        config = next
        schema = SCHEMA
        return next
    }

    /** Write a v1 manifest back as the current schema without losing id/name/config. */
    fun migrate(): Boolean = synchronized(this) {
        if (schema >= SCHEMA) return false
        writeManifestLocked(root, manifest, id, name, createdAt, config)
        schema = SCHEMA
        true
    }

    fun exportConfig(): String = JSONObject()
        .put("format", "uu-workspace-config")
        .put("schema", 1)
        .put("name", name)
        .put("config", config.toJson())
        .toString(2)

    fun importConfig(text: String): WorkspaceProjectConfig = replaceConfig(WorkspaceProjectConfig.validate(text))

    fun statusJson(): JSONObject = JSONObject()
        .put("project", true)
        .put("schema", schema)
        .put("needsMigration", schema < SCHEMA)
        .put("id", id)
        .put("name", name)
        .put("root", root.absolutePath)
        .put("artifactsPath", artifactsDir.absolutePath)
        .put("createdAt", createdAt)
        .put("directories", JSONObject()
            .put("sources", sourcesDir.isDirectory)
            .put("edits", editsDir.isDirectory)
            .put("tools", toolsDir.isDirectory)
            .put("artifacts", artifactsDir.isDirectory)
            .put("chains", chainsDir.isDirectory))
        .put("config", config.toJson())
        .put("dictionaryTerms", dictionaryTerms(limit = 64).size)
        .put("chainCount", chainsDir.listFiles { f -> f.isFile && f.extension == "json" }?.size ?: 0)

    fun dictionaryPairs(limit: Int = 1024): List<Pair<String, String>> {
        val relative = config.dictionary
        if (relative.isEmpty()) return emptyList()
        val file = try { File(root, relative).canonicalFile } catch (_: Exception) { return emptyList() }
        if (!file.isFile || file.length() > 256 * 1024 || Files.isSymbolicLink(file.toPath())) return emptyList()
        if (!file.toPath().startsWith(root.toPath())) return emptyList()
        return try {
            file.readLines(Charsets.UTF_8).asSequence()
                .map { it.trim() }
                .filter { it.isNotEmpty() && !it.startsWith("#") }
                .mapNotNull { line ->
                    val parts = when {
                        '\t' in line -> line.split('\t', limit = 2)
                        "=>" in line -> line.split("=>", limit = 2)
                        '=' in line -> line.split('=', limit = 2)
                        else -> return@mapNotNull null
                    }
                    val source = parts.getOrNull(0)?.trim()?.takeIf { it.isNotEmpty() }?.take(160) ?: return@mapNotNull null
                    val target = parts.getOrNull(1)?.trim()?.takeIf { it.isNotEmpty() }?.take(160) ?: return@mapNotNull null
                    source to target
                }
                .take(limit.coerceIn(1, 2048))
                .toList()
        } catch (_: Exception) {
            emptyList()
        }
    }

    fun dictionaryTerms(limit: Int = 64): List<Pair<String, String>> =
        dictionaryPairs(limit.coerceIn(1, 256))

    fun chainRecords(limit: Int = 40): List<JSONObject> = try {
        chainsDir.listFiles { f -> f.isFile && f.extension == "json" }
            ?.sortedByDescending { it.lastModified() }
            ?.take(limit.coerceIn(1, 200))
            ?.mapNotNull { file ->
                if (file.length() > 512 * 1024) return@mapNotNull null
                try { JSONObject(file.readText(Charsets.UTF_8)) } catch (_: Exception) { null }
            }.orEmpty()
    } catch (_: Exception) { emptyList() }

    companion object {
        const val MANIFEST_NAME = ".uu-workspace.json"
        const val SCHEMA = 2

        fun manifestOf(root: File): File = File(root, MANIFEST_NAME)

        fun open(root: File): WorkspaceProject? {
            val canonical = try { root.canonicalFile } catch (_: Exception) { return null }
            if (!canonical.isDirectory) return null
            val manifest = manifestOf(canonical)
            if (!manifest.isFile || Files.isSymbolicLink(manifest.toPath())) return null
            if (manifest.length() > 64 * 1024) return null
            return try {
                val json = JSONObject(manifest.readText(Charsets.UTF_8))
                val schema = json.optInt("schema", 0)
                if (schema !in 1..SCHEMA) return null
                val id = json.optString("id").takeIf { Regex("ws-[A-Za-z0-9_-]{4,64}").matches(it) } ?: return null
                val name = json.optString("name").takeIf { it.isNotBlank() }?.take(80) ?: canonical.name
                val createdAt = json.optLong("createdAt", manifest.lastModified())
                val project = WorkspaceProject(canonical, manifest, name, id, createdAt,
                    WorkspaceProjectConfig.fromJson(json.optJSONObject("config")), schema)
                if (schema < SCHEMA) {
                    // Opportunistic migration; a read-only workspace still opens as v1.
                    try { project.migrate() } catch (_: Exception) { }
                }
                project
            } catch (_: Exception) { null }
        }

        /** Locate the nearest initialized project containing [path]. */
        fun findFor(path: File, maxDepth: Int = 16): WorkspaceProject? {
            var current: File? = try {
                if (path.isDirectory) path.canonicalFile else (path.parentFile ?: return null).canonicalFile
            } catch (_: Exception) { return null }
            var depth = 0
            while (current != null && depth++ < maxDepth) {
                open(current)?.let { return it }
                val parent = current.parentFile ?: break
                if (parent == current) break
                current = parent
            }
            return null
        }

        @Throws(IOException::class)
        fun initialize(root: File, name: String? = null): WorkspaceProject {
            val canonical = try { root.canonicalFile } catch (e: Exception) { throw IOException("Workspace is unavailable", e) }
            if (!canonical.isDirectory) throw IOException("Workspace directory does not exist")
            open(canonical)?.let { return it }
            val manifest = manifestOf(canonical)
            if (manifest.exists()) throw IOException("Invalid workspace manifest already exists")
            val dirs = listOf("sources", "edits", "tools", "artifacts", "chains").map { File(canonical, it) }
            for (dir in dirs) {
                if (dir.exists() && !dir.isDirectory) throw IOException("Workspace layout conflict: ${dir.name}")
                if (!dir.isDirectory && !dir.mkdirs()) throw IOException("Cannot create workspace directory: ${dir.name}")
                if (Files.isSymbolicLink(dir.toPath())) throw IOException("Workspace layout contains a symbolic link")
            }
            val id = "ws-" + java.util.UUID.randomUUID().toString().replace("-", "").take(16)
            val created = System.currentTimeMillis()
            val cleanName = name?.trim()?.takeIf { it.isNotEmpty() }?.take(80) ?: canonical.name.ifBlank { "workspace" }
            writeManifestLocked(canonical, manifest, id, cleanName, created, WorkspaceProjectConfig())
            return WorkspaceProject(canonical, manifest, cleanName, id, created, WorkspaceProjectConfig())
        }

        fun statusJson(root: File): JSONObject {
            val project = open(root)
            return project?.statusJson() ?: JSONObject()
                .put("project", false)
                .put("root", root.absolutePath)
                .put("reason", if (manifestOf(root).exists()) "INVALID_MANIFEST" else "NOT_INITIALIZED")
        }

        fun setupDirectories(root: File, project: WorkspaceProject) {
            listOf(project.sourcesDir, project.editsDir, project.toolsDir, project.artifactsDir, project.chainsDir).forEach {
                if (!it.exists() && !it.mkdirs()) throw IOException("Cannot restore workspace directory")
                if (Files.isSymbolicLink(it.toPath())) throw IOException("Workspace directory cannot be a symbolic link")
            }
        }

        /** Prefer the active project's encoding; otherwise fall back to app preferences. */
        fun effectiveEncoding(root: File?, prefs: SharedPreferences?): String {
            val project = root?.let { open(it) }
            return project?.config?.encoding
                ?: prefs?.getString("text_encoding", "UTF-8")
                ?: "UTF-8"
        }

        fun effectiveEncodingFor(path: File, prefs: SharedPreferences?): String =
            findFor(path)?.config?.encoding ?: prefs?.getString("text_encoding", "UTF-8") ?: "UTF-8"

        fun effectiveParallel(root: File?, prefs: SharedPreferences?): Int {
            val project = root?.let { open(it) }
            return project?.config?.parallel ?: prefs?.getInt("parallel_threads", 0)?.coerceIn(0, 8) ?: 0
        }

        /** Bounded fixed-term glossary context for Agent/translation prompts. */
        fun dictionaryContext(root: File?, maxTerms: Int = 32): String {
            val project = root?.let { open(it) } ?: return ""
            val terms = project.dictionaryTerms(maxTerms)
            if (terms.isEmpty()) return ""
            return terms.joinToString("\n") { (source, target) -> "$source => $target" }.take(4000)
        }

        fun effectiveOutputDir(root: File?): File? = root?.let { open(it)?.artifactsDir }

        fun applyRuntimeSettings(root: File?, prefs: SharedPreferences?) {
            val parallel = effectiveParallel(root, prefs).coerceIn(0, 8)
            try {
                RarCore.setParallelThreads(parallel)
                ZipCore.setParallelThreads(parallel)
            } catch (_: LinkageError) {
                // Native libraries are absent in host tests.
            } catch (_: Exception) {
            }
        }

        private fun writeManifestLocked(root: File, manifest: File, id: String, name: String, createdAt: Long, config: WorkspaceProjectConfig) {
            if (Files.isSymbolicLink(manifest.toPath())) {
                throw IOException("Workspace manifest cannot be a symbolic link")
            }
            val json = JSONObject()
                .put("schema", SCHEMA)
                .put("id", id)
                .put("name", name)
                .put("createdAt", createdAt)
                .put("config", config.toJson())
            val bytes = json.toString().toByteArray(Charsets.UTF_8)
            val temp = Files.createTempFile(root.toPath(), ".uu-workspace-", ".tmp")
            try {
                temp.toFile().writeBytes(bytes)
                Files.move(temp, manifest.toPath(), StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING)
            } finally {
                Files.deleteIfExists(temp)
            }
        }

        /** Write a chain audit record into a project workspace if one is initialized. */
        fun recordChain(root: File, record: JSONObject) {
            val project = open(root) ?: return
            setupDirectories(root, project)
            val id = record.optString("id")
            if (!Regex("[A-Za-z0-9_-]{1,80}").matches(id)) return
            val file = File(project.chainsDir, "$id.json")
            if (Files.exists(file.toPath()) && Files.isSymbolicLink(file.toPath())) return
            val data = JSONObject(record.toString()).put("recordedAt", System.currentTimeMillis())
            val temp = Files.createTempFile(project.chainsDir.toPath(), ".chain-", ".tmp")
            try {
                temp.toFile().writeText(data.toString(), Charsets.UTF_8)
                Files.move(temp, file.toPath(), StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING)
            } finally {
                Files.deleteIfExists(temp)
            }
        }
    }
}
