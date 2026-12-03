package com.usefulunpacker

import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class TranslationMemoryTest {
    @get:Rule val tmp=TemporaryFolder()
    private fun draft(text:String="hello\nnext")=TranslationDraft.open(tmp.newFile().canonicalFile.apply {writeText(text)},"UTF-8","UTF-8")
    private inline fun rejects(reason:String,block:()->Unit) {try {block();fail(reason)} catch(e:TranslationProblem) {assertEquals(reason,e.reason)}}
    @Test fun collectsOnlyExplicitHumanConfirmationsAndDeduplicates() {
        val d=draft();d.edit(0,"你好");d.edit(1,"接着")
        assertTrue(TranslationMemory().collect(d).entries.isEmpty())
        d.confirm(0,true)
        val m=TranslationMemory().collect(d);assertEquals(listOf(TranslationMemoryEntry("hello","你好")),m.entries)
        assertEquals(m,m.collect(d));assertEquals(m,TranslationMemory.read(m.json()))
        d.edit(0,"您好");assertEquals(m,m.collect(d))
        d.confirm(0,true);assertEquals(2,m.collect(d).entries.size)
    }
    @Test fun exactMatchMatrixDoesNotNormalizePunctuationCaseOrSpacing() {
        val m=TranslationMemory(listOf(TranslationMemoryEntry("Hello","你好")))
        assertEquals(1,m.lookup("Hello").size)
        listOf("hello","HELLO","Hello "," Hello","Hello!","Hello world","Ｈｅｌｌｏ").forEach {assertTrue(it,m.lookup(it).isEmpty())}
    }
    @Test fun variantsRemainSeparateAndNeverAutoSelectOrOverwriteRows() {
        val d=draft("hello");val m=TranslationMemory(listOf(TranslationMemoryEntry("hello","你好"),TranslationMemoryEntry("hello","您好")))
        val hits=m.matchSelection(d,0,1).all;assertEquals(2,hits.size);assertEquals("hello",d.value(0))
        d.applyMemory(hits.last());assertEquals("您好",d.value(0));assertEquals(TranslationRowState.DRAFT,d.state(0))
        d.undo();assertEquals("hello",d.value(0));assertEquals("hello",d.source.readText())
    }
    @Test fun stalePreviewCannotOverwriteNewTypingAndTechnicalChecksStillApply() {
        val d=draft("hello");val hit=TranslationMemory(listOf(TranslationMemoryEntry("hello","你好"))).matchSelection(d,0,1).all.single()
        d.edit(0,"手改");rejects("STALE_DRAFT") {d.applyMemory(hit)};assertEquals("手改",d.value(0))
        val p=draft("hello {name}");val invalid=TranslationMemoryHit(0,p.rowVersion(0),TranslationMemoryEntry("hello {name}","你好"))
        rejects("PLACEHOLDER_MISMATCH") {p.applyMemory(invalid)};assertEquals(0,p.changedCount())
    }
    @Test fun unchangedAndPreviouslyConfirmedRowsBecomeReviewableAfterApply() {
        val d=draft("hello");d.confirm(0,true)
        val hit=TranslationMemory(listOf(TranslationMemoryEntry("hello","hello"))).matchSelection(d,0,1).all.single()
        d.applyMemory(hit);assertEquals(TranslationRowState.DRAFT,d.state(0));d.undo();assertEquals(TranslationRowState.CONFIRMED,d.state(0))
        val u=draft("hello");u.applyMemory(hit.copy(version=u.rowVersion(0)));assertEquals(TranslationRowState.DRAFT,u.state(0))
    }
    @Test fun undoSingleMemoryApplicationRestoresTheImmediatelyPrecedingTypedText() {
        val draft = draft("hello")
        draft.edit(0, "typed")
        val memory = TranslationMemory(listOf(TranslationMemoryEntry("hello", "saved")))
        draft.applyMemory(memory.matchSelection(draft, 0, 1).all.single())
        draft.undo()
        assertEquals("typed", draft.value(0))
        assertEquals(TranslationRowState.DRAFT, draft.state(0))
        draft.undo()
        assertEquals("hello", draft.value(0))
    }
    @Test fun batchPreviewSkipsVariantsMissingAndAllPreviouslyProcessedStates() {
        val draft = draft("outside\nsame\nambiguous\nmanual\nai\nconfirmed\nmissing\nsame\noutside")
        draft.edit(3, "typed")
        draft.propose(draft.begin(4, 1), listOf("ai"))
        draft.confirm(5, true)
        val memory = TranslationMemory(listOf("outside", "same", "manual", "ai", "confirmed", "ambiguous")
            .map { TranslationMemoryEntry(it, "translation") } + TranslationMemoryEntry("ambiguous", "another"))
        val preview = memory.matchSelection(draft, 1, 7)
        assertEquals(listOf(1, 2, 2, 3, 4, 5, 7), preview.all.map { it.row })
        assertEquals(listOf(1, 7), preview.uniqueUnprocessed.map { it.row })
        assertTrue(memory.matchSelection(draft, 2, 5).uniqueUnprocessed.isEmpty())
        val before = draft.snapshot()
        draft.applyMemory(preview.uniqueUnprocessed, onlyUnprocessed = true)
        assertEquals(before.edits + mapOf(1 to "translation", 7 to "translation"), draft.snapshot().edits)
        assertEquals(TranslationRowState.DRAFT, draft.state(1))
        assertEquals(TranslationRowState.DRAFT, draft.state(7))
        assertTrue(memory.matchSelection(draft, 1, 7).uniqueUnprocessed.isEmpty())
        val reopened = TranslationDraft(TranslationSnapshot.read(draft.snapshot().json()))
        reopened.undo()
        assertEquals(before.edits, reopened.snapshot().edits)
        assertEquals(before.rowStates, reopened.snapshot().rowStates)
        assertEquals(before.undo, reopened.snapshot().undo)
    }

    @Test fun batchRejectsStaleLastRowEvenAfterEditIsUndone() {
        val draft = draft("same\nsame")
        val memory = TranslationMemory(listOf(TranslationMemoryEntry("same", "译")))
        val hits = memory.matchSelection(draft, 0, 2).uniqueUnprocessed
        draft.edit(1, "temporary")
        draft.undo()
        val before = draft.snapshot()
        rejects("STALE_DRAFT") { draft.applyMemory(hits, onlyUnprocessed = true) }
        assertEquals(before.revision, draft.revision)
        assertEquals(before.undo, draft.snapshot().undo)
        assertEquals(2, draft.progress().unprocessed)
    }

    @Test fun anyInvalidRowRejectsTheWholePreviewAndKeepsTheOriginalBytes() {
        val file = tmp.newFile().canonicalFile.apply { writeText("a\r\nb {name}\r\n") }
        val draft = TranslationDraft.open(file, "UTF-8", "US-ASCII")
        for ((bad, reason) in listOf("missing" to "PLACEHOLDER_MISMATCH", "译 {name}" to "UNMAPPABLE_TEXT")) {
            val memory = TranslationMemory(listOf(TranslationMemoryEntry("a", "valid"), TranslationMemoryEntry("b {name}", bad)))
            val hits = memory.matchSelection(draft, 0, 2).uniqueUnprocessed
            rejects("${reason}_LINE_2") { draft.applyMemory(hits, onlyUnprocessed = true) }
            assertEquals(0L, draft.revision)
            assertFalse(draft.canUndo())
            assertEquals("a\r\nb {name}\r\n", file.readText())
        }
    }

    @Test fun selectionAcceptsEightRowsAndRejectsEmptyOverflowAndDuplicateInputs() {
        val draft = draft(List(8) { "same" }.joinToString("\n"))
        val memory = TranslationMemory(listOf(TranslationMemoryEntry("same", "same")))
        for ((start, count) in listOf(0 to 0, -1 to 1, 0 to 9, 1 to 8, Int.MAX_VALUE to 2)) {
            rejects("INVALID_RANGE") { memory.matchSelection(draft, start, count) }
        }
        val hits = memory.matchSelection(draft, 0, 8).uniqueUnprocessed
        rejects("INVALID_RANGE") { draft.applyMemory(emptyList(), onlyUnprocessed = true) }
        rejects("INVALID_RANGE") { draft.applyMemory(listOf(hits.first(), hits.first()), onlyUnprocessed = true) }
        draft.applyMemory(hits, onlyUnprocessed = true)
        assertEquals(0, draft.changedCount())
        assertEquals(8, draft.progress().draft)
        draft.undo()
        assertEquals(8, draft.progress().unprocessed)
    }

    @Test fun projectPersistenceScopesAndClearRevisionPreventLostUpdates() {
        val store=TranslationProjectStore(tmp.newFolder().canonicalFile);val a=tmp.newFolder().canonicalFile;val b=tmp.newFolder().canonicalFile
        val m=TranslationMemory(listOf(TranslationMemoryEntry("a","甲")))
        val first=store.saveMemory(a,0,m);assertEquals(m,store.memory(a).memory);assertTrue(store.memory(b).memory.entries.isEmpty())
        rejects("TRANSLATION_MEMORY_CHANGED") {store.saveMemory(a,0,m)}
        val cleared=store.clearMemory(a,first.revision);assertTrue(cleared.memory.entries.isEmpty());assertTrue(cleared.revision>first.revision)
        rejects("TRANSLATION_MEMORY_CHANGED") {store.saveMemory(a,first.revision,m)}
    }
    @Test fun rejectsOversizeAndPoisonedPairsInsteadOfSilentlyTruncating() {
        listOf("", " ","a\nb","a\rb","\u0000","\uD800").forEach {s->rejects("INVALID_TRANSLATION_MEMORY") {TranslationMemory(listOf(TranslationMemoryEntry(s,"x")))}}
        rejects("INVALID_TRANSLATION_MEMORY") {TranslationMemory(List(4001) {TranslationMemoryEntry("s$it","t")})}
        rejects("MEMORY_VARIANTS_LIMIT") {TranslationMemory(List(9) {TranslationMemoryEntry("same","t$it")})}
        rejects("INVALID_TRANSLATION_MEMORY") {TranslationMemory(listOf(TranslationMemoryEntry("s","t"),TranslationMemoryEntry("s","t")))}
    }
}
