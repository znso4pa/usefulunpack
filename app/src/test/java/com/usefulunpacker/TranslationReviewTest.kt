package com.usefulunpacker

import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.util.concurrent.CancellationException

class TranslationReviewTest {
    @get:Rule val temp = TemporaryFolder()
    private fun draft(text: String = "Hello {name}\nKeep\n\n") = TranslationDraft.open(
        temp.newFolder().canonicalFile.resolve("source.txt").apply { writeText(text) }, "UTF-8", "UTF-8")
    private fun propose(draft: TranslationDraft, vararg values: String) {
        val turn = draft.begin(0, values.size); turn.invoke(TranslationTurn.READ, JSONObject())
        turn.invoke(TranslationTurn.PROPOSE, JSONObject().put("revision", turn.token).put("translations", JSONArray(values.toList())))
    }
    @Test fun identicalAiOutputAndBlankRowsAreProcessedWithoutInventingFileChanges() {
        val draft = draft()
        propose(draft, "Hello {name}", "Keep", "")
        assertEquals(0, draft.changedCount())
        assertEquals(TranslationProgress(0, 3, 0, 0), draft.progress())
        assertEquals(TranslationRowState.AI_DRAFT, draft.state(2))
        draft.undo(); assertEquals(TranslationProgress(3, 0, 0, 0), draft.progress())
        assertFalse(draft.canUndo())
    }
    @Test fun confirmingUnchangedTextIsExplicitUndoableAndDoesNotWriteAnyFile() {
        val draft = draft(); val bytes = draft.source.readBytes()
        draft.confirm(0, true)
        assertEquals(TranslationRowState.CONFIRMED, draft.state(0)); assertEquals(0, draft.changedCount())
        assertEquals(TranslationProgress(2, 0, 0, 1), draft.progress())
        draft.undo(); assertEquals(TranslationRowState.UNPROCESSED, draft.state(0))
        assertArrayEquals(bytes, draft.source.readBytes())
    }
    @Test fun editingInvalidatesConfirmationAndUndoRestoresTheExactReviewedValueAndState() {
        val draft = draft(); propose(draft, "你好 {name}")
        draft.confirm(0, true); draft.edit(0, "您好 {name}"); draft.edit(0, "您好呀 {name}")
        assertEquals(TranslationRowState.DRAFT, draft.state(0))
        draft.undo(); assertEquals("你好 {name}", draft.value(0)); assertEquals(TranslationRowState.CONFIRMED, draft.state(0))
        draft.undo(); assertEquals(TranslationRowState.AI_DRAFT, draft.state(0))
        draft.undo(); assertEquals(TranslationRowState.UNPROCESSED, draft.state(0))
    }
    @Test fun noOpTypingDoesNotInvalidateConfirmationButAnotherAiProposalRequiresReviewAgain() {
        val draft = draft(); draft.confirm(0, true); val revision = draft.revision
        draft.edit(0, "Hello {name}"); assertEquals(revision, draft.revision)
        propose(draft, "Hello {name}"); assertEquals(TranslationRowState.AI_DRAFT, draft.state(0))
        draft.undo(); assertEquals(TranslationRowState.CONFIRMED, draft.state(0))
    }
    @Test fun stateOnlyConfirmationOrRestoreInvalidatesPendingSelectedBatch() {
        for (confirm in listOf(true, false)) {
            val draft = draft(); propose(draft, "Hello {name}")
            val turn = draft.begin(0, 1); turn.invoke(TranslationTurn.READ, JSONObject())
            if (confirm) draft.confirm(0, true) else draft.reset(0)
            assertEquals("STALE_DRAFT", assertThrows(TranslationProblem::class.java) {
                turn.invoke(TranslationTurn.PROPOSE, JSONObject().put("revision", turn.token).put("translations", JSONArray(listOf("你好 {name}"))))
            }.reason)
        }
    }
    @Test fun rowRestoreAndResetClearProcessingEvenWhenNoBytesChanged() {
        val draft = draft(); propose(draft, "Hello {name}", "Keep", "")
        draft.reset(0); assertEquals(TranslationRowState.UNPROCESSED, draft.state(0))
        draft.undo(); assertEquals(TranslationRowState.AI_DRAFT, draft.state(0))
        draft.reset(); assertEquals(TranslationProgress(3, 0, 0, 0), draft.progress()); assertFalse(draft.canUndo())
    }
    @Test fun metadataSurvivesCompressedSessionStorageAndOlderAutosavesCannotUndoIt() {
        val directory = temp.newFolder(); val store = AgentSessionStore(directory); val draft = draft()
        val session = store.save(AgentSession(translation = true), translation = draft.snapshot()); val old = draft.snapshot()
        propose(draft, "Hello {name}"); draft.confirm(0, true); draft.setProfile("named")
        store.saveTranslation(session.id, draft.snapshot()); store.saveTranslation(session.id, old)
        val restored = checkNotNull(store.openTranslation(store.open(session.id)))
        assertEquals("named", restored.profile); assertEquals(TranslationRowState.CONFIRMED, restored.state(0))
        restored.undo(); assertEquals(TranslationRowState.AI_DRAFT, restored.state(0))
        restored.undo(); assertEquals(TranslationRowState.UNPROCESSED, restored.state(0))
        store.delete(session) {}; assertTrue(directory.list()!!.isEmpty())
    }
    @Test fun legacySidecarsMigrateEditsConservativelyAndStillUndo() {
        val draft = draft(); draft.edit(0, "你好 {name}")
        val old = draft.snapshot().json().apply {
            remove("q"); remove("f")
            getJSONArray("u").getJSONObject(0).apply { remove("c"); remove("d") }
        }
        val restored = TranslationDraft(TranslationSnapshot.read(old))
        assertEquals("encoding", restored.profile); assertEquals(TranslationRowState.DRAFT, restored.state(0))
        assertEquals(TranslationRowState.UNPROCESSED, restored.state(1))
        restored.undo(); assertEquals(TranslationRowState.UNPROCESSED, restored.state(0))
    }
    @Test fun localChecksNeverGuessGrammarAndUnsupportedSyntaxIsNotAnEncodingError() {
        val draft = draft("Count: %s\nBroken {field\n")
        draft.edit(0, "数量：%d")
        assertTrue(draft.inspect().findings.isEmpty())
        draft.setProfile("printf")
        assertEquals(listOf(TranslationFinding(0, TranslationFindingCode.ARGUMENTS_CHANGED)), draft.inspect().findings)
        assertEquals(0, draft.inspect().errors)
        draft.setProfile("named")
        assertEquals(listOf(TranslationFinding(1, TranslationFindingCode.UNSUPPORTED_GRAMMAR)), draft.inspect().findings)
        assertEquals(1, draft.inspect().skipped)
    }
    @Test fun fieldsAndPrintfUseTheSameRulesAsFileChecksIncludingSafeReordering() {
        for ((profile, source, target) in listOf(
            Triple("named", "Hello {user:>{width}}", "你好 {user}"),
            Triple("printf", "%s: %d", "%2\$d：%1\$s"),
            Triple("printf", "%*s", "%s"),
            Triple("named", "{broken", "literal"))) {
            val draft = draft(source); draft.edit(0, target); draft.setProfile(profile)
            val targetFile = draft.source.parentFile!!.resolve("target.txt").apply { writeText(target) }
            val report = LocalizationChecker.check(draft.source, targetFile, profile = profile)
            val review = draft.inspect()
            assertEquals(profile, report.skippedLines, review.skipped)
            assertEquals(profile, report.totalIssues, review.findings.count { it.code == TranslationFindingCode.ARGUMENTS_CHANGED || it.code == TranslationFindingCode.TARGET_UNMAPPABLE })
        }
    }
    @Test fun invalidRowsAreLocatedAndCannotBeConfirmedButCanBeFixedWithoutAnyModel() {
        val draft = draft(); draft.edit(0, "lost marker")
        assertEquals(TranslationFinding(0, TranslationFindingCode.PROTECTED_TEXT_CHANGED), draft.inspect().findings.single())
        assertEquals("ROW_REVIEW_REQUIRED", assertThrows(TranslationProblem::class.java) { draft.confirm(0, true) }.reason)
        draft.edit(0, "你好 {name}"); assertTrue(draft.reviewRow(0).isEmpty()); draft.confirm(0, true)
        assertEquals(TranslationRowState.CONFIRMED, draft.state(0))
        draft.edit(1, "bad\nline"); assertTrue(TranslationFindingCode.LINE_BREAK in draft.reviewRow(1))
        draft.edit(1, "bad\u0000line"); assertTrue(TranslationFindingCode.NOT_TEXT in draft.reviewRow(1))
        assertEquals("NOT_TEXT", assertThrows(TranslationProblem::class.java) { draft.export() }.reason)
    }
    @Test fun encodingChecksIncludeUntouchedRowsAndExactVendorMapping() {
        val source = temp.newFolder().canonicalFile.resolve("source.txt").apply { writeText("①\n📝") }
        val draft = TranslationDraft.open(source, "UTF-8", "CP932")
        assertEquals(listOf(TranslationFinding(1, TranslationFindingCode.TARGET_UNMAPPABLE)), draft.inspect().findings)
        assertEquals(1, draft.inspect().errors)
        assertThrows(TranslationProblem::class.java) { draft.confirm(1, true) }
        draft.edit(1, "本文"); assertTrue(draft.inspect().findings.isEmpty())
    }
    @Test fun changingRulesInvalidatesPendingProposalsAndSnapshotsKeepTheirOwnRules() {
        val draft = draft(); val snapshot = draft.snapshot()
        val turn = draft.begin(0, 1); turn.invoke(TranslationTurn.READ, JSONObject()); draft.setProfile("printf")
        assertEquals("encoding", TranslationDraft(snapshot).inspect().profile)
        assertEquals("STALE_DRAFT", assertThrows(TranslationProblem::class.java) {
            turn.invoke(TranslationTurn.PROPOSE, JSONObject().put("revision", turn.token).put("translations", JSONArray(listOf("Hello {name}"))))
        }.reason)
    }
    @Test fun reportsAreBoundedCancellableAndCarryOnlyStableCodesAndRowNumbers() {
        val draft = draft((1..1200).joinToString("\n") { "{broken" }); draft.setProfile("named")
        val report = draft.inspect()
        assertEquals(1200, report.total); assertEquals(1000, report.findings.size); assertTrue(report.limited)
        assertEquals(1200, report.skipped); assertEquals(0, report.errors)
        assertFalse(report.toString().contains("{broken"))
        var steps = 0
        assertThrows(CancellationException::class.java) { draft.inspect { if (++steps == 4) throw CancellationException() } }
    }
    @Test fun staleRowMenusCannotConfirmOrRestoreAResultThatChangedWhileTheMenuWasOpen() {
        for (restore in listOf(false, true)) {
            val draft = draft(); val version = draft.rowVersion(0)
            draft.edit(0, "新的 {name}")
            assertEquals("STALE_DRAFT", assertThrows(TranslationProblem::class.java) {
                if (restore) draft.reset(0, version) else draft.confirm(0, true, version)
            }.reason)
            assertEquals("新的 {name}", draft.value(0)); assertEquals(TranslationRowState.DRAFT, draft.state(0))
        }
        val draft = draft(); val version = draft.rowVersion(0); draft.edit(1, "another row")
        draft.confirm(0, true, version)
        assertEquals(TranslationRowState.CONFIRMED, draft.state(0))
    }
    @Test fun malformedMetadataIsRejectedInsteadOfLosingProgressSilently() {
        val draft = draft(); val snapshot = draft.snapshot().json()
        snapshot.put("q", JSONObject().put("999", "CONFIRMED"))
        assertThrows(TranslationProblem::class.java) { TranslationDraft(TranslationSnapshot.read(snapshot)) }
        snapshot.put("q", JSONObject()).put("f", "unknown")
        assertThrows(TranslationProblem::class.java) { TranslationDraft(TranslationSnapshot.read(snapshot)) }
        draft.confirm(0, true)
        val valid = draft.snapshot().json(); valid.getJSONArray("u").getJSONObject(0).put("c", JSONObject())
        assertThrows(TranslationProblem::class.java) { TranslationDraft(TranslationSnapshot.read(valid)) }
    }
}
