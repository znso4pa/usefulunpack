package com.usefulunpacker.fileops

import android.content.Context
import android.content.SharedPreferences
import com.usefulunpacker.RECYCLE_BIN_CLEAN_INTERVAL_MS
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import com.usefulunpacker.featureThread as thread
import java.util.UUID

data class RecycleEntry(
    val id: String,
    val originalPath: File,
    val originalName: String,
    val deletedAt: Long,
    val isDirectory: Boolean,
    val size: Long
)

object RecycleBin {
    private const val RECYCLE_DIR = ".recycle"
    private const val MANIFEST = "manifest.json"

    fun recycleDir(context: Context): File =
        File(context.filesDir, RECYCLE_DIR).also { it.mkdirs() }

    fun isEnabled(prefs: SharedPreferences): Boolean =
        prefs.getBoolean("recycle_bin_enabled", true)

    fun autoCleanDays(prefs: SharedPreferences): Int =
        prefs.getInt("recycle_bin_auto_clean_days", 30)

    /**
     * Copy-fallback progress for [moveToRecycleBin], scoped to the CURRENT target.
     *
     * [doneBytes]/[totalBytes] drive the bar so it moves in proportion to actual
     * work: a folder of many tiny files would otherwise crawl while gigabytes
     * stream past. [done]/[total] (file counts) ride along for the label, because
     * "12/40 files" is what the user actually recognizes.
     *
     * `scanTree()` has always computed the byte total ([ScanResult.size]); it
     * simply wasn't reaching the UI.
     *
     * [totalBytes] is **2× the tree size** on the copy-fallback path: moving
     * across volumes reads the data once (copy) and once more (delete), and both
     * halves are reported. A bar that reads 100% at the end of the copy is
     * claiming the work is done while the originals are still being unlinked.
     */
    /**
     * A snapshot of the copy-fallback move. The byte numbers come in TWO
     * calibrations on purpose, because conflating them was a real bug:
     *
     *  * [barDone] / [barTotal] drive the **bar**. `barTotal` is 2× [dataTotal]:
     *    a cross-volume move reads the data once (copy) and once more (delete),
     *    and both halves are reported so the bar climbs monotonically to 100% and
     *    only reaches it when the move is genuinely finished. A bar that hit 100%
     *    at the end of the copy was claiming completion while the originals were
     *    still being unlinked.
     *  * [dataTotal] is the **real** size of the tree, for the size text. Using
     *    `barTotal` for the text made a 3.6 GB tree display "7.2 GB", which is
     *    work done, not data moved — the user reads that number as "this folder
     *    is 7 GB".
     */
    data class MoveState(
        val filesDone: Int,
        val filesTotal: Int,
        val barDone: Long,
        val barTotal: Long,
        val dataTotal: Long
    ) {
        /** True once the copy half is finished and the originals are going. */
        val cleaningUp: Boolean get() = barDone > dataTotal
    }

    fun interface MoveProgress {
        fun onProgress(s: MoveState)
    }

    private class ScanResult(val size: Long, val fileCount: Int)

    private fun scanTree(file: File): ScanResult {
        if (file.isFile) return ScanResult(file.length(), 1)
        if (!file.isDirectory) return ScanResult(0, 0)
        var size = 0L
        var count = 0
        file.walkBottomUp().forEach { f ->
            if (f.isFile) { size += com.usefulunpacker.observedAttempt("RecycleBin") { f.length() }.getOrDefault(0L); count++ }
        }
        return ScanResult(size, count)
    }

    fun moveToRecycleBin(context: Context, file: File, onProgress: MoveProgress? = null): Boolean =
        moveToDirectory(recycleDir(context), file, onProgress)

    internal fun moveToDirectory(
        dir: File, file: File, onProgress: MoveProgress? = null,
        scheduleBackfill: (() -> Unit) -> Unit = { task -> thread { task() } }
    ): Boolean {
        val id = UUID.randomUUID().toString()
        val entryDir = File(dir, id)
        if (!entryDir.mkdirs() && !entryDir.isDirectory) {
            com.usefulunpacker.AppDiagnostics.failure("recycle_prepare", java.io.IOException("Cannot create recycle entry"))
            return false
        }
        val staging = RecycleStaging(entryDir)
        val originalIsDirectory = file.isDirectory
        fun cleanupFailure() {
            staging.discardIncomplete()
            if (staging.protected) {
                com.usefulunpacker.AppDiagnostics.currentTrace()?.note("backup_preserved entry=$id")
                // The per-entry metadata is authoritative; a stale cache must not hide this backup.
                synchronized(this) { com.usefulunpacker.deleteOutputChecked(File(dir, MANIFEST)) }
            }
        }
        try {
            // Fixed payload name cannot collide with the original's name or our metadata.
            val dest = File(entryDir, "payload")
            fun baseMeta(): JSONObject = JSONObject().apply {
                put("id", id)
                put("originalPath", file.absolutePath)
                put("originalName", file.name)
                put("deletedAt", System.currentTimeMillis())
                put("isDirectory", originalIsDirectory)
                put("storageName", "payload")
                put("complete", true)
            }
            val fastMeta = baseMeta().put("size", 0L)
            File(entryDir, "_meta.json").writeText(fastMeta.toString(2))

            // FAST PATH FIRST: a same-volume rename is instant — no prescan.
            // (The old order walked the whole tree up front, which read as a
            // multi-second "stuck" bar on big folders.) Size is backfilled in
            // the background afterwards; the copy fallback below scans for
            // totals because its progress bar needs them anyway.
            if (file.renameTo(dest)) {
                staging.protect()
                // Report completion even on the instant rename path. The fast path
                // used to report NOTHING, so the card sat on a spinner with an
                // empty size line until the whole target finished — which read as
                // "lost progress" rather than "already done".
                val n = if (dest.isFile) 1 else 0
                val sz = if (dest.isFile) dest.length() else 0L
                onProgress?.onProgress(MoveState(maxOf(n, 1), maxOf(n, 1), sz, sz, sz))
                val meta = fastMeta
                recordEntry(dir, meta)
                scheduleBackfill {
                    com.usefulunpacker.observedAttempt("RecycleBin") {
                        val s = scanTree(dest)
                        // _meta.json 用独立副本写：meta 已被别名进 manifest（裸
                        // HashMap），在锁外再 put 会与并发 updateManifest/listEntries
                        // 竞态。manifest 内那份在下方 updateManifest 的锁内更新。
                        File(entryDir, "_meta.json").writeText(
                            JSONObject(meta.toString()).put("size", s.size).toString(2)
                        )
                        updateManifest(dir) { m ->
                            val e = m.getJSONArray("entries")
                            for (i in 0 until e.length()) {
                                val o = e.getJSONObject(i)
                                if (o.optString("id") == id) { o.put("size", s.size); break }
                            }
                        }
                    }
                }
                return true
            }

            // renameTo失败（跨盘）→ copy+delete：先扫描拿总数驱动进度条。
            // 复制失败必须抛出：吞掉错误再删原树 = 用户文件永久丢失。
            return try {
                val scan = scanTree(file)
                val meta = baseMeta().put("size", scan.size).put("complete", false)
                File(entryDir, "_meta.json").writeText(meta.toString(2))
                var deleteFailed = false
                fun removeOriginal(target: File): Boolean {
                    val ok = com.usefulunpacker.deleteOutputChecked(target)
                    if (!ok) deleteFailed = true
                    return ok
                }
                fun protectCompleteCopy() {
                    meta.put("complete", true)
                    File(entryDir, "_meta.json").writeText(meta.toString(2))
                    staging.protect()
                }

                // The move is TWO passes over the same volume of data — copy,
                // then delete the original — so the byte total is 2× and each
                // pass owns half the bar. Reporting the copy as 0..100% left the
                // bar confidently full while `deleteRecursively()` ground
                // through the tree with nothing to show, which reads as "hit
                // 100% then froze". The bar now reaches 100% only when the move
                // is actually finished.
                val totalBytes = scan.size * 2
                val copyPhaseEnd = scan.size
                var copyFailed: Exception? = null
                var done = 0
                // Accumulates copied bytes so the bar advances by volume, not by
                // file count. A failed copy contributes nothing (it didn't land).
                var doneBytes = 0L
                if (file.isDirectory) {
                    // Record what we copied so the delete pass removes exactly
                    // these paths — same traversal as the copy, so no symlinked
                    // directory can be walked into a second time.
                    val copied = ArrayList<Pair<File, Long>>()
                    file.walkTopDown().forEach { f ->
                        if (copyFailed != null) return@forEach
                        val rel = try { f.relativeTo(file) } catch (e: Exception) { copyFailed = e; return@forEach }
                        val out = File(dest, rel.path)
                        if (f.isDirectory) {
                            if (!out.isDirectory && !out.mkdirs()) throw java.io.IOException("Cannot create recycle payload directory")
                        } else {
                            out.parentFile?.let { if (!it.isDirectory && !it.mkdirs()) throw java.io.IOException("Cannot create recycle payload parent") }
                            val ok = com.usefulunpacker.observedAttempt("RecycleBin") { f.copyTo(out, overwrite = false) }.isSuccess
                            done++
                            val len = com.usefulunpacker.observedAttempt("RecycleBin") { f.length() }.getOrDefault(0L)
                            if (ok) { doneBytes += len; copied.add(f to len) }
                            onProgress?.onProgress(MoveState(done, scan.fileCount, doneBytes, totalBytes, scan.size))
                            if (!ok) {
                                copyFailed = java.io.IOException("copy failed: ${f.path}")
                            }
                        }
                    }
                    if (copyFailed != null) throw copyFailed!!
                    protectCompleteCopy()
                    // Delete originals child-before-parent, feeding the second
                    // half of the bar. Directories carry 0 bytes (they're not in
                    // ScanResult.size) but must still be removed.
                    var deletedBytes = 0L
                    fun reportDelete() {
                        onProgress?.onProgress(
                            MoveState(done, scan.fileCount, copyPhaseEnd + deletedBytes, totalBytes, scan.size)
                        )
                    }
                    for ((target, len) in copied.asReversed()) {
                        if (removeOriginal(target) && len > 0) deletedBytes += len
                        reportDelete()
                    }
                    // Files first, then the directories that contained them.
                    // Reversed walkTopDown = deepest first, so a parent is only
                    // unlinked after its children are gone.
                    val dirs = ArrayList<File>()
                    file.walkTopDown().forEach { f -> if (f != file && f.isDirectory) dirs.add(f) }
                    for (d in dirs.asReversed()) {
                        removeOriginal(d)
                        reportDelete()
                    }
                    removeOriginal(file)
                    // Final report is exact, so the bar lands on 100% even when a
                    // length() drifted between scan, copy and delete.
                    if (!deleteFailed) onProgress?.onProgress(
                        MoveState(scan.fileCount, scan.fileCount, totalBytes, totalBytes, scan.size)
                    )
                } else {
                    file.copyTo(dest, overwrite = false)
                    // Copy is complete, but originals are still intact: exactly half the work.
                    onProgress?.onProgress(MoveState(1, 1, copyPhaseEnd, totalBytes, scan.size))
                    protectCompleteCopy()
                    removeOriginal(file)
                    // scanTree already measured it; report the same number rather
                    // than re-stat'ing, so the bar lands exactly on 100%.
                    if (!deleteFailed) onProgress?.onProgress(MoveState(1, 1, totalBytes, totalBytes, scan.size))
                }
                recordEntry(dir, meta)
                !deleteFailed
            } catch (e: Exception) { com.usefulunpacker.AppDiagnostics.failure("RecycleBin", e);
                cleanupFailure()
                false
            }
        } catch (e: Exception) { com.usefulunpacker.AppDiagnostics.failure("RecycleBin", e);
            // Metadata/progress failures after rename must never destroy the only surviving copy.
            cleanupFailure()
            return false
        }
    }

    fun restore(context: Context, entryId: String): Boolean = restoreFromDirectory(recycleDir(context), entryId)

    internal fun restoreFromDirectory(dir: File, entryId: String, rename: (File, File) -> Boolean = File::renameTo): Boolean {
        val entryDir = File(dir, entryId)
        val metaFile = File(entryDir, "_meta.json")
        if (!metaFile.exists()) return false

        // A truncated/corrupted meta file must not kill the caller's worker
        // thread (restore runs on a bare thread{} — an uncaught throw there
        // takes down the process); report as a failed restore instead. The
        // getString reads can also throw (missing key) — same treatment.
        val meta = try { JSONObject(metaFile.readText()) } catch (e: Exception) { com.usefulunpacker.AppDiagnostics.failure("RecycleBin", e); return false }
        val originalPath: File
        val originalName: String
        try {
            originalPath = File(meta.getString("originalPath"))
            originalName = meta.getString("originalName")
        } catch (e: Exception) { com.usefulunpacker.AppDiagnostics.failure("RecycleBin", e); return false }

        // Proper component-level check: a path is "inside the recycle bin" only
        // if the recycle base is a real ancestor (string startsWith would mis-flag
        // a sibling like "/.recycleXXX/..." and strand the entry forever).
        val inRecycleBin = try {
            val canonicalOriginal = originalPath.canonicalPath
            val recycleBinBase = dir.canonicalPath
            canonicalOriginal == recycleBinBase ||
                canonicalOriginal.startsWith(recycleBinBase + File.separator)
        } catch (e: Exception) { com.usefulunpacker.AppDiagnostics.failure("RecycleBin", e); false }
        if (!inRecycleBin) {
            if (!completeEntry(entryDir, meta)) return false
            val source = File(entryDir, meta.optString("storageName", originalName))

            originalPath.parentFile?.mkdirs()

            val dest = if (originalPath.exists()) {
                val parent = originalPath.parentFile
                if (parent != null) uniqueFile(parent, originalName) else originalPath
            } else {
                originalPath
            }

            val success = rename(source, dest)
            if (!success) {
                // 跨盘 rename 必失败（bin 在 filesDir，原目录在外部存储），目录
                // 还原走的是这里：copyTo 对目录直接抛异常 → 文件夹永远还原不
                // 回来。目录用 copyRecursively；失败时清掉半成品再报失败。
                try {
                    if (source.isDirectory) {
                        if (!source.copyRecursively(dest, overwrite = false)) throw java.io.IOException("Incomplete restore copy")
                    } else source.copyTo(dest, overwrite = false)
                } catch (e: Exception) {
                    com.usefulunpacker.AppDiagnostics.failure("recycle_restore_copy", e)
                    com.usefulunpacker.deleteOutputChecked(dest, recursive = true)
                    return false
                }
            }
            val cleaned = com.usefulunpacker.deleteOutputChecked(entryDir, recursive = true)
            if (!cleaned) return false
            return try {
                removeFromManifestIn(dir, entryId)
                true
            } catch (e: Exception) {
                // The restored destination is now the surviving copy: never roll it back.
                com.usefulunpacker.AppDiagnostics.failure("recycle_restore_manifest", e)
                false
            }
        }
        return false
    }

    fun emptyRecycleBin(context: Context): Boolean = synchronized(this) {
        com.usefulunpacker.deleteOutputChecked(recycleDir(context), recursive = true, cleanup = false)
    }

    fun autoClean(context: Context, prefs: SharedPreferences) {
        val days = autoCleanDays(prefs)
        if (days <= 0) return

        val lastClean = prefs.getLong("recycle_bin_last_clean", 0)
        val now = System.currentTimeMillis()
        if (now - lastClean < RECYCLE_BIN_CLEAN_INTERVAL_MS) return

        prefs.edit().putLong("recycle_bin_last_clean", now).commit()

        val cutoff = now - days * RECYCLE_BIN_CLEAN_INTERVAL_MS
        val dir = recycleDir(context)
        val manifest = readManifest(dir) ?: return
        val entries = manifest.getJSONArray("entries")
        val toRemove = mutableListOf<String>()

        for (i in 0 until entries.length()) {
            // autoClean runs on a bare thread{} (onResume) — a malformed
            // manifest entry must skip, not kill the process.
            val entry = entries.optJSONObject(i) ?: continue
            val id = com.usefulunpacker.observedAttempt("RecycleBin") { entry.getString("id") }.getOrNull() ?: continue
            val deletedAt = com.usefulunpacker.observedAttempt("RecycleBin") { entry.getLong("deletedAt") }.getOrDefault(0L)
            if (deletedAt < cutoff) {
                if (com.usefulunpacker.deleteOutputChecked(File(dir, id), recursive = true)) toRemove.add(id)
            }
        }

        if (toRemove.isNotEmpty()) {
            updateManifest(dir) { m ->
                val newEntries = JSONArray()
                val e = m.getJSONArray("entries")
                for (i in 0 until e.length()) {
                    if (e.getJSONObject(i).getString("id") !in toRemove) {
                        newEntries.put(e.getJSONObject(i))
                    }
                }
                m.put("entries", newEntries)
            }
        }
    }

    fun removeFromManifest(context: Context, entryId: String) = removeFromManifestIn(recycleDir(context), entryId)

    private fun removeFromManifestIn(dir: File, entryId: String) {
        updateManifest(dir) { manifest ->
            val entries = manifest.getJSONArray("entries")
            val newEntries = JSONArray()
            for (i in 0 until entries.length()) {
                if (entries.getJSONObject(i).getString("id") != entryId) {
                    newEntries.put(entries.getJSONObject(i))
                }
            }
            manifest.put("entries", newEntries)
        }
    }

    fun listEntries(context: Context): List<RecycleEntry> = listEntriesIn(recycleDir(context))

    internal fun listEntriesIn(dir: File): List<RecycleEntry> {
        val manifest = readManifest(dir)

        if (manifest == null) {
            return dir.listFiles()?.filter { it.isDirectory && it.name != "." && it.name != ".." }
                ?.mapNotNull { entryDir ->
                    val metaFile = File(entryDir, "_meta.json")
                    if (metaFile.exists()) {
                        try {
                            val meta = JSONObject(metaFile.readText())
                            if (!completeEntry(entryDir, meta)) return@mapNotNull null
                            RecycleEntry(
                                id = meta.getString("id"),
                                originalPath = File(meta.getString("originalPath")),
                                originalName = meta.getString("originalName"),
                                deletedAt = meta.getLong("deletedAt"),
                                isDirectory = meta.getBoolean("isDirectory"),
                                size = meta.optLong("size", 0)
                            )
                        } catch (e: Exception) { com.usefulunpacker.AppDiagnostics.failure("RecycleBin", e); null }
                    } else null
                }?.sortedByDescending { it.deletedAt } ?: emptyList()
        }

        val entries = manifest.getJSONArray("entries")
        return try {
            (0 until entries.length()).mapNotNull { i ->
                val e = entries.getJSONObject(i)
                if (!completeEntry(File(dir, e.getString("id")), e)) return@mapNotNull null
                RecycleEntry(
                    id = e.getString("id"),
                    originalPath = File(e.getString("originalPath")),
                    originalName = e.getString("originalName"),
                    deletedAt = e.getLong("deletedAt"),
                    isDirectory = e.getBoolean("isDirectory"),
                    size = e.optLong("size", 0)
                )
            }.sortedByDescending { it.deletedAt }
        } catch (e: Exception) { com.usefulunpacker.AppDiagnostics.failure("RecycleBin", e); emptyList() }
    }

    fun getUsedSize(context: Context): Long {
        // Sum the recorded per-entry sizes instead of walking the tree — the
        // bin regularly holds fully-extracted multi-GB packages, and a full
        // walk read as "recycle bin stuck" in settings.
        val dir = recycleDir(context)
        if (!dir.exists()) return 0
        val manifest = readManifest(dir)
        if (manifest != null) {
            val entries = manifest.getJSONArray("entries")
            var sum = 0L
            for (i in 0 until entries.length()) {
                sum += entries.optJSONObject(i)?.optLong("size", 0) ?: 0L
            }
            return sum
        }
        // No manifest: fall back to per-entry meta files (still no tree walk).
        var sum = 0L
        dir.listFiles()?.filter { it.isDirectory && it.name != "." && it.name != ".." }?.forEach { entryDir ->
            val metaFile = File(entryDir, "_meta.json")
            if (metaFile.exists()) {
                com.usefulunpacker.observedAttempt("RecycleBin") { sum += JSONObject(metaFile.readText()).optLong("size", 0) }
            }
        }
        return sum
    }

    fun getItemCount(context: Context): Int = itemCountIn(recycleDir(context))

    /**
     * Number of recycle entries in [dir], excluding the manifest file itself.
     * The home card counts restorable items, so counting raw children of the
     * recycle directory over-reported by one whenever manifest.json existed.
     */
    internal fun itemCountIn(dir: File): Int {
        val manifest = readManifest(dir)
        if (manifest != null) return manifest.optJSONArray("entries")?.length() ?: 0
        return dir.listFiles()?.count { it.isDirectory && it.name != "." && it.name != ".." } ?: 0
    }

    private fun uniqueFile(dir: File, name: String): File {
        var candidate = File(dir, name)
        if (!candidate.exists()) return candidate
        val ext = name.substringAfterLast('.', "")
        val base = if (ext.isNotEmpty()) name.substringBeforeLast('.') else name
        var i = 1
        while (candidate.exists()) {
            candidate = if (ext.isNotEmpty()) File(dir, "$base ($i).$ext") else File(dir, "$base ($i)")
            i++
        }
        return candidate
    }

    private fun completeEntry(entryDir: File, meta: JSONObject): Boolean {
        if (!meta.optBoolean("complete", true)) return false
        val source = File(entryDir, meta.optString("storageName", meta.optString("originalName")))
        return source.parentFile?.canonicalPath == entryDir.canonicalPath && source.exists()
    }

    private fun recordEntry(dir: File, meta: JSONObject) = updateManifest(dir) { manifest ->
        val entries = manifest.getJSONArray("entries")
        val id = meta.getString("id")
        val existing = (0 until entries.length()).firstOrNull { entries.getJSONObject(it).optString("id") == id }
        if (existing == null) entries.put(meta) else entries.put(existing, meta)
    }

    private fun readManifest(dir: File): JSONObject? {
        synchronized(this) {
            val file = File(dir, MANIFEST)
            if (!file.exists()) return null
            return try {
                val content = file.readText()
                if (content.isBlank()) null
                else JSONObject(content)
            } catch (e: Exception) { com.usefulunpacker.AppDiagnostics.failure("RecycleBin", e);
                file.renameTo(File(dir, "$MANIFEST.bak"))
                null
            }
        }
    }

    private fun updateManifest(dir: File, transform: (JSONObject) -> Unit) {
        synchronized(this) {
            val file = File(dir, MANIFEST)
            val manifest = if (file.exists()) {
                val content = file.readText()
                if (content.isBlank()) recoverManifest(dir)
                else try { JSONObject(content) } catch (e: Exception) { com.usefulunpacker.AppDiagnostics.failure("RecycleBin", e); recoverManifest(dir) }
            } else {
                recoverManifest(dir)
            }

            transform(manifest)
            // Atomic write: never leave a half-written manifest (a crash mid-write
            // would corrupt the recycle index and strand every entry).
            val tmp = File(dir, "$MANIFEST.tmp")
            tmp.writeText(manifest.toString(2))
            if (!tmp.renameTo(file)) {
                // rename failed (cross-device etc.) — fall back to direct write
                file.writeText(manifest.toString(2))
                com.usefulunpacker.deleteOutputChecked(tmp)
            }
        }
    }

    /// When the manifest JSON is corrupt, rebuild it from the on-disk entry
    /// directories (each has a `_meta.json`) so no entry is stranded and lost.
    private fun recoverManifest(dir: File): JSONObject {
        val manifest = createEmptyManifest()
        val entries = manifest.getJSONArray("entries")
        dir.listFiles()?.filter { it.isDirectory && it.name != "." && it.name != ".." }
            ?.forEach { entryDir ->
                val metaFile = File(entryDir, "_meta.json")
                if (metaFile.exists()) {
                    try {
                        val meta = JSONObject(metaFile.readText())
                        if (meta.getString("id").isNotEmpty() && completeEntry(entryDir, meta)) {
                            entries.put(meta)
                        }
                    } catch (e: Exception) { com.usefulunpacker.AppDiagnostics.failure("RecycleBin", e); /* skip bad meta */ }
                }
            }
        return manifest
    }

    private fun createEmptyManifest(): JSONObject {
        return JSONObject().apply {
            put("version", 1)
            put("entries", JSONArray())
        }
    }
}
