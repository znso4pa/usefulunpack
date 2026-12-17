package com.usefulunpacker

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
        fun fromJson(obj: JSONObject?): WorkspaceProjectConfig {
            if (obj == null) return WorkspaceProjectConfig()
            val encoding = obj.optString("encoding", "UTF-8").takeIf { it in TEXT_ENCODINGS } ?: "UTF-8"
            val dictionary = obj.optString("dictionary", "").takeIf { safeRelativePath(it) } ?: ""
            val parallel = obj.optInt("parallel", 0).coerceIn(0, 8)
            val whitelist = obj.optJSONArray("pluginWhitelist")?.let { array ->
                (0 until minOf(array.length(), 32)).mapNotNull { index ->
                    val value = array.opt(index) as? String ?: return@mapNotNull null
                    value.trim().takeIf { Regex("[a-z0-9][a-z0-9._-]{0,63}").matches(it) }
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
    }
}

internal class WorkspaceProject private constructor(
    val root: File,
    val manifest: File,
    val name: String,
    val id: String,
    val createdAt: Long,
    @Volatile var config: WorkspaceProjectConfig,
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
        writeManifestLocked(root, manifest, id, name, createdAt, next)
        config = next
        return next
    }

    fun statusJson(): JSONObject = JSONObject()
        .put("project", true)
        .put("id", id)
        .put("name", name)
        .put("root", root.absolutePath)
        .put("createdAt", createdAt)
        .put("directories", JSONObject()
            .put("sources", sourcesDir.isDirectory)
            .put("edits", editsDir.isDirectory)
            .put("tools", toolsDir.isDirectory)
            .put("artifacts", artifactsDir.isDirectory)
            .put("chains", chainsDir.isDirectory))
        .put("config", config.toJson())
        .put("chainCount", chainsDir.listFiles { f -> f.isFile && f.extension == "json" }?.size ?: 0)

    companion object {
        const val MANIFEST_NAME = ".uu-workspace.json"
        const val SCHEMA = 1

        fun manifestOf(root: File): File = File(root, MANIFEST_NAME)

        fun open(root: File): WorkspaceProject? {
            val canonical = try { root.canonicalFile } catch (_: Exception) { return null }
            if (!canonical.isDirectory) return null
            val manifest = manifestOf(canonical)
            if (!manifest.isFile || Files.isSymbolicLink(manifest.toPath())) return null
            if (manifest.length() > 64 * 1024) return null
            return try {
                val json = JSONObject(manifest.readText(Charsets.UTF_8))
                if (json.optInt("schema") != SCHEMA) return null
                val id = json.optString("id").takeIf { Regex("ws-[A-Za-z0-9_-]{4,64}").matches(it) } ?: return null
                val name = json.optString("name").takeIf { it.isNotBlank() }?.take(80) ?: canonical.name
                val createdAt = json.optLong("createdAt", manifest.lastModified())
                WorkspaceProject(canonical, manifest, name, id, createdAt, WorkspaceProjectConfig.fromJson(json.optJSONObject("config")))
            } catch (_: Exception) { null }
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

        private fun writeManifestLocked(root: File, manifest: File, id: String, name: String, createdAt: Long, config: WorkspaceProjectConfig) {
            if (Files.isSymbolicLink(manifest.toPath())) throw IOException("Workspace manifest cannot be a symbolic link")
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
            if (Files.isSymbolicLink(file.toPath())) return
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
