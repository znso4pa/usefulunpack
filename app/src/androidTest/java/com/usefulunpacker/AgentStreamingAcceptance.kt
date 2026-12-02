package com.usefulunpacker

import android.app.Activity
import android.app.Instrumentation
import android.os.Bundle
import android.os.Environment
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.util.UUID
import java.util.concurrent.CancellationException

/** Called only behind the explicit synthetic-model gate. At most two requests; no fallback/retry. */
internal object AgentStreamingAcceptance {
    fun run(instrument:Instrumentation) {
        val ctx=instrument.targetContext;val records=JSONArray();var failed=false
        try {
            val prefs=ctx.getSharedPreferences("bm",0)
            val endpoint=checkNotNull(agentEndpoint(prefs.getString("agent_base_url","").orEmpty()))
            val model=prefs.getString("agent_model","").orEmpty();check(model.isNotBlank())
            val key=AgentCredentials(File(ctx.noBackupFilesDir,"agent-credentials")).read(endpoint).orEmpty();check(key.isNotEmpty())
            val root=File(Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_DOWNLOADS),
                "UU-Stream-Acceptance-${UUID.randomUUID().toString().take(8)}").canonicalFile.apply {check(mkdir())}
            val store=AgentSessionStore(File(ctx.noBackupFilesDir,"agent-sessions"))
            for(name in listOf("probe","draft")) {
                val directory=root.resolve(name).apply {check(mkdir())}
                val source=if(name=="draft") directory.resolve("source.txt").apply {writeText("Hello {name}.\nWelcome back.\n")} else null
                val original=source?.readBytes()
                val draft=source?.let {TranslationDraft.open(it,"UTF-8","UTF-8")}
                val limit=if(draft==null) 256 else 1024
                val instruction=if(draft==null) "Reply only OK." else "Translate the selected English rows into Simplified Chinese. Preserve the named placeholder. Use the prepared draft tools."
                val session=store.save(AgentSession(workspace=directory.path,baseUrl=prefs.getString("agent_base_url","").orEmpty(),model=model,
                    translation=draft!=null,streaming=true,taskMode=if(draft!=null) AgentTaskMode.LOCALIZATION else AgentTaskMode.GENERAL,
                    customName="Synthetic stream · $name",maxOutputTokens=limit),translation=draft?.snapshot())
                val record=JSONObject().put("case",name).put("modelAlias","dsv4.1f").put("streaming",true).put("generationLimit",limit)
                val usage=JSONArray();val wire=JSONArray();record.put("usage",usage).put("wireBytes",wire);records.put(record)
                val scope=AppDiagnostics.enterIntent(session.feature,listOf(key),newChain=true)
                val request=AgentRequest();request.setWorker(Thread.currentThread())
                val history=AgentActivityHistory();val started=System.nanoTime();var first:Long?=null;var updates=0
                var running:AgentSession?=null
                var checkpoint:TranslationBatchCheckpoint?=null
                var runner:TranslationBatchRunner?=null
                try {
                    running=store.beginTurn(session,instruction)
                    val client=AgentClient(endpoint,model,key,request)
                    fun text(value:AgentStreamText) {if(first==null) first=(System.nanoTime()-started)/1_000_000;updates++;history.stream(value)}
                    fun count(value:AgentModelUsage) {
                        history.usage(value)
                        usage.put(JSONObject().put("input",value.input).put("output",value.output).put("reasoning",value.reasoning)
                            .put("cached",value.cachedInput).put("elapsedMs",value.elapsedMs))
                    }
                    fun before(bytes:Int,output:Int) {
                        if(wire.length()>=1) throw TranslationBatchStop(TranslationBatchReason.BATCH_LIMIT)
                        runner?.beforeRequest(bytes,output);wire.put(bytes)
                    }
                    if(draft==null) client.testConnection(true,::count,::text,::before)
                    else {
                        val workspace=McpWorkspace(directory);val worker=McpArchiveWorker(workspace,prefs,{id,args->ctx.getString(id,*args)})
                        McpTasks(agentFeature=session.feature,workspaceRoot=directory,execute=worker::execute).use {tasks->
                            val runtime=WorkspaceSkillRuntime(workspace,tasks,prefs)
                            val plan=TranslationBatchPlan(0,2,2,1,16000,instruction,TranslationContextMode.BOUNDED_V1)
                            runner=TranslationBatchRunner(draft,TranslationBatchCommand(plan,false),translationBatchSignature(checkNotNull(running),draft),
                                request,scope.trace.id,{store.saveTranslation(session.id,it)})
                            checkpoint=checkNotNull(runner).run {turn->
                                client.complete(emptyList(),instruction,runtime,translation=turn,maxOutputTokens=limit,streaming=true,
                                    finishOnTranslationProposal=true,translationReference=TranslationContext.build(draft.document,turn.rows),
                                    beforeRequest=::before,onUsage={checkNotNull(runner).usage(it);count(it)},onText=::text,onTool=history::tool)
                            }
                        }
                        check(checkpoint?.status==TranslationBatchStatus.COMPLETE && checkpoint?.rows==2)
                        check(checkNotNull(source).readBytes().contentEquals(checkNotNull(original)))
                        check(draft.value(0).contains("{name}") && (0..1).all {draft.value(it)!=draft.document.original(it) && draft.value(it).any {c->c in '\u4E00'..'\u9FFF'}})
                        val exported=draft.export().readBytes()
                        check(String(exported,Charsets.UTF_8)==draft.value(0)+"\n"+draft.value(1)+"\n")
                        record.put("submittedRows",2).put("sourceUnchanged",true).put("exportChecks","pass")
                    }
                    check((draft!=null || updates>0) && wire.length()==1)
                    record.put("state","PASS");scope.trace.success()
                } catch(e:CancellationException) {
                    failed=true;record.put("state","CANCELLED");scope.trace.cancelled()
                } catch(e:Exception) {
                    failed=true;record.put("state","FAILED").put("error",when(e) {
                        is AgentClientException->"${e.stage}:${e.message}"
                        is TranslationProblem->e.reason
                        else->e.javaClass.simpleName
                    })
                    scope.trace.fail(FailureCode.IO,"STREAM_ACCEPTANCE_FAILED",notifyUser=false)
                } finally {
                    val known=(0 until usage.length()).map {usage.getJSONObject(it)}
                    val input=known.sumOf {it.optLong("input",0)};val output=known.sumOf {it.optLong("output",0)}
                    val missing=wire.length()>known.size || known.any {!it.has("input") || !it.has("output")}
                    val cp=draft?.batch() ?: checkpoint
                    record.put("requests",wire.length()).put("input",input).put("output",output).put("usageUnknown",missing)
                        .put("estimated",cp?.estimated ?: if(missing && wire.length()>0) (wire.getLong(wire.length()-1)+limit+1024-input-output).coerceAtLeast(0) else 0)
                        .put("visibleUpdates",updates).put("firstVisibleMs",first)
                    try {
                        running?.let {store.save(it.completeTurn(AgentExchange(instruction,if(failed) "" else "Synthetic stream acceptance completed",history.snapshot())),inFlight=true)}
                        directory.resolve("acceptance.json").writeText(record.toString(2))
                    } catch(e:Exception) {
                        failed=true;record.put("cleanupError",e.javaClass.simpleName)
                        AppDiagnostics.begin("stream_acceptance_storage").fail(FailureCode.CLEANUP,"ACCEPTANCE_STORAGE_FAILED",notifyUser=false)
                    }
                    request.setWorker(null);store.finish(session.id);AppDiagnostics.leaveIntent(scope)
                }
                instrument.sendStatus(0,Bundle().apply {putString("stream_case",name);putString("stream_case_state",record.optString("state"))})
                if(failed) break
            }
        } catch(e:Exception) {
            failed=true
            records.put(JSONObject().put("state","CONFIGURATION_FAILED").put("error",e.javaClass.simpleName))
        }
        instrument.finish(if(failed) Activity.RESULT_CANCELED else Activity.RESULT_OK,Bundle().apply {
            putString("stream_acceptance",if(failed) "failed" else "pass");putString("stream_results",records.toString())
        })
    }
}
