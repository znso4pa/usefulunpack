package com.usefulunpacker

import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File

class TranslationDraftToolsTest {
    @get:Rule val tmp = TemporaryFolder()

    private fun workspace(): Pair<File, File> {
        val root = tmp.newFolder("ws")
        val drafts = File(tmp.root, "drafts")
        File(root, "script.txt").writeText("Hello {name}\nKeep\nMore\n")
        return root to drafts
    }

    @Test fun openReadProposeConfirmPreviewExportAndDelete() {
        val (root, drafts) = workspace()
        val tools = TranslationDraftTools(drafts, root)
        val opened = tools.execute(JSONObject().put("action", "open").put("path", "script.txt"))
        val id = opened.getString("id")
        assertEquals(3, opened.getInt("rows"))
        assertEquals("script.txt", opened.getString("source"))

        val read = tools.execute(JSONObject().put("action", "read").put("id", id).put("first", 0).put("count", 2))
        val rows = read.getJSONArray("rows")
        assertEquals(2, rows.length())
        assertEquals("Hello {name}", rows.getJSONObject(0).getString("original"))
        var rev = read.getLong("revision")

        val proposed = tools.execute(JSONObject().put("action", "propose").put("id", id).put("first", 0).put("count", 1)
            .put("expectedRevision", rev).put("translations", JSONArray().put("Bonjour {name}")))
        rev = proposed.getLong("revision")
        assertEquals(1, proposed.getInt("updatedRows"))
        assertEquals("AI_DRAFT", tools.execute(JSONObject().put("action", "read").put("id", id).put("first", 0).put("count", 1))
            .getJSONArray("rows").getJSONObject(0).getString("state"))

        val confirmed = tools.execute(JSONObject().put("action", "confirm").put("id", id).put("row", 0)
            .put("confirmed", true).put("expectedRevision", rev))
        assertEquals("CONFIRMED", confirmed.getString("state"))
        rev = confirmed.getLong("revision")
        assertTrue(rev > read.getLong("revision"))

        val preview = tools.execute(JSONObject().put("action", "preview").put("id", id))
        assertEquals("Bonjour {name}\nKeep\nMore\n", preview.getString("text"))
        val exported = tools.execute(JSONObject().put("action", "export").put("id", id))
        assertEquals("script.edited.txt", exported.getString("name"))
        assertEquals("Bonjour {name}\nKeep\nMore\n", File(root, "script.edited.txt").readText())
        assertEquals("Hello {name}\nKeep\nMore\n", File(root, "script.txt").readText())

        val checked = tools.execute(JSONObject().put("action", "check").put("id", id))
        assertEquals(rev, checked.getLong("revision"))
        assertTrue(checked.has("findings"))
        assertEquals(1, tools.execute(JSONObject().put("action", "list")).getJSONArray("drafts").length())
        tools.execute(JSONObject().put("action", "delete").put("id", id))
        assertThrows(IllegalArgumentException::class.java) {
            tools.execute(JSONObject().put("action", "status").put("id", id))
        }
    }

    @Test fun editRequiresRevisionAndWorkspaceBoundary() {
        val (root, drafts) = workspace()
        val tools = TranslationDraftTools(drafts, root)
        val id = tools.execute(JSONObject().put("action", "open").put("path", "script.txt")).getString("id")
        var rev = tools.execute(JSONObject().put("action", "status").put("id", id)).getLong("revision")
        assertThrows(IllegalArgumentException::class.java) {
            tools.execute(JSONObject().put("action", "edit").put("id", id).put("row", 1).put("text", "Keep!"))
        }
        val edited = tools.execute(JSONObject().put("action", "edit").put("id", id).put("row", 1)
            .put("text", "Keep!").put("expectedRevision", rev))
        assertEquals("DRAFT", edited.getString("state"))
        rev = edited.getLong("revision")
        val staleRev = rev
        assertThrows(IllegalArgumentException::class.java) {
            tools.execute(JSONObject().put("action", "edit").put("id", id).put("row", 1)
                .put("text", "old").put("expectedRevision", staleRev - 1))
        }
        val confirmed = tools.execute(JSONObject().put("action", "confirm").put("id", id).put("row", 1)
            .put("confirmed", true).put("expectedRevision", rev))
        assertEquals("CONFIRMED", confirmed.getString("state"))
        rev = confirmed.getLong("revision")
        val undo = tools.execute(JSONObject().put("action", "undo").put("id", id))
        assertEquals(rev + 1, undo.getLong("revision"))
        assertEquals("Keep!", tools.execute(JSONObject().put("action", "read").put("id", id).put("first", 1).put("count", 1))
            .getJSONArray("rows").getJSONObject(0).getString("current"))
        assertThrows(IllegalArgumentException::class.java) {
            tools.execute(JSONObject().put("action", "open").put("path", "../outside.txt"))
        }
        assertThrows(IllegalArgumentException::class.java) {
            tools.execute(JSONObject().put("action", "edit").put("id", id).put("row", 0).put("text", "x").put("expectedRevision", rev))
        }
    }

    @Test fun uuDraftCommandOpensReadsProposesAndExports() {
        val (root, drafts) = workspace()
        val ctx = UuCommands.Ctx(prefs = null, cwd = root, draftDir = drafts, draftRoot = root,
            str = { id, _ -> "!str:$id" })
        val open = UuCommands.dispatch(listOf("draft", "open", "script.txt"), ctx)
        assertEquals(open.text, 0, open.exitCode)
        val id = JSONObject(open.text).getString("id")
        var rev = JSONObject(open.text).getLong("revision")
        val read = UuCommands.dispatch(listOf("draft", "read", id, "0", "2"), ctx)
        assertEquals(read.text, 0, read.exitCode)
        assertEquals(2, JSONObject(read.text).getJSONArray("rows").length())
        val propose = UuCommands.dispatch(listOf("draft", "propose", id, "0", "1", "Bonjour {name}", "--rev", rev.toString()), ctx)
        assertEquals(propose.text, 0, propose.exitCode)
        rev = JSONObject(propose.text).getLong("revision")
        val edit = UuCommands.dispatch(listOf("draft", "edit", id, "1", "Keep!", "--rev", rev.toString()), ctx)
        assertEquals(edit.text, 0, edit.exitCode)
        val preview = UuCommands.dispatch(listOf("draft", "preview", id), ctx)
        assertTrue(preview.text.contains("Bonjour {name}"))
        assertTrue(preview.text.contains("Keep!"))
        val exported = UuCommands.dispatch(listOf("draft", "export", id), ctx)
        assertEquals(exported.text, 0, exported.exitCode)
        assertEquals("Bonjour {name}\nKeep!\nMore\n", File(root, "script.edited.txt").readText())
        assertEquals("Hello {name}\nKeep\nMore\n", File(root, "script.txt").readText())
    }

    @Test fun encodingPreviewPagingStaleSourceAndExportCollision() {
        val root = tmp.newFolder("ws-encoding")
        val drafts = File(tmp.root, "drafts-encoding")
        val source = File(root, "jp.txt")
        source.writeBytes(byteArrayOf(0xFF.toByte(), 0xFE.toByte()) +
            "こんにちは {name}\nKeep\n".toByteArray(Charsets.UTF_16LE))
        val tools = TranslationDraftTools(drafts, root)
        val opened = tools.execute(JSONObject().put("action", "open").put("path", "jp.txt")
            .put("sourceEncoding", "UTF-16").put("outputEncoding", "UTF-8"))
        val id = opened.getString("id")
        assertEquals("UTF-16", opened.getString("sourceEncoding"))
        assertEquals("UTF-8", opened.getString("outputEncoding"))
        val page1 = tools.execute(JSONObject().put("action", "preview").put("id", id).put("offset", 0).put("maxLength", 2))
        assertFalse(page1.getBoolean("eof"))
        assertEquals(2, page1.getInt("nextOffset"))
        val page2 = tools.execute(JSONObject().put("action", "preview").put("id", id)
            .put("offset", page1.getInt("nextOffset")).put("maxLength", 1024))
        assertTrue(page2.getBoolean("eof"))
        assertEquals(page1.getString("text") + page2.getString("text"), "こんにちは {name}\nKeep\n")
        val rev = opened.getLong("revision")
        assertThrows(IllegalArgumentException::class.java) {
            tools.execute(JSONObject().put("action", "propose").put("id", id).put("first", 0).put("count", 1)
                .put("expectedRevision", rev).put("translations", JSONArray().put("Bonjour")))
        }
        val first = tools.execute(JSONObject().put("action", "export").put("id", id))
        val second = tools.execute(JSONObject().put("action", "export").put("id", id))
        assertNotEquals(first.getString("name"), second.getString("name"))
        assertEquals("こんにちは {name}\nKeep\n", File(root, first.getString("name")).readText())
        source.writeText("changed\n")
        assertThrows(IllegalArgumentException::class.java) {
            tools.execute(JSONObject().put("action", "export").put("id", id))
        }
    }

    @Test fun checkReturnsBoundedMetadataNotDocumentText() {
        val (root, drafts) = workspace()
        val tools = TranslationDraftTools(drafts, root)
        val id = tools.execute(JSONObject().put("action", "open").put("path", "script.txt")).getString("id")
        val result = tools.execute(JSONObject().put("action", "check").put("id", id).put("limit", 10))
        assertTrue(result.has("findings"))
        assertTrue(result.getJSONArray("findings").length() <= 10)
        assertFalse(result.toString().contains("Keep"))
    }
}
