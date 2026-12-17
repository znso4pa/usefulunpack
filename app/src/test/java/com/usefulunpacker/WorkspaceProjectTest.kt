package com.usefulunpacker

import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File
import java.io.IOException

class WorkspaceProjectTest {
    @get:Rule val tmp = TemporaryFolder()

    @Test fun initializeCreatesLayoutManifestAndConfigRoundTrip() {
        val root = tmp.newFolder("game")
        val project = WorkspaceProject.initialize(root, "My Game")
        assertTrue(project.sourcesDir.isDirectory)
        assertTrue(project.editsDir.isDirectory)
        assertTrue(project.toolsDir.isDirectory)
        assertTrue(project.artifactsDir.isDirectory)
        assertTrue(project.chainsDir.isDirectory)
        assertTrue(File(root, WorkspaceProject.MANIFEST_NAME).isFile)
        assertEquals(project.id, WorkspaceProject.initialize(root).id)

        project.updateConfig("encoding", "SHIFT-JIS")
        project.updateConfig("parallel", "3")
        project.updateConfig("dictionary", "tools/terms.csv")
        project.updateConfig("plugin-whitelist", "sample-uupk,my-plugin")
        val reopened = WorkspaceProject.open(root) ?: error("manifest should reopen")
        assertEquals("SHIFT-JIS", reopened.config.encoding)
        assertEquals(3, reopened.config.parallel)
        assertEquals("tools/terms.csv", reopened.config.dictionary)
        assertEquals(listOf("sample-uupk", "my-plugin"), reopened.config.pluginWhitelist)
        assertTrue(reopened.pluginAllowed("sample-uupk"))
        assertFalse(reopened.pluginAllowed("other"))
        assertTrue(reopened.statusJson().getBoolean("project"))
        assertFalse(WorkspaceProject.statusJson(tmp.newFolder("plain")).getBoolean("project"))

        assertThrows(IllegalArgumentException::class.java) { reopened.updateConfig("encoding", "EBCDIC") }
        assertThrows(IllegalArgumentException::class.java) { reopened.updateConfig("parallel", "99") }
        assertThrows(IllegalArgumentException::class.java) { reopened.updateConfig("dictionary", "../outside") }
        assertThrows(IllegalArgumentException::class.java) { reopened.updateConfig("dictionary", "/etc/passwd") }
        assertThrows(IllegalArgumentException::class.java) { reopened.updateConfig("plugin-whitelist", "../bad") }
        assertThrows(IllegalArgumentException::class.java) { reopened.updateConfig("unknown", "x") }
    }

    @Test fun rejectsLayoutConflictsAndRecordsChainsInsideProject() {
        val conflict = tmp.newFolder("conflict")
        File(conflict, "sources").writeText("not a directory")
        assertThrows(IOException::class.java) { WorkspaceProject.initialize(conflict) }
        val invalidManifest = tmp.newFolder("bad")
        File(invalidManifest, WorkspaceProject.MANIFEST_NAME).writeText("{not json")
        assertNull(WorkspaceProject.open(invalidManifest))
        assertEquals("INVALID_MANIFEST", WorkspaceProject.statusJson(invalidManifest).getString("reason"))

        val root = tmp.newFolder("project")
        val project = WorkspaceProject.initialize(root)
        WorkspaceProject.recordChain(root, JSONObject().put("id", "chain-42").put("state", "SUCCESS"))
        val chain = File(project.chainsDir, "chain-42.json")
        assertTrue(chain.isFile)
        val json = JSONObject(chain.readText())
        assertEquals("chain-42", json.getString("id"))
        assertNotNull(json.optLong("recordedAt"))
        // Unsafe or malformed ids are ignored rather than used as paths.
        WorkspaceProject.recordChain(root, JSONObject().put("id", "../escape").put("state", "SUCCESS"))
        assertFalse(File(root, "escape.json").exists())
    }
}
