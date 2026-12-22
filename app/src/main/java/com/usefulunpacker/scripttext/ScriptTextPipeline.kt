package com.usefulunpacker.scripttext

import com.usefulunpacker.McpInputException
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.nio.file.Files
import java.nio.file.LinkOption.NOFOLLOW_LINKS
import java.nio.file.StandardCopyOption
import java.util.Locale
import java.util.concurrent.CancellationException

internal data class ScriptTranslationItem(val name: String?, val message: String)

internal sealed class ScriptTranslations {
    data class Dictionary(val map: Map<String, String>) : ScriptTranslations()
    data class Items(val items: List<ScriptTranslationItem>) : ScriptTranslations()

    companion object {
        const val MAX_BYTES = 4 * 1024 * 1024

        fun parse(text: String): ScriptTranslations {
            if (text.toByteArray(Charsets.UTF_8).size > MAX_BYTES) throw McpInputException("Translations exceed 4 MiB")
            val trimmed = text.removePrefix("\uFEFF").trimStart()
            if (trimmed.startsWith("{")) {
                val obj = try { JSONObject(trimmed) } catch (_: Exception) { throw McpInputException("Translations are not valid JSON") }
                val map = LinkedHashMap<String, String>()
                for (key in obj.keys()) {
                    val value = obj.opt(key)
                    if (value is String) map[key] = value
                    else throw McpInputException("Translation dictionary values must be strings")
                }
                return Dictionary(map)
            }
            if (trimmed.startsWith("[")) {
                val array = try { JSONArray(trimmed) } catch (_: Exception) { throw McpInputException("Translations are not valid JSON") }
                val items = ArrayList<ScriptTranslationItem>()
                for (i in 0 until array.length()) {
                    val obj = array.optJSONObject(i) ?: throw McpInputException("Translation item ${i + 1} must be an object")
                    val nameRaw = obj.opt("name")
                    val name = when (nameRaw) {
                        null, JSONObject.NULL -> null
                        is String -> nameRaw
                        else -> throw McpInputException("Translation item ${i + 1} name must be a string")
                    }
                    val messageRaw = obj.opt("message")
                    if (messageRaw !is String) throw McpInputException("Translation item ${i + 1} needs a string message")
                    items += ScriptTranslationItem(name, messageRaw)
                }
                return Items(items)
            }
            if (trimmed.isNotEmpty()) return Dictionary(parseCsvOrTsv(trimmed))
            throw McpInputException("Translations must be a JSON dictionary, an array of {name,message} items, or a CSV/TSV dictionary")
        }

        private fun parseCsvOrTsv(trimmed: String): Map<String, String> {
            val firstLine = trimmed.lineSequence().firstOrNull { it.isNotBlank() } ?: ""
            val delimiter = when {
                firstLine.contains('\t') -> '\t'
                firstLine.contains(',') -> ','
                else -> throw McpInputException("Translations are not valid JSON or a CSV/TSV table")
            }
            val rows = parseDelimitedRows(trimmed, delimiter)
            if (rows.isEmpty()) throw McpInputException("Translations CSV/TSV is empty")
            val sourceHeaders = setOf("source", "original", "key", "原文")
            val targetHeaders = setOf("translation", "target", "value", "译文", "譯文")
            var start = 0
            if (rows[0].size == 2 && rows[0][0].trim().lowercase(Locale.ROOT) in sourceHeaders &&
                rows[0][1].trim().lowercase(Locale.ROOT) in targetHeaders) start = 1
            val map = LinkedHashMap<String, String>()
            for (index in start until rows.size) {
                val row = rows[index]
                if (row.all { it.isBlank() }) continue
                if (row.size != 2) throw McpInputException("Translations CSV/TSV row ${index + 1} must have 2 columns")
                map[row[0]] = row[1]
            }
            return map
        }

        private fun parseDelimitedRows(text: String, delimiter: Char): List<List<String>> {
            val rows = ArrayList<List<String>>()
            var row = ArrayList<String>()
            val field = StringBuilder()
            var inQuotes = false
            var i = 0
            while (i < text.length) {
                val c = text[i]
                if (inQuotes) {
                    if (c == '"') {
                        if (i + 1 < text.length && text[i + 1] == '"') {
                            field.append('"')
                            i += 2
                            continue
                        }
                        inQuotes = false
                        i++
                        continue
                    }
                    field.append(c)
                    i++
                    continue
                }
                when (c) {
                    '"' -> {
                        if (field.isEmpty()) inQuotes = true else field.append(c)
                        i++
                    }
                    delimiter -> {
                        row.add(field.toString())
                        field.setLength(0)
                        i++
                    }
                    '\r' -> {
                        if (i + 1 < text.length && text[i + 1] == '\n') i++
                        row.add(field.toString())
                        field.setLength(0)
                        rows.add(row)
                        row = ArrayList()
                        i++
                    }
                    '\n' -> {
                        row.add(field.toString())
                        field.setLength(0)
                        rows.add(row)
                        row = ArrayList()
                        i++
                    }
                    else -> {
                        field.append(c)
                        i++
                    }
                }
            }
            if (inQuotes) throw McpInputException("Translations CSV/TSV has an unclosed quote")
            if (field.isNotEmpty() || row.isNotEmpty()) {
                row.add(field.toString())
                rows.add(row)
            }
            return rows
        }
    }
}

internal data class ScriptTextDiff(
    val path: String,
    val line: Int,
    val locator: String?,
    val original: String,
    val translated: String,
)

internal data class ScriptCompileReport(
    val profileId: String,
    val filesScanned: Int,
    val filesWritten: Int,
    val changedPieces: Int,
    val unchangedPieces: Int,
    val emptyTranslationPieces: Int,
    val outputs: List<String>,
    val errors: List<String>,
    val notes: List<String>,
    val truncated: Boolean,
    val dryRun: Boolean = false,
    val filesPlanned: Int = 0,
    val changedFiles: Int = 0,
    val copyUnchanged: Boolean = true,
    val diffs: List<ScriptTextDiff> = emptyList(),
)

internal enum class ScriptTemplateFormat(val wire: String) {
    DICT("dict"), ITEMS("items"), CSV("csv"), TSV("tsv");

    companion object {
        fun of(raw: String?): ScriptTemplateFormat? = entries.firstOrNull { it.wire == raw?.trim()?.lowercase(Locale.ROOT) }
    }
}

internal object ScriptTextPipeline {
    private val skipDirectories = setOf(
        ".git", "node_modules", "__pycache__", "save", "saves", "cache", "temp", "tmp",
    )

    fun extract(
        root: File,
        profile: ScriptProfile,
        limits: ScriptExtractLimits = ScriptExtractLimits(),
        isCancelled: () -> Boolean = { false },
    ): ScriptExtraction = extractInternal(root, profile, limits, isCancelled, null)

    private fun extractInternal(
        root: File,
        profile: ScriptProfile,
        limits: ScriptExtractLimits,
        isCancelled: () -> Boolean,
        excludeDir: File?,
    ): ScriptExtraction {
        if (!root.isDirectory) throw McpInputException("Choose an existing game directory")
        val rootCanonical = try { root.canonicalFile } catch (_: Exception) { throw McpInputException("Choose a readable game directory") }
        val excludeCanonical = excludeDir?.let { dir ->
            try { dir.canonicalFile } catch (_: Exception) { null }
        }
        val adapter = ScriptTextAdapters.get(profile.adapter)
        val scan = scanFiles(rootCanonical, profile, limits, excludeCanonical, isCancelled)
        val notes = LinkedHashSet<String>()
        fun note(value: String) {
            if (notes.size < limits.maxNotes) notes += value
        }
        scan.notes.forEach(::note)
        val documents = ArrayList<ScriptDocument>()
        val errors = ArrayList<String>()
        var skipped = scan.skipped
        var truncated = scan.truncated
        var totalPieces = 0
        for (file in scan.files) {
            if (isCancelled()) throw CancellationException("cancelled")
            if (totalPieces >= limits.maxPieces) { truncated = true; note("PIECE_LIMIT"); break }
            val relative = rootCanonical.toPath().relativize(file.toPath()).toString().replace(File.separatorChar, '/')
            val bytes = try { Files.readAllBytes(file.toPath()) } catch (_: Exception) {
                skipped++
                note("READ_FAILED:$relative")
                continue
            }
            if (bytes.size.toLong() > limits.maxFileBytes) {
                skipped++
                note("LARGE_FILE:$relative")
                continue
            }
            val context = ScriptAdapterExtractContext(
                profile = profile,
                relativePath = relative,
                bytes = bytes,
                limits = limits,
                maxPieces = limits.maxPieces - totalPieces,
                isCancelled = isCancelled,
                note = ::note,
            )
            val document = try {
                adapter.extract(context)
            } catch (e: CancellationException) {
                throw e
            } catch (e: ScriptFormatException) {
                skipped++
                note("FILE_FAILED:$relative:${e.message ?: "FORMAT"}")
                errors += "$relative: ${e.message ?: "FORMAT"}"
                continue
            } catch (e: Exception) {
                skipped++
                note("FILE_FAILED:$relative:${e.javaClass.simpleName}")
                errors += "$relative: ${e.message ?: e.javaClass.simpleName}"
                continue
            }
            documents += document
            document.notes.forEach(::note)
            totalPieces += document.pieces.size
            if (document.truncated) { truncated = true; note("PIECE_LIMIT"); break }
        }
        if (scan.files.size >= limits.maxFiles) truncated = true

        val pieces = ArrayList<ScriptPieceRef>()
        val items = ArrayList<ScriptItemRef>()
        val publicItems = ArrayList<ScriptParagraphItem>()
        var base = 0
        for ((docIndex, doc) in documents.withIndex()) {
            val speakers = arrayOfNulls<String>(doc.pieces.size)
            for (item in doc.items) {
                if (item.name != null) {
                    for (pieceIndex in item.messagePieceIndices) if (pieceIndex in speakers.indices) speakers[pieceIndex] = item.name
                }
            }
            for (piece in doc.pieces) {
                val unit = doc.units.getOrNull(piece.unitIndex)
                val kind = when {
                    piece.isName -> ScriptTextKind.NAME
                    piece.type?.lowercase(Locale.ROOT) in setOf("select", "choice", "option") -> ScriptTextKind.CHOICE
                    piece.isUnfinish -> ScriptTextKind.UNFINISH
                    else -> ScriptTextKind.DIALOGUE
                }
                val publicPiece = ScriptTextPiece(
                    path = doc.relativePath,
                    line = unit?.line ?: 0,
                    locator = unit?.locator,
                    text = piece.text,
                    kind = kind,
                    flags = piece.flags,
                    speaker = speakers.getOrNull(piece.localIndex),
                    start = piece.start,
                    end = piece.end,
                )
                pieces += ScriptPieceRef(docIndex, piece.localIndex, publicPiece)
            }
            for (item in doc.items) {
                val globalMessagePieces = item.messagePieceIndices.map { base + it }
                items += ScriptItemRef(
                    docIndex = docIndex,
                    name = item.name,
                    namePieceIndex = item.namePieceIndex?.let { base + it },
                    message = item.message,
                    messagePieceIndices = globalMessagePieces,
                    type = item.type,
                    path = doc.relativePath,
                )
                publicItems += ScriptParagraphItem(doc.relativePath, item.name, item.message, item.type)
            }
            base += doc.pieces.size
        }
        val report = ScriptExtractReport(
            profileId = profile.id,
            profileName = profile.name,
            adapter = profile.adapter,
            driver = profile.driver,
            filesScanned = documents.size,
            skipped = skipped,
            truncated = truncated,
            pieces = pieces.map { it.publicPiece },
            items = publicItems,
            notes = notes.toList(),
        )
        return ScriptExtraction(rootCanonical, profile, documents, pieces, items, report)
    }

    private data class ScanResult(
        val files: List<File>,
        val skipped: Int,
        val truncated: Boolean,
        val notes: List<String>,
    )

    private fun scanFiles(
        root: File,
        profile: ScriptProfile,
        limits: ScriptExtractLimits,
        excludeDir: File?,
        isCancelled: () -> Boolean,
    ): ScanResult {
        val notes = ArrayList<String>()
        var skipped = 0
        var truncated = false
        val queue = ArrayDeque<Pair<File, Int>>()
        queue.add(root to 0)
        val seen = HashSet<String>()
        val files = ArrayList<File>()
        var directories = 0
        while (queue.isNotEmpty() && files.size < limits.maxFiles) {
            if (isCancelled()) throw CancellationException("cancelled")
            val (dir, depth) = queue.removeFirst()
            val key = try { dir.canonicalPath } catch (_: Exception) { continue }
            if (!seen.add(key)) continue
            if (++directories > limits.maxDirectories) { truncated = true; notes += "DIRECTORY_LIMIT"; break }
            val children = try {
                dir.listFiles()?.sortedBy { it.name.lowercase(Locale.ROOT) }.orEmpty()
            } catch (_: Exception) {
                skipped++
                continue
            }
            if (children.size > limits.maxDirectoryEntries) {
                skipped++
                notes += "DIRECTORY_ENTRY_LIMIT"
                continue
            }
            for (child in children) {
                if (isCancelled()) throw CancellationException("cancelled")
                if (files.size >= limits.maxFiles) { truncated = true; break }
                val name = child.name
                if (name.startsWith(".") || name.startsWith(".uu-mcp-")) continue
                if (Files.isSymbolicLink(child.toPath())) { skipped++; continue }
                if (child.isDirectory) {
                    val childCanonical = try { child.canonicalFile } catch (_: Exception) { null } ?: continue
                    if (excludeDir != null && (childCanonical == excludeDir || childCanonical.toPath().startsWith(excludeDir.toPath()))) continue
                    if (depth < limits.maxDepth && name.lowercase(Locale.ROOT) !in skipDirectories) {
                        queue.add(childCanonical to depth + 1)
                    } else if (depth >= limits.maxDepth) truncated = true
                    continue
                }
                if (!child.isFile || !profile.matches(name)) continue
                val canonical = try { child.canonicalFile } catch (_: Exception) { null } ?: continue
                if (!canonical.toPath().startsWith(root.toPath())) continue
                if (excludeDir != null && canonical.toPath().startsWith(excludeDir.toPath())) continue
                files += canonical
            }
        }
        if (queue.isNotEmpty()) truncated = true
        files.sortBy { root.toPath().relativize(it.toPath()).toString().replace(File.separatorChar, '/').lowercase(Locale.ROOT) }
        return ScanResult(files, skipped, truncated, notes)
    }

    fun compile(
        root: File,
        profile: ScriptProfile,
        translations: ScriptTranslations,
        outputDir: File,
        limits: ScriptExtractLimits = ScriptExtractLimits(),
        isCancelled: () -> Boolean = { false },
        copyUnchanged: Boolean = true,
    ): ScriptCompileReport = compileInternal(root, profile, translations, outputDir, limits, isCancelled, dryRun = false, copyUnchanged = copyUnchanged)

    /** Validate and compute the rewrite report without creating or writing output files. */
    fun preflight(
        root: File,
        profile: ScriptProfile,
        translations: ScriptTranslations,
        outputDir: File,
        limits: ScriptExtractLimits = ScriptExtractLimits(),
        isCancelled: () -> Boolean = { false },
        copyUnchanged: Boolean = true,
    ): ScriptCompileReport = compileInternal(root, profile, translations, outputDir, limits, isCancelled, dryRun = true, copyUnchanged = copyUnchanged)

    private fun compileInternal(
        root: File,
        profile: ScriptProfile,
        translations: ScriptTranslations,
        outputDir: File,
        limits: ScriptExtractLimits,
        isCancelled: () -> Boolean,
        dryRun: Boolean,
        copyUnchanged: Boolean,
    ): ScriptCompileReport {
        val rootCanonical = try { root.canonicalFile } catch (_: Exception) { throw McpInputException("Choose an existing game directory") }
        if (!rootCanonical.isDirectory) throw McpInputException("Choose an existing game directory")
        val outputCanonical = validateOutputDir(rootCanonical, outputDir)
        val extraction = extractInternal(rootCanonical, profile, limits, isCancelled, outputCanonical)
        return compileExtractionInternal(extraction, translations, outputCanonical, isCancelled, dryRun, copyUnchanged)
    }

    private fun validateOutputDir(rootCanonical: File, outputDir: File): File {
        if (Files.isSymbolicLink(outputDir.toPath())) throw McpInputException("Output directory cannot be a symbolic link")
        val abs = outputDir.absoluteFile
        val outputCanonical = try {
            when {
                outputDir.exists() -> outputDir.canonicalFile
                abs.parentFile != null -> File(abs.parentFile.canonicalFile, abs.name)
                else -> abs
            }
        } catch (_: Exception) { throw McpInputException("Output directory is invalid") }
        if (outputCanonical == rootCanonical || rootCanonical.toPath().startsWith(outputCanonical.toPath())) {
            throw McpInputException("Output directory must not be or contain the source directory")
        }
        if (outputCanonical.exists() && !outputCanonical.isDirectory) throw McpInputException("Output path must be a directory")
        if (Files.isSymbolicLink(outputCanonical.toPath())) throw McpInputException("Output directory cannot be a symbolic link")
        return outputCanonical
    }

    fun compile(
        extraction: ScriptExtraction,
        translations: ScriptTranslations,
        outputDir: File,
        isCancelled: () -> Boolean = { false },
        copyUnchanged: Boolean = true,
    ): ScriptCompileReport = compileExtractionInternal(
        extraction, translations, validateOutputDir(extraction.root, outputDir), isCancelled, dryRun = false, copyUnchanged = copyUnchanged)

    fun preflight(
        extraction: ScriptExtraction,
        translations: ScriptTranslations,
        outputDir: File,
        isCancelled: () -> Boolean = { false },
        copyUnchanged: Boolean = true,
    ): ScriptCompileReport = compileExtractionInternal(
        extraction, translations, validateOutputDir(extraction.root, outputDir), isCancelled, dryRun = true, copyUnchanged = copyUnchanged)

    private fun compileExtractionInternal(
        extraction: ScriptExtraction,
        translations: ScriptTranslations,
        outputCanonical: File,
        isCancelled: () -> Boolean,
        dryRun: Boolean,
        copyUnchanged: Boolean,
    ): ScriptCompileReport {
        val profile = extraction.profile
        if (outputCanonical.exists() && !outputCanonical.isDirectory) throw McpInputException("Output path must be a directory")
        if (Files.isSymbolicLink(outputCanonical.toPath())) throw McpInputException("Output directory cannot be a symbolic link")
        val translatedByGlobal = HashMap<Int, String>()
        var emptyPieces = 0
        fun put(pieceIndex: Int, value: String?) {
            if (value == null) return
            val original = extraction.pieces.getOrNull(pieceIndex)?.publicPiece?.text ?: return
            if (value.isEmpty() && !profile.allowEmptyTranslation) {
                emptyPieces++
                return
            }
            if (value == original) return
            translatedByGlobal[pieceIndex] = value
        }
        when (translations) {
            is ScriptTranslations.Dictionary -> {
                for ((index, ref) in extraction.pieces.withIndex()) {
                    translations.map[ref.publicPiece.text]?.let { put(index, it) }
                }
            }
            is ScriptTranslations.Items -> {
                if (translations.items.size != extraction.items.size) {
                    throw McpInputException("Translation items (${translations.items.size}) do not match extracted items (${extraction.items.size})")
                }
                for (index in extraction.items.indices) {
                    val original = extraction.items[index]
                    val translated = translations.items[index]
                    original.namePieceIndex?.let { pieceIndex ->
                        if (translated.name != null) put(pieceIndex, translated.name)
                    }
                    val messagePieces = original.messagePieceIndices
                    if (messagePieces.isEmpty()) continue
                    if (messagePieces.size == 1) {
                        put(messagePieces[0], translated.message)
                    } else {
                        val separator = extraction.profile.paragraphSeparator
                        val split = if (separator.isEmpty()) listOf(translated.message) else translated.message.split(separator)
                        if (split.size == messagePieces.size) {
                            for (i in messagePieces.indices) put(messagePieces[i], split[i])
                        } else if (translated.message != original.message) {
                            throw McpInputException("Translation item ${index + 1} line count does not match the original paragraph")
                        }
                    }
                }
            }
        }
        val errors = ArrayList<String>()
        val outputs = ArrayList<String>()
        val notes = LinkedHashSet<String>()
        val diffs = ArrayList<ScriptTextDiff>()
        var changed = 0
        var unchanged = 0
        var changedFiles = 0
        val adapter = ScriptTextAdapters.get(profile.adapter)
        var base = 0
        for (doc in extraction.documents) {
            if (isCancelled()) throw CancellationException("cancelled")
            val localTranslations = LinkedHashMap<Int, String>()
            for (piece in doc.pieces) {
                translatedByGlobal[base + piece.localIndex]?.let { localTranslations[piece.localIndex] = it }
                val translated = translatedByGlobal[base + piece.localIndex] ?: continue
                val unit = doc.units.getOrNull(piece.unitIndex)
                diffs += ScriptTextDiff(
                    path = doc.relativePath,
                    line = unit?.line ?: 0,
                    locator = unit?.locator,
                    original = piece.text,
                    translated = translated,
                )
            }
            val context = ScriptAdapterCompileContext(profile, doc.relativePath, doc, localTranslations)
            val result = try {
                adapter.compile(context)
            } catch (e: ScriptFormatException) {
                errors += "${doc.relativePath}: ${e.message ?: "COMPILE_FAILED"}"
                base += doc.pieces.size
                continue
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                errors += "${doc.relativePath}: ${e.message ?: e.javaClass.simpleName}"
                base += doc.pieces.size
                continue
            }
            val changedBytes = !result.bytes.contentEquals(doc.sourceBytes)
            val changedFile = result.changedPieces > 0 || changedBytes
            changed += result.changedPieces
            unchanged += result.unchangedPieces
            if (changedFile) changedFiles++
            result.notes.forEach { if (notes.size < 32) notes += it }
            if (!copyUnchanged && !changedFile) {
                base += doc.pieces.size
                continue
            }
            val target = try {
                val normalized = normalizeOutputRelative(doc.relativePath)
                if (!dryRun) {
                    ensureOutputRoot(outputCanonical)
                    writeOutputFile(outputCanonical, normalized, result.bytes)
                }
                normalized
            } catch (e: Exception) {
                errors += "${doc.relativePath}: ${e.message ?: e.javaClass.simpleName}"
                base += doc.pieces.size
                continue
            }
            outputs += target
            base += doc.pieces.size
        }
        return ScriptCompileReport(
            profileId = profile.id,
            filesScanned = extraction.report.filesScanned,
            filesWritten = if (dryRun) 0 else outputs.size,
            changedPieces = changed,
            unchangedPieces = unchanged,
            emptyTranslationPieces = emptyPieces,
            outputs = outputs,
            errors = errors,
            notes = notes.toList(),
            truncated = extraction.report.truncated,
            dryRun = dryRun,
            filesPlanned = outputs.size,
            changedFiles = changedFiles,
            copyUnchanged = copyUnchanged,
            diffs = diffs.toList(),
        )
    }

    private fun ensureOutputRoot(outputCanonical: File) {
        if (!outputCanonical.exists() && !outputCanonical.mkdirs()) throw McpInputException("Cannot create output directory")
        if (Files.isSymbolicLink(outputCanonical.toPath())) throw McpInputException("Output directory cannot be a symbolic link")
        if (!outputCanonical.isDirectory) throw McpInputException("Output path must be a directory")
    }

    private fun normalizeOutputRelative(relative: String): String {
        val normalized = relative.replace('\\', '/')
        if (normalized.isEmpty() || normalized.startsWith("/") || normalized.split('/').any { it == ".." || it.isEmpty() }) {
            throw ScriptFormatException("UNSAFE_OUTPUT_PATH")
        }
        return normalized
    }

    private fun writeOutputFile(root: File, relative: String, bytes: ByteArray): File {
        val normalized = normalizeOutputRelative(relative)
        var dir = root
        val parts = normalized.split('/')
        for (part in parts.dropLast(1)) {
            dir = File(dir, part)
            if (Files.isSymbolicLink(dir.toPath())) throw ScriptFormatException("UNSAFE_OUTPUT_PATH")
            if (!dir.exists() && !dir.mkdirs()) throw ScriptFormatException("OUTPUT_DIRECTORY_FAILED")
            if (!dir.isDirectory) throw ScriptFormatException("OUTPUT_DIRECTORY_FAILED")
        }
        val target = File(dir, parts.last())
        if (Files.isSymbolicLink(target.toPath())) throw ScriptFormatException("UNSAFE_OUTPUT_PATH")
        if (target.exists() && !target.isFile) throw ScriptFormatException("OUTPUT_PATH_NOT_FILE")
        val temp = Files.createTempFile(dir.toPath(), ".uu-script-", ".tmp")
        try {
            temp.toFile().writeBytes(bytes)
            try {
                Files.move(temp, target.toPath(), StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING)
            } catch (_: java.nio.file.AtomicMoveNotSupportedException) {
                Files.move(temp, target.toPath(), StandardCopyOption.REPLACE_EXISTING)
            }
        } finally {
            Files.deleteIfExists(temp)
        }
        return target
    }

    fun exportDictionary(extraction: ScriptExtraction, defaults: Map<String, String> = emptyMap()): JSONObject {
        val obj = JSONObject()
        val seen = HashSet<String>()
        for (piece in extraction.pieces) {
            val text = piece.publicPiece.text
            if (seen.add(text)) obj.put(text, defaults[text] ?: "")
        }
        return obj
    }

    fun exportItems(extraction: ScriptExtraction, defaults: Map<String, String> = emptyMap()): JSONArray {
        val array = JSONArray()
        for (item in extraction.items) {
            val obj = JSONObject()
            if (item.name != null) obj.put("name", defaults[item.name] ?: item.name)
            obj.put("message", defaults[item.message] ?: item.message)
            array.put(obj)
        }
        return array
    }

    private fun delimitedEscape(value: String, delimiter: Char): String {
        if (value.none { it == delimiter || it == '"' || it == '\r' || it == '\n' }) return value
        return "\"" + value.replace("\"", "\"\"") + "\""
    }

    fun exportDelimited(
        extraction: ScriptExtraction,
        delimiter: Char,
        defaults: Map<String, String> = emptyMap(),
    ): String {
        val out = StringBuilder()
        out.append("source").append(delimiter).append("translation").append('\n')
        val seen = HashSet<String>()
        for (piece in extraction.pieces) {
            val text = piece.publicPiece.text
            if (!seen.add(text)) continue
            out.append(delimitedEscape(text, delimiter)).append(delimiter)
                .append(delimitedEscape(defaults[text] ?: "", delimiter)).append('\n')
        }
        return out.toString().trimEnd('\n')
    }

    fun templateText(
        extraction: ScriptExtraction,
        format: ScriptTemplateFormat,
        defaults: Map<String, String> = emptyMap(),
    ): String = when (format) {
        ScriptTemplateFormat.DICT -> exportDictionary(extraction, defaults).toString(2)
        ScriptTemplateFormat.ITEMS -> exportItems(extraction, defaults).toString(2)
        ScriptTemplateFormat.CSV -> exportDelimited(extraction, ',', defaults)
        ScriptTemplateFormat.TSV -> exportDelimited(extraction, '\t', defaults)
    }

    fun summaryJson(extraction: ScriptExtraction): JSONObject = JSONObject()
        .put("profile", extraction.report.profileId)
        .put("profileName", extraction.report.profileName)
        .put("adapter", extraction.report.adapter)
        .put("driver", extraction.report.driver.wire)
        .put("filesScanned", extraction.report.filesScanned)
        .put("skipped", extraction.report.skipped)
        .put("truncated", extraction.report.truncated)
        .put("pieces", extraction.report.pieces.size)
        .put("items", extraction.report.items.size)
        .put("notes", JSONArray(extraction.report.notes))

    fun compileReportJson(report: ScriptCompileReport): JSONObject = JSONObject()
        .put("profile", report.profileId)
        .put("filesScanned", report.filesScanned)
        .put("filesWritten", report.filesWritten)
        .put("filesPlanned", report.filesPlanned)
        .put("changedFiles", report.changedFiles)
        .put("copyUnchanged", report.copyUnchanged)
        .put("dryRun", report.dryRun)
        .put("changedPieces", report.changedPieces)
        .put("unchangedPieces", report.unchangedPieces)
        .put("emptyTranslationPieces", report.emptyTranslationPieces)
        .put("truncated", report.truncated)
        .put("outputs", JSONArray(report.outputs))
        .put("diffs", JSONArray().apply {
            for (diff in report.diffs) {
                put(JSONObject()
                    .put("path", diff.path)
                    .put("line", diff.line)
                    .put("locator", diff.locator ?: JSONObject.NULL)
                    .put("original", diff.original)
                    .put("translated", diff.translated))
            }
        })
        .put("errors", JSONArray(report.errors))
        .put("notes", JSONArray(report.notes))
}
