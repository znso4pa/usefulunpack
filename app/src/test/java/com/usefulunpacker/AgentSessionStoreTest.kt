package com.usefulunpacker

import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.IOException

class AgentSessionStoreTest {
    @get:Rule val tmp = TemporaryFolder()

    @Test fun streamSettingsAndPartialTimelineStayLocalAndRoundTrip() {
        val store=AgentSessionStore(tmp.newFolder())
        val history=AgentActivityHistory()
        history.stream(AgentStreamText("request:0",true,"first"))
        history.stream(AgentStreamText("request:0",true,"first second"))
        history.stream(AgentStreamText("request:1",false,"partial answer"))
        history.tool(AgentToolEvent(0,"WORKSPACE_LIST","."))
        val session=store.save(AgentSession(streaming=true,turns=listOf(AgentExchange("question","",history.snapshot()))))
        assertEquals(session,store.open(session.id));assertEquals(3,session.turns.single().activity.size)
        assertEquals("first second",session.turns.single().activity.first().stream?.text)
        assertTrue(session.turns.single().activity[1].stream?.incomplete==true)
        assertTrue(session.historyWindow().isEmpty())
        assertFalse(store.open(store.save(AgentSession()).id).streaming)
        val changed=session.withModelSettings("https://model.example/v1","model",stream=false)
        assertFalse(changed.streaming)
    }

    @Test fun streamModeIsPartOfBatchFingerprintButLegacyFingerprintIsUnchanged() {
        val file=tmp.newFile().canonicalFile.apply {writeText("source")};val draft=TranslationDraft.open(file,"UTF-8","UTF-8")
        val session=AgentSession(baseUrl="https://model.example/v1",model="model")
        val data=org.json.JSONArray(listOf(agentEndpoint(session.baseUrl)?.toExternalForm().orEmpty(),session.model,
            session.context,session.maxOutputTokens.toString(),draft.profile,draft.outputEncoding)).toString()
        val expected=java.security.MessageDigest.getInstance("SHA-256").digest(data.toByteArray(Charsets.UTF_8)).joinToString("") {"%02x".format(it.toInt() and 255)}
        assertEquals(expected,translationBatchSignature(session,draft))
        assertNotEquals(expected,translationBatchSignature(session.copy(streaming=true),draft))
    }

    @Test fun activityHistoryRestoresChronologyWithoutEnteringModelHistory() {
        val history = AgentActivityHistory()
        history.reasoning("Inspect the local folder")
        history.tool(AgentToolEvent(0, "WORKSPACE_LIST", "."))
        history.tool(AgentToolEvent(0, "WORKSPACE_LIST", ".", stage = AgentToolStage.SUCCESS, resultCount = 2))
        history.reasoning("Enough evidence")
        history.usage(AgentModelUsage(100, 30, null, 20, 42))
        val turn = AgentExchange("Inspect", "Done", history.snapshot())
        val directory = tmp.newFolder()
        val saved = AgentSessionStore(directory).save(AgentSession(turns = listOf(turn)))
        val restored = AgentSessionStore(directory).open(saved.id)
        assertEquals(turn, restored.turns.single())
        assertEquals(4, turn.activity.size)
        assertEquals(AgentToolStage.SUCCESS, turn.activity[1].tool?.stage)
        assertEquals(listOf("Inspect", "Done"), restored.historyWindow().flatMap { listOf(it.question, it.answer) })
    }

    @Test fun legacyTwoFieldExchangeStillLoadsWithEmptyActivity() {
        val directory = tmp.newFolder()
        val store = AgentSessionStore(directory)
        val saved = store.save(AgentSession(turns = listOf(AgentExchange("Earlier", "Answer"))))
        val file = directory.resolve("${saved.id}.gz")
        val json = java.util.zip.GZIPInputStream(file.inputStream()).bufferedReader().use { org.json.JSONObject(it.readText()) }
        assertEquals(2, json.getJSONArray("h").getJSONArray(0).length())
        assertEquals(emptyList<AgentActivityRecord>(), AgentSessionStore(directory).open(saved.id).turns.single().activity)
    }

    @Test fun taskModeIsSavedPerSessionAndDefaultsToGeneral() {
        val store = AgentSessionStore(tmp.newFolder())
        val legacy = store.save(AgentSession())
        val scoped = store.save(AgentSession(taskMode = AgentTaskMode.ARCHIVES))
        assertEquals(AgentTaskMode.GENERAL, store.open(legacy.id).taskMode)
        assertEquals(AgentTaskMode.ARCHIVES, store.open(scoped.id).taskMode)
        assertFalse(store.open(scoped.id).canCheckEngineLocally("What engine does this game use?", false))
    }

    @Test fun engineQuestionRoutesLocallyOnlyWithUnambiguousNewSessionInputs() {
        val question = "What engine does this game use?"
        val fresh = AgentSession()
        val vectors = listOf(
            Triple(fresh, question, true),
            Triple(fresh, "这个游戏是什么引擎？", true),
            Triple(fresh, "這個遊戲用的是什麼引擎？", true),
            Triple(fresh, "このゲームのエンジンは何ですか。", true),
            Triple(fresh, "$question Also repack the archive.", false),
            Triple(fresh, "Identify the game engine in subdirectory A.", false),
            Triple(fresh.copy(context = "Always check the sibling directory."), question, false),
            Triple(fresh.copy(turns = listOf(AgentExchange("Inspect directory A", "Ready"))), question, false),
        )
        for ((session, prompt, expected) in vectors) {
            assertEquals(prompt, expected, session.canCheckEngineLocally(prompt, referenceSelected = false))
        }
        assertFalse(fresh.canCheckEngineLocally(question, referenceSelected = true))
    }

    @Test fun customNameSurvivesSavingAndBlankRestoresTheOriginalTitle() {
        val directory = tmp.newFolder()
        val store = AgentSessionStore(directory)
        val original = store.save(AgentSession(workspace = "/example/workspace",
            turns = listOf(AgentExchange("Find the engine\nfor this folder", "Ren\u0027Py"))))
        assertEquals("Find the engine", AgentSessionStore(directory).list().single().title)

        val named = store.save(original.withName("  翻译\n项目  "))
        assertEquals("翻译 项目", named.title)
        assertEquals(original.id, named.id)
        assertEquals(original.turns, named.turns)
        assertEquals(original.workspace, named.workspace)
        assertEquals(named, AgentSessionStore(directory).list().single())

        val automatic = store.save(named.withName("  \n "))
        assertNull(automatic.customName)
        assertEquals(original.title, AgentSessionStore(directory).list().single().title)
    }

    @Test fun sessionCanBeNamedBeforeTheFirstMessage() {
        val store = AgentSessionStore(tmp.newFolder())
        val name = "A".repeat(AGENT_SESSION_NAME_LIMIT - 1)
        val named = store.save(AgentSession().withName(name + "😀"))
        assertEquals(name, named.title)
        val running = store.beginTurn(named, "First question")
        try {
            assertEquals(name, running.title)
        } finally {
            store.finish(running.id)
        }
    }

    @Test fun catalogKeepsHealthySessionsVisibleAndRefreshesAfterRenameOrDelete() {
        val directory = tmp.newFolder()
        val store = AgentSessionStore(directory)
        val original = store.save(AgentSession().withName("First title"))
        directory.resolve("${"a".repeat(32)}.gz").writeText("damaged snapshot")
        assertEquals(AgentSessionCatalog(listOf(original.summary), 1), store.catalog())

        val otherStore = AgentSessionStore(directory)
        val renamed = otherStore.save(original.withName("Latest title"))
        assertEquals(listOf(renamed.summary), store.catalog().sessions)
        assertEquals(renamed, store.open(renamed.id))
        otherStore.delete(renamed) {}
        assertEquals(AgentSessionCatalog(emptyList(), 1), store.catalog())
        assertThrows(IOException::class.java) { store.open(renamed.id) }
    }

    @Test fun catalogIdentifiesWorkbenchWithoutOpeningItsDraft() {
        val dir = tmp.newFolder()
        val store = AgentSessionStore(dir)
        val file = tmp.newFile().canonicalFile.apply { writeText("line") }
        val draft = TranslationDraft.open(file, "UTF-8", "UTF-8")
        val workbench = store.save(AgentSession(translation = true), translation = draft.snapshot())
        val chat = store.save(AgentSession())
        dir.resolve("${workbench.id}.translation.gz").writeText("unreadable draft")
        val entries = store.catalog().sessions.associateBy { it.id }
        assertTrue(entries.getValue(workbench.id).translation)
        assertFalse(entries.getValue(chat.id).translation)
        assertThrows(IOException::class.java) { store.openTranslation(workbench) }
    }

    @Test fun contextWindowOnlyAdvancesWhenAChunkIsCompacted() {
        val turns = List(13) { AgentExchange("question $it", "answer $it") }
        fun window(count: Int) = AgentSession(turns = turns.take(count) + AgentExchange("pending")).historyWindow()
        assertEquals(turns.take(8), window(8))
        assertEquals(turns.subList(4, 9), window(9))
        assertEquals(turns.subList(4, 12), window(12))
        assertEquals(turns.subList(8, 13), window(13))
    }

    @Test fun changingModelAddressDoesNotCarryConversationContextOrPermissionsAcross() {
        val saved = AgentSession(
            workspace = "/example/workspace", permission = AgentPermission.FULL_LOCAL, context = "private context",
            baseUrl = "https://model.example/one", model = "first",
            turns = listOf(AgentExchange("question", "answer")),
        )
        val next = saved.withModelSettings("https://model.example/two", "second")
        assertTrue(saved.changesModelEndpoint("https://model.example/two"))
        assertNotEquals(saved.id, next.id)
        assertNull(next.workspace)
        assertEquals(AgentPermission.READ_ONLY, next.permission)
        assertEquals("", next.context)
        assertTrue(next.turns.isEmpty())
        val same = saved.withModelSettings("https://model.example/one/", "second")
        assertFalse(saved.changesModelEndpoint("https://model.example/one/"))
        assertEquals(saved.context, same.context)
        assertEquals(saved.workspace, same.workspace)
    }

    @Test fun changingOutputBudgetKeepsExistingSessionAndPersistsTheOverride() {
        val directory = tmp.newFolder()
        val store = AgentSessionStore(directory)
        val saved = store.save(AgentSession(workspace = "/example/workspace", context = "Preferences",
            turns = listOf(AgentExchange("Question", "Answer")), permission = AgentPermission.ARCHIVES,
            baseUrl = "https://model.example/v1", model = "test"))
        assertEquals(4096, store.open(saved.id).maxOutputTokens)
        val changed = saved.withModelSettings(saved.baseUrl, saved.model, 8192)
        assertEquals(saved.copy(maxOutputTokens = 8192), changed)
        val updated = store.save(changed)
        assertEquals(updated, AgentSessionStore(directory).open(saved.id))
    }

    @Test fun oldSessionViewCannotDeleteNewerRevision() {
        val store = AgentSessionStore(tmp.newFolder())
        val original = store.save(AgentSession())
        val newer = store.save(original.copy(context = "Later edit"))
        assertThrows(IOException::class.java) { store.delete(original) { error("No log deletion for a stale revision") } }
        assertEquals(listOf(newer), store.list())
    }

    @Test fun beginningTurnPersistsAndReservesTheSessionTogether() {
        val store = AgentSessionStore(tmp.newFolder())
        val original = store.save(AgentSession())
        val active = store.beginTurn(original, "first")
        try {
            assertEquals(listOf(AgentExchange("first")), store.list().single().turns)
            assertThrows(IOException::class.java) { store.beginTurn(active, "second") }
            assertThrows(IOException::class.java) { store.save(active.copy(context = "concurrent edit")) }
        } finally {
            store.finish(active.id)
        }
        assertThrows(IOException::class.java) { store.beginTurn(original, "stale") }
        val retry = store.beginTurn(active, "second")
        try {
            assertEquals(listOf("first", "second"), retry.turns.map { it.question })
        } finally {
            store.finish(retry.id)
        }
    }

    @Test fun deletesCompressedSessionAndOnlyItsDiagnosticFiles() {
        val directory = tmp.newFolder()
        val store = AgentSessionStore(directory)
        val logDir = tmp.newFolder()
        val logs = DiagnosticStore(logDir)
        try {
            val session = store.save(AgentSession(permission = AgentPermission.EDIT_FILES,
                context = "Project instructions", turns = listOf(AgentExchange("List archives", "example.zip"))))
            assertEquals(listOf(session), AgentSessionStore(directory).list())
            assertEquals(listOf("${session.id}.gz"), directory.list()?.toList())

            logs.append("agent-log", session.feature, "STEP_END")
            logs.append("mcp-log", "mcp_read_text", "STEP_END")
            val running = store.beginTurn(session, "pending")
            assertThrows(IOException::class.java) { store.delete(running, logs::deleteAgentSession) }
            store.finish(running.id)
            store.delete(running, logs::deleteAgentSession)
            logs.append("late-agent-log", session.feature, "CHAIN_END")
            logs.flush()

            assertTrue(store.list().isEmpty())
            assertTrue(directory.list().orEmpty().isEmpty())
            assertNull(logs.readEntry("agent-log"))
            assertNull(logs.readEntry("late-agent-log"))
            assertNotNull(logs.readEntry("mcp-log"))
            assertEquals(listOf("mcp-log.log"), logDir.list()?.toList())
            assertThrows(IOException::class.java) { store.save(session) }
        } finally {
            logs.close()
        }
    }
}
