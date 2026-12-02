package com.usefulunpacker

import android.app.AlertDialog
import android.view.View
import android.widget.LinearLayout
import java.io.File

internal fun MainActivity.showTranslationMemory(draft: TranslationDraft, window: Pair<Int,Int>, editable: () -> Boolean, changed: () -> Unit) {
    val project=checkNotNull(draft.source.parentFile)
    val store=TranslationProjectStore(File(noBackupFilesDir,"translation-projects"))
    var saved: TranslationProjectMemory?=null
    var busy=false
    var closed=false
    val error=lineLabel(this,"",R.color.state_error)
    val status=lineLabel(this,"",R.color.text_secondary)
    val results=LinearLayout(this).apply {orientation=LinearLayout.VERTICAL}
    val body=UuActionPanel(this)
    lateinit var render: () -> Unit
    fun fail(e: Exception) {
        val reason=(e as? TranslationProblem)?.reason ?: "TRANSLATION_MEMORY_IO"
        val f=AppDiagnostics.begin("translation_memory").fail(FailureCode.IO,reason,notifyUser=false)
        error.text=getString(R.string.translation_failed,reason,f.logId)
    }
    val controls=UuActionBar(this)
    fun work(action: () -> TranslationProjectMemory) {
        if(busy || closed || !editable()) return
        busy=true;error.text="";render()
        val scope=AppDiagnostics.enterIntent("translation_memory",newChain=true)
        executeFeature(TranslationProjectIo.executor) {
            try {
                val result=action();scope.trace.success()
                runFeatureOnUiThread {
                    if(isFinishing || isDestroyed || closed) return@runFeatureOnUiThread
                    saved=result;busy=false;render()
                }
            } catch(e: Exception) {
                val reason=(e as? TranslationProblem)?.reason ?: "TRANSLATION_MEMORY_IO"
                val f=scope.trace.fail(FailureCode.IO,reason,notifyUser=false)
                runFeatureOnUiThread {
                    if(isFinishing || isDestroyed || closed) return@runFeatureOnUiThread
                    busy=false;error.text=getString(R.string.translation_failed,reason,f.logId);render()
                }
            }
        }
        AppDiagnostics.leaveIntent(scope)
    }
    fun button(label: Int, action: () -> Unit) = UuButton(this).apply {
        actionStyle=ActionStyle.TEXT;setText(label);setOnClickListener {action()}
    }
    val reload=button(R.string.translation_memory_reload) {work {store.memory(project)}}
    val collect=button(R.string.translation_memory_collect) {
        val owner=saved ?: return@button
        work {store.saveMemory(project,owner.revision,owner.memory.collect(draft))}
    }
    val clear=button(R.string.translation_memory_clear) {
        val owner=saved ?: return@button
        UuDialogBuilder(this,keepChainOpen=false).setTitle(R.string.translation_memory_clear)
            .setMessage(R.string.translation_memory_clear_notice).setNegativeButton(R.string.action_cancel,null)
            .setPositiveButton(R.string.action_confirm) {_,_->work {store.clearMemory(project,owner.revision)}}.show()
    }
    controls.addView(reload);controls.addView(collect);controls.addView(clear)
    render={
        status.text=if(busy) getString(R.string.translation_memory_loading) else getString(R.string.translation_memory_count,saved?.memory?.entries?.size ?: 0)
        reload.isEnabled=!busy;collect.isEnabled=!busy && saved!=null;clear.isEnabled=!busy && saved?.memory?.entries?.isNotEmpty()==true
        results.removeAllViews()
        if(!busy) saved?.memory?.let {memory ->
            val hits=memory.hits(draft,window.first,window.second)
            if(hits.isEmpty()) results.addView(lineLabel(this,getString(R.string.translation_memory_no_match),R.color.text_secondary))
            hits.forEach {hit ->
                results.addView(UuActionRow(this).apply {
                    maxLines=3;ellipsize=android.text.TextUtils.TruncateAt.END
                    bind(getString(R.string.translation_memory_row,hit.row+1),hit.entry.translated,navigation=true) {
                        if(!busy && editable()) {
                            val form=agentForm().apply {
                                addView(lineLabel(this@showTranslationMemory,hit.entry.original,R.color.text_secondary))
                                addView(lineLabel(this@showTranslationMemory,hit.entry.translated,R.color.accent))
                            }
                            UuDialogBuilder(this@showTranslationMemory,keepChainOpen=false).setTitle(R.string.translation_memory_apply)
                                .setMessage(R.string.translation_memory_apply_notice).setView(UuScrollView(this@showTranslationMemory).apply {addView(form)})
                                .setNegativeButton(R.string.action_cancel,null).setPositiveButton(R.string.action_confirm) {_,_->
                                    if(!busy && editable()) try {draft.applyMemory(hit);changed();render()} catch(e:Exception) {fail(e)}
                                }.show()
                        }
                    }
                })
            }
        }
    }
    body.addView(lineLabel(this,getString(R.string.translation_memory_notice),R.color.text_secondary))
    body.addView(status);body.addView(controls);body.addView(error);body.addView(results)
    val dialog=UuDialogBuilder(this,keepChainOpen=false).setTitle(R.string.translation_memory_title)
        .setView(UuScrollView(this).apply {addView(body)}).setNegativeButton(R.string.action_close,null).create()
    dialog.setOnDismissListener {closed=true}
    dialog.show();work {store.memory(project)}
}
