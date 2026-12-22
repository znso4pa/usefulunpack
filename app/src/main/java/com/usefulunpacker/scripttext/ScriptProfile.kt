package com.usefulunpacker.scripttext

import com.usefulunpacker.McpInputException
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.nio.charset.Charset
import java.nio.file.Files
import java.nio.file.LinkOption.NOFOLLOW_LINKS
import java.util.Locale

/**
 * Generic script-text extraction/compile framework inspired by SExtractor's
 * profile/driver split. Engine specializations are intentionally absent here:
 * built-ins are generic text/JSON templates and profiles can be supplied as
 * JSON files. Future engine adapters plug in through [ScriptTextAdapter].
 */
internal enum class ScriptFileDriver(val wire: String) {
    TEXT("text"), BIN("bin"), JSON("json");

    companion object {
        fun of(raw: String): ScriptFileDriver? = entries.firstOrNull { it.wire == raw.trim().lowercase(Locale.ROOT) }
    }
}

internal enum class ScriptRuleKind { SKIP, SEARCH }

internal enum class ScriptSeparatorMode { LINES, LITERAL, REGEX }

internal enum class ScriptLengthPolicy { VARIABLE, PRESERVE }

internal data class ScriptRule(val name: String, val kind: ScriptRuleKind, val pattern: String)

internal data class ScriptLengthPrefix(
    val width: Int,
    val offset: Int,
    val scale: Int = 1,
    val add: Long = 0L,
    val strict: Boolean = true,
    val relativeToMatch: Boolean = false,
)

internal data class ScriptAddressFix(
    val pattern: String,
    val group: Int,
    val base: Long = 0L,
    val width: Int = 4,
    val bigEndian: Boolean = false,
)

internal data class CompiledScriptRule(val rule: ScriptRule, val regex: Regex, val groupNames: List<String?>)

internal data class CompiledAddressFix(
    val rule: ScriptAddressFix,
    val regex: Regex,
    val group: Int,
)

internal class ScriptProfile internal constructor(
    val schema: Int,
    val id: String,
    val name: String,
    val adapter: String,
    val driver: ScriptFileDriver,
    val extensions: Set<String>,
    val sourceEncoding: String,
    val targetEncoding: String,
    val sourceEncodingExplicit: Boolean = true,
    val targetEncodingExplicit: Boolean = true,
    val separatorMode: ScriptSeparatorMode,
    val separator: String,
    val startLine: Int,
    val rules: List<ScriptRule>,
    val paragraphSeparator: String,
    val structure: String,
    val postSkip: String?,
    val ignoreDecodeError: Boolean,
    val pureText: Boolean,
    val checkJisAllowedSingle: String?,
    val keepBytes: String?,
    val skipIgnoreUnfinish: Boolean,
    val skipIgnoreCtrl: Boolean,
    val lengthPrefix: ScriptLengthPrefix?,
    val addressFix: List<ScriptAddressFix>,
    val lengthPolicy: ScriptLengthPolicy,
    val padBytes: ByteArray,
    val truncate: Boolean,
    val allowEmptyTranslation: Boolean,
    val compiledRules: List<CompiledScriptRule>,
    val compiledPostSkip: Regex?,
    val compiledCheckJisSingle: Regex?,
    val compiledKeepBytes: Regex?,
    val compiledAddressFix: List<CompiledAddressFix>,
) {
    fun matches(name: String): Boolean {
        if (extensions.isEmpty()) return true
        val extension = name.substringAfterLast('.', "").lowercase(Locale.ROOT)
        return extension in extensions
    }

    fun summaryJson(builtin: Boolean, sourcePath: String? = null): JSONObject = JSONObject()
        .put("schema", schema)
        .put("id", id)
        .put("name", name)
        .put("adapter", adapter)
        .put("driver", driver.wire)
        .put("extensions", JSONArray(extensions.toList()))
        .put("sourceEncoding", sourceEncoding)
        .put("targetEncoding", targetEncoding)
        .put("rules", rules.size)
        .put("builtin", builtin)
        .apply { if (sourcePath != null) put("path", sourcePath) }

    /** Serialize the effective profile back to schema 1 for workspace editing. */
    fun toJson(): JSONObject {
        val options = JSONObject()
            .put("ignoreDecodeError", ignoreDecodeError)
            .put("pureText", pureText)
            .put("skipIgnoreUnfinish", skipIgnoreUnfinish)
            .put("skipIgnoreCtrl", skipIgnoreCtrl)
            .put("lengthPolicy", lengthPolicy.name.lowercase(Locale.ROOT))
            .put("padHex", padBytes.joinToString("") { "%02x".format(it.toInt() and 0xFF) })
            .put("truncate", truncate)
            .put("allowEmptyTranslation", allowEmptyTranslation)
        if (!postSkip.isNullOrEmpty()) options.put("postSkip", postSkip)
        if (!checkJisAllowedSingle.isNullOrEmpty()) options.put("checkJisAllowedSingle", checkJisAllowedSingle)
        if (!keepBytes.isNullOrEmpty()) options.put("keepBytes", keepBytes)
        lengthPrefix?.let { prefix ->
            options.put("lengthPrefix", JSONObject()
                .put("width", prefix.width)
                .put("offset", prefix.offset)
                .put("scale", prefix.scale)
                .put("add", prefix.add)
                .put("strict", prefix.strict)
                .put("relativeToMatch", prefix.relativeToMatch))
        }
        if (addressFix.isNotEmpty()) {
            val array = JSONArray()
            for (fix in addressFix) {
                array.put(JSONObject()
                    .put("pattern", fix.pattern)
                    .put("group", fix.group)
                    .put("base", fix.base)
                    .put("width", fix.width)
                    .put("endian", if (fix.bigEndian) "big" else "little"))
            }
            options.put("addressFix", array)
        }
        val rulesJson = JSONArray()
        for (rule in rules) {
            rulesJson.put(JSONObject()
                .put("name", rule.name)
                .put("kind", if (rule.kind == ScriptRuleKind.SKIP) "skip" else "search")
                .put("pattern", rule.pattern))
        }
        val json = JSONObject()
            .put("schema", schema)
            .put("id", id)
            .put("name", name)
            .put("adapter", adapter)
            .put("driver", driver.wire)
            .put("extensions", JSONArray(extensions.toList()))
            .put("separatorMode", separatorMode.name.lowercase(Locale.ROOT))
            .put("separator", separator)
            .put("startLine", startLine)
            .put("rules", rulesJson)
            .put("paragraphSeparator", paragraphSeparator)
            .put("structure", structure.ifEmpty { "paragraph" })
            .put("options", options)
        if (sourceEncodingExplicit) json.put("sourceEncoding", sourceEncoding)
        if (targetEncodingExplicit) json.put("targetEncoding", targetEncoding)
        return json
    }

    /**
     * Use workspace encoding only for fields the profile did not specify
     * explicitly; built-in generic profiles omit encodings so a project's
     * encoding config can drive them without overriding tailored profiles.
     */
    fun withEncodings(source: String? = null, target: String? = null): ScriptProfile {
        val nextSource = if (sourceEncodingExplicit) sourceEncoding else source ?: sourceEncoding
        val nextTarget = if (targetEncodingExplicit) targetEncoding else target ?: targetEncoding
        if (nextSource == sourceEncoding && nextTarget == targetEncoding) return this
        return ScriptProfileParser.parse(toJson()
            .put("sourceEncoding", nextSource)
            .put("targetEncoding", nextTarget))
    }
}

internal object ScriptProfileParser {
    private val PROFILE_ID = Regex("[a-z0-9][a-z0-9._-]{0,63}")
    private val ADAPTER_ID = Regex("[a-z0-9][a-z0-9._-]{0,63}")
    private val EXTENSION = Regex("[a-z0-9][a-z0-9_-]{0,15}")
    private val MAX_PROFILE_BYTES = 128 * 1024
    private const val MAX_RULES = 128

    fun parseFile(file: File): ScriptProfile {
        if (!file.isFile || Files.isSymbolicLink(file.toPath())) throw McpInputException("Script profile is missing or is a symbolic link")
        if (file.length() > MAX_PROFILE_BYTES) throw McpInputException("Script profile exceeds 128 KiB")
        return parse(file.readText(Charsets.UTF_8))
    }

    fun parse(text: String): ScriptProfile {
        if (text.length > MAX_PROFILE_BYTES) throw McpInputException("Script profile exceeds 128 KiB")
        val json = try { JSONObject(text) } catch (_: Exception) { throw McpInputException("Script profile is not valid JSON") }
        return parse(json)
    }

    fun parse(json: JSONObject): ScriptProfile {
        val schema = json.optInt("schema", 1)
        if (schema != 1) throw McpInputException("Unsupported script profile schema: $schema")
        val id = json.optString("id").trim()
        if (!PROFILE_ID.matches(id)) throw McpInputException("Invalid script profile id (lowercase letters, digits, ._-)")
        val name = json.optString("name", id).trim().takeIf { it.isNotEmpty() }?.take(80) ?: id
        val adapter = json.optString("adapter", "regex").trim()
        if (!ADAPTER_ID.matches(adapter)) throw McpInputException("Invalid script adapter id: $adapter")
        val driverRaw = json.optString("driver").trim().ifEmpty { json.optString("file").trim() }
        val driver = ScriptFileDriver.of(driverRaw) ?: throw McpInputException("Script profile driver must be text, bin or json")
        val extensions = parseExtensions(json.opt("extensions") ?: json.opt("postfix"))
        val sourceEncodingExplicit = json.has("sourceEncoding") || json.has("encode")
        val targetEncodingExplicit = json.has("targetEncoding") || json.has("encode") || sourceEncodingExplicit
        val sourceEncoding = normalizeScriptEncoding(json.optString("sourceEncoding", json.optString("encode", "UTF-8")))
        val targetEncoding = normalizeScriptEncoding(json.optString("targetEncoding", sourceEncoding))
        val separatorModeDefault = if (driver == ScriptFileDriver.BIN) ScriptSeparatorMode.LITERAL else ScriptSeparatorMode.LINES
        val separatorMode = when (json.optString("separatorMode", "").trim().lowercase(Locale.ROOT)) {
            "" -> if (driver == ScriptFileDriver.JSON) ScriptSeparatorMode.LINES
                else if (json.has("separator") || json.has("contentSeparate")) {
                    val raw = json.optString("separator", json.optString("contentSeparate", ""))
                    if (driver == ScriptFileDriver.BIN) ScriptSeparatorMode.LITERAL
                    else if (raw == "\\r\\n" || raw == "\r\n" || raw == "\n" || raw == "\\n" || raw == "") ScriptSeparatorMode.LINES
                    else ScriptSeparatorMode.LITERAL
                } else separatorModeDefault
            "lines" -> ScriptSeparatorMode.LINES
            "literal" -> ScriptSeparatorMode.LITERAL
            "regex" -> ScriptSeparatorMode.REGEX
            else -> throw McpInputException("Unsupported separatorMode")
        }
        val separator = if (json.has("separator")) json.optString("separator") else json.optString("contentSeparate", "")
        if (separator.length > 256) throw McpInputException("Script separator is too long")
        if (separatorMode == ScriptSeparatorMode.REGEX) {
            try {
                compileScriptRegex(separator.ifEmpty { throw McpInputException("Regex separator cannot be empty") })
            } catch (e: IllegalArgumentException) {
                throw McpInputException("Invalid separator regex: ${e.message}")
            }
        }
        val startLine = json.optInt("startLine", 0)
        if (startLine !in 0..1_000_000) throw McpInputException("startLine must be 0..1000000")
        val rules = parseRules(json.opt("rules") ?: json.opt("regDic"))
        val paragraphSeparator = json.optString("paragraphSeparator", "\r\n")
        if (paragraphSeparator.length > 16) throw McpInputException("paragraphSeparator is too long")
        val structure = json.optString("structure", "paragraph").trim().lowercase(Locale.ROOT)
        if (structure !in setOf("", "paragraph", "para")) throw McpInputException("Unsupported structure: $structure")
        val options = json.optJSONObject("options") ?: JSONObject()
        val postSkip = options.opt("postSkip")?.takeIf { it != JSONObject.NULL }?.toString()?.takeIf { it.isNotEmpty() }
        val compiledPostSkip = postSkip?.let { regexOrThrow(it, "postSkip") }
        val checkJisAllowedSingle = options.opt("checkJisAllowedSingle")?.takeIf { it != JSONObject.NULL }?.toString()?.takeIf { it.isNotEmpty() }
        val compiledCheckJis = checkJisAllowedSingle?.let { regexOrThrow(it, "checkJisAllowedSingle") }
        val keepBytes = options.opt("keepBytes")?.takeIf { it != JSONObject.NULL }?.toString()?.takeIf { it.isNotEmpty() }
        val compiledKeepBytes = keepBytes?.let { regexOrThrow(it, "keepBytes") }
        val lengthPrefix = parseLengthPrefix(options.optJSONObject("lengthPrefix"))
        val addressFix = parseAddressFix(options.optJSONArray("addressFix") ?: JSONArray())
        val lengthPolicy = when (options.optString("lengthPolicy", "variable").trim().lowercase(Locale.ROOT)) {
            "variable" -> ScriptLengthPolicy.VARIABLE
            "preserve" -> ScriptLengthPolicy.PRESERVE
            else -> throw McpInputException("lengthPolicy must be variable or preserve")
        }
        val compiledRules = rules.map { rule ->
            val compiled = compileScriptPattern(rule.pattern)
            CompiledScriptRule(rule, compiled.regex, compiled.groupNames)
        }
        val pureText = options.optBoolean("pureText", false)
        val ignoreDecodeError = options.optBoolean("ignoreDecodeError", false)
        val skipIgnoreUnfinish = options.optBoolean("skipIgnoreUnfinish", false)
        val skipIgnoreCtrl = options.optBoolean("skipIgnoreCtrl", false)
        val padHexBytes = parseHexBytes(options.optString("padHex", "20"))
        if (padHexBytes.isEmpty() || padHexBytes.size > 8) throw McpInputException("padHex must be 1..8 bytes")
        if (driver != ScriptFileDriver.BIN && (pureText || ignoreDecodeError || checkJisAllowedSingle != null ||
                keepBytes != null || lengthPrefix != null || addressFix.isNotEmpty() ||
                lengthPolicy == ScriptLengthPolicy.PRESERVE || skipIgnoreUnfinish || skipIgnoreCtrl)) {
            throw McpInputException("Binary-only options require driver=bin")
        }
        return ScriptProfile(
            schema = 1,
            id = id,
            name = name,
            adapter = adapter,
            driver = driver,
            extensions = extensions,
            sourceEncoding = sourceEncoding,
            targetEncoding = targetEncoding,
            sourceEncodingExplicit = sourceEncodingExplicit,
            targetEncodingExplicit = targetEncodingExplicit,
            separatorMode = separatorMode,
            separator = separator,
            startLine = startLine,
            rules = rules,
            paragraphSeparator = paragraphSeparator,
            structure = structure,
            postSkip = postSkip,
            ignoreDecodeError = ignoreDecodeError,
            pureText = pureText,
            checkJisAllowedSingle = checkJisAllowedSingle,
            keepBytes = keepBytes,
            skipIgnoreUnfinish = skipIgnoreUnfinish,
            skipIgnoreCtrl = skipIgnoreCtrl,
            lengthPrefix = lengthPrefix,
            addressFix = addressFix,
            lengthPolicy = lengthPolicy,
            padBytes = padHexBytes,
            truncate = options.optBoolean("truncate", false),
            allowEmptyTranslation = options.optBoolean("allowEmptyTranslation", false),
            compiledRules = compiledRules,
            compiledPostSkip = compiledPostSkip,
            compiledCheckJisSingle = compiledCheckJis,
            compiledKeepBytes = compiledKeepBytes,
            compiledAddressFix = addressFix.map { fix ->
                val compiled = compileScriptPattern(fix.pattern)
                val captures = compiled.groupNames.size - 1
                if (fix.group > captures) throw McpInputException("addressFix group ${fix.group} exceeds pattern groups ($captures)")
                val group = if (fix.group == -1) { if (captures > 0) 1 else 0 } else fix.group
                CompiledAddressFix(fix.copy(group = group), compiled.regex, group)
            },
        )
    }

    private fun parseExtensions(raw: Any?): Set<String> {
        val out = linkedSetOf<String>()
        when (raw) {
            null, JSONObject.NULL -> return emptySet()
            is JSONArray -> {
                if (raw.length() > 64) throw McpInputException("Too many script profile extensions")
                for (i in 0 until raw.length()) {
                    val value = (raw.opt(i) as? String)?.trim()?.removePrefix(".")?.lowercase(Locale.ROOT)
                        ?: throw McpInputException("Script profile extensions must be strings")
                    if (!EXTENSION.matches(value)) throw McpInputException("Invalid script extension: $value")
                    out += value
                }
            }
            is String -> {
                for (part in raw.split(',')) {
                    val value = part.trim().removePrefix(".").lowercase(Locale.ROOT)
                    if (value.isEmpty()) continue
                    if (!EXTENSION.matches(value)) throw McpInputException("Invalid script extension: $value")
                    if (out.size >= 64) throw McpInputException("Too many script profile extensions")
                    out += value
                }
            }
            else -> throw McpInputException("Script profile extensions must be an array or string")
        }
        return out
    }

    private data class RawRule(val name: String, val pattern: String, val explicitKind: String)

    private fun parseRules(raw: Any?): List<ScriptRule> {
        val items = ArrayList<RawRule>()
        when (raw) {
            null, JSONObject.NULL -> return emptyList()
            is JSONArray -> {
                if (raw.length() > MAX_RULES) throw McpInputException("Too many script rules")
                for (i in 0 until raw.length()) {
                    val obj = raw.optJSONObject(i) ?: throw McpInputException("Script rule ${i + 1} must be an object")
                    val kind = obj.optString("kind", "").trim().lowercase(Locale.ROOT)
                    val name = obj.optString("name", "").trim().ifEmpty {
                        "%03d_%s".format(i, if (kind == "skip") "skip" else "search")
                    }
                    val pattern = obj.optString("pattern", "")
                    items += RawRule(name, pattern, kind)
                }
            }
            is JSONObject -> {
                if (raw.length() > MAX_RULES) throw McpInputException("Too many script rules")
                for (key in raw.keys()) {
                    val value = raw.opt(key)
                    if (value is String) items += RawRule(key, value, "")
                    else throw McpInputException("Script rule $key must be a string")
                }
            }
            else -> throw McpInputException("Script profile rules must be an array or object")
        }
        return items.mapIndexed { index, item ->
            if (item.pattern.isEmpty() || item.pattern.length > 4096) {
                throw McpInputException("Script rule ${index + 1} pattern must be 1..4096 characters")
            }
            if (item.name.isEmpty() || item.name.length > 80) throw McpInputException("Script rule ${index + 1} name is invalid")
            val kind = when (item.explicitKind) {
                "skip" -> ScriptRuleKind.SKIP
                "search", "" -> if (item.name.endsWith("_skip") || item.name.startsWith("skip", ignoreCase = true)) {
                    ScriptRuleKind.SKIP
                } else ScriptRuleKind.SEARCH
                else -> throw McpInputException("Script rule ${index + 1} kind must be skip or search")
            }
            ScriptRule(item.name, kind, item.pattern)
        }
    }

    private fun parseLengthPrefix(obj: JSONObject?): ScriptLengthPrefix? {
        if (obj == null) return null
        val width = obj.optInt("width", 1)
        if (width !in 1..8) throw McpInputException("lengthPrefix.width must be 1..8")
        val offsetRaw = obj.opt("offset")
        val offset = when (offsetRaw) {
            null, JSONObject.NULL -> -width
            is Number -> offsetRaw.toInt()
            else -> throw McpInputException("lengthPrefix.offset must be an integer")
        }
        if (offset !in -64..64) throw McpInputException("lengthPrefix.offset must be -64..64")
        val scale = obj.optInt("scale", 1)
        if (scale !in 1..1024) throw McpInputException("lengthPrefix.scale must be 1..1024")
        val add = obj.optLong("add", 0L)
        return ScriptLengthPrefix(width, offset, scale, add, obj.optBoolean("strict", true), obj.optBoolean("relativeToMatch", false))
    }

    private fun parseAddressFix(array: JSONArray): List<ScriptAddressFix> {
        if (array.length() > 32) throw McpInputException("At most 32 addressFix patterns are supported")
        val out = ArrayList<ScriptAddressFix>()
        for (i in 0 until array.length()) {
            val obj = array.optJSONObject(i) ?: throw McpInputException("addressFix ${i + 1} must be an object")
            val pattern = obj.optString("pattern")
            if (pattern.isEmpty() || pattern.length > 2048) throw McpInputException("addressFix pattern is invalid")
            val width = obj.optInt("width", 4)
            if (width !in 1..8) throw McpInputException("addressFix.width must be 1..8")
            val bigEndian = when (obj.optString("endian", "little").lowercase(Locale.ROOT)) {
                "little", "le" -> false
                "big", "be" -> true
                else -> throw McpInputException("addressFix.endian must be little or big")
            }
            val group = obj.optInt("group", -1)
            if (group < -1 || group > 32) throw McpInputException("addressFix.group is invalid")
            out += ScriptAddressFix(pattern, group, obj.optLong("base", 0L), width, bigEndian)
        }
        return out
    }

    private fun parseHexBytes(raw: String): ByteArray {
        val clean = raw.trim().removePrefix("0x").replace(" ", "")
        if (clean.isEmpty() || clean.length % 2 != 0 || clean.length > 32 ||
            clean.any { it !in "0123456789abcdefABCDEF" }) {
            throw McpInputException("padHex must be 1..8 bytes of hexadecimal")
        }
        return ByteArray(clean.length / 2) { i -> clean.substring(i * 2, i * 2 + 2).toInt(16).toByte() }
    }

    private fun regexOrThrow(pattern: String, field: String): Regex = try {
        compileScriptPattern(pattern).regex
    } catch (e: Exception) {
        throw McpInputException("Invalid $field regex: ${e.message}")
    }
}

internal data class CompiledScriptPattern(val regex: Regex, val groupNames: List<String?>)

/**
 * Converts Python/SExtractor-style named groups (including underscores) into
 * plain capturing groups while keeping a group-number -> semantic-name map.
 */
internal fun compileScriptPattern(pattern: String): CompiledScriptPattern {
    if (pattern.isEmpty()) throw McpInputException("Regex pattern cannot be empty")
    val out = StringBuilder()
    val names = ArrayList<String?>()
    names.add(null) // group 0
    val seenNames = HashSet<String>()
    var i = 0
    var inClass = false
    while (i < pattern.length) {
        val c = pattern[i]
        if (c == '\\') {
            if (i + 1 >= pattern.length) throw McpInputException("Regex ends with a dangling backslash")
            out.append(c).append(pattern[i + 1])
            i += 2
            continue
        }
        if (inClass) {
            out.append(c)
            if (c == ']') inClass = false
            i++
            continue
        }
        if (c == '[') {
            inClass = true
            out.append(c)
            i++
            continue
        }
        if (c != '(') {
            out.append(c)
            i++
            continue
        }
        // Group opener.
        if (pattern.startsWith("(?P<", i)) {
            val close = pattern.indexOf('>', i + 4)
            if (close < 0) throw McpInputException("Unclosed named group")
            val name = pattern.substring(i + 4, close)
            if (!name.matches(Regex("[A-Za-z][A-Za-z0-9_]{0,63}"))) throw McpInputException("Invalid group name: $name")
            if (!seenNames.add(name)) throw McpInputException("Duplicate group name: $name")
            names.add(name)
            out.append('(')
            i = close + 1
            continue
        }
        if (pattern.startsWith("(?P=", i)) {
            throw McpInputException("Python named backreferences are not supported")
        }
        if (pattern.startsWith("(?<", i) && !pattern.startsWith("(?<=", i) && !pattern.startsWith("(?<!", i)) {
            val close = pattern.indexOf('>', i + 3)
            if (close < 0) throw McpInputException("Unclosed named group")
            val name = pattern.substring(i + 3, close)
            if (!name.matches(Regex("[A-Za-z][A-Za-z0-9_]{0,63}"))) throw McpInputException("Invalid group name: $name")
            if (!seenNames.add(name)) throw McpInputException("Duplicate group name: $name")
            names.add(name)
            out.append('(')
            i = close + 1
            continue
        }
        if (pattern.startsWith("(?", i)) {
            // Non-capturing group, lookaround, inline flags, atomic group, etc.
            out.append(c)
            i++
            continue
        }
        names.add(null)
        out.append(c)
        i++
    }
    val regex = try {
        Regex(out.toString())
    } catch (e: Exception) {
        throw McpInputException("Invalid regex pattern: ${e.message}")
    }
    return CompiledScriptPattern(regex, names)
}

internal fun compileScriptRegex(pattern: String): Regex = compileScriptPattern(pattern).regex

internal fun normalizeScriptEncoding(raw: String): String {
    val value = raw.trim().ifEmpty { "UTF-8" }
    return when (value.uppercase(Locale.ROOT)) {
        "UTF-8", "UTF8" -> "UTF-8"
        "SHIFT-JIS", "SHIFT_JIS", "SHIFTJIS", "SJIS", "CP932", "WINDOWS-31J", "MS932" -> "CP932"
        "GBK", "CP936", "GB2312" -> "GBK"
        "GB18030" -> "GB18030"
        "UTF-16", "UTF16" -> "UTF-16"
        "UTF-16LE", "UTF16LE" -> "UTF-16LE"
        "UTF-16BE", "UTF16BE" -> "UTF-16BE"
        else -> {
            try {
                Charset.forName(value)
            } catch (_: Exception) {
                throw McpInputException("Unsupported script encoding: $raw")
            }
            value.uppercase(Locale.ROOT)
        }
    }
}

internal fun scriptCharset(name: String): Charset = when (normalizeScriptEncoding(name)) {
    "UTF-8" -> Charsets.UTF_8
    "CP932" -> Charset.forName("windows-31j")
    "GBK" -> Charset.forName("GBK")
    "GB18030" -> Charset.forName("GB18030")
    "UTF-16" -> Charsets.UTF_16LE
    "UTF-16LE" -> Charsets.UTF_16LE
    "UTF-16BE" -> Charsets.UTF_16BE
    else -> Charset.forName(normalizeScriptEncoding(name))
}

internal object ScriptProfileStore {
    private val builtins: List<ScriptProfile> by lazy {
        listOf(
            ScriptProfileParser.parse(JSONObject()
                .put("schema", 1).put("id", "plain-text").put("name", "Plain text lines")
                .put("driver", "text").put("extensions", JSONArray(listOf("txt")))
                .put("rules", JSONArray()
                    .put(JSONObject().put("name", "00_skip").put("pattern", "^\\s*$"))
                    .put(JSONObject().put("name", "10_search").put("pattern", "^(?P<text>.+)$")))
                .toString()),
            ScriptProfileParser.parse(JSONObject()
                .put("schema", 1).put("id", "plain-json-strings").put("name", "Plain JSON strings")
                .put("driver", "json").put("extensions", JSONArray(listOf("json")))
                .put("rules", JSONArray()
                    .put(JSONObject().put("name", "00_skip").put("pattern", "^\\s*$"))
                    .put(JSONObject().put("name", "10_search").put("pattern", "^(?P<text>[\\s\\S]+)$")))
                .toString()),
            ScriptProfileParser.parse(JSONObject()
                .put("schema", 1).put("id", "renpy-rpy").put("name", "Ren'Py (.rpy)")
                .put("adapter", "renpy").put("driver", "text")
                .put("extensions", JSONArray(listOf("rpy")))
                .put("sourceEncoding", "UTF-8").put("targetEncoding", "UTF-8")
                .put("rules", JSONArray())
                .toString()),
            ScriptProfileParser.parse(JSONObject()
                .put("schema", 1).put("id", "kag-script").put("name", "KAG / Tyrano (.ks/.scn)")
                .put("adapter", "kag").put("driver", "text")
                .put("extensions", JSONArray(listOf("ks", "scn")))
                .put("rules", JSONArray())
                .toString()),
            ScriptProfileParser.parse(JSONObject()
                .put("schema", 1).put("id", "rpgmaker-json").put("name", "RPG Maker MV/MZ JSON")
                .put("adapter", "rpgmaker-json").put("driver", "json")
                .put("extensions", JSONArray(listOf("json")))
                .put("sourceEncoding", "UTF-8").put("targetEncoding", "UTF-8")
                .put("rules", JSONArray())
                .toString()),
        )
    }

    private const val PROFILE_DIR = ".uu-script-profiles"
    private val PROFILE_ID = Regex("[a-z0-9][a-z0-9._-]{0,63}")

    fun builtins(): List<ScriptProfile> = builtins

    fun workspaceProfiles(cwd: File): List<Pair<ScriptProfile, File>> {
        val dir = File(cwd, PROFILE_DIR)
        if (!dir.isDirectory || Files.isSymbolicLink(dir.toPath())) return emptyList()
        val files = try { dir.listFiles()?.sortedBy { it.name } ?: return emptyList() } catch (_: Exception) { return emptyList() }
        return files.mapNotNull { file ->
            if (!file.isFile || file.name.contains('/') || file.name.contains('\\') || Files.isSymbolicLink(file.toPath())) return@mapNotNull null
            val canonical = try { file.canonicalFile } catch (_: Exception) { return@mapNotNull null }
            if (!canonical.toPath().startsWith(dir.canonicalFile.toPath())) return@mapNotNull null
            try { ScriptProfileParser.parseFile(canonical) to canonical } catch (_: Exception) { null }
        }
    }

    fun list(cwd: File): List<Pair<ScriptProfile, Boolean>> =
        builtins.map { it to true } + workspaceProfiles(cwd).map { it.first to false }

    fun load(cwd: File, reference: String): ScriptProfile {
        val ref = reference.trim()
        if (ref.isEmpty()) throw McpInputException("Script profile reference is required")
        builtins.firstOrNull { it.id == ref }?.let { return it }
        // Workspace profile directory by id first.
        if (PROFILE_ID.matches(ref)) {
            val file = File(File(cwd, PROFILE_DIR), "$ref.json")
            if (file.isFile) {
                val canonical = try { file.canonicalFile } catch (_: Exception) { throw McpInputException("Script profile path is invalid") }
                if (canonical.toPath().startsWith(File(cwd, PROFILE_DIR).canonicalFile.toPath()) && !Files.isSymbolicLink(file.toPath())) {
                    return ScriptProfileParser.parseFile(canonical)
                }
            }
        }
        val file = File(ref).let { if (it.isAbsolute) it else File(cwd, ref) }
        val canonical = try { file.canonicalFile } catch (_: Exception) { throw McpInputException("Script profile not found: $ref") }
        if (!canonical.isFile) throw McpInputException("Script profile not found: $ref")
        return ScriptProfileParser.parseFile(canonical)
    }

    private fun builtinIds(): Set<String> = builtins.mapTo(HashSet()) { it.id }

    fun isBuiltin(id: String): Boolean = id in builtinIds()

    fun isWorkspaceProfile(cwd: File, id: String): Boolean =
        id !in builtinIds() && File(File(cwd, PROFILE_DIR), "$id.json").isFile

    /** Validate and atomically save a workspace profile under .uu-script-profiles/. */
    fun save(cwd: File, text: String): ScriptProfile {
        val profile = ScriptProfileParser.parse(text)
        if (isBuiltin(profile.id)) throw McpInputException("Profile id conflicts with a builtin: ${profile.id}")
        val dir = File(cwd, PROFILE_DIR)
        if (Files.exists(dir.toPath()) && Files.isSymbolicLink(dir.toPath())) {
            throw McpInputException("Profile directory cannot be a symbolic link")
        }
        if (!dir.exists() && !dir.mkdirs()) throw McpInputException("Cannot create profile directory")
        if (!dir.isDirectory) throw McpInputException("Profile path is not a directory")
        val target = File(dir, "${profile.id}.json")
        if (Files.isSymbolicLink(target.toPath())) throw McpInputException("Profile file cannot be a symbolic link")
        val canonicalDir = dir.canonicalFile.toPath()
        if (!target.canonicalFile.toPath().startsWith(canonicalDir)) {
            throw McpInputException("Profile path escapes workspace")
        }
        val temp = Files.createTempFile(dir.toPath(), ".uu-profile-", ".tmp")
        try {
            temp.toFile().writeText(profile.toJson().toString(2) + "\n", Charsets.UTF_8)
            try {
                Files.move(temp, target.toPath(), java.nio.file.StandardCopyOption.ATOMIC_MOVE,
                    java.nio.file.StandardCopyOption.REPLACE_EXISTING)
            } catch (_: java.nio.file.AtomicMoveNotSupportedException) {
                Files.move(temp, target.toPath(), java.nio.file.StandardCopyOption.REPLACE_EXISTING)
            }
        } finally {
            Files.deleteIfExists(temp)
        }
        return profile
    }

    /** Raw JSON text for editing a profile; built-ins synthesize a canonical copy. */
    fun rawJson(cwd: File, reference: String): String {
        val profile = load(cwd, reference)
        if (isBuiltin(profile.id)) return profile.toJson().toString(2)
        val workspaceFile = workspaceProfiles(cwd).firstOrNull { it.first.id == profile.id }?.second
        return try {
            workspaceFile?.readText(Charsets.UTF_8) ?: profile.toJson().toString(2)
        } catch (_: Exception) {
            profile.toJson().toString(2)
        }
    }

    fun deleteWorkspace(cwd: File, id: String): Boolean {
        if (isBuiltin(id) || !PROFILE_ID.matches(id)) return false
        val dir = File(cwd, PROFILE_DIR)
        if (!dir.isDirectory || Files.isSymbolicLink(dir.toPath())) return false
        val file = File(dir, "$id.json")
        if (!file.isFile || Files.isSymbolicLink(file.toPath())) return false
        val canonicalDir = dir.canonicalFile.toPath()
        if (!file.canonicalFile.toPath().startsWith(canonicalDir)) return false
        return Files.deleteIfExists(file.toPath())
    }
}
