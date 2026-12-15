package com.usefulunpacker

import android.text.InputType
import android.view.View
import android.widget.FrameLayout
import android.widget.LinearLayout
import android.widget.TextView
import androidx.core.view.doOnNextLayout
import androidx.core.view.ViewCompat
import androidx.core.view.WindowInsetsCompat
import androidx.core.view.isVisible
import androidx.core.widget.doAfterTextChanged
import androidx.recyclerview.widget.LinearLayoutManager
import androidx.recyclerview.widget.RecyclerView

/** The translation table replaces the conversation viewport, never the tab strip or dialog host. */
internal class TranslationWorkspaceView(
    private val activity: MainActivity,
    val draft: TranslationDraft,
    private val onChanged: () -> Unit,
    private val onTranslate: () -> Unit,
    private val onSave: () -> Unit,
    private val onInstructions: () -> Unit,
    private val onCancel: () -> Unit,
    private val onBatch: () -> Unit,
    private val batchPhase: () -> String?,
    private val sectionPreview: Boolean = false,
) : LinearLayout(activity) {
    private var generating = false
    private var cancellable = false
    private fun canEdit() = !generating || cancellable
    private fun canOpenBatch() = !generating || batchPhase()!=null
    private var writingRange = false
    private var showingPreview = false
    private var showingReview = false
    private var closing = false
    private var compactChrome = false
    private var previewGeneration = 0L
    private var checkingRevision: Long? = null
    private var checkCancellation: java.util.concurrent.atomic.AtomicBoolean? = null
    private data class CachedRow(val version: Long, val findings: List<TranslationFindingCode>)
    private val rowChecks = mutableMapOf<Int, CachedRow>()
    private val summary = lineLabel(activity, "", R.color.text_secondary).apply { maxLines = 2; ellipsize = android.text.TextUtils.TruncateAt.END }
    private val agreed = UuSwitch(activity)
    private val acknowledgement = UuToggleRow(activity).apply { bind(activity.getString(R.string.translation_ack), agreed) }
    private val first = UuTextField(activity).apply { inputType = InputType.TYPE_CLASS_NUMBER; setText("1"); setHint(R.string.translation_start); contentDescription = activity.getString(R.string.translation_start) }
    private val count = UuTextField(activity).apply { inputType = InputType.TYPE_CLASS_NUMBER; setText(minOf(8, draft.document.size).toString()); setHint(R.string.translation_count); contentDescription = activity.getString(R.string.translation_count) }
    private fun button(label: Int, action: () -> Unit) = UuButton(activity).apply { actionStyle = ActionStyle.TEXT; setText(label); setOnClickListener { action() } }
    private val next = button(R.string.translation_next) {
        safely {
            val (start, size) = range()
            val nextRow = start + size
            if (nextRow >= draft.document.size) throw TranslationProblem("END_OF_FILE")
            locateRows(nextRow, minOf(size, draft.document.size - nextRow))
        }
    }
    private val generate = button(R.string.translation_generate) {
        if (generating) { if (cancellable) onCancel() }
        else safely { if (!agreed.isChecked) throw TranslationProblem("CONFIRM_PLAIN_TEXT"); range(); onTranslate() }
    }.apply { actionStyle = ActionStyle.PRIMARY }
    private val rangeBar = UuActionBar(activity).apply {
        val fields = UuActionBar(activity).apply {
            val width = UuMetrics.px(activity, R.dimen.touch_target) + UuMetrics.px(activity, R.dimen.space_xl)
            addView(lineLabel(activity, activity.getString(R.string.translation_start_short), R.color.text_secondary))
            addView(first, LayoutParams(width, WRAP).apply {
                marginStart = UuMetrics.px(activity, R.dimen.space_xs); marginEnd = UuMetrics.px(activity, R.dimen.space_sm)
            })
            addView(lineLabel(activity, activity.getString(R.string.translation_count_short), R.color.text_secondary))
            addView(count, LayoutParams(width, WRAP).apply { marginStart = UuMetrics.px(activity, R.dimen.space_xs) })
        }
        addView(UuHorizontalScrollView(activity).apply { addView(fields) }, LayoutParams(0, WRAP, 1f))
        addView(next); addView(generate)
    }

    private val check = button(R.string.translation_check) { if (showingReview) returnToTable() else runCheck() }
    private val batchRow = UuActionRow(activity).apply { maxLines=2; ellipsize=android.text.TextUtils.TruncateAt.END; isVisible=false }
    private val summaryBar = UuActionBar(activity).apply { addView(summary, LayoutParams(0, WRAP, 1f));addView(batchRow,LayoutParams(0,WRAP,1f)); addView(check) }
    private val undo = button(R.string.translation_undo) { if(canEdit()) safely { clearFocus(); draft.undo(); changed() } }
    private fun resetAll() {
        if(!canEdit()) return
        val revision = draft.revision
        UuDialogBuilder(activity, keepChainOpen = false).setTitle(R.string.translation_reset_all)
            .setMessage(R.string.translation_reset_notice).setNegativeButton(R.string.action_cancel, null)
            .setPositiveButton(R.string.action_confirm) { _, _ ->
                safely {
                    if (!canEdit()) throw TranslationProblem("DRAFT_BUSY")
                    clearFocus()
                    draft.reset(expectedVersion = revision)
                    changed()
                }
            }.show()
    }
    private val preview = button(R.string.translation_preview) { userIntent("translation_preview") { safely { preview() } } }
    private val save = button(R.string.line_edit_save_copy, onSave).apply { actionStyle = ActionStyle.SECONDARY }
    private val more = UuIconButton(activity).apply {
        setImageResource(R.drawable.ic_overflow); contentDescription = activity.getString(R.string.translation_options)
        setOnClickListener { UuPopupMenu(activity, this).apply {
            action(2, R.string.translation_batch_title, canOpenBatch()) { onBatch() }
            action(3, R.string.translation_next_review, !generating) { navigate(TranslationRowTarget.NEEDS_REVIEW) }
            action(4, R.string.translation_next_unprocessed, !generating) { navigate(TranslationRowTarget.UNPROCESSED) }
            action(6, R.string.translation_memory_title, !generating) { safely { activity.showTranslationMemory(draft,range(),{isAttachedToWindow && !generating}) {changed()} } }
            action(5, R.string.translation_project_title, !generating) { activity.showTranslationRules(draft, {isAttachedToWindow && !generating}) {changed()} }
            action(0, R.string.translation_instructions) { onInstructions() }
            action(1, R.string.translation_reset_all, canEdit() && draft.canResetAll()) { resetAll() }
        }.show() }
    }
    private val actions = UuActionBar(activity).apply {
        addView(undo); addView(preview)
        addView(View(activity), LayoutParams(0, 1, 1f))
        addView(save); addView(more)
    }
    private val columns = lineColumns(activity, lineLabel(activity, activity.getString(R.string.translation_original), R.color.text_secondary),
        lineLabel(activity, activity.getString(R.string.translation_target), R.color.accent)).apply {
        val p = UuMetrics.px(activity, R.dimen.space_xs)
        setPadding(0, p, 0, p)
    }
    private val adapter = LineEditAdapter(activity, draft.document, emptyMap(), { null }, { row, _, text ->
        safely { draft.edit(row, text); onChanged(); refresh(false) }
    }, draft::value, null, ::inSection, ::rowStatus, { row, anchor -> showRowActions(row, anchor) },
        canEdit = ::canEdit, canEditRow = { row -> !sectionPreview || inSection(row) })
    private val table = RecyclerView(activity).apply {
        layoutManager = LinearLayoutManager(activity); itemAnimator = null
        isVerticalScrollBarEnabled = false; isHorizontalScrollBarEnabled = false
        adapter = this@TranslationWorkspaceView.adapter
    }
    private val previewText = TextView(activity).apply { UuMetrics.text(this); setTextIsSelectable(true) }
    private val previewScroll = UuScrollView(activity).apply { addView(previewText); isVisible = false }
    private val reader = if (sectionPreview) TranslationSectionReader(activity, ::editPreviewRow).apply { isVisible = false } else null
    private val review = TranslationReviewView(activity, { profile ->
        safely { draft.setProfile(profile); onChanged(); rowChecks.clear(); adapter.notifyItemRangeChanged(0, adapter.itemCount); runCheck() }
    }, { runCheck() }, { row -> locateRows(row,1) }).apply { isVisible = false }
    init {
        orientation = VERTICAL
        if (sectionPreview) id = R.id.translationWorkbenchEditor
        setBackgroundColor(activity.getColor(R.color.bg_surface_dark))
        val gap = UuMetrics.px(activity, R.dimen.space_sm)
        setPadding(gap, 0, gap, 0)
        addView(summaryBar); addView(acknowledgement); addView(rangeBar); addView(columns)
        addView(FrameLayout(activity).apply {
            addView(table, FrameLayout.LayoutParams(MATCH, MATCH)); addView(previewScroll, FrameLayout.LayoutParams(MATCH, MATCH)); addView(review, FrameLayout.LayoutParams(MATCH, MATCH))
            reader?.let { addView(it, FrameLayout.LayoutParams(MATCH, MATCH)) }
        }, LayoutParams(MATCH, 0, 1f))
        addView(actions)
        agreed.setOnCheckedChangeListener { _, _ -> refresh(false) }
        first.doAfterTextChanged { updateRangeFromInput() }
        count.doAfterTextChanged { updateRangeFromInput() }
        refresh(false)
    }
    // Keep the fields responsive while the user types a multi-digit physical line.
    private val scrollToTypedRange = Runnable {
        if (table.isShown && !showingReview && !showingPreview) validRange()?.let { table.scrollToPosition(it.first) }
    }

    private fun updateRangeFromInput() {
        if (writingRange) return
        removeCallbacks(scrollToTypedRange)
        if (sectionPreview) previewGeneration++
        val previous = draft.selection()
        rememberSection()
        if (sectionPreview) {
            if (showingPreview) returnToTable()
            refresh(false)
            if (previous != null) adapter.notifyItemRangeChanged(previous.first, previous.count)
            else adapter.notifyItemRangeChanged(0, minOf(8, draft.document.size))
            validRange()?.let { (start, size) -> adapter.notifyItemRangeChanged(start, size) }
        } else refresh()
        if (validRange() != null) postDelayed(scrollToTypedRange, 250)
    }

    fun begin(changed: () -> Unit): TranslationTurn {
        if(generating) throw TranslationProblem("DRAFT_BUSY")
        if (!agreed.isChecked) throw TranslationProblem("CONFIRM_PLAIN_TEXT")
        val (start, size) = range()
        return draft.begin(start, size, changed)
    }
    fun batchWindow(): Pair<Int,Int> {
        if(!canOpenBatch()) throw TranslationProblem("DRAFT_BUSY")
        if (!agreed.isChecked) throw TranslationProblem("CONFIRM_PLAIN_TEXT")
        return range()
    }
    fun revealOutputIssue(issue: LineEditIssue) {
        returnToTable()
        table.scrollToPosition(issue.row)
    }
    fun locateRows(start: Int, size: Int) {
        if(generating) return
        safely {
            if(start !in 0 until draft.document.size || size !in 1..8 || start+size>draft.document.size) throw TranslationProblem("INVALID_RANGE")
            clearFocus();returnToTable()
            writingRange=true
            try {first.setText((start+1).toString());count.setText(size.toString())} finally {writingRange=false}
            rememberSection()
            refresh();table.scrollToPosition(start)
        }
    }
    private fun navigate(target: TranslationRowTarget, after: Int=(first.text.toString().toIntOrNull() ?: 1)-1) {
        if(generating) return
        val row=draft.findNextRow(after.coerceIn(-1,draft.document.size-1),target)
        if(row!=null) locateRows(row,1)
        else UuNotice.makeText(activity,if(target==TranslationRowTarget.NEEDS_REVIEW) R.string.translation_no_pending_review else R.string.translation_no_unprocessed,
            android.widget.Toast.LENGTH_SHORT).show()
    }
    fun showBatchProgress(value: TranslationBatchCheckpoint) {
        val oldStart=(first.text.toString().toIntOrNull() ?: 1)-1
        val oldCount=count.text.toString().toIntOrNull() ?: 0
        if(value.lastCount>0) {
            writingRange=true
            try {
                val start=(value.lastStart+1).toString();val size=value.lastCount.toString()
                if(first.text.toString()!=start) first.setText(start)
                if(count.text.toString()!=size) count.setText(size)
            } finally {writingRange=false}
            rememberSection()
            if(oldStart>=0 && oldCount>0 && oldStart+oldCount<=draft.document.size) adapter.notifyItemRangeChanged(oldStart,oldCount)
            adapter.notifyItemRangeChanged(value.lastStart,value.lastCount)
            if(!table.hasFocus()) table.scrollToPosition(value.lastStart)
        }
        refresh(false)
    }
    private fun typedStart() = first.text.toString().toIntOrNull()?.takeIf { it > 0 }?.minus(1) ?: -1

    private fun validRange(): Pair<Int, Int>? {
        val from = typedStart()
        val size = count.text.toString().toIntOrNull() ?: return null
        return (from to size).takeIf { size in 1..TranslationSelection.availableRows(from, draft.document.size) }
    }

    private fun range(): Pair<Int, Int> = validRange() ?: throw TranslationProblem("INVALID_RANGE")

    private fun inSection(row: Int): Boolean {
        val (from, size) = validRange() ?: return false
        return row in from until from + size
    }

    private fun rememberSection() {
        if (!sectionPreview) return
        val (from, size) = validRange() ?: return
        if (draft.selectSection(from, size)) onChanged()
    }
    private fun changed() { onChanged(); refresh() }
    fun setGenerating(value: Boolean, canCancel: Boolean = value) {
        if (value) removeCallbacks(scrollToTypedRange)
        val wasEditable=canEdit()
        generating = value
        cancellable = value && canCancel
        if(wasEditable!=canEdit()) adapter.notifyItemRangeChanged(0,adapter.itemCount)
        if (value && (showingReview || showingPreview)) returnToTable()
        check.isEnabled = !value
        first.isEnabled = !value; count.isEnabled = !value; next.isEnabled = !value; agreed.isEnabled = !value
        refresh(false)
    }
    fun refresh(rows: Boolean = true) {
        val changed = draft.changedCount()
        val progress = draft.progress()
        val range = validRange()
        val invalid = range == null && sectionPreview
        summary.text = if (invalid) {
            val available = TranslationSelection.availableRows(typedStart(), draft.document.size)
            if (available == 0) activity.getString(R.string.translation_range_start_hint, draft.document.size)
            else activity.getString(R.string.translation_range_hint, available)
        } else activity.getString(R.string.translation_summary_progress, changed, draft.document.size, progress.confirmed, draft.outputEncoding)
        summary.setTextColor(activity.getColor(if (invalid) R.color.state_warning else R.color.text_secondary))
        if (checkingRevision != null && checkingRevision != draft.revision) returnToTable()
        val checkpoint=draft.batch()
        batchRow.isVisible=checkpoint!=null && !invalid;summary.isVisible=checkpoint==null || invalid
        checkpoint?.let {
            val state=if(batchPhase()==null && it.status in setOf(TranslationBatchStatus.QUEUED,TranslationBatchStatus.RUNNING,TranslationBatchStatus.PAUSING))
                activity.getString(R.string.translation_batch_reason_interrupted) else activity.getString(batchStatusLabel(
                    if(batchPhase()=="PAUSING") TranslationBatchStatus.PAUSING else it.status))
            batchRow.bind(activity.getString(R.string.translation_batch_badge,state),activity.getString(R.string.translation_batch_review_summary,
                progress.confirmed,draft.document.size,progress.ai+progress.draft,it.spent,it.plan.budget),navigation=true,
                onClick=if(canOpenBatch()) onBatch else null)
        }
        generate.isEnabled = if (generating) cancellable else agreed.isChecked && range != null
        preview.isEnabled = !generating && !invalid
        val label = activity.getString(if (cancellable) R.string.action_cancel else R.string.translation_generate)
        if (generate.text.toString() != label) generate.text = label
        val style = if (cancellable) ActionStyle.SECONDARY else ActionStyle.PRIMARY
        if (generate.actionStyle != style) generate.actionStyle = style
        next.isEnabled = !generating && range != null && range.first + range.second < draft.document.size
        undo.isEnabled = canEdit() && draft.canUndo()
        save.isEnabled = !generating && changed > 0
        acknowledgement.isVisible = !agreed.isChecked && !(sectionPreview && showingPreview) && !compactChrome
        if (rows) {
            if (showingPreview) returnToTable()
            adapter.notifyDataSetChanged()
        }
    }
    fun backToTable(): Boolean {
        if (!showingPreview && !showingReview) return false
        val row = reader?.currentRow
        returnToTable()
        if (row != null) (table.layoutManager as LinearLayoutManager).scrollToPositionWithOffset(row, 0)
        return true
    }

    private fun editPreviewRow(row: Int) {
        returnToTable()
        val generation = previewGeneration
        (table.layoutManager as LinearLayoutManager).scrollToPositionWithOffset(row, 0)
        table.doOnNextLayout {
            // A tab switch, another preview or a batch may have taken ownership of input.
            if (generation != previewGeneration || !table.isShown || !table.hasWindowFocus() ||
                activity.activeTab.translationWorkbench?.content?.findViewById<View>(id) !== this ||
                !canEdit() || !inSection(row)) return@doOnNextLayout
            val input = (table.findViewHolderForAdapterPosition(row) as? LineEditAdapter.Row)?.input ?: return@doOnNextLayout
            if (input.requestFocus()) {
                input.setSelection(input.length())
                activity.getSystemService(android.view.inputmethod.InputMethodManager::class.java)
                    ?.showSoftInput(input, android.view.inputmethod.InputMethodManager.SHOW_IMPLICIT)
            }
        }
    }

    private fun returnToTable() {
        removeCallbacks(scrollToTypedRange)
        previewGeneration++
        checkCancellation?.set(true); checkCancellation = null; checkingRevision = null
        showingPreview = false; showingReview = false
        reader?.apply { clear(); isVisible = false }
        previewScroll.isVisible = false; review.isVisible = false; table.isVisible = true; columns.isVisible = true
        preview.setText(R.string.translation_preview); check.setText(R.string.translation_check)
    }
    private fun rowStatus(row: Int): LineEditRowStatus {
        val version = draft.rowVersion(row)
        val findings = rowChecks[row]?.takeIf { it.version == version }?.findings ?: draft.reviewRow(row).also {
            if (rowChecks.size > 256) rowChecks.clear()
            rowChecks[row] = CachedRow(version, it)
        }
        val state = draft.state(row)
        val blocked = findings.any { it.blocking }
        val label = when {
            blocked -> R.string.translation_state_repair
            findings.isNotEmpty() -> R.string.translation_state_review
            state == TranslationRowState.AI_DRAFT -> R.string.translation_state_ai
            state == TranslationRowState.DRAFT -> R.string.translation_state_draft
            state == TranslationRowState.CONFIRMED -> R.string.translation_state_confirmed
            else -> R.string.translation_state_unprocessed
        }
        val color = when {
            blocked -> R.color.state_error
            findings.isNotEmpty() -> R.color.state_warning
            state == TranslationRowState.CONFIRMED -> R.color.state_success
            state == TranslationRowState.AI_DRAFT -> R.color.agent_tool_accent
            state == TranslationRowState.DRAFT -> R.color.accent
            else -> R.color.text_secondary
        }
        val text = activity.getString(label) + findings.firstOrNull()?.let { " · " + activity.getString(it.label()) }.orEmpty()
        return LineEditRowStatus(text, color, state == TranslationRowState.CONFIRMED, findings.all {it==TranslationFindingCode.PROJECT_TERM}, state != TranslationRowState.UNPROCESSED, version)
    }
    private fun showRowActions(row: Int, anchor: View) {
        if(!canEdit()) return
        val state = rowStatus(row)
        UuPopupMenu(activity, anchor).apply {
            action(3, R.string.translation_term_hint, draft.rules.hints(draft.document.original(row),draft.value(row)).isNotEmpty()) {
                UuDialogBuilder(activity,keepChainOpen=false).setTitle(R.string.translation_term_hint)
                    .setMessage(draft.rules.hints(draft.document.original(row),draft.value(row)).joinToString("\n") { "${it.source} → ${it.target}" })
                    .setPositiveButton(R.string.action_close,null).show()
            }
            action(2, R.string.translation_confirm_next, !generating && !state.confirmed && state.canConfirm) {
                if(!generating) safely { draft.confirm(row,true,state.version);changed();navigate(TranslationRowTarget.NEEDS_REVIEW,row) }
            }
            action(0, if (state.confirmed) R.string.translation_unconfirm_row else R.string.translation_confirm_row,
                state.confirmed || state.canConfirm) { if(canEdit()) safely { draft.confirm(row, !state.confirmed, state.version); changed() } }
            action(1, R.string.translation_reset_row, state.processed) {
                if(canEdit()) safely { draft.reset(row, state.version); changed() }
            }
        }.show()
    }
    override fun onMeasure(widthMeasureSpec: Int, heightMeasureSpec: Int) {
        val ime = ViewCompat.getRootWindowInsets(this)?.isVisible(WindowInsetsCompat.Type.ime()) == true
        val compact = ime && MeasureSpec.getSize(heightMeasureSpec) < UuMetrics.px(activity, R.dimen.touch_target) * 6
        compactChrome = compact
        // Change chrome before measuring weights; never hide the focused range editor.
        val reading = sectionPreview && showingPreview
        val rangeNeedsHint = sectionPreview && rangeBar.hasFocus() && validRange() == null
        summaryBar.isVisible = (!compact || rangeNeedsHint) && !reading
        rangeBar.isVisible = !reading && (!compact || rangeBar.hasFocus())
        acknowledgement.isVisible = !reading && !compact && !agreed.isChecked
        actions.isVisible = !compact && !reading
        super.onMeasure(widthMeasureSpec, heightMeasureSpec)
    }
    private fun runCheck() {
        returnToTable()
        findFocus()?.let { focused ->
            (activity.getSystemService(android.content.Context.INPUT_METHOD_SERVICE) as? android.view.inputmethod.InputMethodManager)
                ?.hideSoftInputFromWindow(focused.windowToken, 0)
            focused.clearFocus()
        }
        checkCancellation?.set(true)
        val cancelled = java.util.concurrent.atomic.AtomicBoolean()
        checkCancellation = cancelled
        val snapshot = draft.snapshot(); checkingRevision = snapshot.revision
        showingPreview = false; showingReview = true
        table.isVisible = false; columns.isVisible = false; previewScroll.isVisible = false; review.isVisible = true
        preview.setText(R.string.translation_preview); check.setText(R.string.translation_table)
        review.running(snapshot.profile)
        val scope = AppDiagnostics.enterIntent("translation_check", newChain = true)
        try {
            featureThread {
                val trace = AppDiagnostics.begin("local_rules")
                try {
                    val result = TranslationDraft(snapshot).inspect {
                        if (cancelled.get() || Thread.currentThread().isInterrupted) throw java.util.concurrent.CancellationException()
                    }
                    activity.runFeatureOnUiThread(onUnavailable = { trace.cancelled() }) {
                        if (activity.isFinishing || activity.isDestroyed) { trace.cancelled(); return@runFeatureOnUiThread }
                        if (closing || cancelled.get() || draft.revision != result.revision) { trace.cancelled(); return@runFeatureOnUiThread }
                        trace.note("profile=${result.profile} findings=${result.total} errors=${result.errors} skipped=${result.skipped}")
                        trace.success(); review.show(result)
                    }
                } catch (_: java.util.concurrent.CancellationException) { trace.cancelled() }
                catch (e: Exception) {
                    trace.fail(FailureCode.INVALID_RESULT, "TRANSLATION_CHECK_FAILED", notifyUser = false)
                    activity.runFeatureOnUiThread {
                        if (activity.isFinishing || activity.isDestroyed) return@runFeatureOnUiThread
                        if (!closing && isAttachedToWindow && !cancelled.get()) { review.failed(); failure(e) }
                    }
                }
            }
        } finally { AppDiagnostics.leaveIntent(scope) }
    }
    fun close() {
        closing = true
        previewGeneration++
        checkCancellation?.set(true)
        checkCancellation = null
        checkingRevision = null
    }

    override fun onDetachedFromWindow() {
        removeCallbacks(scrollToTypedRange)
        if (closing) {
            if (sectionPreview && showingReview) returnToTable()
            else { previewGeneration++; checkCancellation?.set(true) }
        }
        super.onDetachedFromWindow()
    }
    fun refreshRange() {
        if (showingPreview) { refresh(); return }
        refresh(false)
        val range = validRange() ?: return
        adapter.notifyItemRangeChanged(range.first, range.second)
    }
    private fun preview() {
        if (showingReview) returnToTable()
        if (showingPreview) { refresh(); return }
        removeCallbacks(scrollToTypedRange)
        val generation = ++previewGeneration
        val section = if (sectionPreview) range() else null
        val revision = draft.revision
        featureThread {
            try {
                val selected = section?.let { draft.previewSection(it.first, it.second) }
                val text = if (selected == null) TranslationDraft(draft.snapshot()).preview() else ""
                activity.runFeatureOnUiThread {
                    if (activity.isFinishing || activity.isDestroyed) return@runFeatureOnUiThread
                    if (closing) return@runFeatureOnUiThread
                    if (generation != previewGeneration || showingReview) return@runFeatureOnUiThread
                    if (draft.revision != revision) { failure(TranslationProblem("STALE_DRAFT")); return@runFeatureOnUiThread }
                    if (selected != null) {
                        checkNotNull(reader).apply { open(section.first, selected); isVisible = true }
                    } else {
                        val prefix = if (text.length > 65536) activity.getString(R.string.translation_preview_limit) + "\n\n" else ""
                        previewText.text = prefix + text.take(65536).dropLastWhile(Char::isHighSurrogate)
                        previewScroll.scrollTo(0, 0)
                        previewScroll.isVisible = true
                    }
                    findFocus()?.let { focus ->
                        activity.getSystemService(android.view.inputmethod.InputMethodManager::class.java)
                            ?.hideSoftInputFromWindow(focus.windowToken, 0)
                        focus.clearFocus()
                    }
                    showingPreview = true; table.isVisible = false; columns.isVisible = false
                    preview.setText(R.string.translation_table)
                }
            } catch (e: Exception) {
                activity.runFeatureOnUiThread {
                    if (activity.isFinishing || activity.isDestroyed) return@runFeatureOnUiThread
                    if (closing || !isAttachedToWindow || generation != previewGeneration || showingReview) return@runFeatureOnUiThread
                    if (draft.revision != revision) { failure(TranslationProblem("STALE_DRAFT")); return@runFeatureOnUiThread }
                    (e as? TranslationProblem)?.issue?.let(::revealOutputIssue)
                    failure(e)
                }
            }
        }
    }
    private fun safely(action: () -> Unit) { try { action() } catch (e: Exception) { failure(e) } }
    private fun failure(e: Exception) {
        val reason = (e as? TranslationProblem)?.reason ?: e.javaClass.simpleName
        val failure = AppDiagnostics.begin("translation_draft").fail(FailureCode.INVALID_RESULT, reason, notifyUser = false)
        UuNotice.failure(activity, activity.getString(R.string.translation_failed, (e as? TranslationProblem)?.issue?.message(activity) ?: reason, failure.logId), android.widget.Toast.LENGTH_LONG).show()
    }
}

/** Shared-storage regular file in a user-chosen subdirectory; never Android/data, Android/obb, root children or links. */
internal fun translationSourceEligible(file: java.io.File): Boolean {
    return try {
        val source = file.canonicalFile
        val storage = android.os.Environment.getExternalStorageDirectory().canonicalFile
        if (!source.toPath().startsWith(storage.toPath()) || source.parentFile == storage) return false
        if (java.nio.file.Files.isSymbolicLink(file.toPath()) || !source.isFile || !source.canRead()) return false
        val parts = storage.toPath().relativize(source.toPath()).map { it.toString().lowercase(java.util.Locale.ROOT) }
        !(parts.size >= 2 && parts[0] == "android" && parts[1] in setOf("data", "obb"))
    } catch (_: Exception) { false }
}

internal fun MainActivity.showTranslationAgent(file: java.io.File, sourceEncoding: String, initialLine: Int = 0) {
    if (!hasRoomForTranslationWorkbench()) return
    val ownerTab = activeTab
    fun chooseEncoding() {
        UuDialogBuilder(this).setTitle(R.string.translation_output)
            .setItems(LOCALIZATION_ENCODINGS.toTypedArray()) { _, which ->
                val scope = AppDiagnostics.enterIntent("translation_open", newChain = true)
                try {
                    featureThread {
                        try {
                            if (!translationSourceEligible(file)) throw TranslationProblem("CHOOSE_SHARED_SUBDIRECTORY")
                            val source = file.canonicalFile
                            val draft = TranslationDraft.open(source, sourceEncoding, LOCALIZATION_ENCODINGS[which])
                            runFeatureOnUiThread(onUnavailable = { scope.trace.cancelled() }) {
                                if (isFinishing || isDestroyed) return@runFeatureOnUiThread
                                if (ownerTab !in tabs) { scope.trace.cancelled(); return@runFeatureOnUiThread }
                                if (!hasRoomForTranslationWorkbench()) return@runFeatureOnUiThread
                                openTranslationWorkbench(draft, initialLine, selectNew = activeTab === ownerTab)
                                scope.trace.success()
                            }
                        } catch (e: Exception) {
                            val reason = (e as? TranslationProblem)?.reason ?: e.javaClass.simpleName
                            val failure = AppDiagnostics.begin("translation_open").fail(FailureCode.INVALID_RESULT, reason, notifyUser = false)
                            runFeatureOnUiThread {
                                if (isFinishing || isDestroyed) return@runFeatureOnUiThread
                                UuNotice.failure(this, getString(R.string.translation_failed, reason, failure.logId), android.widget.Toast.LENGTH_LONG).show()
                            }
                        }
                    }
                } finally { AppDiagnostics.leaveIntent(scope) }
            }.setNegativeButton(R.string.action_cancel, null).show()
    }
    UuDialogBuilder(this).setTitle(R.string.translation_title).setMessage(R.string.translation_notice)
        .setNegativeButton(R.string.action_cancel, null)
        .setPositiveButton(R.string.translation_output) { _, _ -> chooseEncoding() }.show()
}
