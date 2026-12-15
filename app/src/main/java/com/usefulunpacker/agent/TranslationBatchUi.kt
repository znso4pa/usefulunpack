package com.usefulunpacker

import android.app.AlertDialog
import android.content.Context
import android.text.InputType
import android.widget.LinearLayout
import android.widget.TextView

internal fun Context.batchSummary(t: TranslationBatchTotals) = getString(R.string.translation_batch_summary,t.rows,t.batches,t.attempts,t.spent,t.budget)
internal fun Context.batchReceiptText(t: TranslationBatchTotals): String = getString(R.string.translation_batch_receipt,
    getString(batchStatusLabel(t.status)),getString(batchReasonLabel(t.reason)),t.rows,t.batches,t.attempts,t.input,t.output,t.estimated,t.reserved,t.budget)
internal fun batchStatusLabel(s: TranslationBatchStatus): Int = when(s) {
    TranslationBatchStatus.QUEUED -> R.string.task_center_queued
    TranslationBatchStatus.RUNNING -> R.string.task_center_running
    TranslationBatchStatus.PAUSING -> R.string.translation_batch_pausing
    TranslationBatchStatus.PAUSED -> R.string.translation_batch_paused
    TranslationBatchStatus.COMPLETE -> R.string.task_center_success
    TranslationBatchStatus.CANCELLED -> R.string.msg_cancelled
}
private fun batchReasonLabel(r: TranslationBatchReason): Int = when(r) {
    TranslationBatchReason.NONE -> R.string.translation_batch_reason_none
    TranslationBatchReason.USER -> R.string.translation_batch_reason_user
    TranslationBatchReason.BUDGET -> R.string.translation_batch_reason_budget
    TranslationBatchReason.BATCH_LIMIT -> R.string.translation_batch_reason_limit
    TranslationBatchReason.REVIEW -> R.string.translation_batch_reason_review
    TranslationBatchReason.NO_PROPOSAL -> R.string.translation_batch_reason_proposal
    TranslationBatchReason.INTERRUPTED -> R.string.translation_batch_reason_interrupted
    TranslationBatchReason.USAGE_UNKNOWN -> R.string.translation_batch_reason_usage
    TranslationBatchReason.ERROR -> R.string.translation_batch_reason_error
}

/** One tab-owned settings/progress panel. Native controls and presentation belong to the shared kit. */
internal fun MainActivity.showTranslationBatchPanel(draft: TranslationDraft, window: Pair<Int,Int>, instructions: String,
    active: () -> TranslationBatchRunner?, changed: () -> Unit, onReview: (() -> Unit)? = null, start: (TranslationBatchCommand) -> Unit) {
    val owner = draft.batch()
    fun number(value: Long, label: Int) = UuTextField(this).apply {
        inputType=InputType.TYPE_CLASS_NUMBER; setText(value.toString()); contentDescription=getString(label)
    }
    val from=number((owner?.plan?.start ?: window.first).toLong()+1,R.string.translation_start)
    val end=number((owner?.plan?.end ?: minOf(draft.document.size,window.first+window.second*3)).toLong(),R.string.translation_batch_end)
    val size=number((owner?.plan?.size ?: window.second).toLong(),R.string.translation_count)
    val count=number((owner?.plan?.maxBatches ?: 3).toLong(),R.string.translation_batch_limit)
    val budget=number(owner?.plan?.budget ?: 32_000,R.string.translation_batch_budget)
    val context=UuSwitch(this).apply {isChecked=owner?.plan?.contextMode==TranslationContextMode.BOUNDED_V1}
    val prompt=UuTextField(this).apply {
        inputType=InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_FLAG_MULTI_LINE
        maxLines=3; filters=arrayOf(android.text.InputFilter.LengthFilter(4096))
        setText(owner?.plan?.instructions ?: instructions); contentDescription=getString(R.string.translation_instructions)
    }
    val status=lineLabel(this,"",R.color.text_secondary)
    val error=lineLabel(this,"",R.color.state_error)
    val body=UuActionPanel(this)
    fun padded(view: android.widget.TextView) = view.apply {
        val p = UuMetrics.px(this@showTranslationBatchPanel, R.dimen.space_lg)
        setPadding(p, UuMetrics.px(this@showTranslationBatchPanel, R.dimen.space_xs), p, UuMetrics.px(this@showTranslationBatchPanel, R.dimen.space_xs))
    }
    body.addView(padded(status))
    val location=UuActionRow(this).apply { visibility=android.view.View.GONE }
    body.addView(location)
    fun field(label: Int, input: android.view.View) = LinearLayout(this).apply {
        orientation=LinearLayout.VERTICAL
        val p = UuMetrics.px(this@showTranslationBatchPanel, R.dimen.space_lg)
        setPadding(p, UuMetrics.px(this@showTranslationBatchPanel, R.dimen.space_xs), p, UuMetrics.px(this@showTranslationBatchPanel, R.dimen.space_xs))
        addView(lineLabel(this@showTranslationBatchPanel,getString(label),R.color.text_secondary));addView(input)
    }
    fun pair(a: android.view.View,b: android.view.View) { body.addView(lineColumns(this,a,b)) }
    pair(field(R.string.translation_start_short,from),field(R.string.translation_batch_end,end))
    pair(field(R.string.translation_count_short,size),field(R.string.translation_batch_limit,count))
    body.addView(field(R.string.translation_batch_budget,budget))
    body.addView(UuToggleRow(this).apply {bind(getString(R.string.translation_context_enable),context)})
    val contextNotice=padded(lineLabel(this,getString(R.string.translation_context_notice),R.color.text_secondary)).apply {
        visibility=if(context.isChecked) android.view.View.VISIBLE else android.view.View.GONE
    }
    body.addView(contextNotice)
    context.setOnCheckedChangeListener {_,enabled->contextNotice.visibility=if(enabled) android.view.View.VISIBLE else android.view.View.GONE}
    body.addView(field(R.string.translation_instructions,prompt))
    body.addView(padded(lineLabel(this,getString(R.string.translation_batch_policy),R.color.text_secondary)))
    body.addView(padded(error))
    // This panel only controls the job; closing it must not cancel the job's intent chain.
    val dialog=UuDialogBuilder(this,keepChainOpen=false).setTitle(R.string.translation_batch_title).setView(UuScrollView(this).apply {addView(body)})
        .setNegativeButton(R.string.action_close,null).setPositiveButton(R.string.translation_batch_start,null)
        .setNeutralButton(R.string.translation_batch_new,null).create()
    lateinit var refresh: Runnable
    var previous=""
    fun render() {
        val current=draft.batch();val run=active()
        val interrupted=current!=null && run==null && current.status in setOf(TranslationBatchStatus.RUNNING,TranslationBatchStatus.QUEUED,TranslationBatchStatus.PAUSING)
        val display=when {
            interrupted -> current?.recovered()
            run?.phase=="PAUSING" -> current?.copy(status=TranslationBatchStatus.PAUSING)
            else -> current
        }
        val text=display?.let { batchReceiptText(it.totals()) } ?: getString(R.string.translation_batch_intro)
        if(previous!=text) {status.text=text;previous=text}
        location.visibility=if(current!=null && current.lastCount>0 && onReview!=null) android.view.View.VISIBLE else android.view.View.GONE
        if(current!=null && current.lastCount>0) {
            location.bind(getString(R.string.translation_locate_batch),getString(R.string.translation_batch_location,current.lastStart+1,current.lastStart+current.lastCount),
                navigation=true,onClick=if(run==null && onReview!=null) {{dialog.dismiss();onReview()}} else null)
        }
        for (input in listOf(from,end,size,prompt)) input.isEnabled=owner==null && run==null
        count.isEnabled=run==null;budget.isEnabled=run==null
        context.isEnabled=owner==null && run==null
        dialog.getButton(AlertDialog.BUTTON_POSITIVE).apply {
            setText(if(run!=null) R.string.translation_batch_pause else if(owner!=null) R.string.translation_batch_resume else R.string.translation_batch_start)
            isEnabled=run?.phase!="PAUSING" && display?.status!=TranslationBatchStatus.COMPLETE && display?.reason!=TranslationBatchReason.USAGE_UNKNOWN
        }
        dialog.getButton(AlertDialog.BUTTON_NEUTRAL).apply {
            setText(if(run!=null) R.string.task_center_stop else R.string.translation_batch_new)
            visibility=if(owner!=null) android.view.View.VISIBLE else android.view.View.GONE
        }
    }
    dialog.setOnShowListener {
        render()
        dialog.getButton(AlertDialog.BUTTON_POSITIVE).setOnClickListener {
            val run=active()
            if(run!=null) {run.pause();render();return@setOnClickListener}
            try {
                val plan=TranslationBatchPlan((from.text.toString().toIntOrNull() ?: 0)-1,end.text.toString().toIntOrNull() ?: 0,
                    size.text.toString().toIntOrNull() ?: 0,count.text.toString().toIntOrNull() ?: 0,budget.text.toString().toLongOrNull() ?: 0,prompt.text.toString().trim(),
                    if(context.isChecked) TranslationContextMode.BOUNDED_V1 else TranslationContextMode.ISOLATED)
                if(plan.end>draft.document.size) throw TranslationProblem("INVALID_BATCH_PLAN")
                val current=draft.batch()
                if(owner?.id!=current?.id) throw TranslationProblem("STALE_DRAFT")
                if(owner!=null && (plan.budget<owner.plan.budget || plan.maxBatches<owner.plan.maxBatches)) throw TranslationProblem("BATCH_LIMIT_CANNOT_DECREASE")
                fun launch(ack: Boolean) {dialog.dismiss();start(TranslationBatchCommand(plan,owner!=null,ack))}
                if(current?.status in setOf(TranslationBatchStatus.RUNNING,TranslationBatchStatus.QUEUED,TranslationBatchStatus.PAUSING) || current?.reason==TranslationBatchReason.INTERRUPTED) {
                    UuDialogBuilder(this,keepChainOpen=false).setTitle(R.string.translation_batch_resume).setMessage(R.string.translation_batch_interrupted_notice)
                        .setNegativeButton(R.string.action_cancel,null).setPositiveButton(R.string.action_confirm) {_,_->launch(true)}.show()
                } else launch(false)
            } catch (e: TranslationProblem) {
                val failure=AppDiagnostics.begin("translation_batch_setup").fail(FailureCode.INVALID_RESULT,e.reason,notifyUser=false)
                error.text=getString(R.string.translation_failed,e.reason,failure.logId)
            }
        }
        dialog.getButton(AlertDialog.BUTTON_NEUTRAL).setOnClickListener {
            val run=active()
            if(run!=null) {run.cancel();dialog.dismiss();return@setOnClickListener}
            UuDialogBuilder(this,keepChainOpen=false).setTitle(R.string.translation_batch_new).setMessage(R.string.translation_batch_new_notice)
                .setNegativeButton(R.string.action_cancel,null).setPositiveButton(R.string.action_confirm) {_,_->
                    if(active()==null && draft.batch()?.id==owner?.id) {draft.setBatch(null);changed();dialog.dismiss();showTranslationBatchPanel(draft,window,instructions,active,changed,onReview,start)}
                }.show()
        }
        body.post(refresh)
    }
    refresh=Runnable {
        if(isFinishing || isDestroyed || !dialog.isShowing) return@Runnable
        render();body.postDelayed(refresh,1000)
    }
    dialog.belowTabs(fitContent=true,also={body.removeCallbacks(refresh)})
    dialog.show()
}
