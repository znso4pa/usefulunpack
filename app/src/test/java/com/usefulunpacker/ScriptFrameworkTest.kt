package com.usefulunpacker

import com.usefulunpacker.scripttext.ScriptAdapterCompileContext
import com.usefulunpacker.scripttext.ScriptAdapterCompileResult
import com.usefulunpacker.scripttext.ScriptAdapterExtractContext
import com.usefulunpacker.scripttext.ScriptDocument
import com.usefulunpacker.scripttext.ScriptDocumentItem
import com.usefulunpacker.scripttext.ScriptDocumentPiece
import com.usefulunpacker.scripttext.ScriptDocumentUnit
import com.usefulunpacker.scripttext.ScriptExtractLimits
import com.usefulunpacker.scripttext.ScriptProfileParser
import com.usefulunpacker.scripttext.ScriptProfileStore
import com.usefulunpacker.scripttext.ScriptTextAdapter
import com.usefulunpacker.scripttext.ScriptTextAdapters
import com.usefulunpacker.scripttext.ScriptTextKind
import com.usefulunpacker.scripttext.ScriptTextPipeline
import com.usefulunpacker.scripttext.ScriptTranslations
import com.usefulunpacker.scripttext.compileScriptPattern
import org.json.JSONArray
import org.json.JSONObject
import org.junit.After
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File
import java.nio.charset.Charset
import java.util.concurrent.CancellationException

class ScriptFrameworkTest {
    @get:Rule val tmp = TemporaryFolder()

    @After fun cleanup() {
        ScriptTextAdapters.resetForTests()
    }

    private fun profile(
        id: String,
        driver: String,
        extensions: List<String>,
        rules: List<Pair<String, String>>,
        sourceEncoding: String = "UTF-8",
        targetEncoding: String = sourceEncoding,
        separatorMode: String? = null,
        separator: String? = null,
        options: JSONObject = JSONObject(),
        adapter: String = "regex",
    ): com.usefulunpacker.scripttext.ScriptProfile {
        val json = JSONObject()
            .put("schema", 1).put("id", id).put("name", id).put("adapter", adapter)
            .put("driver", driver)
            .put("extensions", JSONArray(extensions))
            .put("sourceEncoding", sourceEncoding)
            .put("targetEncoding", targetEncoding)
            .put("options", options)
        if (separatorMode != null) json.put("separatorMode", separatorMode)
        if (separator != null) json.put("separator", separator)
        val array = JSONArray()
        for ((name, pattern) in rules) array.put(JSONObject().put("name", name).put("pattern", pattern))
        json.put("rules", array)
        return ScriptProfileParser.parse(json)
    }

    private fun textRules(): List<Pair<String, String>> = listOf(
        "00_skip" to "^error",
        "10_search" to "^(?P<name>Name.*)$",
        "20_search" to "^(?P<pre_name>「.+」)$",
        "30_search" to "^(?P<unfinish>.*)$",
    )

    @Test fun pythonNamedGroupsWithUnderscoresAreCompiledAndProfileStoreLoadsWorkspaceProfiles() {
        val compiled = compileScriptPattern("^(?P<pre_name>「.+」)$")
        assertEquals(listOf(null, "pre_name"), compiled.groupNames)
        val root = tmp.newFolder("store")
        File(root, ".uu-script-profiles").mkdirs()
        File(root, ".uu-script-profiles/custom.json").writeText(JSONObject()
            .put("schema", 1).put("id", "custom").put("driver", "text")
            .put("extensions", JSONArray(listOf("txt")))
            .put("rules", JSONArray().put(JSONObject().put("name", "10_search").put("pattern", "^(?P<msg>.+)$")))
            .toString())
        val loaded = ScriptProfileStore.load(root, "custom")
        assertEquals("custom", loaded.id)
        assertTrue(ScriptProfileStore.list(root).any { it.first.id == "custom" && !it.second })
        assertTrue(ScriptProfileStore.load(root, "plain-text").id == "plain-text")

        fun rejects(json: JSONObject) {
            try {
                ScriptProfileParser.parse(json)
                error("profile must be rejected")
            } catch (_: McpInputException) { }
        }
        rejects(JSONObject().put("schema", 2).put("id", "bad").put("driver", "text"))
        rejects(JSONObject().put("schema", 1).put("id", "Bad ID").put("driver", "text"))
        rejects(JSONObject().put("schema", 1).put("id", "bad").put("driver", "nope"))
        rejects(JSONObject().put("schema", 1).put("id", "bad").put("driver", "text")
            .put("rules", JSONArray().put(JSONObject().put("pattern", "("))))
        rejects(JSONObject().put("schema", 1).put("id", "bad").put("driver", "text")
            .put("options", JSONObject().put("pureText", true))
            .put("rules", JSONArray().put(JSONObject().put("pattern", ".+"))))
        rejects(JSONObject().put("schema", 1).put("id", "bad").put("driver", "text")
            .put("rules", JSONArray().put(JSONObject().put("pattern", "^(?P<name>a)(?P<name>b)$"))))
    }

    @Test fun customAdapterSpiCanReplaceTheRegexDriver() {
        val fake = object : ScriptTextAdapter {
            override val id = "fake-adapter"
            override fun extract(context: ScriptAdapterExtractContext): ScriptDocument {
                val text = context.bytes.toString(Charsets.UTF_8)
                val piece = ScriptDocumentPiece(0, 0, text, setOf("name"), 0, text.length)
                return ScriptDocument(
                    context.relativePath, context.bytes, "UTF-8", ByteArray(0), text,
                    listOf(ScriptDocumentUnit(0, 1, null, 0, text.length)),
                    listOf(piece),
                    listOf(ScriptDocumentItem(text, 0, "", emptyList(), null)),
                    emptyList(), false,
                )
            }
            override fun compile(context: ScriptAdapterCompileContext): ScriptAdapterCompileResult {
                val source = context.document.originalText.orEmpty()
                val replacement = context.translations[0]
                return if (replacement == null) ScriptAdapterCompileResult(context.document.sourceBytes.copyOf(), 0, 1)
                else ScriptAdapterCompileResult("[$replacement]".toByteArray(), 1, 0)
            }
        }
        ScriptTextAdapters.register(fake)
        val root = tmp.newFolder("spi")
        File(root, "a.txt").writeText("hello")
        val p = profile("fake-spi", "text", listOf("txt"), emptyList(), adapter = "fake-adapter")
        val extraction = ScriptTextPipeline.extract(root, p)
        assertEquals("fake-adapter", extraction.report.adapter)
        assertEquals("hello", extraction.pieces.single().publicPiece.text)
        val report = ScriptTextPipeline.compile(root, p, ScriptTranslations.Dictionary(mapOf("hello" to "world")), File(root, "out"))
        assertEquals(1, report.filesWritten)
        assertEquals("[world]", File(root, "out/a.txt").readText())
        ScriptTextAdapters.resetForTests()
    }

    @Test fun textExtractionBuildsParagraphsAndPreNameSemantics() {
        val root = tmp.newFolder("text")
        val source = File(root, "story.txt").apply {
            writeText(
                """
                error ignored
                Name1
                「Text1」
                MaybeName
                「Text2」
                end line
                """.trimIndent() + "\n",
            )
        }
        val p = profile("story", "text", listOf("txt"), textRules())
        val extraction = ScriptTextPipeline.extract(root, p)
        assertEquals(1, extraction.report.filesScanned)
        assertEquals(listOf("Name1", "「Text1」", "MaybeName", "「Text2」", "end line"),
            extraction.report.pieces.map { it.text })
        assertEquals(ScriptTextKind.NAME, extraction.report.pieces[0].kind)
        assertEquals(ScriptTextKind.NAME, extraction.report.pieces[2].kind)
        assertTrue("unfinish" in extraction.report.pieces[2].flags)
        assertEquals(3, extraction.report.items.size)
        val items = ScriptTextPipeline.exportItems(extraction)
        assertEquals("Name1", items.getJSONObject(0).getString("name"))
        assertEquals("「Text1」", items.getJSONObject(0).getString("message"))
        assertEquals("MaybeName", items.getJSONObject(1).getString("name"))
        assertEquals("「Text2」", items.getJSONObject(1).getString("message"))
        assertFalse(items.getJSONObject(2).has("name"))
        assertEquals("end line", items.getJSONObject(2).getString("message"))
        // Name piece gets the speaker context for message pieces in the report.
        assertEquals("Name1", extraction.report.pieces[1].speaker)
        assertEquals("MaybeName", extraction.report.pieces[3].speaker)

        val template = ScriptTextPipeline.exportDictionary(extraction)
        assertTrue(template.has("Name1"))
        assertTrue(template.has("end line"))
        assertEquals(5, template.length())
    }

    @Test fun textCompileWithDictionaryAndItemsWritesNewCopiesPreservingEncoding() {
        val root = tmp.newFolder("compile-text")
        File(root, "a.txt").writeText("Name1\n「Text1」\n")
        File(root, "b.txt").writeText("unchanged\n")
        val p = profile("story", "text", listOf("txt"), textRules())
        val translations = ScriptTranslations.Dictionary(mapOf(
            "Name1" to "名字1",
            "「Text1」" to "「文本1」",
        ))
        val out = File(root, "out")
        val report = ScriptTextPipeline.compile(root, p, translations, out)
        assertEquals(2, report.filesWritten)
        assertEquals(2, report.changedPieces)
        assertTrue(report.errors.isEmpty())
        assertEquals("名字1\n「文本1」\n", File(out, "a.txt").readText())
        assertEquals("Name1\n「Text1」\n", File(root, "a.txt").readText())
        assertArrayEquals(File(root, "b.txt").readBytes(), File(out, "b.txt").readBytes())

        val extraction = ScriptTextPipeline.extract(root, p)
        val items = ScriptTextPipeline.exportItems(extraction)
        items.getJSONObject(0).put("name", "名前1")
        items.getJSONObject(0).put("message", "「テキスト1」")
        val outItems = File(root, "out-items")
        val itemReport = ScriptTextPipeline.compile(root, p,
            ScriptTranslations.parse(items.toString()), outItems)
        assertEquals(0, itemReport.errors.size)
        assertEquals("名前1\n「テキスト1」\n", File(outItems, "a.txt").readText())

        val utf16Root = tmp.newFolder("utf16")
        val utf16Source = File(utf16Root, "a.txt").apply {
            writeBytes(byteArrayOf(0xFE.toByte(), 0xFF.toByte()) + "Name1\n「Text1」\n".toByteArray(Charsets.UTF_16BE))
        }
        val utf16Profile = profile("utf16", "text", listOf("txt"), textRules(), sourceEncoding = "UTF-16", targetEncoding = "UTF-16")
        val utf16Out = File(utf16Root, "out")
        val utf16Report = ScriptTextPipeline.compile(utf16Root, utf16Profile,
            ScriptTranslations.Dictionary(mapOf("Name1" to "名前1", "「Text1」" to "「テキスト1」")), utf16Out)
        assertEquals(0, utf16Report.errors.size)
        val bytes = File(utf16Out, "a.txt").readBytes()
        assertArrayEquals(byteArrayOf(0xFE.toByte(), 0xFF.toByte()) + "名前1\n「テキスト1」\n".toByteArray(Charsets.UTF_16BE), bytes)
        assertEquals(0xFE.toByte(), utf16Source.readBytes()[0])
    }

    @Test fun emptyTranslationKeepsOriginalUnlessAllowed() {
        val root = tmp.newFolder("empty")
        File(root, "a.txt").writeText("Hello\n")
        val p = profile("lines", "text", listOf("txt"), listOf("10_search" to "^(?P<msg>.+)$"))
        val out = File(root, "out")
        val report = ScriptTextPipeline.compile(root, p, ScriptTranslations.Dictionary(mapOf("Hello" to "")), out)
        assertEquals(1, report.emptyTranslationPieces)
        assertEquals("Hello\n", File(out, "a.txt").readText())
        val allowedProfile = profile("lines-empty", "text", listOf("txt"),
            listOf("10_search" to "^(?P<msg>.+)$"), options = JSONObject().put("allowEmptyTranslation", true))
        val out2 = File(root, "out2")
        val report2 = ScriptTextPipeline.compile(root, allowedProfile, ScriptTranslations.Dictionary(mapOf("Hello" to "")), out2)
        assertEquals(0, report2.emptyTranslationPieces)
        assertEquals("\n", File(out2, "a.txt").readText())
    }

    @Test fun binRegexDecodesShiftJisAndWritesTargetEncodingWithSeparatorsPreserved() {
        val root = tmp.newFolder("bin")
        val cp932 = Charset.forName("windows-31j")
        val original = ByteArray(0).toMutableList()
        original += "HDR".toByteArray(Charsets.US_ASCII).toList()
        original += 0x00
        original += "テスト".toByteArray(cp932).toList()
        original += 0x00
        original += "テスト2".toByteArray(cp932).toList()
        val source = File(root, "data.dat").apply { writeBytes(original.toByteArray()) }
        val p = profile("bin-lines", "bin", listOf("dat"), listOf(
            "01_skip" to "^\\x00",
            "10_search" to "^(?P<msg>.+)$",
        ), sourceEncoding = "CP932", targetEncoding = "GBK",
            separatorMode = "literal", separator = "\\x00")
        val extraction = ScriptTextPipeline.extract(root, p)
        assertEquals(listOf("テスト", "テスト2"), extraction.report.pieces.filter { it.text != "HDR" }.map { it.text })
        // HDR is a unit too; filter demonstrates raw regex still runs on every unit.
        assertTrue(extraction.report.pieces.any { it.text == "HDR" })
        val report = ScriptTextPipeline.compile(root, p,
            ScriptTranslations.Dictionary(mapOf("テスト" to "测试")), File(root, "out"))
        assertEquals(0, report.errors.size)
        val out = File(root, "out/data.dat").readBytes()
        val expected = "HDR".toByteArray(Charsets.US_ASCII) + byteArrayOf(0) +
            "测试".toByteArray(Charset.forName("GBK")) + byteArrayOf(0) + "テスト2".toByteArray(cp932)
        assertArrayEquals(expected, out)
        assertTrue(source.readBytes().contentEquals(original.toByteArray()))
    }

    @Test fun binPureTextAndCheckJisValidateAndRewriteByteSpans() {
        val root = tmp.newFolder("bin-pure")
        val cp932 = Charset.forName("windows-31j")
        val data = "テスト".toByteArray(cp932) + byteArrayOf(0) + byteArrayOf(0x81.toByte()) + byteArrayOf(0) +
            "テスト".toByteArray(cp932)
        File(root, "x.dat").writeBytes(data)
        val p = profile("bin-pure", "bin", listOf("dat"),
            listOf("10_search" to "^(?P<msg>テスト)$"),
            sourceEncoding = "CP932", targetEncoding = "GBK",
            separatorMode = "literal", separator = "\\x00",
            options = JSONObject().put("pureText", true).put("checkJisAllowedSingle", "[ -~]").put("ignoreDecodeError", true)
        )
        val extraction = ScriptTextPipeline.extract(root, p)
        assertEquals(2, extraction.report.pieces.size)
        assertTrue(extraction.report.notes.any { it == "DECODE_ERROR" })
        val report = ScriptTextPipeline.compile(root, p,
            ScriptTranslations.Dictionary(mapOf("テスト" to "测试")), File(root, "out"))
        assertEquals(0, report.errors.size)
        val out = File(root, "out/x.dat").readBytes()
        val gbk = "测试".toByteArray(Charset.forName("GBK"))
        assertArrayEquals(gbk + byteArrayOf(0, 0x81.toByte(), 0) + gbk, out)
    }

    private fun ByteArray.containsSlice(slice: ByteArray): Boolean {
        if (slice.isEmpty()) return true
        outer@ for (i in 0..size - slice.size) {
            for (j in slice.indices) if (this[i + j] != slice[j]) continue@outer
            return true
        }
        return false
    }

    private fun Charset.encode(text: String): ByteArray = text.toByteArray(this)

    @Test fun binKeepBytesPreservesControlPlaceholdersAndRejectsLostTokens() {
        val root = tmp.newFolder("keep")
        val cp932 = Charset.forName("windows-31j")
        val data = "テスト".toByteArray(cp932) + byteArrayOf(0x01, 0x02) + "世界".toByteArray(cp932)
        File(root, "k.dat").writeBytes(data)
        val p = profile("keep", "bin", listOf("dat"), listOf("10_search" to "^(?P<msg>[\\s\\S]+)$"),
            sourceEncoding = "CP932", targetEncoding = "CP932",
            separatorMode = "literal", separator = "",
            options = JSONObject().put("keepBytes", "[\\x00-\\x08]+"))
        val extraction = ScriptTextPipeline.extract(root, p)
        assertEquals("テスト<0102>世界", extraction.report.pieces.single().text)
        val report = ScriptTextPipeline.compile(root, p, ScriptTranslations.parse(
            JSONObject().put("テスト<0102>世界", "翻訳<0102>世界").toString()), File(root, "out"))
        assertEquals(0, report.errors.size)
        val expected = "翻訳".toByteArray(cp932) + byteArrayOf(0x01, 0x02) + "世界".toByteArray(cp932)
        assertArrayEquals(expected, File(root, "out/k.dat").readBytes())

        val badOut = File(root, "bad-out")
        val bad = ScriptTextPipeline.compile(root, p, ScriptTranslations.parse(
            JSONObject().put("テスト<0102>世界", "翻訳世界").toString()), badOut)
        assertTrue(bad.errors.any { it.contains("PLACEHOLDER_MISMATCH") })
        assertFalse(File(badOut, "k.dat").exists())
    }

    @Test fun binLengthPrefixAndFixedLengthPolicyAreUpdatedOnRewrite() {
        val root = tmp.newFolder("prefix")
        val prefixData = byteArrayOf(0x03) + "ABC".toByteArray(Charsets.US_ASCII)
        File(root, "a.dat").writeBytes(prefixData)
        val p = profile("prefix", "bin", listOf("dat"), listOf("10_search" to "^\\x03(?P<msg>.+)$"),
            sourceEncoding = "UTF-8", targetEncoding = "UTF-8",
            separatorMode = "literal", separator = "",
            options = JSONObject().put("lengthPrefix", JSONObject().put("width", 1).put("offset", -1)))
        val extraction = ScriptTextPipeline.extract(root, p)
        assertEquals("ABC", extraction.report.pieces.single().text)
        val report = ScriptTextPipeline.compile(root, p, ScriptTranslations.Dictionary(mapOf("ABC" to "HELLO")), File(root, "out"))
        assertEquals(0, report.errors.size)
        assertArrayEquals(byteArrayOf(0x05) + "HELLO".toByteArray(Charsets.US_ASCII), File(root, "out/a.dat").readBytes())

        val fixedRoot = tmp.newFolder("fixed")
        File(fixedRoot, "f.dat").writeBytes("ABCD".toByteArray(Charsets.UTF_8))
        fun fixedProfile(truncate: Boolean) = profile("fixed", "bin", listOf("dat"),
            listOf("10_search" to "^(?P<msg>.+)$"), sourceEncoding = "UTF-8", targetEncoding = "UTF-8",
            separatorMode = "literal", separator = "",
            options = JSONObject().put("lengthPolicy", "preserve").put("padHex", "20").put("truncate", truncate))
        val tooLong = ScriptTextPipeline.compile(fixedRoot, fixedProfile(false),
            ScriptTranslations.Dictionary(mapOf("ABCD" to "日本語")), File(fixedRoot, "bad"))
        assertTrue(tooLong.errors.any { it.contains("TRANSLATION_TOO_LONG") })
        val truncated = ScriptTextPipeline.compile(fixedRoot, fixedProfile(true),
            ScriptTranslations.Dictionary(mapOf("ABCD" to "日本語")), File(fixedRoot, "trunc"))
        assertEquals(0, truncated.errors.size)
        val truncBytes = File(fixedRoot, "trunc/f.dat").readBytes()
        assertEquals(4, truncBytes.size)
        assertArrayEquals("日".toByteArray(Charsets.UTF_8) + byteArrayOf(0x20), truncBytes)
        val padded = ScriptTextPipeline.compile(fixedRoot, fixedProfile(false),
            ScriptTranslations.Dictionary(mapOf("ABCD" to "A")), File(fixedRoot, "pad"))
        assertEquals(0, padded.errors.size)
        assertArrayEquals("A   ".toByteArray(Charsets.UTF_8), File(fixedRoot, "pad/f.dat").readBytes())
    }

    @Test fun binAddressFixerAdjustsPointersAfterTextLengthChange() {
        val root = tmp.newFolder("addr")
        val data = byteArrayOf(7, 0, 0, 0) + "AB!XYZ".toByteArray(Charsets.US_ASCII)
        File(root, "p.dat").writeBytes(data)
        val p = profile("addr", "bin", listOf("dat"), listOf("10_search" to "(?P<msg>AB)"),
            sourceEncoding = "UTF-8", targetEncoding = "UTF-8",
            separatorMode = "literal", separator = "",
            options = JSONObject().put("addressFix", JSONArray().put(JSONObject()
                .put("pattern", "^(.{4})").put("width", 4).put("endian", "little").put("base", 0))))
        val report = ScriptTextPipeline.compile(root, p,
            ScriptTranslations.Dictionary(mapOf("AB" to "ABC")), File(root, "out"))
        assertEquals(0, report.errors.size)
        val out = File(root, "out/p.dat").readBytes()
        assertArrayEquals(byteArrayOf(8, 0, 0, 0) + "ABC!XYZ".toByteArray(Charsets.US_ASCII), out)
    }

    @Test fun jsonDriverExtractsStringValuesPreservesEscapesAndEscapesTranslations() {
        val root = tmp.newFolder("json")
        val source = File(root, "data.json")
        source.writeText(
            """{
  "name" : "Alice",
  "nested": {"message": "\u3042\u3044", "number": 7},
  "list": ["One", "Two"]
}
""",
        )
        val p = profile("json", "json", listOf("json"), listOf(
            "00_skip" to "^\\s*$",
            "10_search" to "^(?P<msg>[\\s\\S]+)$",
        ))
        val extraction = ScriptTextPipeline.extract(root, p)
        assertEquals(listOf("Alice", "あい", "One", "Two"), extraction.report.pieces.map { it.text })
        assertEquals("$.name", extraction.report.pieces[0].locator)
        assertEquals("$.nested.message", extraction.report.pieces[1].locator)
        assertEquals("$.list[0]", extraction.report.pieces[2].locator)
        val report = ScriptTextPipeline.compile(root, p, ScriptTranslations.Dictionary(mapOf(
            "Alice" to "アリス",
            "One" to "一\"1\"\n",
        )), File(root, "out"))
        assertEquals(0, report.errors.size)
        val outText = File(root, "out/data.json").readText()
        assertTrue(outText.contains("\"name\" : \"アリス\""))
        assertTrue(outText.contains("\\u3042\\u3044"))
        val parsed = JSONObject(outText)
        assertEquals("アリス", parsed.getString("name"))
        assertEquals("一\"1\"\n", parsed.getJSONArray("list").getString(0))
        assertEquals("Two", parsed.getJSONArray("list").getString(1))
        assertEquals(7, parsed.getJSONObject("nested").getInt("number"))
    }

    @Test fun malformedJsonAndLimitsAreReportedWithoutCrashing() {
        val root = tmp.newFolder("badjson")
        File(root, "bad.json").writeText("{not json")
        val p = profile("json", "json", listOf("json"), listOf("10_search" to "^(?P<msg>.+)$"))
        val extraction = ScriptTextPipeline.extract(root, p)
        assertEquals(0, extraction.report.filesScanned)
        assertEquals(1, extraction.report.skipped)
        assertTrue(extraction.report.notes.any { it.startsWith("FILE_FAILED:bad.json") })

        val limitedRoot = tmp.newFolder("limited")
        File(limitedRoot, "a.json").writeText("""{"a":"1","b":"2","c":"3"}""")
        val limited = ScriptTextPipeline.extract(limitedRoot, p, ScriptExtractLimits(maxPieces = 2))
        assertTrue(limited.report.truncated)
        assertEquals(2, limited.report.pieces.size)

        val cancelRoot = tmp.newFolder("cancel")
        File(cancelRoot, "a.json").writeText("""{"a":"1"}""")
        try {
            ScriptTextPipeline.extract(cancelRoot, p) { true }
            error("cancellation must propagate")
        } catch (_: CancellationException) { }
    }

    @Test fun cliProfilesExportCompileAndMcpPathsWork() {
        val root = tmp.newFolder("cli")
        File(root, "game").mkdirs()
        File(root, "game/a.txt").writeText("Name1\n「Text1」\n")
        val profileFile = File(root, "story.json")
        profileFile.writeText(JSONObject()
            .put("schema", 1).put("id", "story").put("driver", "text")
            .put("extensions", JSONArray(listOf("txt")))
            .put("rules", JSONArray()
                .put(JSONObject().put("name", "10_search").put("pattern", "^(?P<name>Name.*)$"))
                .put(JSONObject().put("name", "20_search").put("pattern", "^(?P<pre_name>「.+」)$")))
            .toString())
        val ctx = UuCommands.Ctx(null, root)
        val profiles = UuCommands.dispatch(listOf("script", "profiles", "-j"), ctx)
        assertEquals(0, profiles.exitCode)
        assertTrue(profiles.text.contains("plain-text"))

        val export = UuCommands.dispatch(listOf("script", "export", "game", "--profile", "story.json", "-o", "template.json", "-j"), ctx)
        assertEquals(export.text, 0, export.exitCode)
        val template = JSONObject(File(root, "template.json").readText())
        assertTrue(template.has("Name1") && template.has("「Text1」"))
        assertEquals(2, template.length())

        val translationFile = File(root, "trans.json")
        translationFile.writeText(JSONObject().put("Name1", "名前1").put("「Text1」", "「テキスト1」").toString())
        val compile = UuCommands.dispatch(listOf("script", "compile", "game", "--profile", "story.json",
            "--translations", "trans.json", "-o", "out", "-j"), ctx)
        assertEquals(compile.text, 0, compile.exitCode)
        val summary = JSONObject(compile.text)
        assertEquals(2, summary.getInt("changedPieces"))
        assertEquals("名前1\n「テキスト1」\n", File(root, "out/a.txt").readText())

        val parsed = McpCommand.parse(listOf("uu", "script", "compile", "game", "--profile", "story.json",
            "--translations", "trans.json", "-o", "out"))
        assertTrue(parsed.pathsToCheck.containsAll(listOf("game", "story.json", "trans.json", "out")))
        val missing = UuCommands.dispatch(listOf("script", "compile", "game", "--profile", "story.json", "-o", "out"), ctx)
        assertEquals(1, missing.exitCode)
        val badFormat = UuCommands.dispatch(listOf("script", "export", "game", "--profile", "story.json", "--format", "xml"), ctx)
        assertEquals(2, badFormat.exitCode)
    }
}
