package com.usefulunpacker

import android.content.Context
import android.net.Uri
import android.os.Build
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.io.IOException
import java.nio.file.Files
import java.nio.file.StandardCopyOption
import java.util.zip.ZipInputStream

internal data class LocalPlugin(
    val id: String,
    val name: String,
    val version: String,
    val extensions: List<String>,
    val capabilities: Int,
    val abi: String,
    val library: String,
    val sha256: String,
    val directory: File,
) {
    val canList get() = capabilities and 1 != 0
    val canExtract get() = capabilities and 2 != 0
    val canPack get() = capabilities and 4 != 0
    val canProgress get() = capabilities and 8 != 0
}

internal enum class PluginCapability(val key: String, val labelRes: Int) {
    LIST("list", R.string.plugins_cap_list),
    EXTRACT("extract", R.string.plugins_cap_extract),
    PACK("pack", R.string.plugins_cap_pack),
    PROGRESS("progress", R.string.plugins_cap_progress),
    MEDIA_PREVIEW("media-preview", R.string.plugins_cap_media_preview),
    TRANSCODE("transcode", R.string.plugins_cap_transcode);

    companion object {
        fun fromKey(key: String): PluginCapability? = entries.firstOrNull { it.key == key }
    }
}

internal fun LocalPlugin.supportedCapabilities(): Set<PluginCapability> = buildSet {
    if (canList) add(PluginCapability.LIST)
    if (canExtract) add(PluginCapability.EXTRACT)
    if (canPack) add(PluginCapability.PACK)
    if (canProgress) add(PluginCapability.PROGRESS)
    add(PluginCapability.MEDIA_PREVIEW)
    add(PluginCapability.TRANSCODE)
}

/** Pure migration helper for legacy all-or-nothing plugin automation grants. */
internal fun migratePluginCapabilityMap(
    legacyAllowed: Set<String>,
    enabled: Set<String>,
    supportedByPlugin: Map<String, Set<PluginCapability>>,
    stored: Map<String, Set<PluginCapability>>,
): Map<String, Set<PluginCapability>> {
    val result = LinkedHashMap<String, Set<PluginCapability>>()
    for ((id, caps) in stored) {
        val supported = supportedByPlugin[id] ?: continue
        val valid = caps.filterTo(linkedSetOf()) { it in supported }
        if (valid.isNotEmpty()) result[id] = valid
    }
    for (id in legacyAllowed) {
        if (id !in enabled || id in result) continue
        val supported = supportedByPlugin[id] ?: continue
        val migrated = supported.filter { it in setOf(PluginCapability.LIST, PluginCapability.EXTRACT, PluginCapability.PACK, PluginCapability.PROGRESS) }.toSet()
        if (migrated.isNotEmpty()) result[id] = migrated
    }
    return result
}

internal object PluginStore {
    private const val MAX_ZIP = 64L * 1024 * 1024
    private const val MAX_TOTAL = 128L * 1024 * 1024
    private const val MAX_FILE = 32L * 1024 * 1024
    private const val MAX_MANIFEST = 64L * 1024
    private const val MAX_FILES = 64
    private val ID = Regex("[a-z0-9][a-z0-9._-]{0,63}")
    private val mutationLock = Any()

    fun directory(context: Context) = File(context.noBackupFilesDir, "local-plugins")
    private fun enabledKey() = "local_plugins_enabled"
    private fun toolsKey() = "local_plugins_tools"
    private fun capsKey() = "local_plugins_caps_v2"

    fun enabledIds(context: Context): Set<String> =
        context.getSharedPreferences("bm", Context.MODE_PRIVATE)
            .getStringSet(enabledKey(), emptySet())?.toSet().orEmpty()

    fun toolAllowedIds(context: Context): Set<String> =
        allowedCapabilitiesMap(context).keys

    fun allowedCapabilitiesMap(context: Context): Map<String, Set<PluginCapability>> {
        val prefs = context.getSharedPreferences("bm", Context.MODE_PRIVATE)
        synchronized(mutationLock) {
            val stored = prefs.getString(capsKey(), null)
            if (stored != null) {
                return parseCapabilityMap(stored)
            }
            val legacy = prefs.getStringSet(toolsKey(), emptySet())?.toSet().orEmpty()
            val enabled = prefs.getStringSet(enabledKey(), emptySet())?.toSet().orEmpty()
            val installed = installed(context)
            val supported = installed.associate { it.id to it.supportedCapabilities() }
            val migrated = migratePluginCapabilityMap(legacy, enabled, supported, emptyMap())
            if (migrated.isNotEmpty() || legacy.isNotEmpty()) {
                prefs.edit().putString(capsKey(), encodeCapabilityMap(migrated)).apply()
            }
            return migrated
        }
    }

    private fun parseCapabilityMap(raw: String): Map<String, Set<PluginCapability>> = try {
        val obj = JSONObject(raw)
        val result = LinkedHashMap<String, Set<PluginCapability>>()
        for (id in obj.keys()) {
            if (!ID.matches(id)) continue
            val array = obj.optJSONArray(id) ?: continue
            val caps = linkedSetOf<PluginCapability>()
            for (index in 0 until minOf(array.length(), PluginCapability.entries.size)) {
                PluginCapability.fromKey(array.optString(index))?.let(caps::add)
            }
            if (caps.isNotEmpty()) result[id] = caps
        }
        result
    } catch (_: Exception) {
        emptyMap()
    }

    private fun encodeCapabilityMap(map: Map<String, Set<PluginCapability>>): String {
        val obj = JSONObject()
        for ((id, caps) in map) {
            obj.put(id, JSONArray(caps.map { it.key }))
        }
        return obj.toString()
    }

    fun allowedCapabilities(context: Context, id: String): Set<PluginCapability> =
        allowedCapabilitiesMap(context)[id].orEmpty()

    fun setCapabilityAllowed(context: Context, id: String, capability: PluginCapability, allowed: Boolean) {
        if (allowed && id !in enabledIds(context)) return
        synchronized(mutationLock) {
            val prefs = context.getSharedPreferences("bm", Context.MODE_PRIVATE)
            val current = allowedCapabilitiesMap(context).toMutableMap()
            val next = (current[id] ?: emptySet()).toMutableSet()
            if (allowed) next += capability else next -= capability
            current[id] = next
            val cleaned = current.filterValues { it.isNotEmpty() }
            prefs.edit().putString(capsKey(), encodeCapabilityMap(cleaned)).apply()
        }
        PluginRegistry.refresh(context)
    }

    fun setEnabled(context: Context, id: String, enabled: Boolean) {
        setEnabledInternal(context, id, enabled)
        if (!enabled) setToolsAllowedInternal(context, id, false)
        PluginRegistry.refresh(context)
    }

    fun setToolsAllowed(context: Context, id: String, allowed: Boolean) {
        if (allowed && id !in enabledIds(context)) return
        synchronized(mutationLock) {
            val prefs = context.getSharedPreferences("bm", Context.MODE_PRIVATE)
            val current = allowedCapabilitiesMap(context).toMutableMap()
            if (allowed) {
                val plugin = installed(context).firstOrNull { it.id == id }
                current[id] = plugin?.supportedCapabilities() ?: emptySet()
            } else {
                current.remove(id)
            }
            prefs.edit().putString(capsKey(), encodeCapabilityMap(current)).apply()
        }
        PluginRegistry.refresh(context)
    }

    fun installed(context: Context): List<LocalPlugin> {
        val root = directory(context)
        if (!root.isDirectory) return emptyList()
        return root.listFiles { file -> file.isDirectory && !file.name.startsWith(".") }?.mapNotNull { dir ->
            observedAttempt("plugin_store_read") { readInstalled(context, dir) }.getOrNull()
        }?.sortedBy { it.name.lowercase() }.orEmpty()
    }

    private fun readInstalled(context: Context, dir: File): LocalPlugin {
        val manifest = File(dir, "installed.json")
        require(manifest.isFile && manifest.length() <= MAX_MANIFEST) { "invalid plugin record" }
        val installed = JSONObject(manifest.readText()).getJSONObject("plugin")
        val id = installed.getString("id")
        require(ID.matches(id))
        val library = installed.getString("library")
        require(library.endsWith(".so", ignoreCase = true))
        val file = File(dir, library)
        require(file.isFile && file.canonicalFile.toPath().startsWith(dir.canonicalFile.toPath()))
        return LocalPlugin(
            id = id,
            name = installed.optString("name", id),
            version = installed.optString("version", ""),
            extensions = installed.optJSONArray("extensions")?.let { array ->
                List(array.length()) { array.optString(it) }.filter(String::isNotBlank)
            }.orEmpty(),
            capabilities = installed.optInt("capabilities", 0),
            abi = installed.optString("abi", ""),
            library = library,
            sha256 = installed.optString("sha256", ""),
            directory = dir,
        )
    }

    fun libraryOf(plugin: LocalPlugin): File = File(plugin.directory, plugin.library)

    /** Verifies the stored SHA-256 before a native call; metadata-only listing stays fast on the UI thread. */
    fun verifiedLibrary(plugin: LocalPlugin): File {
        val file = libraryOf(plugin)
        require(file.isFile && file.canonicalFile.toPath().startsWith(plugin.directory.canonicalFile.toPath())) { "invalid plugin library" }
        val record = JSONObject(File(plugin.directory, "installed.json").readText()).getJSONObject("plugin")
        val expected = record.optString("sha256")
        require(expected.matches(Regex("[0-9a-f]{64}"))) { "Plugin integrity metadata is missing" }
        require(sha256(file) == expected) { "Plugin library changed" }
        return file
    }

    private fun setEnabledInternal(context: Context, id: String, enabled: Boolean) {
        val prefs = context.getSharedPreferences("bm", Context.MODE_PRIVATE)
        val next = prefs.getStringSet(enabledKey(), emptySet()).orEmpty().toMutableSet()
        if (enabled) next += id else next -= id
        prefs.edit().putStringSet(enabledKey(), next).apply()
    }

    private fun setToolsAllowedInternal(context: Context, id: String, allowed: Boolean) {
        val prefs = context.getSharedPreferences("bm", Context.MODE_PRIVATE)
        val next = prefs.getStringSet(toolsKey(), emptySet()).orEmpty().toMutableSet()
        if (allowed) next += id else next -= id
        val caps = allowedCapabilitiesMap(context).toMutableMap()
        if (!allowed) {
            caps.remove(id)
            prefs.edit().putString(capsKey(), encodeCapabilityMap(caps)).apply()
        } else if (id !in caps) {
            val plugin = installed(context).firstOrNull { it.id == id }
            val supported = plugin?.supportedCapabilities().orEmpty()
            if (supported.isNotEmpty()) caps[id] = supported
            prefs.edit().putString(capsKey(), encodeCapabilityMap(caps)).apply()
        }
        prefs.edit().putStringSet(toolsKey(), next).apply()
    }

    fun remove(context: Context, plugin: LocalPlugin): Boolean {
        val removed = synchronized(mutationLock) {
            try { PluginCore.pluginForget(libraryOf(plugin).absolutePath) } catch (_: LinkageError) { }
            val ok = deleteOutputChecked(plugin.directory, recursive = true)
            if (ok) {
                val caps = allowedCapabilitiesMap(context).toMutableMap().also { it.remove(plugin.id) }
                context.getSharedPreferences("bm", Context.MODE_PRIVATE).edit()
                    .putString(capsKey(), encodeCapabilityMap(caps)).apply()
                setEnabledInternal(context, plugin.id, false)
                setToolsAllowedInternal(context, plugin.id, false)
            }
            ok
        }
        PluginRegistry.refresh(context)
        return removed
    }

    fun install(context: Context, uri: Uri): LocalPlugin {
        val result = synchronized(mutationLock) { installLocked(context, uri) }
        PluginRegistry.refresh(context)
        return result
    }

    private fun installLocked(context: Context, uri: Uri): LocalPlugin {
        val temp = File(context.noBackupFilesDir, "plugin-install-${System.nanoTime()}").apply { mkdirs() }
        val download = File(temp, "download").apply { mkdirs() }
        val stage = File(temp, "stage").apply { mkdirs() }
        try {
            val zip = File(download, "plugin.zip")
            copyBounded(context, uri, zip)
            extractZip(zip, stage)
            val manifestFile = File(stage, "plugin.json")
            require(manifestFile.isFile && manifestFile.length() <= MAX_MANIFEST) { "invalid plugin manifest" }
            val manifest = JSONObject(manifestFile.readText())
            val id = manifest.optString("id")
            require(ID.matches(id)) { "invalid plugin id" }
            val declaredAbi = manifest.optInt("abi", 0)
            require(declaredAbi in 1..2) { "unsupported plugin ABI" }
            val libraries = manifest.optJSONObject("library") ?: throw IOException("missing library map")
            val abi = Build.SUPPORTED_ABIS.firstOrNull { libraries.has(it) }
                ?: throw IOException("no plugin library for this CPU")
            val relative = libraries.getString(abi)
            require(relative.endsWith(".so", ignoreCase = true)) { "library must be a .so" }
            val source = File(stage, relative)
            require(source.isFile && source.canonicalFile.toPath().startsWith(stage.canonicalFile.toPath())) { "invalid plugin library path" }
            val declaredHash = when (val declared = manifest.opt("sha256")) {
                is String -> declared.trim().lowercase()
                is JSONObject -> declared.optString(abi).trim().lowercase()
                else -> ""
            }
            if (declaredHash.isNotEmpty()) {
                require(Regex("[0-9a-f]{64}").matches(declaredHash)) { "invalid plugin sha256" }
                require(sha256(source) == declaredHash) { "plugin library sha256 mismatch" }
            }
            val probeJson = try {
                PluginCore.pluginProbe(source.absolutePath) ?: throw IOException("plugin probe returned null")
            } finally {
                try { PluginCore.pluginForget(source.absolutePath) } catch (_: LinkageError) { }
            }
            val probe = JSONObject(probeJson)
            require(probe.optInt("abi", 0) == declaredAbi) { "unsupported plugin ABI" }
            require(probe.optString("id") == id) { "plugin id does not match manifest" }
            val extensions = probe.optJSONArray("extensions")?.let { array ->
                List(array.length()) { array.optString(it) }
            }.orEmpty().map { it.trim().removePrefix(".").lowercase() }
                .filter { Regex("[a-z0-9][a-z0-9_-]{0,15}").matches(it) }
                .distinct()
            require(extensions.isNotEmpty()) { "plugin declares no valid extensions" }
            require(extensions.none { it in ARCHIVE_EXTS }) { "plugin extension conflicts with a built-in format" }
            val libraryHash = sha256(source)
            val installed = JSONObject().put("plugin", JSONObject()
                .put("id", id)
                .put("name", probe.optString("name", id))
                .put("version", probe.optString("version", manifest.optString("version", "")))
                .put("extensions", JSONArray(extensions))
                .put("capabilities", probe.optInt("capabilities", 0))
                .put("abi", abi)
                .put("library", relative)
                .put("sha256", libraryHash))
            File(stage, "installed.json").writeText(installed.toString())
            val root = directory(context).apply { mkdirs() }
            val target = File(root, id)
            val backup = File(root, ".$id.previous")
            if (backup.exists() && !target.exists()) {
                if (!backup.renameTo(target)) throw IOException("cannot restore the previous plugin")
            }
            if (target.exists()) {
                try { PluginCore.pluginForget(target.absolutePath) } catch (_: LinkageError) { }
                try {
                    val previous = JSONObject(File(target, "installed.json").readText()).getJSONObject("plugin").optString("library")
                    if (previous.isNotEmpty()) PluginCore.pluginForget(File(target, previous).absolutePath)
                } catch (_: Exception) { /* a damaged old record is simply replaced */ }
                catch (_: LinkageError) { /* host unavailable: nothing cached to drop */ }
                if (!deleteOutputChecked(backup, recursive = true)) throw IOException("cannot clear the previous plugin backup")
                if (!target.renameTo(backup)) throw IOException("cannot stage the existing plugin")
            }
            try {
                try {
                    Files.move(stage.toPath(), target.toPath(), StandardCopyOption.ATOMIC_MOVE)
                } catch (_: java.nio.file.AtomicMoveNotSupportedException) {
                    Files.move(stage.toPath(), target.toPath(), StandardCopyOption.REPLACE_EXISTING)
                }
            } catch (e: Exception) {
                if (backup.exists() && !backup.renameTo(target)) {
                    throw IOException("cannot restore the previous plugin", e)
                }
                throw e
            }
            val result = try {
                readInstalled(context, target)
            } catch (e: Exception) {
                if (backup.exists()) {
                    deleteOutputChecked(target, recursive = true)
                    backup.renameTo(target)
                }
                throw e
            }
            if (backup.exists()) deleteOutputChecked(backup, recursive = true)
            return result
        } finally {
            if (temp.exists()) deleteOutputChecked(temp, recursive = true)
        }
    }

    private fun sha256(file: File): String {
        val digest = java.security.MessageDigest.getInstance("SHA-256")
        file.inputStream().use { input ->
            val buffer = ByteArray(8192)
            while (true) {
                val count = input.read(buffer)
                if (count < 0) break
                digest.update(buffer, 0, count)
            }
        }
        return digest.digest().joinToString("") { "%02x".format(it) }
    }

    private fun copyBounded(context: Context, uri: Uri, destination: File) {
        context.contentResolver.openInputStream(uri)?.use { input ->
            destination.outputStream().use { output ->
                val buffer = ByteArray(8192)
                var total = 0L
                while (true) {
                    val count = input.read(buffer)
                    if (count < 0) break
                    total += count
                    if (total > MAX_ZIP) throw IOException("plugin package is too large")
                    output.write(buffer, 0, count)
                }
            }
        } ?: throw IOException("cannot read plugin package")
    }

    private fun extractZip(zip: File, destination: File) {
        var total = 0L
        var entriesCount = 0
        ZipInputStream(zip.inputStream()).use { input ->
            while (true) {
                val entry = input.nextEntry ?: break
                if (++entriesCount > MAX_FILES) throw IOException("too many plugin entries")
                val name = entry.name.replace('\\', '/')
                require(!name.startsWith('/') && !name.split('/').any { it == ".." } && !name.contains('\u0000')) {
                    "unsafe plugin path"
                }
                val target = File(destination, name)
                require(target.canonicalFile.toPath().startsWith(destination.canonicalFile.toPath())) { "unsafe plugin path" }
                if (entry.isDirectory) { target.mkdirs(); continue }
                target.parentFile?.mkdirs()
                var fileBytes = 0L
                target.outputStream().use { output ->
                    val buffer = ByteArray(8192)
                    while (true) {
                        val count = input.read(buffer)
                        if (count < 0) break
                        fileBytes += count
                        total += count
                        if (fileBytes > MAX_FILE) throw IOException("plugin file is too large")
                        if (total > MAX_TOTAL) throw IOException("plugin package is too large")
                        output.write(buffer, 0, count)
                    }
                }
            }
        }
    }
}
