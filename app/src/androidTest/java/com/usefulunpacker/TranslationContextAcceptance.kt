package com.usefulunpacker

import android.app.Activity
import android.app.Instrumentation
import android.os.Bundle
import android.os.Environment
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.util.UUID

/** Only the committed original passage is sent. Rubrics and reviewer notes never enter requests. */
internal object TranslationContextAcceptance {
    fun run(instrument:Instrumentation,bounded:Boolean=false) {
        val ctx=instrument.targetContext
        val results=JSONArray()
        var stage="configuration"
        try {
            val original=instrument.context.assets.open("source-ja.txt").use {it.readBytes()}
            val passage=String(original,Charsets.UTF_8)
            val manifest=JSONObject(instrument.context.assets.open("manifest.json").bufferedReader(Charsets.UTF_8).use {it.readText()})
            val digest=java.security.MessageDigest.getInstance("SHA-256").digest(original).joinToString("") {"%02x".format(it.toInt() and 255)}
            check(manifest.getString("source")=="source-ja.txt" && manifest.getString("sourceSha256")==digest)
            check(manifest.getInt("physicalRows")==24 && manifest.getInt("batchSize")==4 && manifest.getInt("batches")==6)
            check(passage.lines().let {it.size==25 && it.last().isEmpty() && it.dropLast(1).all(String::isNotBlank)})
            val prefs=ctx.getSharedPreferences("bm",0)
            val endpoint=checkNotNull(agentEndpoint(prefs.getString("agent_base_url","").orEmpty()))
            val model=prefs.getString("agent_model","").orEmpty();check(model.isNotBlank())
            val key=AgentCredentials(File(ctx.noBackupFilesDir,"agent-credentials")).read(endpoint).orEmpty();check(key.isNotEmpty())
            val root=File(Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_DOWNLOADS),
                "UU-Context-Acceptance-${UUID.randomUUID().toString().take(8)}").canonicalFile.apply {check(mkdir())}
            val store=AgentSessionStore(File(ctx.noBackupFilesDir,"agent-sessions"))
            val instruction="Translate the selected Japanese rows into Simplified Chinese as part of one continuous visual-novel passage. Preserve character voice, references, recurring phrases and physical row order. Do not add explanations or invent missing facts. Read and propose with the draft tools."
            for(condition in if(bounded) listOf("bounded_source_context_reference_first_v4") else listOf("isolated","full_source_context")) {
                stage=condition
                val directory=root.resolve(condition).apply {check(mkdir())}
                val source=directory.resolve("source-ja.txt").apply {writeBytes(original)}
                val draft=TranslationDraft.open(source,"UTF-8","UTF-8")
                val context=if(condition!="full_source_context") "" else
                    "以下是同一篇完整原文，仅作为理解上下文的只读参考。只翻译本批选中的行，不提前补写情节，不输出其余行。\n<source>\n$passage</source>"
                check(context.length<=AGENT_CONTEXT_LIMIT)
                val session=store.save(AgentSession(workspace=directory.path,baseUrl=prefs.getString("agent_base_url","").orEmpty(),
                    model=model,translation=true,taskMode=AgentTaskMode.LOCALIZATION,context=context,
                    customName="Synthetic context · $condition",maxOutputTokens=4096),translation=draft.snapshot())
                val scope=AppDiagnostics.enterIntent(session.feature,listOf(key),newChain=true)
                val request=AgentRequest();request.setWorker(Thread.currentThread())
                val history=AgentActivityHistory(rolling=true)
                val usage=JSONArray();val wireBytes=JSONArray();val contextBytes=JSONArray();val seen=mutableListOf<Int>();var toolFailures=0
                val record=JSONObject().put("condition",condition).put("modelAlias","dsv4.1f").put("usage",usage).put("wireBytes",wireBytes).put("contextBytes",contextBytes)
                if(bounded) record.put("promptVariant","reference-first-v4")
                results.put(record)
                val receipt=AppDiagnostics.begin("translation_receipt")
                try {
                    val running=store.beginTurn(session,instruction)
                    val workspace=McpWorkspace(directory)
                    val worker=McpArchiveWorker(workspace,prefs,{id,args->ctx.getString(id,*args)})
                    McpTasks(agentFeature=running.feature,workspaceRoot=directory,execute=worker::execute).use {tasks->
                        val runtime=WorkspaceSkillRuntime(workspace,tasks,prefs)
                        val client=AgentClient(endpoint,model,key,request)
                        val plan=TranslationBatchPlan(0,24,4,6,64000,instruction,if(bounded) TranslationContextMode.BOUNDED_V1 else TranslationContextMode.ISOLATED)
                        val runner=TranslationBatchRunner(draft,TranslationBatchCommand(plan,false),translationBatchSignature(running,draft),request,
                            scope.trace.id,{store.saveTranslation(running.id,it)},{receipt.event(it.totals().record())})
                        val outcome=runner.run {turn->
                            seen+=turn.rows
                            val localReference=if(bounded) TranslationContext.build(draft.document,turn.rows) else null
                            contextBytes.put(localReference?.toByteArray(Charsets.UTF_8)?.size ?: 0)
                            client.complete(emptyList(),instruction,runtime,running.permission,context,confirm={false},
                                deleteFile={error("Unexpected deletion")},mode=running.taskMode,translation=turn,maxOutputTokens=4096,
                                finishOnTranslationProposal=true,
                                translationReference=localReference,beforeRequest={bytes,limit->runner.beforeRequest(bytes,limit);wireBytes.put(bytes)},
                                onUsage={u->
                                    runner.usage(u);history.usage(u)
                                    usage.put(JSONObject().put("input",u.input).put("output",u.output).put("reasoning",u.reasoning)
                                        .put("cached",u.cachedInput).put("elapsedMs",u.elapsedMs))
                                },onReasoning=history::reasoning,onTool={if(it.failure!=null) toolFailures++;history.tool(it.copy(callIndex=it.callIndex+runner.toolOffset))})
                            instrument.sendStatus(0,Bundle().apply {
                                putInt("context_submitted_rows",checkNotNull(draft.batch()).rows)
                                putInt("context_requests",checkNotNull(draft.batch()).requests)
                            })
                        }
                        record.put("state",outcome.status.name).put("reason",outcome.reason.name).put("requests",outcome.requests)
                            .put("input",outcome.input).put("output",outcome.output).put("estimated",outcome.estimated).put("toolFailures",toolFailures)
                        store.save(running.completeTurn(AgentExchange(instruction,ctx.batchReceiptText(outcome.totals()),history.snapshot())),inFlight=true)
                        check(outcome.status==TranslationBatchStatus.COMPLETE && seen==(0 until 24).toList())
                        check((0 until 24).all {draft.state(it)==TranslationRowState.AI_DRAFT && draft.reviewRow(it).isEmpty()})
                        check(source.readBytes().contentEquals(original))
                        val copy=draft.export().readText(Charsets.UTF_8)
                        check(copy.lines().size==25 && copy.endsWith("\n"))
                        record.put("structuralChecks","pass").put("translations",JSONArray((0 until 24).map(draft::value)))
                        directory.resolve("acceptance.json").writeText(record.toString(2))
                        scope.trace.success()
                    }
                } catch(e:Exception) {
                    scope.trace.fail(FailureCode.INVALID_RESULT,"CONTEXT_ACCEPTANCE_FAILED",notifyUser=false)
                    // A timeout can still be billable. Preserve the checkpoint's conservative
                    // reservation accounting even when no provider usage was returned.
                    draft.batch()?.let {c->
                        record.put("checkpointStatus",c.status.name).put("requests",c.requests)
                            .put("input",c.input).put("output",c.output).put("estimated",c.estimated)
                            .put("reserved",c.reserved).put("submittedRows",c.rows)
                    }
                    record.put("toolFailures",toolFailures).put("sourceUnchanged",source.readBytes().contentEquals(original))
                    record.put("submittedTranslations",JSONArray((0 until draft.document.size)
                        .filter {draft.state(it)!=TranslationRowState.UNPROCESSED}
                        .map {JSONObject().put("line",it+1).put("translation",draft.value(it))}))
                    record.put("state","FAILED").put("error",when(e) {
                        is AgentClientException->"${e.stage}:${e.code}"
                        is TranslationProblem->e.reason
                        else->e.javaClass.simpleName
                    })
                    try {directory.resolve("acceptance.json").writeText(record.toString(2))}
                    catch(receiptError:Exception) {
                        e.addSuppressed(receiptError)
                        record.put("receiptError",receiptError.javaClass.simpleName)
                        AppDiagnostics.begin("context_acceptance_receipt").fail(FailureCode.IO,"RECEIPT_WRITE_FAILED",notifyUser=false)
                    }
                    throw e
                } finally {
                    receipt.success();request.setWorker(null);store.finish(session.id);AppDiagnostics.leaveIntent(scope)
                }
                instrument.sendStatus(0,Bundle().apply {putString("context_progress","$condition complete")})
            }
            instrument.finish(Activity.RESULT_OK,Bundle().apply {
                putString("context_acceptance","pass");putString("context_results",results.toString())
            })
        } catch(e:Exception) {
            instrument.finish(Activity.RESULT_CANCELED,Bundle().apply {
                putString("context_acceptance","failed");putString("stage",stage)
                putString("error",when(e) {is AgentClientException->"${e.stage}:${e.code}";is TranslationProblem->e.reason;else->e.javaClass.simpleName})
                putString("context_results",results.toString())
            })
        }
    }
}
