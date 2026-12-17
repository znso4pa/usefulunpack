package com.usefulunpacker

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class IdeWorkspaceSupportTest {
    @get:Rule val tmp = TemporaryFolder()
    @Test fun recentWorkspacesUpsertDedupeAndBound() {
        val initial = listOf("/a", "/b", "/c")
        assertEquals(listOf("/b", "/a", "/c"), updateRecentWorkspaces(initial, "/b"))
        val capped = updateRecentWorkspaces(initial, "/d", max = 3)
        assertEquals(listOf("/d", "/a", "/b"), capped)
        assertEquals(initial, updateRecentWorkspaces(initial, "  "))
    }

    @Test fun recentWorkspacesPersistRoundTripAndRejectMalformedData() {
        val list = listOf("/storage/emulated/0/Download/qa-ide", "/sdcard/game", "/a \"quoted\"")
        assertEquals(list, parseRecentWorkspaces(encodeRecentWorkspaces(list)))
        assertEquals(emptyList<String>(), parseRecentWorkspaces("not json"))
        assertEquals(emptyList<String>(), parseRecentWorkspaces(""))
        assertEquals(listOf("/a", "/b"), parseRecentWorkspaces("[\"/a\",\"/a\",\"/b\",\"\",3]"))
    }

    @Test fun entryNameFilterIsCaseInsensitiveAndTrimsQuery() {
        assertTrue(ideEntryNameMatches("Main.ks", ""))
        assertTrue(ideEntryNameMatches("Main.ks", "  MAIN "))
        assertTrue(ideEntryNameMatches("script.rpy", "py"))
        assertFalse(ideEntryNameMatches("readme.txt", "ks"))
    }

    @Test fun newFileNameValidationRejectsPathsAndControlChars() {
        assertEquals("notes.txt", validIdeNewFileName("  notes.txt  "))
        assertEquals("中文 脚本.ks", validIdeNewFileName("中文 脚本.ks"))
        assertNull(validIdeNewFileName(""))
        assertNull(validIdeNewFileName("   "))
        assertNull(validIdeNewFileName("."))
        assertNull(validIdeNewFileName(".."))
        assertNull(validIdeNewFileName("a/b.txt"))
        assertNull(validIdeNewFileName("a\\b.txt"))
        assertNull(validIdeNewFileName("bad\u0007name"))
        assertNull(validIdeNewFileName("x".repeat(IDE_NEW_FILE_NAME_MAX + 1)))
    }

    @Test fun workspaceSearchFindsUtf8AndShiftJisLinesAndSkipsHiddenBinaryAndLarge() {
        val root = tmp.newFolder("workspace")
        java.io.File(root, "sub").mkdirs()
        java.io.File(root, "sub/script.ks").writeText("line one\nHello 世界\nline three\n")
        java.io.File(root, "sjis.txt").writeBytes("こんにちは\nhello sjis\n".toByteArray(java.nio.charset.Charset.forName("SHIFT-JIS")))
        java.io.File(root, ".hidden/secret.txt").apply { parentFile!!.mkdirs(); writeText("hello hidden") }
        java.io.File(root, "bin.dat").writeBytes(byteArrayOf(0, 1, 2, 3, 0, 0, 72, 101, 108, 108, 111))
        java.io.File(root, "large.txt").writeText("hello " + "x".repeat(2048))
        val hits = searchIdeWorkspace(root, "  hello ", maxFileBytes = 1024)
        assertEquals(2, hits.size)
        assertTrue(hits.any { it.path.endsWith("script.ks") && it.line == 2 && it.text == "Hello 世界" })
        assertTrue(hits.any { it.path.endsWith("sjis.txt") && it.line == 2 && it.text == "hello sjis" })
        assertTrue(searchIdeWorkspace(root, "   ").isEmpty())
        assertTrue(searchIdeWorkspace(root, "hello", maxHits = 1).size == 1)
        assertTrue(searchIdeWorkspace(root, "hello", maxFiles = 1).size <= 1)
    }
}
