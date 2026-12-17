package com.usefulunpacker

import android.app.AlertDialog
import android.os.Environment
import android.view.View
import android.widget.LinearLayout
import android.widget.TextView
import android.widget.Toast
import com.usefulunpacker.archive.OpScheduler
import java.io.File

private data class TaskCenterItem(
    val id: String,
    val feature: String,
    val state: String,
    val outputs: List<String>,
    val batch: TranslationBatchTotals? = null,
    val text: String = "",
    val plan: List<String> = emptyList(),
    val steps: List<TaskStepRecord> = emptyList(),
    val errorCode: String? = null,
    val errorDetail: String? = null,
    val retryOf: String? = null,
    val updatedAt: Long = 0L,
)

internal fun MainActivity.showTaskCenter() {
    val tab = activeTab
    val body = taskCenterForm()
    val dialog = UuDialogBuilder(this, keepChainOpen = false).setTitle(R.string.task_center_title)
        .setView(UuScrollView(this).apply { addView(body) })
        .setNegativeButton(R.string.action_close, null).create()
    val detailText = TextView(this).apply { UuMetrics.text(this); setText(R.string.task_center_loading) }
    body.addView(detailText)
    lateinit var refresh: Runnable
    var previous: Pair<List<TaskCenterItem>, Boolean>? = null
    refresh = Runnable {
        if (isFinishing || isDestroyed || !dialog.isShowing) return@Runnable
        if (activeTab.tabId != tab.tabId) {
            body.postDelayed(refresh, 1000)
            return@Runnable
        }
        featureThread(trace = null) {
            val store = AppDiagnostics.store
            val nativeQueue = OpScheduler.queuedChains()
            val diagnostics = store?.snapshot(includeOutputs = true).orEmpty()
                .filter { it.id != "application" }
            val diagById = diagnostics.associateBy { it.id }
            val activeStates = setOf("QUEUED", "RUNNING", "PAUSING", "PAUSED", "CANCELLING")
            val merged = LinkedHashMap<String, TaskCenterItem>()
            for (record in TaskKernel.list(80)) {
                val diag = diagById[record.id]
                val batch = diag?.text?.let { translationTaskReceipt(it, record.id) }
                val control = TaskCenterControls.state(record.id)
                val stored = batch?.status?.name?.let { state -> when (state) {
                    "COMPLETE" -> "SUCCESS"
                    "RUNNING", "QUEUED", "PAUSING" -> "INTERRUPTED"
                    else -> state
                } }
                val ownerState = control ?: record.state.name.takeIf {
                    it in setOf("FAILED", "CANCELLED", "PARTIAL_FAILURE", "INTERRUPTED", "SKIPPED", "RESOLVED", "SUCCESS")
                        && diag == null
                } ?: stored ?: control ?: record.state.name
                val state = if (ownerState == "RUNNING" && record.id in nativeQueue) "QUEUED" else ownerState
                val outputs = (record.outputs + diag?.outputs.orEmpty()).distinct()
                merged[record.id] = TaskCenterItem(
                    record.id, record.feature, state, outputs, batch, diag?.text.orEmpty(),
                    record.plan, record.steps, record.errorCode, record.errorDetail, record.retryOf, record.updatedAt,
                )
            }
            for (it in diagnostics) {
                if (it.id in merged) continue
                val control = TaskCenterControls.state(it.id)
                val batch = translationTaskReceipt(it.text, it.id)
                val stored = batch?.status?.name?.let { state -> when (state) {
                    "COMPLETE" -> "SUCCESS"
                    "RUNNING", "QUEUED", "PAUSING" -> "INTERRUPTED"
                    else -> state
                } }
                val ownerState = control ?: stored ?: it.status
                val state = if (ownerState == "RUNNING" && it.id in nativeQueue) "QUEUED" else ownerState
                merged[it.id] = TaskCenterItem(it.id, it.feature, state, it.outputs, batch, it.text)
            }
            val items = merged.values.sortedWith(
                compareBy<TaskCenterItem> { it.state !in activeStates }.thenByDescending { it.updatedAt }
            )
            val update = items to (store?.storageError != null)
            runFeatureOnUiThread {
                if (isFinishing || isDestroyed || !dialog.isShowing) return@runFeatureOnUiThread
                if (previous != update) {
                    body.removeAllViews()
                    if (update.second || items.isEmpty()) {
                        detailText.setText(if (update.second) R.string.diagnostics_storage_failed else R.string.task_center_empty)
                        body.addView(detailText)
                    }
                    for (item in items) {
                        body.addView(UuActionRow(this).apply {
                            bind(taskLabel(item), getString(R.string.task_center_row_detail, item.id, item.outputs.size) +
                                    item.batch?.let { "\n" + batchSummary(it) }.orEmpty(),
                                navigation = true) { showTaskReceipt(item, tab) }
                        })
                    }
                    previous = update
                }
                body.postDelayed(refresh, 1000)
            }
        }
    }
    rootDialogToTab(dialog, tab.tabId)
    dialog.window?.decorView?.setTag(R.id.taskCenterPanel, true)
    dialog.belowTabs { body.removeCallbacks(refresh) }
    dialog.show()
    body.post(refresh)
}

private fun MainActivity.showTaskReceipt(item: TaskCenterItem, tab: TabState) {
    val body = taskCenterForm()
    body.addView(TextView(this).apply {
        UuMetrics.text(this)
        setTextIsSelectable(true)
        text = getString(R.string.task_center_row_detail, item.id, item.outputs.size)
    })
    item.batch?.let { body.addView(TextView(this).apply { UuMetrics.text(this); text = batchReceiptText(it) }) }
    if (item.errorDetail != null || item.errorCode != null) {
        val errorText = listOfNotNull(item.errorCode, item.errorDetail).joinToString(" · ")
        body.addView(TextView(this).apply {
            UuMetrics.text(this)
            setTextColor(C["error"]!!)
            text = getString(R.string.task_center_step_error, errorText)
        })
    }
    if (item.plan.isNotEmpty()) body.addView(TextView(this).apply {
        UuMetrics.text(this)
        text = getString(R.string.task_center_step_plan, item.plan.joinToString(" → "))
    })
    if (item.steps.isNotEmpty()) {
        val lines = item.steps.takeLast(12).joinToString("\n") { step ->
            val mark = when (step.state) {
                "SUCCESS" -> "✓"; "FAILED" -> "✗"; "SKIPPED" -> "⏭"; "CANCELLED" -> "⏹"; "RUNNING" -> "▶"; else -> "•"
            }
            "$mark ${step.name}" + (step.detail?.takeIf { step.state == "FAILED" }?.let { " — ${it.take(120)}" } ?: "")
        }
        body.addView(TextView(this).apply {
            UuMetrics.text(this)
            text = getString(R.string.task_center_step_count, item.steps.size) + "\n" + lines
        })
    }
    if (item.retryOf != null) body.addView(TextView(this).apply {
        UuMetrics.text(this)
        text = getString(R.string.task_center_retry_of, item.retryOf)
    })
    var receiptDialog: AlertDialog? = null
    val canRetry = TaskKernel.canRetry(item.id)
    val recoverable = item.state in setOf("FAILED", "PARTIAL_FAILURE", "CANCELLED", "INTERRUPTED")
    if (canRetry || recoverable) {
        val recoverRow = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL }
        fun recoverButton(label: Int, action: () -> Unit) = UuButton(this).apply {
            actionStyle = ActionStyle.SECONDARY
            setText(label)
            setOnClickListener { action() }
        }
        if (canRetry) recoverRow.addView(recoverButton(R.string.task_center_retry) {
            featureThread(trace = null) {
                val started = TaskKernel.retry(item.id)
                runFeatureOnUiThread {
                    if (isFinishing || isDestroyed) return@runFeatureOnUiThread
                    UuNotice.makeText(this, getString(if (started) R.string.task_center_retry_started else R.string.task_center_recovery_unavailable), Toast.LENGTH_SHORT).show()
                }
            }
        }, LinearLayout.LayoutParams(WRAP, WRAP).apply { marginEnd = UuMetrics.px(this@showTaskReceipt, R.dimen.space_sm) })
        if (recoverable) recoverRow.addView(recoverButton(R.string.task_center_skip) {
            featureThread(trace = null) {
                val ok = TaskKernel.skip(item.id)
                runFeatureOnUiThread {
                    if (isFinishing || isDestroyed) return@runFeatureOnUiThread
                    UuNotice.makeText(this, getString(if (ok) R.string.task_center_skipped_toast else R.string.task_center_recovery_unavailable), Toast.LENGTH_SHORT).show()
                    if (ok) receiptDialog?.dismiss()
                }
            }
        }, LinearLayout.LayoutParams(WRAP, WRAP).apply { marginEnd = UuMetrics.px(this@showTaskReceipt, R.dimen.space_sm) })
        if (recoverable) recoverRow.addView(recoverButton(R.string.task_center_resolve) {
            val ok = TaskKernel.resolve(item.id, "manual-takeover")
            UuNotice.makeText(this, getString(if (ok) R.string.task_center_resolved_toast else R.string.task_center_recovery_unavailable), Toast.LENGTH_SHORT).show()
            if (ok) receiptDialog?.dismiss()
        })
        body.addView(recoverRow, LinearLayout.LayoutParams(MATCH, WRAP).apply {
            topMargin = UuMetrics.px(this@showTaskReceipt, R.dimen.space_sm)
        })
    }
    val reportText = buildString {
        append(taskLabel(item)).append('\n')
        append(getString(R.string.task_center_row_detail, item.id, item.outputs.size)).append('\n')
        item.batch?.let { append(batchReceiptText(it)).append('\n') }
        if (item.outputs.isNotEmpty()) {
            append(item.outputs.joinToString("\n")).append('\n')
        }
        append(item.text.trimEnd())
    }
    body.addView(UuButton(this).apply {
        actionStyle = ActionStyle.SECONDARY
        setText(R.string.task_center_copy_report)
        setOnClickListener {
            copyToClipboard(this@showTaskReceipt, reportText)
            UuNotice.makeText(this@showTaskReceipt, getString(R.string.task_center_report_copied), Toast.LENGTH_SHORT).show()
        }
    }, LinearLayout.LayoutParams(LinearLayout.LayoutParams.WRAP_CONTENT, LinearLayout.LayoutParams.WRAP_CONTENT).apply {
        topMargin = UuMetrics.px(this@showTaskReceipt, R.dimen.space_sm)
        bottomMargin = UuMetrics.px(this@showTaskReceipt, R.dimen.space_sm)
    })
    body.addView(UuActionRow(this).apply {
        bind(getString(R.string.diagnostics_title), navigation = true) { showDiagnostics(item.id, ownerTabId = tab.tabId) }
    })
    for (path in item.outputs) {
        body.addView(UuActionRow(this).apply {
            bind(visibleAgentText(File(path).name), getString(R.string.task_center_output_location), navigation = true) {
                openTaskOutput(path, tab, this)
            }
        })
    }
    val builder = UuDialogBuilder(this, keepChainOpen = false)
    builder.setTitle(taskLabel(item))
        .setView(UuScrollView(this).apply { addView(body) })
        .setNegativeButton(R.string.action_close, null)
    if (TaskCenterControls.canCancel(item.id)) {
        builder.setNeutralButton(R.string.task_center_stop) { _, _ ->
            UuDialogBuilder(this, keepChainOpen = false).setTitle(R.string.task_center_stop_confirm)
                .setMessage(item.id)
                .setNegativeButton(R.string.action_close, null)
                .setPositiveButton(R.string.action_confirm) { _, _ -> TaskCenterControls.cancel(item.id) }
                .show().keepTabsTappable()
        }
    }
    if (TaskCenterControls.canPause(item.id)) builder.setPositiveButton(R.string.translation_batch_pause) { _, _ -> TaskCenterControls.pause(item.id) }
    val dialog = builder.create()
    receiptDialog = dialog
    dialog.window?.decorView?.setTag(R.id.taskCenterPanel, true)
    rootDialogToTab(dialog, tab.tabId)
    dialog.keepTabsTappable()
    dialog.show()
}

private fun MainActivity.openTaskOutput(path: String, tab: TabState, anchor: View) {
    featureThread(trace = null) {
        val output = observedAttempt("task_output_lookup") {
            taskOutputInStorage(Environment.getExternalStorageDirectory(), path)
        }.getOrNull()
        val directory = output?.let { if (it.isDirectory) it else it.parentFile }
        runFeatureOnUiThread {
            if (isFinishing || isDestroyed || activeTab.tabId != tab.tabId || !anchor.isAttachedToWindow) {
                return@runFeatureOnUiThread
            }
            if (directory == null) {
                UuNotice.makeText(this, R.string.task_center_output_missing, Toast.LENGTH_LONG).show()
            } else {
                val ownerDialogs = rootedDialogs.filter { it.ownerTabId == tab.tabId }
                val taskDialogs = ownerDialogs.filter { it.dlg.window?.decorView?.getTag(R.id.taskCenterPanel) == true }
                val opensNewTab = ownerDialogs.any { it !in taskDialogs && it.dlg.isShowing }
                if (opensNewTab && tabs.size >= MainActivity.MAX_TABS) {
                    UuNotice.makeText(this, R.string.msg_max_tabs, Toast.LENGTH_SHORT).show()
                    return@runFeatureOnUiThread
                }
                taskDialogs.asReversed().forEach { it.dlg.dismiss() }
                if (opensNewTab) addTab(directory) else enterBrowserAt(tab, directory)
            }
        }
    }
}

private fun MainActivity.taskLabel(item: TaskCenterItem): String {
    val source = when {
        item.batch != null -> R.string.translation_batch_title
        item.feature.startsWith("workflow") -> R.string.task_center_workflow
        item.feature.startsWith("workspace") -> R.string.task_center_workspace
        item.feature.startsWith("plugin") -> R.string.task_center_plugin
        item.feature == "text_line_edit" -> R.string.line_edit_title
        item.feature in setOf("directory_compare", "uu_dircmp", "mcp_COMPARE_DIRECTORY") -> R.string.directory_title
        item.feature in setOf("localization_check", "uu_check", "mcp_LOCALIZATION_CHECK") -> R.string.localization_title
        item.feature.startsWith("agent_") -> R.string.agent_title
        item.feature.startsWith("mcp_") -> R.string.task_center_mcp
        item.feature.contains("extract") -> R.string.task_center_extract
        item.feature.contains("compress") || item.feature.contains("pack") -> R.string.task_center_pack
        else -> R.string.task_center_app
    }
    val state = when (item.state) {
        "QUEUED" -> R.string.task_center_queued
        "RUNNING" -> R.string.task_center_running
        "CANCELLING" -> R.string.task_center_cancelling
        "PAUSING" -> R.string.translation_batch_pausing
        "PAUSED" -> R.string.translation_batch_paused
        "SUCCESS" -> R.string.task_center_success
        "PARTIAL_FAILURE" -> R.string.task_center_partial
        "FAILED" -> R.string.task_center_failed
        "CANCELLED" -> R.string.msg_cancelled
        "SKIPPED" -> R.string.task_center_skipped
        "RESOLVED" -> R.string.task_center_resolved
        else -> R.string.task_center_interrupted
    }
    return getString(R.string.task_center_row, getString(source), getString(state))
}

private fun MainActivity.taskCenterForm() = LinearLayout(this).apply {
    orientation = LinearLayout.VERTICAL
    val inset = UuMetrics.px(context, R.dimen.space_md)
    setPadding(inset, 0, inset, inset)
}
