package com.usefulunpacker

import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.nio.charset.Charset
import java.nio.charset.StandardCharsets
import java.nio.file.Files
import java.util.Random

class BinaryAnalysisTest {
    private fun temp(bytes: ByteArray): java.io.File =
        Files.createTempFile("uu-binary-", ".bin").toFile().also { it.writeBytes(bytes) }

    @Test fun inspectFindsApateReversedHeaderWithoutChangingTheFile() {
        val originalHead = byteArrayOf(0x50, 0x4B, 0x03, 0x04) + ByteArray(28) { (it + 1).toByte() }
        val body = ByteArray(80) { (it * 3).toByte() }
        val original = originalHead + body
        val maskLength = originalHead.size
        val disguised = ByteArray(32) { 0x20 } + original.copyOfRange(maskLength, original.size) +
            originalHead.reversedArray() + ByteBuffer.allocate(4).order(ByteOrder.LITTLE_ENDIAN).putInt(maskLength).array()
        val file = temp(disguised)
        try {
            val before = file.readBytes()
            val report = BinaryAnalysis.inspect(file)
            val apate = report.optJSONObject("apate")
            assertNotNull(apate)
            assertEquals(32L, apate!!.getLong("maskLength"))
            assertEquals("zip", apate.getString("recognizedHeader"))
            assertEquals("504B0304", apate.getString("restoredHeaderHex").take(8))
            assertArrayEquals(before, file.readBytes())
            assertNull(BinaryAnalysis.inspect(temp(original)).optJSONObject("apate"))
        } finally {
            file.delete()
        }
    }

    @Test fun entropyReportsBlocksPagingAndHighEntropyRanges() {
        val random = ByteArray(4096).also { Random(42).nextBytes(it) }
        val file = temp(ByteArray(4096) + random)
        try {
            val report = BinaryAnalysis.entropy(file, 0, null, 4096)
            assertEquals(8192L, report.getLong("scannedBytes"))
            assertTrue(report.getBoolean("eof"))
            assertFalse(report.getBoolean("limited"))
            val blocks = report.getJSONArray("blocks")
            assertEquals(2, blocks.length())
            assertEquals(0.0, blocks.getJSONObject(0).getDouble("entropy"), 0.0001)
            assertTrue(blocks.getJSONObject(1).getDouble("entropy") > 7.0)
            val high = report.getJSONArray("highRanges")
            assertEquals(4096L, high.getJSONObject(0).getLong("offset"))
            assertEquals(4096L, high.getJSONObject(0).getLong("length"))
            assertTrue(report.getJSONObject("summary").getInt("highEntropyBlocks") >= 1)

            val page = BinaryAnalysis.entropy(file, 0, 4096, 4096)
            assertEquals(1, page.getJSONArray("blocks").length())
            assertEquals(4096L, page.getLong("nextOffset"))
            assertFalse(page.getBoolean("eof"))
            assertTrue(page.getBoolean("limited"))
            val next = BinaryAnalysis.entropy(file, page.getLong("nextOffset"), 4096, 4096)
            assertEquals(8192L, next.getLong("nextOffset"))
            assertEquals(1, next.getJSONArray("blocks").length())
        } finally {
            file.delete()
        }
    }

    @Test fun stringsSupportsEncodingsOffsetsAndPaging() {
        val prefix = ByteArray(7) { 0 }
        val ascii = "Hello world".toByteArray(StandardCharsets.US_ASCII)
        val utf8 = "你好，世界".toByteArray(StandardCharsets.UTF_8)
        val sjis = "日本語テスト".toByteArray(Charset.forName("Shift_JIS"))
        val gbk = "中文测试".toByteArray(Charset.forName("GBK"))
        val utf16 = "漢字テスト".toByteArray(StandardCharsets.UTF_16LE)
        val all = prefix + ascii + byteArrayOf(0, 1, 2) + utf8 + byteArrayOf(0) + sjis + byteArrayOf(0) + gbk +
            byteArrayOf(0) + ByteArray(9) { 0 } + utf16 + byteArrayOf(0, 0, 0)
        val utf16Offset = (all.size - 3 - utf16.size).toLong()
        val file = temp(all)
        try {
            fun texts(encoding: String, offset: Long = 0, limit: Int = 20): JSONArray =
                BinaryAnalysis.strings(file, offset, null, 2, encoding, limit).getJSONArray("strings")

            val a = texts("ascii")
            assertTrue(a.toString().contains("Hello world"))
            assertEquals(7L, a.getJSONObject(0).getLong("offset"))
            assertTrue(texts("utf8").toString().contains("你好，世界"))
            assertTrue(texts("shift_jis").toString().contains("日本語テスト"))
            assertTrue(texts("gbk").toString().contains("中文测试"))
            assertTrue(texts("utf16le", utf16Offset, 200).toString().contains("漢字テスト"))

            val paged = BinaryAnalysis.strings(file, 0, null, 2, "ascii", 1)
            assertEquals(1, paged.getJSONArray("strings").length())
            assertTrue(paged.getBoolean("limited"))
            assertTrue(paged.getLong("nextOffset") > 7L)
            val after = BinaryAnalysis.strings(file, paged.getLong("nextOffset"), null, 2, "ascii", 1)
            assertTrue(after.getLong("offset") > 7L || after.getBoolean("eof"))
        } finally {
            file.delete()
        }
    }

    @Test fun probesHonorCancellationAndReportProgress() {
        val file = temp(ByteArray(4096) { 0 })
        try {
            var ticks = 0
            var checks = 0
            val cancelled = assertThrows(java.util.concurrent.CancellationException::class.java) {
                BinaryAnalysis.entropy(file, 0, null, 64,
                    onProgress = { _, _ -> ticks++ },
                    checkCancelled = { checks++; if (checks >= 2) throw java.util.concurrent.CancellationException() })
            }
            assertTrue(ticks >= 1)
            var stringChecks = 0
            assertThrows(java.util.concurrent.CancellationException::class.java) {
                BinaryAnalysis.strings(file, 0, null, 2, "ascii", 10,
                    checkCancelled = { stringChecks++; throw java.util.concurrent.CancellationException() })
            }
            assertEquals(1, stringChecks)
        } finally {
            file.delete()
        }
    }

    @Test fun structParsesDeclarativeFieldsArraysAndReportsErrors() {
        val buffer = ByteBuffer.allocate(4 + 4 + 8 + 2 + 2 + 32).order(ByteOrder.LITTLE_ENDIAN)
        buffer.put("MAGI".toByteArray(StandardCharsets.US_ASCII))
        buffer.putInt(7)
        buffer.putLong(123L)
        buffer.putShort(11)
        buffer.putShort(22)
        buffer.put(ByteArray(32) { (it + 1).toByte() })
        val file = temp(buffer.array())
        try {
            val schema = JSONObject()
                .put("name", "Example")
                .put("fields", JSONArray()
                    .put(JSONObject().put("name", "magic").put("type", "bytes").put("length", 4))
                    .put(JSONObject().put("name", "version").put("type", "u32le"))
                    .put(JSONObject().put("name", "offset").put("type", "u64le"))
                    .put(JSONObject().put("name", "items").put("type", "array").put("count", 2)
                        .put("fields", JSONArray().put(JSONObject().put("name", "v").put("type", "u16le")))))
            val report = BinaryAnalysis.struct(file, 0, schema, 128)
            assertTrue(report.toString(), report.getBoolean("ok"))
            val fields = report.getJSONArray("fields")
            fun field(name: String): JSONObject =
                (0 until fields.length()).map { fields.getJSONObject(it) }.first { it.getString("name") == name }
            assertEquals("4D414749", field("magic").getString("hex"))
            assertEquals(7L, field("version").getLong("value"))
            assertEquals("123", field("offset").getString("value"))
            assertEquals(11L, field("items[0].v").getLong("value"))
            assertEquals(22L, field("items[1].v").getLong("value"))
            assertEquals(2, field("items").getInt("count"))
            assertEquals(32, report.getInt("trailingBytes"))

            val truncated = BinaryAnalysis.struct(file, 0,
                JSONObject().put("fields", JSONArray().put(JSONObject().put("name", "x").put("type", "bytes").put("length", 500))), 128)
            assertFalse(truncated.getBoolean("ok"))
            assertEquals("TRUNCATED", truncated.getJSONArray("errors").getJSONObject(0).getString("code"))
            val unknown = BinaryAnalysis.struct(file, 0,
                JSONObject().put("fields", JSONArray().put(JSONObject().put("name", "x").put("type", "wat"))), 128)
            assertEquals("UNKNOWN_TYPE", unknown.getJSONArray("errors").getJSONObject(0).getString("code"))
        } finally {
            file.delete()
        }
    }
}
