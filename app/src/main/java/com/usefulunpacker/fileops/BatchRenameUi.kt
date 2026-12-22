package com.usefulunpacker

import android.app.AlertDialog
import android.view.View
import android.widget.LinearLayout
import android.widget.TextView
import android.widget.Toast
import androidx.core.widget.doAfterTextChanged

/** Cross-tab batch rename sheet: literal/regex replace, {n}/{name}/{ext} template, preview. */
internal fun MainActivity.showBatchRenameDialog() {
    if (isFinishing || isDestroyed) return
    val files = allSelectedFiles().values.flatten().distinctBy { it.absolutePath }
    if (files.isEmpty()) {
        toast(getString(R.string.batch_rename_empty))
        return
    }
    val pad = UuMetrics.px(this, R.dimen.space_lg)
    val findField = UuTextField(this).apply {
        setSingleLine(true)
        setHint(R.string.batch_rename_find_hint)
    }
    val replaceField = UuTextField(this).apply {
        setSingleLine(true)
        setHint(R.string.batch_rename_replace_hint)
    }
    val templateField = UuTextField(this).apply {
        setSingleLine(true)
        setHint(R.string.batch_rename_template_hint)
    }
    val regexSwitch = UuSwitch(this)
    val caseSwitch = UuSwitch(this).apply { isChecked = true }
    val keepSwitch = UuSwitch(this).apply { isChecked = true }
    val preview = TextView(this).apply {
        UuMetrics.text(this)
        setTextIsSelectable(true)
        text = getString(R.string.batch_rename_preview, 0, files.size)
    }
    val errorView = TextView(this).apply {
        UuMetrics.text(this)
        setTextColor(getColor(R.color.state_error))
        visibility = View.GONE
    }
    val form = LinearLayout(this).apply {
        orientation = LinearLayout.VERTICAL
        setPadding(pad, 0, pad, 0)
        addView(TextView(this@showBatchRenameDialog).apply {
            UuMetrics.text(this)
            text = getString(R.string.batch_rename_scope, files.size)
            setPadding(0, 0, 0, UuMetrics.px(this@showBatchRenameDialog, R.dimen.space_sm))
        })
        addView(findField)
        addView(replaceField)
        addView(templateField)
        addView(UuToggleRow(this@showBatchRenameDialog).apply { bind(getString(R.string.batch_rename_regex), regexSwitch) })
        addView(UuToggleRow(this@showBatchRenameDialog).apply { bind(getString(R.string.batch_rename_case), caseSwitch) })
        addView(UuToggleRow(this@showBatchRenameDialog).apply { bind(getString(R.string.batch_rename_keep_ext), keepSwitch) })
        addView(TextView(this@showBatchRenameDialog).apply {
            UuMetrics.text(this)
            text = getString(R.string.batch_rename_placeholders)
            setPadding(0, UuMetrics.px(this@showBatchRenameDialog, R.dimen.space_sm), 0, UuMetrics.px(this@showBatchRenameDialog, R.dimen.space_xs))
        })
        addView(errorView)
        addView(preview)
    }
    val dialog = UuDialogBuilder(this, keepChainOpen = false)
        .setTitle(R.string.batch_rename_title)
        .setView(UuScrollView(this).apply { addView(form) })
        .setNegativeButton(R.string.action_cancel, null)
        .setPositiveButton(R.string.batch_rename_apply, null)
        .create()

    var currentPlan = BatchRename.plan(files, BatchRenameRule())
    fun ruleNow() = BatchRenameRule(
        find = findField.text?.toString().orEmpty(),
        replacement = replaceField.text?.toString().orEmpty(),
        regex = regexSwitch.isChecked,
        caseSensitive = caseSwitch.isChecked,
        template = templateField.text?.toString().orEmpty(),
        keepExtension = keepSwitch.isChecked,
    )
    fun updatePreview() {
        if (isFinishing || isDestroyed) return
        val plan = BatchRename.plan(files, ruleNow())
        currentPlan = plan
        if (plan.errors.isEmpty()) {
            errorView.visibility = View.GONE
        } else {
            errorView.visibility = View.VISIBLE
            errorView.text = getString(R.string.batch_rename_errors, plan.errors.take(4).joinToString(", "))
        }
        preview.text = buildString {
            append(getString(R.string.batch_rename_preview, plan.pendingCount, files.size))
            for (change in plan.changes.take(10)) {
                append('\n').append(visibleAgentText(change.source.name)).append(" → ")
                    .append(if (change.unchanged) getString(R.string.batch_rename_unchanged) else visibleAgentText(change.target.name))
            }
            if (plan.changes.size > 10) append("\n…")
        }
        dialog.getButton(AlertDialog.BUTTON_POSITIVE).isEnabled = plan.valid && plan.pendingCount > 0
    }
    findField.doAfterTextChanged { updatePreview() }
    replaceField.doAfterTextChanged { updatePreview() }
    templateField.doAfterTextChanged { updatePreview() }
    regexSwitch.setOnCheckedChangeListener { _, _ -> updatePreview() }
    caseSwitch.setOnCheckedChangeListener { _, _ -> updatePreview() }
    keepSwitch.setOnCheckedChangeListener { _, _ -> updatePreview() }
    dialog.setOnShowListener {
        dialog.getButton(AlertDialog.BUTTON_POSITIVE).setOnClickListener {
            val plan = currentPlan
            if (!plan.valid || plan.pendingCount == 0) return@setOnClickListener
            dialog.dismiss()
            featureThread(trace = null) {
                val scope = AppDiagnostics.enterIntent("batch_rename", newChain = true)
                var result: BatchRenameResult
                try {
                    val step = AppDiagnostics.begin("batch_rename")
                    result = try {
                        val r = BatchRename.execute(plan)
                        if (r.ok) {
                            step.note("renamed=${r.renamed} errors=${r.errors.size}")
                            step.success()
                        } else {
                            step.fail(FailureCode.IO, "Batch rename failed: ${r.errors.take(3).joinToString(",")}", notifyUser = false)
                        }
                        r
                    } catch (e: Exception) {
                        step.fail(FailureCode.IO, "Batch rename failed: ${e.message ?: e.javaClass.simpleName}", e, notifyUser = false)
                        BatchRenameResult(0, listOf(e.message ?: e.javaClass.simpleName))
                    }
                } finally {
                    AppDiagnostics.leaveIntent(scope)
                }
                runFeatureOnUiThread {
                    if (isFinishing || isDestroyed) return@runFeatureOnUiThread
                    if (result.ok) {
                        toast(getString(R.string.batch_rename_done, result.renamed))
                        exitAllMultiSelect()
                        navTab(activeTab, activeTab.currentDir)
                        syncAllTabAdapters()
                    } else {
                        UuNotice.failure(this, getString(R.string.batch_rename_failed, result.errors.take(2).joinToString("; ")), Toast.LENGTH_LONG).show()
                    }
                }
            }
        }
    }
    dialog.show()
    dialog.keepTabsTappable()
    dialog.getButton(AlertDialog.BUTTON_POSITIVE).isEnabled = false
}
