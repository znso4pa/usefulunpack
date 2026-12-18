package com.usefulunpacker.scripttext

import com.usefulunpacker.AppDiagnostics
import com.usefulunpacker.McpInputException
import com.usefulunpacker.OperationTrace
import com.usefulunpacker.TaskKernel
import com.usefulunpacker.WorkspaceProject
import java.io.File
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/**
 * Glue between the generic script framework and workspace project defaults:
 * source/target encoding fallback, dictionary-seeded templates, artifact output
 * folders and task-chain audit binding. Engine-specific behavior stays in adapters.
 */
internal object ScriptWorkspaceSupport {
    fun projectFor(root: File, fallback: File? = null): WorkspaceProject? =
        WorkspaceProject.open(root) ?: WorkspaceProject.findFor(root)
            ?: fallback?.let { WorkspaceProject.open(it) ?: WorkspaceProject.findFor(it) }

    /** Load a profile and adapt unspecified encodings to the project's encoding config. */
    fun loadProfile(cwd: File, root: File, reference: String): ScriptProfile {
        val base = ScriptProfileStore.load(cwd, reference)
        return adaptEncoding(base, projectFor(root, cwd))
    }

    fun adaptEncoding(profile: ScriptProfile, project: WorkspaceProject?): ScriptProfile {
        if (project == null) return profile
        val encoding = normalizeScriptEncoding(project.config.encoding)
        return profile.withEncodings(encoding, encoding)
    }

    fun dictionaryMap(project: WorkspaceProject?): Map<String, String> {
        if (project == null) return emptyMap()
        val result = LinkedHashMap<String, String>()
        for ((source, target) in project.dictionaryPairs(1024)) {
            if (source !in result) result[source] = target
        }
        return result
    }

    fun templateText(extraction: ScriptExtraction, format: ScriptTemplateFormat, project: WorkspaceProject?): String =
        ScriptTextPipeline.templateText(extraction, format, dictionaryMap(project))

    fun defaultOutputDir(root: File, profileId: String, project: WorkspaceProject?): File {
        val stamp = SimpleDateFormat("yyyyMMdd-HHmmss-SSS", Locale.ROOT).format(Date())
        val safeId = profileId.replace(Regex("[^a-z0-9._-]"), "_").take(48).ifEmpty { "profile" }
        val base = if (project != null) {
            File(project.artifactsDir, "script-$safeId-$stamp")
        } else {
            val absRoot = root.absoluteFile
            File(absRoot.parentFile ?: absRoot, "${absRoot.name}-script-$safeId-$stamp")
        }
        var candidate = base
        var suffix = 1
        while (candidate.exists() && suffix < 100) {
            candidate = File(base.parentFile, "${base.name}-$suffix")
            suffix++
        }
        return candidate
    }

    fun resolveOutputPath(root: File, raw: String): File {
        val value = raw.trim()
        if (value.isEmpty()) throw McpInputException("Output folder is required")
        val file = File(value)
        return if (file.isAbsolute) file else File(root, value)
    }

    /** Attach the active diagnostic chain to a workspace so TaskKernel records chains/<id>.json. */
    fun bindCurrentChain(project: WorkspaceProject?) {
        if (project == null) return
        val id = AppDiagnostics.currentTrace()?.id ?: return
        TaskKernel.setWorkspace(id, project.root)
    }

    fun publishOutputs(trace: OperationTrace?, outputDir: File, outputs: List<String>) {
        if (trace == null) return
        val canonicalRoot = try { outputDir.canonicalFile.toPath() } catch (_: Exception) { return }
        for (relative in outputs) {
            try {
                val file = File(outputDir, relative).canonicalFile
                if (file.toPath().startsWith(canonicalRoot)) trace.publishOutput(file)
            } catch (_: Exception) {
                // A bad relative path is already reported by compile; never crash result publication.
            }
        }
    }
}
