package com.usefulunpacker

import java.io.File
import java.io.IOException
import java.nio.file.Files
import java.nio.file.StandardCopyOption.ATOMIC_MOVE
import java.nio.file.StandardCopyOption.REPLACE_EXISTING
import java.util.zip.GZIPInputStream
import java.util.zip.GZIPOutputStream
import org.json.JSONObject

private const val TRANSLATION_STORAGE_LIMIT = 8 * 1024 * 1024

/** One live table per session. A closing table holds its lease until the final autosave finishes. */
internal object TranslationEditors {
    private data class Owner(val token: Any, var pins: Int = 0, var released: Boolean = false, var generation: Long = 0)
    private val owners = mutableMapOf<String, Owner>()
    private var sequence = 0L
    @Synchronized fun claim(id: String, owner: Any): Boolean {
        val current = owners[id]
        if (current != null) return current.token === owner && !current.released
        owners[id] = Owner(owner); return true
    }
    /** A new claim epoch, so a stale async flush cannot release a later claim of the same id. */
    @Synchronized fun claimVersion(id: String, owner: Any): Long? {
        val current = owners[id]
        if (current != null && (current.token !== owner || current.released)) return null
        val state = current ?: Owner(owner).also { owners[id] = it }
        state.generation = ++sequence
        return state.generation
    }
    @Synchronized fun release(id: String, owner: Any, generation: Long) {
        val current = owners[id] ?: return
        if (current.token !== owner || current.generation != generation) return
        if (current.pins > 0) current.released = true else owners.remove(id)
    }
    @Synchronized fun pin(id: String, owner: Any): AutoCloseable {
        val current = owners[id]?.takeIf { it.token === owner && !it.released } ?: throw TranslationProblem("DRAFT_BUSY")
        current.pins++
        val closed = java.util.concurrent.atomic.AtomicBoolean()
        return AutoCloseable { synchronized(this) {
            if (closed.compareAndSet(false,true)) {
                current.pins--
                if (current.released && current.pins==0) owners.remove(id,current)
            }
        } }
    }
    @Synchronized fun release(id: String, owner: Any) {
        owners[id]?.takeIf { it.token === owner }?.let { if (it.pins>0) it.released=true else owners.remove(id) }
    }
    @Synchronized fun heldByOther(id: String, owner: Any) = owners[id]?.let { it.token !== owner || it.released } == true
}

internal fun readTranslationSnapshot(file: File): TranslationSnapshot {
    val output = java.io.ByteArrayOutputStream()
    GZIPInputStream(file.inputStream()).use { input ->
        val buffer = ByteArray(8192)
        while (true) {
            val n = input.read(buffer); if (n < 0) break
            if (output.size() + n > TRANSLATION_STORAGE_LIMIT) throw IOException("Translation draft exceeds limit")
            output.write(buffer, 0, n)
        }
    }
    return TranslationSnapshot.read(JSONObject(output.toString("UTF-8")))
}

/** Called under the session store lock, including owner deletion and out-of-order autosaves. */
internal fun writeTranslationSnapshot(file: File, snapshot: TranslationSnapshot) {
    val saved = if (file.isFile) readTranslationSnapshot(file) else null
    val content = if (saved != null && saved.revision > snapshot.revision) saved else snapshot
    // Navigation and content can be saved in different orders without invalidating a model proposal.
    val selection = if ((saved?.selection?.revision ?: 0) > (snapshot.selection?.revision ?: 0)) {
        saved?.selection
    } else snapshot.selection
    if (content === saved && selection == saved?.selection) return
    val bytes = content.copy(selection = selection).json().toString().toByteArray(Charsets.UTF_8)
    if (bytes.size > TRANSLATION_STORAGE_LIMIT) throw IOException("Translation draft exceeds limit")
    val temp = File(file.parentFile, "${file.name}.tmp")
    withPrivateTemporary(temp) {
        GZIPOutputStream(temp.outputStream()).use { it.write(bytes) }
        Files.move(temp.toPath(), file.toPath(), ATOMIC_MOVE, REPLACE_EXISTING)
    }
}
