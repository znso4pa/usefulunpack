package com.usefulunpacker

import android.widget.LinearLayout
import java.io.File

internal fun MainActivity.showTranslationMemory(
    draft: TranslationDraft, window: Pair<Int,Int>, editable: () -> Boolean,
    store: TranslationProjectStore = TranslationProjectStore(File(noBackupFilesDir, "translation-projects")),
    changed: () -> Unit,
) {
    val project=checkNotNull(draft.source.parentFile)
    var saved: TranslationProjectMemory?=null
    var busy=false
    var closed=false
    val error=lineLabel(this,"",R.color.state_error)
    val status=lineLabel(this,"",R.color.text_secondary)
    val results=LinearLayout(this).apply {orientation=LinearLayout.VERTICAL}
    val body=UuActionPanel(this)
    lateinit var render: () -> Unit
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
    val exportJson=button(R.string.translation_memory_export_json) {
        val owner=saved ?: return@button
        copyToClipboard(this@showTranslationMemory,TranslationExchange.memoryToJson(owner.memory))
        toast(getString(R.string.translation_memory_exported))
    }
    val exportCsv=button(R.string.translation_memory_export_csv) {
        val owner=saved ?: return@button
        copyToClipboard(this@showTranslationMemory,TranslationExchange.memoryToCsv(owner.memory))
        toast(getString(R.string.translation_memory_exported))
    }
    val importMemory=button(R.string.translation_memory_import) {
        if(busy || closed || !editable()) return@button
        val input=UuTextField(this@showTranslationMemory).apply {
            setSingleLine(false)
            inputType=android.text.InputType.TYPE_CLASS_TEXT or android.text.InputType.TYPE_TEXT_FLAG_MULTI_LINE
            minLines=6
            maxLines=12
            setHint(R.string.translation_memory_import_hint)
        }
        val importDialog=UuDialogBuilder(this@showTranslationMemory,keepChainOpen=false)
            .setTitle(R.string.translation_memory_import).setMessage(R.string.translation_memory_import_hint)
            .setView(UuScrollView(this@showTranslationMemory).apply{addView(input)})
            .setNegativeButton(R.string.action_cancel,null).setPositiveButton(R.string.action_confirm,null).create()
        importDialog.setOnShowListener {
            importDialog.getButton(android.app.AlertDialog.BUTTON_POSITIVE).setOnClickListener {
                val text=input.text?.toString().orEmpty()
                importDialog.dismiss()
                work {
                    val owner=saved ?: store.memory(project)
                    store.saveMemory(project,owner.revision,TranslationExchange.importMemory(text))
                }
            }
        }
        importDialog.show()
        importDialog.keepTabsTappable()
    }
    controls.addView(reload);controls.addView(collect);controls.addView(importMemory)
    controls.addView(exportJson);controls.addView(exportCsv);controls.addView(clear)
    fun preview(hits: List<TranslationMemoryHit>, batch: Boolean) = userIntent(
        if (batch) "translation_memory_batch" else "translation_memory_apply"
    ) {
        if (busy || closed || !editable()) return@userIntent
        val form = agentForm()
        val notice = if (batch) R.string.translation_memory_batch_notice else R.string.translation_memory_apply_notice
        form.addView(lineLabel(this, getString(notice), R.color.text_secondary))
        for (hit in hits) {
            form.addView(lineLabel(this, getString(R.string.line_edit_row, hit.row + 1), R.color.text_secondary))
            form.addView(lineLabel(this, hit.entry.original, R.color.text_secondary))
            form.addView(lineLabel(this, hit.entry.translated.ifEmpty { getString(R.string.line_edit_blank) }, R.color.accent))
        }
        UuDialogBuilder(this)
            .setTitle(if (batch) R.string.translation_memory_batch else R.string.translation_memory_apply)
            .setView(UuScrollView(this).apply { addView(form) })
            .setNegativeButton(R.string.action_cancel, null)
            .setPositiveButton(R.string.action_confirm) { _, _ ->
                if (!closed) {
                    val step = AppDiagnostics.begin("apply_memory")
                    try {
                        if (busy || !editable()) throw TranslationProblem("DRAFT_BUSY")
                        draft.applyMemory(hits, onlyUnprocessed = batch)
                        error.text = ""
                        changed()
                        step.success()
                    } catch (e: java.util.concurrent.CancellationException) {
                        step.cancelled()
                        throw e
                    } catch (e: Exception) {
                        val reason = (e as? TranslationProblem)?.reason ?: "TRANSLATION_MEMORY_IO"
                        val failure = step.fail(FailureCode.IO, reason, notifyUser = false)
                        error.text = getString(R.string.translation_failed, reason, failure.logId)
                    }
                    render()
                }
            }.show()
        Unit
    }
    render={
        status.text=if(busy) getString(R.string.translation_memory_loading) else getString(R.string.translation_memory_count,saved?.memory?.entries?.size ?: 0)
        reload.isEnabled=!busy;collect.isEnabled=!busy && saved!=null;clear.isEnabled=!busy && saved?.memory?.entries?.isNotEmpty()==true
        importMemory.isEnabled=!busy
        exportJson.isEnabled=!busy && saved?.memory?.entries?.isNotEmpty()==true
        exportCsv.isEnabled=!busy && saved?.memory?.entries?.isNotEmpty()==true
        results.removeAllViews()
        if(!busy) saved?.memory?.let {memory ->
            val matches = memory.matchSelection(draft, window.first, window.second)
            if (matches.all.isEmpty()) results.addView(lineLabel(this, getString(R.string.translation_memory_no_match), R.color.text_secondary))
            if (matches.uniqueUnprocessed.isNotEmpty()) {
                results.addView(UuActionRow(this).apply {
                    bind(getString(R.string.translation_memory_batch), getString(R.string.translation_memory_eligible, matches.uniqueUnprocessed.size), navigation = true) {
                        preview(matches.uniqueUnprocessed, batch = true)
                    }
                })
            }
            matches.all.forEach { hit ->
                results.addView(UuActionRow(this).apply {
                    maxLines=3;ellipsize=android.text.TextUtils.TruncateAt.END
                    bind(getString(R.string.translation_memory_row,hit.row+1),hit.entry.translated,navigation=true) {
                        preview(listOf(hit), batch = false)
                    }
                })
            }
        }
    }
    fun padded(view: android.widget.TextView) = view.apply {
        val p = UuMetrics.px(this@showTranslationMemory, R.dimen.space_lg)
        setPadding(p, UuMetrics.px(this@showTranslationMemory, R.dimen.space_xs), p, UuMetrics.px(this@showTranslationMemory, R.dimen.space_xs))
    }
    body.addView(padded(lineLabel(this,getString(R.string.translation_memory_notice),R.color.text_secondary)))
    body.addView(padded(status));body.addView(UuHorizontalScrollView(this).apply { addView(controls) });body.addView(padded(error));body.addView(results)
    val dialog=UuDialogBuilder(this,keepChainOpen=false).setTitle(R.string.translation_memory_title)
        .setView(UuScrollView(this).apply {addView(body)}).setNegativeButton(R.string.action_close,null).create()
    dialog.setOnDismissListener {closed=true}
    dialog.show();work {store.memory(project)}
}
