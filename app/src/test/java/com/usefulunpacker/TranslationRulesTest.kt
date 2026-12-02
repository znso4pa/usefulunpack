package com.usefulunpacker

import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class TranslationRulesTest {
    @get:Rule val tmp=TemporaryFolder()
    private val rule=TranslationRules(true,listOf(TranslationTerm("radio","无线电")),listOf(TranslationCharacter("Hina","younger sister; shy")))
    private fun draft(text:String="Hina holds the radio.")=TranslationDraft.open(tmp.newFile().canonicalFile.apply {writeText(text)},"UTF-8","UTF-8")
    private inline fun rejects(reason:String,block:()->Unit) {try {block();fail(reason)} catch(e:TranslationProblem) {assertEquals(reason,e.reason)}}
    @Test fun exactBoundaryMatrixAndNoImplicitCaseFolding() {
        val yes=listOf("Ann","Ann.","(Ann)","Ann さん"," Ann ","Ann-chan")
        val no=listOf("Anne","JoAnn","ANN","ann","Ann2","Ann_")
        yes.forEach {assertTrue(it,rule.matches(it,"Ann"))};no.forEach {assertFalse(it,rule.matches(it,"Ann"))}
        listOf("日向","日向さん","小日向").forEach {assertTrue(rule.matches(it,"日向"))}
    }
    @Test fun attachesOnlyRelevantDataAndOnlyWhenEnabled() {
        assertNull(rule.copy(enabled=false).reference(listOf("Hina radio")))
        assertNull(rule.reference(listOf("Unrelated")))
        val selected=rule.reference(listOf("radio"))!!
        assertEquals(1,selected.getJSONArray("terms").length());assertEquals(0,selected.getJSONArray("characters").length())
        assertEquals(rule,TranslationRules.read(rule.json()))
        val long=TranslationRules(true,listOf(TranslationTerm("radio","无线电"),TranslationTerm("radio room","无线电室")))
        assertEquals(2,long.reference(listOf("radio room and radio"))!!.getJSONArray("terms").length())
        assertEquals("radio room",long.reference(listOf("radio room"))!!.getJSONArray("terms").getJSONArray(0).getString(0))
    }
    @Test fun referenceIsBoundedWithWholeEntriesAndOmissionCount() {
        val rules=TranslationRules(true,(0..60).map {TranslationTerm("word$it","译".repeat(100))})
        val data=rules.reference(listOf((0..60).joinToString(" ") {"word$it"}))!!
        assertTrue(data.toString().toByteArray().size<=TranslationRules.MAX_REFERENCE_BYTES)
        assertEquals(61,data.getJSONArray("terms").length()+data.getInt("omitted"))
        assertTrue(data.getInt("omitted")>0)
        for(i in 0 until data.getJSONArray("terms").length()) assertEquals(100,data.getJSONArray("terms").getJSONArray(i).getString(1).length)
    }
    @Test fun rejectsInvalidUserRulesInsteadOfSilentlyDroppingThem() {
        listOf(""," ","a\nb","\u0000","\uD800").forEach {bad -> rejects("INVALID_PROJECT_RULES") {TranslationRules(true,listOf(TranslationTerm(bad,"ok")))}}
        rejects("INVALID_PROJECT_RULES") {rule.copy(terms=rule.terms+rule.terms)}
        rejects("INVALID_PROJECT_RULES") {rule.copy(characters=List(33) {TranslationCharacter("p$it","note")})}
        rejects("INVALID_PROJECT_RULES") {TranslationRules.read(rule.json().put("enabled","true"))}
    }
    @Test fun proposalCannotApplyAfterRulesChangeAndLegacySnapshotsStillLoad() {
        val d=draft();val before=translationBatchSignature(AgentSession(),d)
        val turn=d.begin(0,1);assertFalse(turn.invoke(TranslationTurn.READ,JSONObject()).has("projectReference"))
        d.setRules(rule);assertNotEquals(before,translationBatchSignature(AgentSession(),d))
        rejects("STALE_DRAFT") {d.propose(turn,listOf("译文"))}
        assertTrue(d.begin(0,1).invoke(TranslationTurn.READ,JSONObject()).has("projectReference"))
        assertEquals(rule,TranslationDraft(TranslationSnapshot.read(d.snapshot().json())).rules)
        val old=d.snapshot().json().apply {remove("k")}
        assertEquals(TranslationRules(),TranslationSnapshot.read(old).rules)
    }
    @Test fun termHintsNeverRewriteAndAllowDeliberateHumanConfirmation() {
        val d=draft("radio");d.setRules(rule);d.edit(0,"电台")
        assertEquals(listOf(TranslationFindingCode.PROJECT_TERM),d.reviewRow(0))
        d.confirm(0,true);assertEquals(TranslationRowState.CONFIRMED,d.state(0));assertEquals("电台",d.value(0))
        assertEquals("radio",d.source.readText())
    }
    @Test fun projectRulesArePrivateScopedAndRejectLostUpdates() {
        val store=TranslationProjectStore(tmp.newFolder().canonicalFile)
        val a=tmp.newFolder().canonicalFile;val b=tmp.newFolder().canonicalFile
        assertEquals(0L,store.load(a).revision);assertEquals(1L,store.save(a,0,rule).revision)
        assertEquals(rule,store.load(a).rules);assertEquals(TranslationRules(),store.load(b).rules)
        rejects("PROJECT_RULES_CHANGED") {store.save(a,0,TranslationRules())}
        assertEquals(rule,store.load(a).rules)
    }
}
