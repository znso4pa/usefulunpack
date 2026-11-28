package com.usefulunpacker

import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.IOException
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit

class TranslationBatchTest {
    @get:Rule val temp=TemporaryFolder()
    private val signature="a".repeat(64)
    private fun draft(lines: Int=6):TranslationDraft = TranslationDraft.open(temp.newFolder().canonicalFile.resolve("source.txt").apply {
        writeText((1..lines).joinToString("\r\n",postfix="\r\n") {"Hello {name} $it"})
    },"UTF-8","UTF-8")
    private fun plan(draft:TranslationDraft,size:Int=2,batches:Int=3,budget:Long=32_000)=TranslationBatchPlan(0,draft.document.size,size,batches,budget,"Translate the selected rows")
    private fun runner(draft:TranslationDraft,plan:TranslationBatchPlan=plan(draft),resume:Boolean=false,request:AgentRequest=AgentRequest(),
        acknowledge:Boolean=false,persist:(TranslationSnapshot)->Unit={}):TranslationBatchRunner = TranslationBatchRunner(draft,
        TranslationBatchCommand(plan,resume,acknowledge),signature,request,"run1",persist)
    private fun translate(run:TranslationBatchRunner,turn:TranslationTurn,unchanged:Boolean=false) {
        run.beforeRequest(100,200);run.usage(AgentModelUsage(50,20,10,40,1))
        val rows=turn.invoke(TranslationTurn.READ,JSONObject()).getJSONArray("rows")
        run.beforeRequest(200,200);run.usage(AgentModelUsage(80,30,20,60,1))
        turn.invoke(TranslationTurn.PROPOSE,JSONObject().put("revision",turn.token).put("translations",JSONArray(
            (0 until rows.length()).map {rows.getJSONObject(it).getString("original").let {s->if(unchanged) s else s.replace("Hello","你好")} })))
    }
    @Test fun threeIndependentBatchesCommitOnceAndNeverWriteTheSource() {
        val draft=draft();val source=draft.source.readBytes();val seen=mutableListOf<List<Int>>()
        val run=runner(draft);val result=run.run {seen+=it.rows;translate(run,it)}
        assertEquals(listOf(listOf(0,1),listOf(2,3),listOf(4,5)),seen)
        assertEquals(TranslationBatchStatus.COMPLETE,result.status);assertEquals(6,result.rows)
        assertEquals(3,result.batches);assertEquals(6,result.requests);assertEquals(540,result.spent)
        assertEquals(390,result.input);assertEquals(150,result.output);assertEquals(0,result.estimated)
        assertArrayEquals(source,draft.source.readBytes())
    }
    @Test fun limitPauseAndResumeSkipAllPreviouslyCommittedRowsIncludingUnchangedOutput() {
        val draft=draft();val limited=plan(draft,batches=1)
        val first=runner(draft,limited);val a=first.run {translate(first,it,unchanged=true)}
        assertEquals(TranslationBatchReason.BATCH_LIMIT,a.reason);assertEquals(2,a.cursor);assertEquals(0,draft.changedCount())
        val seen=mutableListOf<Int>();val second=runner(draft,limited.copy(maxBatches=3),resume=true)
        val b=second.run {seen+=it.rows;translate(second,it)}
        assertEquals(listOf(2,3,4,5),seen);assertEquals(TranslationBatchStatus.COMPLETE,b.status)
        assertEquals(3,b.attempts);assertEquals(6,b.rows)
    }
    @Test fun manualAndConfirmedRowsSplitBatchesAndAreNeverOverwritten() {
        val draft=draft();draft.edit(1,"manual {name}");draft.confirm(3,true)
        val seen=mutableListOf<List<Int>>();val run=runner(draft,plan(draft,size=4))
        val result=run.run {seen+=it.rows;translate(run,it)}
        assertEquals(listOf(listOf(0),listOf(2),listOf(4,5)),seen)
        assertEquals("manual {name}",draft.value(1));assertEquals("Hello {name} 4",draft.value(3))
        assertEquals(4,result.rows);assertEquals(2,result.skipped);assertEquals(TranslationBatchStatus.COMPLETE,result.status)
    }
    @Test fun pauseCompletesOnlyTheCurrentBatchAndDoesNotCancelItsRequests() {
        val draft=draft();val request=AgentRequest();val run=runner(draft,request=request)
        val result=run.run {run.pause();translate(run,it)}
        assertEquals(TranslationBatchReason.USER,result.reason);assertEquals(2,result.rows);assertEquals(2,result.requests)
        assertFalse(request.cancellationRequested)
    }
    @Test fun budgetAdmissionRejectsBeforeAnyNetworkAttemptAndPreservesTheCheckpoint() {
        val draft=draft();val run=runner(draft,plan(draft,budget=1000))
        val result=run.run {run.beforeRequest(100,200);fail("Not admitted")}
        assertEquals(TranslationBatchReason.BUDGET,result.reason);assertEquals(0,result.requests)
        assertEquals(0,result.attempts);assertEquals(0,result.spent);assertEquals(0,draft.changedCount())
    }
    @Test fun reservationsAreDurableBeforeTheCallerIsAllowedToSend() {
        val draft=draft();var saved:TranslationSnapshot?=null
        val run=runner(draft,persist={saved=it})
        assertThrows(IOException::class.java) {run.run {
            run.beforeRequest(100,200)
            assertEquals(1324,checkNotNull(saved?.batch).reserved)
            throw IOException("Transport stopped")
        }}
    }
    @Test fun failedRequestsChargeTheirReservationAndDoNotAutomaticallyRetry() {
        val draft=draft();val run=runner(draft)
        assertThrows(IOException::class.java) {run.run {run.beforeRequest(100,200);throw IOException("Disconnected")}}
        val state=checkNotNull(draft.batch())
        assertEquals(TranslationBatchReason.ERROR,state.reason);assertEquals(1324,state.estimated)
        assertEquals(0,state.reserved);assertEquals(1,state.requests);assertEquals(0,state.cursor)
    }
    @Test fun partialUsageIsExplicitlyEstimatedAndCannotBeRepeatedByBlindContinue() {
        val draft=draft();val run=runner(draft)
        val result=run.run {
            run.beforeRequest(100,200);run.usage(AgentModelUsage(50,null,null,null,1))
            run.beforeRequest(200,200);fail("Missing usage must block a second request")
        }
        assertEquals(TranslationBatchReason.USAGE_UNKNOWN,result.reason);assertEquals(1324,result.spent)
        assertEquals(50,result.input);assertEquals(1274,result.estimated);assertEquals(1,result.requests)
        assertEquals("BATCH_USAGE_REQUIRED",assertThrows(TranslationProblem::class.java) {runner(draft,resume=true).run {fail("No request")}}.reason)
    }
    @Test fun stopAfterACommittedProposalRetainsThePaidDraftAndItsCursor() {
        val draft=draft();val request=AgentRequest();val run=runner(draft,request=request)
        val result=run.run {translate(run,it);request.cancel()}
        assertEquals(TranslationBatchStatus.CANCELLED,result.status);assertEquals(2,result.rows);assertEquals(2,result.cursor)
        val seen=mutableListOf<Int>();val next=runner(draft,resume=true)
        next.run {seen+=it.rows;translate(next,it)}
        assertEquals(listOf(2,3,4,5),seen)
    }
    @Test fun unknownInterruptedOutcomeRequiresAcknowledgementAndKeepsItsReservedCharge() {
        val draft=draft();val p=plan(draft)
        draft.setBatch(TranslationBatchCheckpoint(p,signature=signature,status=TranslationBatchStatus.RUNNING,attempts=1,requests=1,reserved=1324))
        assertEquals("BATCH_INTERRUPTED",assertThrows(TranslationProblem::class.java) {runner(draft,p,resume=true).run {fail("No network")}}.reason)
        val run=runner(draft,p,resume=true,acknowledge=true)
        val result=run.run {translate(run,it)}
        assertEquals(1324,result.estimated);assertEquals(3,result.attempts);assertEquals(4,result.rows)
    }
    @Test fun changingModelContextOrLimitsCannotSilentlyResetTheOriginalBudget() {
        val draft=draft();val p=plan(draft,batches=1)
        val run=runner(draft,p);run.run {translate(run,it)}
        assertEquals("BATCH_CONFIG_CHANGED",assertThrows(TranslationProblem::class.java) {
            TranslationBatchRunner(draft,TranslationBatchCommand(p,true),"b".repeat(64),AgentRequest(),"new",{}).run {fail("No network")}
        }.reason)
        assertThrows(TranslationProblem::class.java) {runner(draft,p.copy(budget=1000),resume=true).run {fail("No network")}}
        assertThrows(TranslationProblem::class.java) {runner(draft,p.copy(instructions="Other direction"),resume=true).run {fail("No network")}}
    }
    @Test fun staleProposalProtectsHandEditsAndStopsBeforeAnotherBatch() {
        val draft=draft();val run=runner(draft)
        assertEquals("STALE_DRAFT",assertThrows(TranslationProblem::class.java) {run.run {turn->
            draft.edit(0,"manual {name}");translate(run,turn)
        }}.reason)
        assertEquals("manual {name}",draft.value(0));assertEquals(0,checkNotNull(draft.batch()).cursor)
        assertEquals(TranslationBatchReason.ERROR,checkNotNull(draft.batch()).reason)
    }
    @Test fun localFindingsStopBeforeSendingAndLaterFindingsKeepTheDraftForReview() {
        val draft=draft(1);draft.setProfile("named")
        val broken=temp.newFolder().canonicalFile.resolve("text.txt").apply {writeText("{broken")}
        val unknown=TranslationDraft.open(broken,"UTF-8","UTF-8");unknown.setProfile("named")
        val noCall=runner(unknown);assertEquals(TranslationBatchReason.REVIEW,noCall.run {fail("No request")}.reason)
        val source=temp.newFolder().canonicalFile.resolve("format.txt").apply {writeText("%s")}
        val printf=TranslationDraft.open(source,"UTF-8","UTF-8");printf.setProfile("printf")
        val run=runner(printf);val result=run.run {turn->
            run.beforeRequest(100,200);run.usage(AgentModelUsage(10,10,null,null,1))
            turn.invoke(TranslationTurn.READ,JSONObject())
            turn.invoke(TranslationTurn.PROPOSE,JSONObject().put("revision",turn.token).put("translations",JSONArray(listOf("%d"))))
        }
        assertEquals(TranslationBatchReason.REVIEW,result.reason);assertEquals("%d",printf.value(0))
        assertEquals("ROW_REVIEW_REQUIRED",assertThrows(TranslationProblem::class.java) {runner(printf,resume=true).run {fail("No network")}}.reason)
    }
    @Test fun noProposalHasNoImplicitRetryAndOversizedRowsStopLocally() {
        val draft=draft();val run=runner(draft)
        assertEquals(TranslationBatchReason.NO_PROPOSAL,run.run {}.reason)
        val source=temp.newFolder().canonicalFile.resolve("long.txt").apply {writeText("x".repeat(13*1024))}
        val large=TranslationDraft.open(source,"UTF-8","UTF-8");val largeRun=runner(large)
        assertEquals("BATCH_TOO_LARGE",assertThrows(TranslationProblem::class.java) {largeRun.run {fail("No network")}}.reason)
        assertEquals(0,checkNotNull(large.batch()).requests)
    }
    @Test fun checkpointAndAccountingShareTheSameCompressedSidecarAndDeleteWithSession() {
        val dir=temp.newFolder();val store=AgentSessionStore(dir);val draft=draft()
        val session=store.save(AgentSession(translation=true),translation=draft.snapshot())
        val run=runner(draft,plan(draft,batches=1),persist={store.saveTranslation(session.id,it)})
        val result=run.run {translate(run,it)}
        val loaded=checkNotNull(store.openTranslation(store.open(session.id)))
        assertEquals(result,loaded.batch());assertEquals(draft.preview(),loaded.preview())
        store.delete(session) {};assertTrue(dir.list()!!.isEmpty())
    }
    @Test fun aPinnedClosingEditorCannotBeClaimedByAnotherTab() {
        val owner=Any();val other=Any();val id="batch-lease"
        assertTrue(TranslationEditors.claim(id,owner));val pin=TranslationEditors.pin(id,owner)
        TranslationEditors.release(id,owner);assertFalse(TranslationEditors.claim(id,other))
        assertFalse(TranslationEditors.claim(id,owner));pin.close();pin.close()
        assertTrue(TranslationEditors.claim(id,other));TranslationEditors.release(id,owner)
        assertTrue(TranslationEditors.heldByOther(id,owner));TranslationEditors.release(id,other)
    }
    @Test fun queuedPauseAndCancelNeverInterruptTheRunningSession() {
        for(cancel in listOf(false,true)) {
            val pool=Executors.newFixedThreadPool(2);val entered=CountDownLatch(1);val release=CountDownLatch(1);val queued=CountDownLatch(1)
            try {
                val first=runner(draft(1));val a=pool.submit<TranslationBatchCheckpoint> {first.run {entered.countDown();check(release.await(5,TimeUnit.SECONDS));translate(first,it)}}
                assertTrue(entered.await(3,TimeUnit.SECONDS))
                val request=AgentRequest();val second=runner(draft(1),request=request,persist={if(it.batch?.status==TranslationBatchStatus.QUEUED)queued.countDown()})
                val b=pool.submit<TranslationBatchCheckpoint> {request.setWorker(Thread.currentThread());try {second.run {fail("Queued job must never send")}} finally {request.setWorker(null)}}
                assertTrue(queued.await(3,TimeUnit.SECONDS));if(cancel) second.cancel() else second.pause()
                assertEquals(if(cancel) TranslationBatchStatus.CANCELLED else TranslationBatchStatus.PAUSED,b.get(3,TimeUnit.SECONDS).status)
                release.countDown();assertEquals(TranslationBatchStatus.COMPLETE,a.get(3,TimeUnit.SECONDS).status)
            } finally {release.countDown();pool.shutdownNow();assertTrue(pool.awaitTermination(5,TimeUnit.SECONDS))}
        }
    }
    @Test fun taskReceiptAcceptsOnlyTypedMetadataFromTheMatchingChainAndStage() {
        val t=TranslationBatchTotals(TranslationBatchStatus.PAUSED,TranslationBatchReason.BUDGET,2,1,1,100,20,0,0,32000)
        val line="100 [chain=run1 seq=1 span=abc parent=root step=translation_receipt] ${t.record()}"
        assertEquals(t,translationTaskReceipt(line,"run1"));assertNull(translationTaskReceipt(line,"wrong"))
        assertNull(translationTaskReceipt(line.replace("step=translation_receipt","step=tool_output"),"run1"))
        assertNull(translationTaskReceipt(line.replace("rows=2","rows=999999999999999999999"),"run1"))
    }
    @Test fun providerAndProfileFingerprintDoesNotExposeConfigurationAndDetectsChanges() {
        val draft=draft();val session=AgentSession(baseUrl="https://example.invalid/v1",model="model",context="private context")
        val key=translationBatchSignature(session,draft);assertEquals(64,key.length);assertFalse(key.contains("private"))
        assertNotEquals(key,translationBatchSignature(session.copy(context="changed"),draft))
        draft.setProfile("printf");assertNotEquals(key,translationBatchSignature(session,draft))
    }
    @Test fun corruptedOrOutOfDocumentCheckpointsAreRejected() {
        val draft=draft();assertThrows(TranslationProblem::class.java) {draft.setBatch(TranslationBatchCheckpoint(plan(draft).copy(end=100),signature=signature))}
        val j=draft.snapshot().json().put("g","wrong")
        assertThrows(TranslationProblem::class.java) {TranslationSnapshot.read(j)}
        val invalid=listOf(-1 to 1,1 to 1,0 to 20001)
        for((start,end) in invalid) assertThrows(TranslationProblem::class.java) {TranslationBatchPlan(start,end,instructions="Translate")}
        for(size in listOf(0,9)) assertThrows(TranslationProblem::class.java) {plan(draft,size=size)}
        for(b in listOf(999L,1_000_001L)) assertThrows(TranslationProblem::class.java) {plan(draft,budget=b)}
    }
}
