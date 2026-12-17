package com.usefulunpacker

import java.io.RandomAccessFile
import java.nio.charset.CharacterCodingException
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class IdeDocumentSessionTest {
    @get:Rule val tmp = TemporaryFolder()

    @Test fun editsUndoRedoAndLinePositionsStayConsistent() {
        val file = tmp.newFile("script.ks").apply { writeText("one\ntwo\nthree") }
        val doc = TextDocumentSession.load(file, "UTF-8")
        assertEquals("one\ntwo\nthree", doc.text)
        assertFalse(doc.isDirty)
        assertEquals(3, doc.lineCount())
        assertEquals(1 to 1, doc.lineColumn(0))
        assertEquals(2 to 1, doc.lineColumn(4))
        assertEquals(3 to 6, doc.lineColumn(doc.text.length))
        assertEquals(8, doc.lineStartOffset(3))

        doc.update("one\ntwo!\nthree")
        assertTrue(doc.isDirty)
        assertTrue(doc.undo())
        assertEquals("one\ntwo\nthree", doc.text)
        assertFalse(doc.isDirty)
        assertTrue(doc.redo())
        assertEquals("one\ntwo!\nthree", doc.text)
        assertTrue(doc.isDirty)
    }

    @Test fun saveMarksBaselineAndDetectsExternalChanges() {
        val file = tmp.newFile("script.rpy").apply { writeText("old", Charsets.UTF_8) }
        val doc = TextDocumentSession.load(file, "UTF-8")
        doc.update("new")
        assertTrue(doc.sourceUnchanged())
        val bytes = doc.encode()
        file.writeBytes(bytes)
        doc.markSaved(bytes)
        assertFalse(doc.isDirty)
        assertTrue(doc.sourceUnchanged())

        file.writeText("changed elsewhere")
        assertFalse(doc.sourceUnchanged())
        assertTrue(doc.isDirty.not())
    }

    @Test fun replaceAllCountsMatchesAndSupportsUndo() {
        val file = tmp.newFile("data.json").apply { writeText("a a a") }
        val doc = TextDocumentSession.load(file, "UTF-8")
        assertEquals(3, doc.replaceAll("a", "bb"))
        assertEquals("bb bb bb", doc.text)
        assertTrue(doc.isDirty)
        assertTrue(doc.undo())
        assertEquals("a a a", doc.text)
        assertEquals(0, doc.replaceAll("", "x"))
    }

    @Test fun strictEncodingRejectsUnmappableTextAndKeepsBom() {
        val utf8Bom = byteArrayOf(0xef.toByte(), 0xbb.toByte(), 0xbf.toByte()) + "hi".toByteArray()
        val file = tmp.newFile("bom.txt").apply { writeBytes(utf8Bom) }
        val doc = TextDocumentSession.load(file, "UTF-8")
        assertTrue(doc.bom)
        assertArrayEquals(utf8Bom, doc.encode())
        doc.outputEncoding = "SHIFT-JIS"
        doc.update("emoji 📝")
        assertThrows(CharacterCodingException::class.java) { doc.encode() }
    }

    @Test fun rejectsOversizedFilesAndBinaryNulContent() {
        val large = tmp.newFile("large.txt")
        RandomAccessFile(large, "rw").use { it.setLength(TextDocumentSession.MAX_BYTES + 1) }
        val largeError = assertThrows(IdeDocumentException::class.java) {
            TextDocumentSession.load(large, "UTF-8")
        }
        assertEquals("FILE_LIMIT", largeError.reason)

        val binary = tmp.newFile("binary.bin").apply { writeBytes(byteArrayOf(0x41, 0x00, 0x42)) }
        val binaryError = assertThrows(IdeDocumentException::class.java) {
            TextDocumentSession.load(binary, "UTF-8")
        }
        assertEquals("NOT_TEXT", binaryError.reason)
    }
}
