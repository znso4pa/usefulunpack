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

    fun detail(line: EngineTextLine) {
        val location = if (line.line > 0) getString(R.string.engine_text_line_label, line.line) else line.locator.orEmpty()
        val message = buildString {
            append(visibleAgentText(line.path))
            append('\n').append(location)
            line.speaker?.let { append('\n').append(getString(R.string.engine_text_speaker, visibleAgentText(it))) }
            append('\n').append(kindLabel(line.kind))
            append("\n\n").append(visibleAgentText(line.text, keepNewlines = true))
        }
        val detailDialog = UuDialogBuilder(this, keepChainOpen = false)
            .setTitle(R.string.engine_text_detail_title)
            .setMessage(message)
            .setNegativeButton(R.string.action_close, null)
            .setNeutralButton(R.string.engine_text_copy, null)
            .apply {
                if (line.line > 0) setPositiveButton(R.string.engine_text_preview_source, null)
            }
            .create()
        detailDialog.setButton(AlertDialog.BUTTON_NEUTRAL, getString(R.string.engine_text_copy)) { _, _ ->
            copyToClipboard(this, line.text)
            UuNotice.makeText(this, R.string.engine_text_copied, android.widget.Toast.LENGTH_SHORT).show()
        }
        if (line.line > 0) {
            detailDialog.setButton(AlertDialog.BUTTON_POSITIVE, getString(R.string.engine_text_preview_source)) { _, _ ->
                val file = File(folder, line.path)
                if (file.isFile) showTextPreview(this, file, line.line, showEdit = false)
            }
        }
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
