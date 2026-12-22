package com.usefulunpacker

import android.content.SharedPreferences
import java.io.File
import java.util.Locale
import java.util.UUID

/**
 * Generic container conversion between ZIP, 7z and TAR. The archive is
 * extracted into a private cache directory and repacked to a new sibling
 * copy; the source archive is never modified.
 */
internal object ArchiveConverter {
    val formats: List<String> = listOf("zip", "7z", "tar")

    fun sourceFormatOf(file: File): String? {
        if (!file.isFile) return null
        val fmt = detectFormat(file) ?: detectFormatByMagic(file)
        return fmt?.takeIf { it in formats }
    }

    fun targetsFor(sourceFormat: String): List<String> = formats.filter { it != sourceFormat }

    fun extensionFor(targetFormat: String): String = when (targetFormat) {
        "zip" -> "zip"
        "7z" -> "7z"
        "tar" -> "tar"
        else -> targetFormat
    }

    fun defaultOutputBase(source: File, targetFormat: String): String {
        val base = source.nameWithoutExtension.ifEmpty { source.name }
        return "$base-converted"
    }

    /** User edits only the base name; the target extension is appended once. */
    fun sanitizeBaseName(raw: String, targetFormat: String): String? {
        var value = raw.trim()
        val suffix = ".${extensionFor(targetFormat)}"
        if (value.endsWith(suffix, ignoreCase = true)) value = value.dropLast(suffix.length).trim()
        if (!BatchRename.validComponent(value)) return null
        if (value.length > 180) return null
        return value
    }

    fun outputFile(directory: File, base: String, targetFormat: String): File =
        uniqueFile(directory, "$base.${extensionFor(targetFormat)}")

    fun convert(
        tempRoot: File,
        source: File,
        sourceFormat: String,
        targetFormat: String,
        output: File,
        prefs: SharedPreferences,
        sourcePassword: String,
        targetPassword: String,
        level: Int,
        isCancelled: () -> Boolean,
        onStage: (String) -> Unit = {},
    ): String? {
        if (sourceFormat !in formats || targetFormat !in targetsFor(sourceFormat)) return "UNSUPPORTED_CONVERSION"
        if (source.canonicalFile == output.canonicalFile) return "OUTPUT_EQUALS_SOURCE"
        val tempDir = File(tempRoot, "archive-convert/${UUID.randomUUID()}")
        try {
            if (!tempDir.mkdirs()) return "TEMP_FAILED"
            onStage("extract")
            val extracted = extractByFormat(sourceFormat, source.path, tempDir.path, "", prefs, sourcePassword)
            if (isCancelled()) {
                deleteOutputChecked(output)
                return "CANCELLED"
            }
            if (!extracted.counts.ok) {
                deleteOutputChecked(output)
                return extracted.error ?: "EXTRACT_FAILED"
            }
            onStage("compress")
            val packed = compressDispatch(
                tempDir, output, targetFormat, level, targetPassword, prefs,
                splitOverride = 0L, enc = "",
            )
            if (isCancelled()) {
                deleteOutputChecked(output)
                return "CANCELLED"
            }
            if (!packed) {
                deleteOutputChecked(output)
                return PackErrors.last.ifEmpty { "COMPRESS_FAILED" }
            }
            if (!output.isFile) {
                deleteOutputChecked(output)
                return "OUTPUT_MISSING"
            }
            return null
        } catch (e: java.util.concurrent.CancellationException) {
            deleteOutputChecked(output)
            return "CANCELLED"
        } catch (e: Exception) {
            deleteOutputChecked(output)
            return e.message ?: e.javaClass.simpleName
        } finally {
            deleteOutputChecked(tempDir, recursive = true)
        }
    }
}
