package com.usefulunpacker

import android.app.AlertDialog
import android.os.Environment
import android.view.View
import android.widget.LinearLayout
import android.widget.TextView
import android.widget.Toast
import com.usefulunpacker.archive.OpScheduler
import java.io.File
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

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
    val source: String = "UI",
    val workspace: String? = null,
    val etaMs: Long? = null,
)

internal fun MainActivity.showTaskCenter() {
    val tab = activeTab
    var stateFilter = ""
    var sourceFilter = ""
    var workspaceFilter = ""
    val summary = TextView(this).apply {
        UuMetrics.text(this)
        setPadding(UuMetrics.px(this@showTaskCenter, R.dimen.space_lg), UuMetrics.px(this@showTaskCenter, R.dimen.space_sm),
            UuMetrics.px(this@showTaskCenter, R.dimen.space_lg), UuMetrics.px(this@showTaskCenter, R.dimen.space_xs))
    }
    val controls = UuActionBar(this)
    val filterSource = UuButton(this).apply { actionStyle = ActionStyle.TEXT; setText(R.string.task_center_filter_source) }
    val filterState = UuButton(this).apply { actionStyle = ActionStyle.TEXT; setText(R.string.task_center_filter_state) }
    val filterWorkspace = UuButton(this).apply { actionStyle = ActionStyle.TEXT; setText(R.string.task_center_filter_workspace) }
    val exportAll = UuButton(this).apply { actionStyle = ActionStyle.TEXT; setText(R.string.task_center_export_report) }
    val clearHistory = UuButton(this).apply { actionStyle = ActionStyle.TEXT; setText(R.string.task_center_clear_history) }
    controls.addView(filterSource)
    controls.addView(filterState)
    controls.addView(filterWorkspace)
    controls.addView(exportAll)
    controls.addView(clearHistory)
    val controlScroll = UuHorizontalScrollView(this).apply { addView(controls) }
    val body = taskCenterForm()
    val scroll = UuScrollView(this).apply { addView(body) }
    val outer = LinearLayout(this).apply {
        orientation = LinearLayout.VERTICAL
        addView(summary)
        addView(controlScroll)
        addView(scroll, LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, 0, 1f))
    }
    val dialog = UuDialogBuilder(this, keepChainOpen = false).setTitle(R.string.task_center_title)
        .setView(outer)
        .setNegativeButton(R.string.action_close, null).create()
    val detailText = TextView(this).apply { UuMetrics.text(this); setText(R.string.task_center_loading) }
    body.addView(detailText)
    lateinit var refresh: Runnable
    var previous: Pair<List<TaskCenterItem>, Boolean>? = null
    var currentVisible: List<TaskCenterItem> = emptyList()
    val knownWorkspaces = java.util.concurrent.atomic.AtomicReference<List<String>>(emptyList())

    fun updateFilterLabels() {
        filterSource.text = getString(R.string.task_center_filter_source) + " · " +
            (if (sourceFilter.isEmpty()) getString(R.string.task_center_filter_all) else sourceLabel(sourceFilter))
        filterState.text = getString(R.string.task_center_filter_state) + " · " +
            stateLabelForFilter(stateFilter).takeIf { it.isNotEmpty() }?.let { label ->
                label
            } ?: getString(R.string.task_center_filter_all)
        filterWorkspace.text = getString(R.string.task_center_filter_workspace) + " · " +
            workspaceFilter.takeIf { it.isNotEmpty() }?.let { File(it).name.ifBlank { it } }
                .orEmpty().ifEmpty { getString(R.string.task_center_filter_all) }
    }
    updateFilterLabels()

    fun chooseFilter(title: Int, labels: Array<String>, values: Array<String>, current: String, onPick: (String) -> Unit) {
        val idx = values.indexOf(current).coerceAtLeast(0)
        UuDialogBuilder(this).setTitle(title)
            .setSingleChoiceItems(labels, idx) { d, which ->
                d.dismiss()
                onPick(values[which])
                updateFilterLabels()
                body.removeCallbacks(refresh)
                body.post(refresh)
            }
            .setNegativeButton(R.string.action_close, null)
            .show().also { it.keepTabsTappable() }
    }

    filterSource.setOnClickListener {
        val values = arrayOf("") + TaskSource.entries.map { it.name }.toTypedArray()
        val labels = arrayOf(getString(R.string.task_center_filter_all)) + TaskSource.entries.map { sourceLabel(it.name) }.toTypedArray()
        chooseFilter(R.string.task_center_filter_source, labels, values, sourceFilter) { sourceFilter = it }
    }
    filterState.setOnClickListener {
        val states = listOf("QUEUED", "RUNNING", "PAUSED", "PAUSING", "SUCCESS", "PARTIAL_FAILURE", "FAILED",
            "CANCELLED", "INTERRUPTED", "SKIPPED", "RESOLVED")
        val values = (listOf("") + states).toTypedArray()
        val labels = (listOf(getString(R.string.task_center_filter_all)) + states.map { stateLabelForFilter(it) }).toTypedArray()
        chooseFilter(R.string.task_center_filter_state, labels, values, stateFilter) { stateFilter = it }
    }
    filterWorkspace.setOnClickListener {
        val workspaces = knownWorkspaces.get()
        val values = (listOf("") + workspaces).toTypedArray()
        val labels = (listOf(getString(R.string.task_center_filter_all)) + workspaces.map { workspace ->
            File(workspace).name.ifBlank { workspace }
        }).toTypedArray()
        chooseFilter(R.string.task_center_filter_workspace, labels, values, workspaceFilter) { workspaceFilter = it }
    }
    exportAll.setOnClickListener {
        val items = currentVisible
        val report = buildString {
            items.forEach { item ->
                append(taskReportText(item)).append("\n").append("-".repeat(40)).append("\n")
            }
        }.trimEnd()
        if (report.isBlank()) {
            UuNotice.makeText(this, getString(R.string.task_center_empty), Toast.LENGTH_SHORT).show()
            return@setOnClickListener
        }
        val project = WorkspaceProject.findFor(tab.currentDir)?.takeIf { it.root.isDirectory }
        if (project != null) {
            val stamp = SimpleDateFormat("yyyyMMdd-HHmmss", Locale.US).format(Date())
            val out = File(project.artifactsDir, "task-report-$stamp.txt")
            try {
                if (!project.artifactsDir.isDirectory) project.artifactsDir.mkdirs()
                out.writeText(report, Charsets.UTF_8)
                UuNotice.makeText(this, getString(R.string.task_center_export_done, out.absolutePath), Toast.LENGTH_LONG).show()
                return@setOnClickListener
            } catch (_: Exception) { }
        }
        copyToClipboard(this, report)
        UuNotice.makeText(this, getString(R.string.task_center_report_copied), Toast.LENGTH_SHORT).show()
    }
    clearHistory.setOnClickListener {
        UuDialogBuilder(this, keepChainOpen = false).setTitle(R.string.task_center_clear_history)
            .setMessage(R.string.task_center_clear_confirm)
            .setNegativeButton(R.string.action_cancel, null)
            .setPositiveButton(R.string.action_confirm) { _, _ ->
                featureThread(trace = null) {
                    val removed = TaskKernel.clearFinished()
                    runFeatureOnUiThread {
                        if (isFinishing || isDestroyed) return@runFeatureOnUiThread
                        UuNotice.makeText(this, getString(R.string.task_center_clear_done, removed), Toast.LENGTH_SHORT).show()
                        body.removeCallbacks(refresh)
                        body.post(refresh)
                    }
                }
            }
            .show().also { it.keepTabsTappable() }
    }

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
            val kernelJson = TaskKernel.listJson(limit = 200)
            val kernelTasks = kernelJson.optJSONArray("tasks")
            val etaById = HashMap<String, Long>()
            val kernelSourceById = HashMap<String, String>()
            val kernelWorkspaceById = HashMap<String, String?>()
            if (kernelTasks != null) for (i in 0 until kernelTasks.length()) {
                val t = kernelTasks.optJSONObject(i) ?: continue
                val id = t.optString("id")
                if (id.isEmpty()) continue
                if (t.has("etaMs")) etaById[id] = t.optLong("etaMs")
                kernelSourceById[id] = t.optString("source", "UI")
                kernelWorkspaceById[id] = if (t.has("workspace") && !t.isNull("workspace")) t.optString("workspace") else null
            }
            val merged = LinkedHashMap<String, TaskCenterItem>()
            for (record in TaskKernel.list(200)) {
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
                    record.source.name, record.workspace, etaById[record.id],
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
                merged[it.id] = TaskCenterItem(
                    it.id, it.feature, state, it.outputs, batch, it.text,
                    source = kernelSourceById[it.id] ?: TaskKernel.inferSource(it.feature).name,
                    workspace = kernelWorkspaceById[it.id],
                    etaMs = etaById[it.id],
                )
            }
            val all = merged.values.sortedWith(
                compareBy<TaskCenterItem> { it.state !in activeStates }.thenByDescending { it.updatedAt }
            )
            knownWorkspaces.set(all.mapNotNull { it.workspace }.distinct().sorted())
            val items = all.filter { item ->
                (stateFilter.isEmpty() || item.state == stateFilter) &&
                    (sourceFilter.isEmpty() || item.source == sourceFilter) &&
                    (workspaceFilter.isEmpty() || item.workspace == workspaceFilter)
            }
            val update = Triple(items, store?.storageError != null, kernelJson.optInt("activeCount"))
            runFeatureOnUiThread {
                if (isFinishing || isDestroyed || !dialog.isShowing) return@runFeatureOnUiThread
                currentVisible = items
                val avg = kernelJson.optLong("averageDurationMs")
                summary.text = getString(R.string.task_center_summary, update.third, items.size,
                    if (avg > 0) avg else 0L)
                if (previous?.first != update.first || previous?.second != update.second) {
                    body.removeAllViews()
                    if (update.second || items.isEmpty()) {
                        body.addView(detailText)
                        detailText.setText(if (update.second) R.string.diagnostics_storage_failed else R.string.task_center_empty)
                    }
                    for (item in items) {
                        val detail = buildString {
                            append(getString(R.string.task_center_row_detail, item.id, item.outputs.size))
                            append("\n").append(getString(R.string.task_center_row_source,
                                sourceLabel(item.source), stateLabelForFilter(item.state)))
                            if (!item.workspace.isNullOrBlank()) append("\n").append(File(item.workspace!!).name)
                            item.etaMs?.takeIf { item.state == "QUEUED" }?.let {
                                append("\n").append(getString(R.string.task_center_eta, (it / 1000).coerceAtLeast(1)))
                            }
                            item.batch?.let { append("\n").append(batchSummary(it)) }
                        }
                        body.addView(UuActionRow(this).apply {
                            bind(taskLabel(item), detail, navigation = true) { showTaskReceipt(item, tab) }
                        })
                    }
                    previous = update.first to update.second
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

private fun MainActivity.stateLabelForFilter(state: String): String = when (state) {
    "" -> ""
    "QUEUED" -> getString(R.string.task_center_queued)
    "RUNNING" -> getString(R.string.task_center_running)
    "PAUSING" -> getString(R.string.translation_batch_pausing)
    "PAUSED" -> getString(R.string.translation_batch_paused)
    "SUCCESS" -> getString(R.string.task_center_success)
    "PARTIAL_FAILURE" -> getString(R.string.task_center_partial)
    "FAILED" -> getString(R.string.task_center_failed)
    "CANCELLED" -> getString(R.string.msg_cancelled)
    "INTERRUPTED" -> getString(R.string.task_center_interrupted)
    "SKIPPED" -> getString(R.string.task_center_skipped)
    "RESOLVED" -> getString(R.string.task_center_resolved)
    else -> state
}

private fun MainActivity.sourceLabel(source: String): String = getString(when (source) {
    "UI" -> R.string.task_center_source_ui
    "CLI" -> R.string.task_center_source_cli
    "MCP" -> R.string.task_center_source_mcp
    "AGENT" -> R.string.task_center_source_agent
    "UUT" -> R.string.task_center_source_uut
    else -> R.string.task_center_source_system
})

private fun MainActivity.taskReportText(item: TaskCenterItem): String = buildString {
    append(taskLabel(item)).append('\n')
    append(getString(R.string.task_center_row_detail, item.id, item.outputs.size)).append('\n')
    append(sourceLabel(item.source)).append(" · ").append(item.state)
    item.workspace?.takeIf { it.isNotBlank() }?.let { append(" · ").append(it) }
    append('\n')
    if (item.errorDetail != null || item.errorCode != null) {
        append(getString(R.string.task_center_step_error,
            listOfNotNull(item.errorCode, item.errorDetail).joinToString(" · "))).append('\n')
    }
    if (item.plan.isNotEmpty()) append(getString(R.string.task_center_step_plan, item.plan.joinToString(" → "))).append('\n')
    if (item.steps.isNotEmpty()) {
        append(getString(R.string.task_center_step_count, item.steps.size)).append('\n')
        for (step in item.steps) {
            append(step.state).append(' ').append(step.name)
            step.detail?.takeIf { it.isNotBlank() }?.let { append(" — ").append(it.take(160)) }
            append('\n')
        }
    }
    if (item.retryOf != null) append(getString(R.string.task_center_retry_of, item.retryOf)).append('\n')
    item.batch?.let { append(batchReceiptText(it)).append('\n') }
    if (item.outputs.isNotEmpty()) append(item.outputs.joinToString("\n")).append('\n')
    append(item.text.trimEnd())
}

private fun MainActivity.showTaskReceipt(item: TaskCenterItem, tab: TabState) {
    val body = taskCenterForm()
    body.addView(TextView(this).apply {
        UuMetrics.text(this)
        setTextIsSelectable(true)
        text = getString(R.string.task_center_row_detail, item.id, item.outputs.size) + "\n" +
            getString(R.string.task_center_row_source, sourceLabel(item.source), stateLabelForFilter(item.state))
    })
    if (!item.workspace.isNullOrBlank()) body.addView(TextView(this).apply {
        UuMetrics.text(this)
        text = item.workspace
        setTextIsSelectable(true)
    })
    if (item.state == "QUEUED") item.etaMs?.let { eta ->
        body.addView(TextView(this).apply {
            UuMetrics.text(this)
            text = getString(R.string.task_center_eta, (eta / 1000).coerceAtLeast(1))
        })
    }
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
        val stepsView = TextView(this).apply {
            UuMetrics.text(this)
            setTextIsSelectable(true)
            val lines = item.steps.joinToString("\n") { step ->
                val mark = when (step.state) {
                    "SUCCESS" -> "✓"; "FAILED" -> "✗"; "SKIPPED" -> "⏭"; "CANCELLED" -> "⏹"; "RUNNING" -> "▶"; else -> "•"
                }
                "$mark ${step.name}" + (step.detail?.takeIf { it.isNotBlank() }?.let { " — ${it.take(160)}" } ?: "")
            }
            text = getString(R.string.task_center_step_count, item.steps.size) + "\n" + lines
            visibility = View.GONE
        }
        body.addView(stepsView)
        body.addView(UuButton(this).apply {
            actionStyle = ActionStyle.TEXT
            setText(R.string.task_center_steps_show)
            setOnClickListener {
                val show = stepsView.visibility != View.VISIBLE
                stepsView.visibility = if (show) View.VISIBLE else View.GONE
                setText(if (show) R.string.task_center_steps_hide else R.string.task_center_steps_show)
            }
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
            val noteField = UuTextField(this).apply { setSingleLine(true); setHint(R.string.task_center_resolve_hint) }
            UuDialogBuilder(this, keepChainOpen = false).setTitle(R.string.task_center_resolve)
                .setMessage(getString(R.string.task_center_resolve_note, item.id))
                .setView(noteField)
                .setNegativeButton(R.string.action_cancel, null)
                .setPositiveButton(R.string.action_confirm) { _, _ ->
                    val note = noteField.text?.toString()?.trim().orEmpty().ifBlank { "manual-takeover" }
                    val ok = TaskKernel.resolve(item.id, note)
                    UuNotice.makeText(this, getString(if (ok) R.string.task_center_resolved_toast else R.string.task_center_recovery_unavailable), Toast.LENGTH_SHORT).show()
                    if (ok) receiptDialog?.dismiss()
                }
                .show().also { it.keepTabsTappable() }
        })
        body.addView(recoverRow, LinearLayout.LayoutParams(MATCH, WRAP).apply {
            topMargin = UuMetrics.px(this@showTaskReceipt, R.dimen.space_sm)
        })
    }
    val reportText = taskReportText(item)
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
