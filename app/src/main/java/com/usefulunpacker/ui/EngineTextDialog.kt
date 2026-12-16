package com.usefulunpacker

import android.app.AlertDialog
import android.graphics.Color
import android.graphics.drawable.ColorDrawable
import android.text.InputType
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.widget.BaseAdapter
import android.widget.LinearLayout
import android.widget.ListView
import android.widget.TextView
import androidx.core.widget.doAfterTextChanged
import java.io.File
import java.util.concurrent.CancellationException
import java.util.concurrent.atomic.AtomicBoolean

/**
 * Read-only engine text discovery. This dialog never edits a script and never
 * calls a model; it only maps plausible dialogue lines back to their physical
 * line or structured locator so the user can inspect them.
 */
internal fun MainActivity.showEngineTextExtraction(folder: File) {
    val ownerTabId = activeTab.tabId
    val cancelled = AtomicBoolean(false)
    val summary = TextView(this).apply {
        UuMetrics.text(this)
        setText(R.string.engine_text_loading)
    }
    val empty = TextView(this).apply {
        UuMetrics.text(this)
        gravity = Gravity.CENTER
        setText(R.string.engine_text_empty)
        visibility = View.GONE
    }
    val search = UuTextField(this).apply {
        setSingleLine(true)
        inputType = InputType.TYPE_CLASS_TEXT
        setHint(R.string.engine_text_search)
        visibility = View.GONE
    }
    val list = ListView(this).apply {
        isVerticalScrollBarEnabled = false
        isHorizontalScrollBarEnabled = false
        divider = ColorDrawable(Color.TRANSPARENT)
        dividerHeight = UuMetrics.px(this@showEngineTextExtraction, R.dimen.space_xs)
        visibility = View.GONE
    }
    val body = LinearLayout(this).apply {
        orientation = LinearLayout.VERTICAL
        val margin = UuMetrics.px(this@showEngineTextExtraction, R.dimen.space_lg)
        setPadding(margin, 0, margin, 0)
        addView(summary)
        addView(search, LinearLayout.LayoutParams(MATCH, WRAP).apply { topMargin = UuMetrics.px(this@showEngineTextExtraction, R.dimen.space_sm) })
        addView(list, LinearLayout.LayoutParams(MATCH, 0, 1f))
        addView(empty, LinearLayout.LayoutParams(MATCH, 0, 1f))
    }
    val dialog = UuDialogBuilder(this)
        .setTitle(R.string.engine_text_title)
        .setView(body)
        .setNegativeButton(R.string.action_close, null)
        .create()
    var report: EngineTextReport? = null
    var shown: List<EngineTextLine> = emptyList()

    fun kindLabel(kind: EngineTextKind): String = getString(when (kind) {
        EngineTextKind.DIALOGUE -> R.string.engine_text_kind_dialogue
        EngineTextKind.NAME -> R.string.engine_text_kind_name
        EngineTextKind.CHOICE -> R.string.engine_text_kind_choice
        EngineTextKind.EXISTING_TRANSLATION -> R.string.engine_text_kind_translation
    })

    fun editCopy(line: EngineTextLine) {
        val input = agentField(R.string.engine_text_edit_hint, 2000, line.text)
        val body = agentForm().apply { addView(input) }
        val editDialog = UuDialogBuilder(this, keepChainOpen = false)
            .setTitle(R.string.engine_text_edit_copy_title)
            .setMessage(R.string.engine_text_edit_notice)
            .setView(UuScrollView(this).apply { addView(body) })
            .setNegativeButton(R.string.action_cancel, null)
            .setPositiveButton(R.string.line_edit_save_copy, null)
            .create()
        editDialog.setOnShowListener {
            editDialog.getButton(AlertDialog.BUTTON_POSITIVE).setOnClickListener {
                val text = input.text?.toString().orEmpty()
                if (text.contains('\n') || text.contains('\r')) {
                    input.error = getString(R.string.engine_text_edit_single_line)
                    return@setOnClickListener
                }
                val button = editDialog.getButton(AlertDialog.BUTTON_POSITIVE)
                val cancel = editDialog.getButton(AlertDialog.BUTTON_NEGATIVE)
                button.isEnabled = false
                cancel.isEnabled = false
                input.isEnabled = false
                val scope = AppDiagnostics.enterIntent("engine_text_edit", newChain = true)
                try {
                featureThread {
                    var output: File? = null
                    var failure: AppFailure? = null
                    var reason: String? = null
                    try {
                        output = EngineTextExtractor.replaceCopy(folder, line, text)
                    } catch (e: Exception) {
                        reason = e.message
                        failure = AppDiagnostics.begin("engine_text_edit").fail(FailureCode.IO, "Engine text copy failed (${e.javaClass.simpleName})", notifyUser = false)
                    }
                    runFeatureOnUiThread {
                        if (isFinishing || isDestroyed) return@runFeatureOnUiThread
                        if (output != null) {
                            if (editDialog.isShowing) editDialog.dismiss()
                            UuNotice.makeText(this, getString(R.string.engine_text_saved, visibleAgentText(output.name)), android.widget.Toast.LENGTH_LONG).show()
                        } else if (editDialog.isShowing) {
                            button.isEnabled = true
                            cancel.isEnabled = true
                            input.isEnabled = true
                            input.error = getString(R.string.engine_text_edit_failed, reason ?: failure?.logId.orEmpty())
                        }
                    }
                }
                } finally {
                    AppDiagnostics.leaveIntent(scope)
                }
            }
        }
        rootDialogToTab(editDialog, ownerTabId)
        editDialog.keepTabsTappable()
        editDialog.show()
    }

    fun writeBack(line: EngineTextLine, onWritten: () -> Unit = {}) {
        val input = agentField(R.string.engine_text_edit_hint, 2000, line.text)
        val body = agentForm().apply { addView(input) }
        val writeDialog = UuDialogBuilder(this, keepChainOpen = false)
            .setTitle(R.string.engine_text_writeback_title)
            .setMessage(R.string.engine_text_writeback_notice)
            .setView(UuScrollView(this).apply { addView(body) })
            .setNegativeButton(R.string.action_cancel, null)
            .setPositiveButton(R.string.engine_text_writeback_confirm, null)
            .create()
        writeDialog.setOnShowListener {
            writeDialog.getButton(AlertDialog.BUTTON_POSITIVE).setOnClickListener {
                val text = input.text?.toString().orEmpty()
                if (text.contains('\n') || text.contains('\r')) {
                    input.error = getString(R.string.engine_text_edit_single_line)
                    return@setOnClickListener
                }
                val button = writeDialog.getButton(AlertDialog.BUTTON_POSITIVE)
                val cancel = writeDialog.getButton(AlertDialog.BUTTON_NEGATIVE)
                button.isEnabled = false
                cancel.isEnabled = false
                input.isEnabled = false
                val scope = AppDiagnostics.enterIntent("engine_text_writeback", newChain = true)
                try {
                    featureThread {
                        var result: EngineWriteBack? = null
                        var failure: AppFailure? = null
                        var reason: String? = null
                        try {
                            result = EngineTextExtractor.writeBack(folder, line, text)
                        } catch (e: Exception) {
                            reason = e.message
                            failure = AppDiagnostics.begin("engine_text_writeback").fail(
                                if (reason == "STALE_SOURCE") FailureCode.INVALID_RESULT else FailureCode.IO,
                                "Engine text write-back failed (${e.javaClass.simpleName})", notifyUser = false,
                            )
                        }
                        runFeatureOnUiThread {
                            if (isFinishing || isDestroyed) return@runFeatureOnUiThread
                            if (result != null) {
                                if (writeDialog.isShowing) writeDialog.dismiss()
                                onWritten()
                                UuNotice.makeText(this, getString(R.string.engine_text_writeback_saved, visibleAgentText(result.backup.name)),
                                    android.widget.Toast.LENGTH_LONG).show()
                            } else if (writeDialog.isShowing) {
                                button.isEnabled = true
                                cancel.isEnabled = true
                                input.isEnabled = true
                                input.error = getString(R.string.engine_text_writeback_failed, reason ?: failure?.logId.orEmpty())
                            }
                        }
                    }
                } finally {
                    AppDiagnostics.leaveIntent(scope)
                }
            }
        }
        rootDialogToTab(writeDialog, ownerTabId)
        writeDialog.keepTabsTappable()
        writeDialog.show()
    }

    fun detail(line: EngineTextLine) {
        val file = File(folder, line.path)
        val location = if (line.line > 0) getString(R.string.engine_text_line_label, line.line) else line.locator.orEmpty()
        val message = buildString {
            append(visibleAgentText(line.path))
            append('\n').append(location)
            line.speaker?.let { append('\n').append(getString(R.string.engine_text_speaker, visibleAgentText(it))) }
            append('\n').append(kindLabel(line.kind))
            append("\n\n").append(visibleAgentText(line.text, keepNewlines = true))
        }
        lateinit var detailDialog: AlertDialog
        val content = TextView(this).apply {
            UuMetrics.text(this)
            setTextIsSelectable(true)
            text = message
            setPadding(UuMetrics.px(this@showEngineTextExtraction, R.dimen.space_lg), UuMetrics.px(this@showEngineTextExtraction, R.dimen.space_md),
                UuMetrics.px(this@showEngineTextExtraction, R.dimen.space_lg), UuMetrics.px(this@showEngineTextExtraction, R.dimen.space_md))
        }
        val actions = UuActionBar(this).apply {
            addView(UuButton(this@showEngineTextExtraction).apply {
                actionStyle = ActionStyle.TEXT
                setText(R.string.engine_text_preview_source)
                setOnClickListener {
                    if (!file.isFile) return@setOnClickListener
                    detailDialog.dismiss()
                    showTextPreview(this@showEngineTextExtraction, file, if (line.line > 0) line.line else 0,
                        highlightQuery = if (line.line > 0) "" else line.text, showEdit = false)
                }
            })
            if (line.line > 0 && translationSourceEligible(file)) addView(UuButton(this@showEngineTextExtraction).apply {
                actionStyle = ActionStyle.TEXT
                setText(R.string.engine_text_open_workbench)
                setOnClickListener {
                    detailDialog.dismiss()
                    showTranslationAgent(file, line.encoding ?: "UTF-8", line.line)
                }
            })
            if (line.spanStart >= 0) addView(UuButton(this@showEngineTextExtraction).apply {
                actionStyle = ActionStyle.TEXT
                setText(R.string.line_edit_save_copy)
                setOnClickListener { editCopy(line) }
            })
            if (line.spanStart >= 0) addView(UuButton(this@showEngineTextExtraction).apply {
                actionStyle = ActionStyle.TEXT
                setText(R.string.engine_text_writeback)
                setOnClickListener { writeBack(line) { if (detailDialog.isShowing) detailDialog.dismiss() } }
            })
            addView(UuButton(this@showEngineTextExtraction).apply {
                actionStyle = ActionStyle.TEXT
                setText(R.string.engine_text_copy)
                setOnClickListener {
                    copyToClipboard(this@showEngineTextExtraction, line.text)
                    UuNotice.makeText(this@showEngineTextExtraction, R.string.engine_text_copied, android.widget.Toast.LENGTH_SHORT).show()
                }
            })
        }
        val body = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            addView(content, LinearLayout.LayoutParams(MATCH, WRAP))
            addView(UuHorizontalScrollView(this@showEngineTextExtraction).apply { addView(actions) })
        }
        detailDialog = UuDialogBuilder(this, keepChainOpen = false)
            .setTitle(R.string.engine_text_detail_title)
            .setView(UuScrollView(this).apply { addView(body) })
            .setNegativeButton(R.string.action_close, null)
            .create()
        rootDialogToTab(detailDialog, ownerTabId)
        detailDialog.keepTabsTappable()
        detailDialog.show()
    }

    val adapter = object : BaseAdapter() {
        override fun getCount(): Int = shown.size
        override fun getItem(position: Int): EngineTextLine = shown[position]
        override fun getItemId(position: Int): Long = position.toLong()
        override fun getView(position: Int, view: View?, parent: ViewGroup): View {
            val line = getItem(position)
            val location = if (line.line > 0) "${line.path}:${line.line}" else line.path
            val label = buildString {
                append(location)
                line.speaker?.let { append(" · ").append(it) }
                append(" · ").append(line.text.lineSequence().firstOrNull().orEmpty())
            }
            return (view as? UuChoiceCell ?: UuChoiceCell(parent.context)).apply {
                bind(label, listMode = true) { detail(line) }
            }
        }
    }
    list.adapter = adapter
    list.emptyView = empty

    fun applyFilter(query: String) {
        val all = report?.lines.orEmpty()
        val needle = query.trim()
        shown = if (needle.isEmpty()) all else all.filter { line ->
            line.text.contains(needle, ignoreCase = true) ||
                line.path.contains(needle, ignoreCase = true) ||
                line.speaker?.contains(needle, ignoreCase = true) == true
        }
        adapter.notifyDataSetChanged()
        if (all.isEmpty() || shown.isEmpty()) {
            empty.setText(if (all.isEmpty()) R.string.engine_text_empty else R.string.engine_text_no_match)
            empty.visibility = View.VISIBLE
            list.visibility = View.GONE
        } else {
            empty.visibility = View.GONE
            list.visibility = View.VISIBLE
        }
    }
    search.doAfterTextChanged { applyFilter(it?.toString().orEmpty()) }

    fun render(result: EngineTextReport) {
        report = result
        val counts = getString(R.string.engine_text_summary, result.engine, result.lines.size, result.filesScanned)
        val extra = buildList {
            if (result.truncated) add(getString(R.string.engine_text_truncated))
            if (result.skipped > 0) add(getString(R.string.engine_text_skipped, result.skipped))
            result.notes.forEach { code ->
                add(getString(when (code) {
                    "LARGE_FILE" -> R.string.engine_text_note_large
                    "MALFORMED_JSON" -> R.string.engine_text_note_malformed
                    else -> R.string.engine_text_note_malformed
                }))
            }
        }
        summary.text = (listOf(counts) + extra).joinToString("\n")
        search.visibility = if (result.lines.isEmpty()) View.GONE else View.VISIBLE
        applyFilter("")
    }

    rootDialogToTab(dialog, ownerTabId)
    dialog.belowTabs(fillViewport = true, also = { cancelled.set(true) })
    dialog.show()

    val scope = AppDiagnostics.enterIntent("engine_text_extract", newChain = true)
    val step = AppDiagnostics.begin("extract_engine_text")
    try {
    featureThread {
        val result = try {
            EngineTextExtractor.extract(folder) { cancelled.get() || Thread.currentThread().isInterrupted }.also {
                step.note("engine=${it.engine} files=${it.filesScanned} lines=${it.lines.size} truncated=${it.truncated}")
                step.success()
            }
        } catch (_: CancellationException) {
            step.cancelled()
            null
        } catch (e: Exception) {
            val failure = step.fail(FailureCode.IO, "Engine text extraction failed (${e.javaClass.simpleName})", notifyUser = false)
            runFeatureOnUiThread {
                if (isFinishing || isDestroyed) return@runFeatureOnUiThread
                summary.setText(getString(R.string.engine_text_failed, failure.logId))
                empty.setText(R.string.engine_text_empty)
                empty.visibility = View.VISIBLE
                UuNotice.failure(this, getString(R.string.engine_text_failed, failure.logId), android.widget.Toast.LENGTH_LONG).show()
            }
            null
        }
        if (result == null) return@featureThread
        runFeatureOnUiThread {
            if (isFinishing || isDestroyed) return@runFeatureOnUiThread
            if (!dialog.isShowing || cancelled.get()) return@runFeatureOnUiThread
            render(result)
        }
    }
    } finally {
        AppDiagnostics.leaveIntent(scope)
    }
}
