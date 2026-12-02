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
        val hits=m.hits(d,0,1);assertEquals(2,hits.size);assertEquals("hello",d.value(0))
        d.applyMemory(hits.last());assertEquals("您好",d.value(0));assertEquals(TranslationRowState.DRAFT,d.state(0))
        d.undo();assertEquals("hello",d.value(0));assertEquals("hello",d.source.readText())
    }
    @Test fun stalePreviewCannotOverwriteNewTypingAndTechnicalChecksStillApply() {
        val d=draft("hello");val hit=TranslationMemory(listOf(TranslationMemoryEntry("hello","你好"))).hits(d,0,1).single()
        d.edit(0,"手改");rejects("STALE_DRAFT") {d.applyMemory(hit)};assertEquals("手改",d.value(0))
        val p=draft("hello {name}");val invalid=TranslationMemoryHit(0,p.rowVersion(0),TranslationMemoryEntry("hello {name}","你好"))
        rejects("PLACEHOLDER_MISMATCH") {p.applyMemory(invalid)};assertEquals(0,p.changedCount())
    }
    @Test fun unchangedAndPreviouslyConfirmedRowsBecomeReviewableAfterApply() {
        val d=draft("hello");d.confirm(0,true)
        val hit=TranslationMemory(listOf(TranslationMemoryEntry("hello","hello"))).hits(d,0,1).single()
        d.applyMemory(hit);assertEquals(TranslationRowState.DRAFT,d.state(0));d.undo();assertEquals(TranslationRowState.CONFIRMED,d.state(0))
        val u=draft("hello");u.applyMemory(hit.copy(version=u.rowVersion(0)));assertEquals(TranslationRowState.DRAFT,u.state(0))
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
