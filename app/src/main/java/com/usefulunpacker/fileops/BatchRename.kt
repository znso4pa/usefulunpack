package com.usefulunpacker

import java.io.File
import java.util.Locale
import java.util.UUID

internal data class BatchRenameRule(
    val find: String = "",
    val replacement: String = "",
    val regex: Boolean = false,
    val caseSensitive: Boolean = true,
    val template: String = "",
    val keepExtension: Boolean = true,
    val startNumber: Int = 1,
    val step: Int = 1,
)

internal data class BatchRenameChange(
    val source: File,
    val target: File,
    val unchanged: Boolean = false,
)

internal data class BatchRenamePlan(
    val changes: List<BatchRenameChange>,
    val errors: List<String>,
) {
    val valid: Boolean get() = errors.isEmpty()
    val pendingCount: Int get() = changes.count { !it.unchanged }
}

internal data class BatchRenameResult(
    val renamed: Int,
    val errors: List<String>,
) {
    val ok: Boolean get() = errors.isEmpty()
}

/**
 * Previewable, conflict-checked batch rename. Source files are only touched
 * by [execute]; it validates every target first and stages sources to
 * temporary sibling names so swaps/cycles and rollback cannot destroy data.
 */
internal object BatchRename {
    private val numberToken = Regex("\\{n(?::(\\d{1,2}))?\\}")

    fun plan(files: List<File>, rule: BatchRenameRule): BatchRenamePlan {
        if (files.isEmpty()) return BatchRenamePlan(emptyList(), listOf("NO_FILES"))
        if (rule.step == 0) return BatchRenamePlan(emptyList(), listOf("STEP_ZERO"))
        val compiled = if (rule.find.isNotEmpty() && rule.regex) {
            try {
                Regex(rule.find, if (rule.caseSensitive) emptySet() else setOf(RegexOption.IGNORE_CASE))
            } catch (e: Exception) {
                return BatchRenamePlan(emptyList(), listOf("INVALID_REGEX:${e.message ?: "PATTERN"}"))
            }
        } else null

        val changes = ArrayList<BatchRenameChange>()
        val errors = ArrayList<String>()
        val distinct = files.distinctBy { it.absolutePath }
        for ((index, file) in distinct.withIndex()) {
            if (!file.exists()) {
                errors += "MISSING_SOURCE:${file.name}"
                continue
            }
            if (file.parentFile == null) {
                errors += "NO_PARENT:${file.name}"
                continue
            }
            val name = proposedName(file, rule, compiled, index)
            if (name == null) {
                errors += "INVALID_NAME:${file.name}"
                continue
            }
            if (!validComponent(name)) {
                errors += "INVALID_NAME:${file.name}"
                continue
            }
            val target = File(file.parentFile, name)
            changes += BatchRenameChange(file, target, file.name == name)
        }
        if (errors.isEmpty()) {
            val plannedSources = changes.filter { !it.unchanged }.associateBy { it.source.absolutePath }
            val seenTargets = HashMap<String, BatchRenameChange>()
            for (change in changes) {
                if (change.unchanged) continue
                val key = change.target.absolutePath.lowercase(Locale.ROOT)
                if (seenTargets.put(key, change) != null) {
                    errors += "DUPLICATE_TARGET:${change.target.name}"
                    continue
                }
                val existing = change.target
                if (existing.exists() && existing.absolutePath != change.source.absolutePath) {
                    val other = plannedSources[existing.absolutePath]
                    if (other == null) errors += "TARGET_EXISTS:${change.target.name}"
                }
            }
        }
        return BatchRenamePlan(changes, errors.distinct())
    }

    fun execute(plan: BatchRenamePlan): BatchRenameResult {
        if (!plan.valid) return BatchRenameResult(0, plan.errors)
        val pending = plan.changes.filter { !it.unchanged }
        if (pending.isEmpty()) return BatchRenameResult(0, emptyList())
        for (change in pending) {
            if (!change.source.exists()) return BatchRenameResult(0, listOf("MISSING_SOURCE:${change.source.name}"))
            if (!change.source.parentFile?.isDirectory.orFalse()) {
                return BatchRenameResult(0, listOf("MISSING_PARENT:${change.source.name}"))
            }
        }
        val temps = ArrayList<Pair<BatchRenameChange, File>>()
        val errors = ArrayList<String>()
        try {
            for (change in pending) {
                val temp = File(change.source.parentFile, ".uu-batch-${UUID.randomUUID()}.tmp")
                if (change.source.renameTo(temp)) {
                    temps += change to temp
                } else {
                    errors += "STAGE_FAILED:${change.source.name}"
                    break
                }
            }
        } finally {
            if (errors.isNotEmpty() && temps.isNotEmpty()) {
                for ((change, temp) in temps.asReversed()) {
                    if (!temp.renameTo(change.source)) errors += "ROLLBACK_FAILED:${change.source.name}"
                }
                temps.clear()
            }
        }
        if (errors.isNotEmpty()) return BatchRenameResult(0, errors)

        val done = ArrayList<Pair<BatchRenameChange, File>>()
        for ((change, temp) in temps) {
            if (change.target.exists()) {
                errors += "TARGET_EXISTS:${change.target.name}"
                break
            }
            if (temp.renameTo(change.target)) {
                done += change to temp
            } else {
                errors += "RENAME_FAILED:${change.source.name}"
                break
            }
        }
        if (errors.isNotEmpty()) {
            for ((change, _) in done.asReversed()) {
                if (change.target.exists() && !change.target.renameTo(change.source)) {
                    errors += "ROLLBACK_FAILED:${change.source.name}"
                }
            }
            for (change in pending) {
                if (done.any { it.first === change }) continue
                val temp = temps.firstOrNull { it.first === change }?.second ?: continue
                if (temp.exists() && !temp.renameTo(change.source)) errors += "ROLLBACK_FAILED:${change.source.name}"
            }
            return BatchRenameResult(0, errors)
        }
        return BatchRenameResult(done.size, emptyList())
    }

    private fun proposedName(
        file: File,
        rule: BatchRenameRule,
        compiled: Regex?,
        index: Int,
    ): String? {
        val original = file.name
        val ext = if (!file.isDirectory && original.contains('.')) original.substringAfterLast('.', "") else ""
        val hasExt = ext.isNotEmpty()
        val base = if (rule.keepExtension && hasExt) original.dropLast(ext.length + 1) else original
        var transformed = base
        if (rule.find.isNotEmpty()) {
            transformed = if (compiled != null) {
                try { compiled.replace(transformed, rule.replacement) } catch (_: Exception) { return null }
            } else if (rule.caseSensitive) {
                transformed.replace(rule.find, rule.replacement)
            } else {
                transformed.replace(rule.find, rule.replacement, ignoreCase = true)
            }
        }
        if (rule.template.isBlank()) {
            return if (rule.keepExtension && hasExt) "$transformed.$ext" else transformed
        }
        val number = rule.startNumber + index * rule.step
        var generated = rule.template
        generated = numberToken.replace(generated) { match ->
            val width = match.groupValues[1].toIntOrNull()?.coerceIn(1, 12)
            val digits = number.toString()
            if (width != null) digits.padStart(width, '0') else digits
        }
        generated = generated.replace("{name}", transformed).replace("{ext}", ext)
        val hasExtToken = "{ext}" in rule.template
        return if (rule.keepExtension && hasExt && !hasExtToken) "$generated.$ext" else generated
    }

    internal fun validComponent(name: String): Boolean {
        if (name.isEmpty() || name == "." || name == ".." || name.length > 240) return false
        if (name.contains('/') || name.contains('\\')) return false
        if (name.any { it.isISOControl() }) return false
        return true
    }
}

private fun Boolean?.orFalse(): Boolean = this == true
