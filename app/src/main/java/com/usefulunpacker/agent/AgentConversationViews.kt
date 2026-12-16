package com.usefulunpacker

import android.content.Context
import android.view.Gravity
import android.view.View
import android.widget.LinearLayout
import android.widget.TextView
import androidx.core.graphics.ColorUtils
import androidx.core.view.ViewCompat
import androidx.core.view.isVisible

/** One turn in the conversation stream: question bubble, collapsible process, answer, receipts. */
internal class AgentTurnCard(private val context: Context, question: String, private val onChange: (AgentFileChange) -> Unit) {
    private val changeFiles = LinearLayout(context).apply { orientation = LinearLayout.VERTICAL; isVisible = false }
    private val changeBody = LinearLayout(context).apply { orientation = LinearLayout.VERTICAL; isVisible = false }
    private val changeToggle = UuButton(context).apply { actionStyle = ActionStyle.TEXT }
    init {
        changeFiles.addView(changeToggle)
        changeFiles.addView(changeBody)
    }
    fun setChanges(files: List<AgentFileChange>, incomplete: Boolean) {
        changeFiles.isVisible = files.isNotEmpty() || incomplete
        val single = files.singleOrNull()?.takeUnless { incomplete }
        changeToggle.setOnClickListener {
            if (single != null) onChange(single)
            else { changeBody.isVisible = !changeBody.isVisible; changeToggle.isSelected = changeBody.isVisible }
        }
        if (single != null) changeBody.isVisible = false
        changeToggle.text = if (single != null) context.agentChangeLabel(single)
        else if (files.isNotEmpty() && files.none { it.limited } && !incomplete) {
            context.getString(R.string.agent_changes_count_diff, files.size,
                files.sumOf { file -> file.lines.count { it.kind == 1 } },
                files.sumOf { file -> file.lines.count { it.kind == -1 } })
        } else context.getString(R.string.agent_changes_count, files.size)
        changeBody.removeAllViews()
        if (incomplete) changeBody.addView(TextView(context).apply {
            UuMetrics.text(this)
            setText(R.string.agent_changes_incomplete)
        })
        for (file in files) changeBody.addView(UuActionRow(context).apply {
            bind(context.agentChangeLabel(file), navigation = true) { onChange(file) }
        })
    }

    private val truncated = line(R.dimen.text_sm, R.color.text_secondary).apply {
        setText(R.string.translation_batch_activity_limit); isVisible = false
    }
    private val toolRows = mutableMapOf<Int, AgentActivityEntry>()
    private val streamRows = linkedMapOf<String, Pair<AgentStreamText, AgentActivityEntry>>()
    private var finalAnswer = ""
    private var finalSet = false
    private var processExpanded = true
    private val timeline = LinearLayout(context).apply { orientation = LinearLayout.VERTICAL }
    private val processHeader = UuActionRow(context).apply {
        isVisible = false
        setTextSize(android.util.TypedValue.COMPLEX_UNIT_PX, resources.getDimension(R.dimen.text_sm))
        setTextColor(context.getColor(R.color.text_secondary))
        setOnClickListener {
            processExpanded = !processExpanded
            refreshProcess()
        }
    }
    private val usageRows = mutableListOf<String>()
    private var expanded = false
    private val disclosure = UuButton(context).apply {
        actionStyle = ActionStyle.TEXT
        setText(R.string.agent_activity_expand)
        visibility = View.GONE
        setOnClickListener {
            expanded = !expanded
            setText(if (expanded) R.string.agent_activity_collapse else R.string.agent_activity_expand)
            refreshDetails()
        }
    }
    private val answer = line(R.dimen.text_lg, R.color.text_primary).apply {
        setTextIsSelectable(true)
        setLineSpacing(0f, 1.16f)
        visibility = View.GONE
    }
    private val usageDetails = line(R.dimen.text_sm, R.color.text_secondary).apply {
        visibility = View.GONE
    }
    private val questionBubble = line(R.dimen.text_lg, R.color.text_primary).apply {
        text = question
        setTextIsSelectable(true)
        val horizontal = UuMetrics.px(context, R.dimen.space_md)
        val vertical = UuMetrics.px(context, R.dimen.space_sm)
        setPadding(horizontal, vertical, horizontal, vertical)
        maxWidth = (resources.displayMetrics.widthPixels * 0.86f).toInt()
        background = roundedBg(
            UuMetrics.px(context, R.dimen.corner_card),
            ColorUtils.blendARGB(context.getColor(R.color.bg_surface_raised), context.getColor(R.color.accent), 0.12f),
            context.dp(1), context.getColor(R.color.hairline),
        )
    }

    val view = LinearLayout(context).apply {
        orientation = LinearLayout.VERTICAL
        val gap = UuMetrics.px(context, R.dimen.space_xs)
        setPadding(0, gap, 0, UuMetrics.px(context, R.dimen.space_sm))
        addView(questionBubble, LinearLayout.LayoutParams(WRAP, WRAP).apply { gravity = Gravity.END })
        addSpaced(processHeader, R.dimen.space_xs)
        addSpaced(truncated, R.dimen.space_xs)
        addSpaced(timeline, R.dimen.space_xs)
        addSpaced(answer, R.dimen.space_sm)
        addView(changeFiles)
        addView(disclosure, LinearLayout.LayoutParams(WRAP, WRAP))
        addView(usageDetails)
    }

    private fun refreshProcess() {
        val count = timeline.childCount
        processHeader.isVisible = count > 0
        if (count > 0) {
            val label = context.getString(R.string.agent_process_title, count)
            processHeader.text = label + if (processExpanded) " ▾" else " ▸"
            processHeader.contentDescription = label + " · " + context.getString(
                if (processExpanded) R.string.agent_step_expanded else R.string.agent_step_collapsed)
        }
        timeline.isVisible = count > 0 && processExpanded
    }

    private fun afterActivityAdded() {
        if (finalSet) processExpanded = false
        refreshProcess()
    }

    fun setAnswer(value: String): View = answer.apply {
        finalAnswer = value
        finalSet = value.isNotEmpty()
        if (finalSet) processExpanded = false
        text = value
        refreshProcess()
        refreshStreamAnswer()
    }

    fun updateStream(value: AgentStreamText) {
        val entry = streamRows[value.id]?.second ?: AgentActivityEntry(context,
            if (value.reasoning) R.color.agent_reasoning_accent else R.color.text_primary,
            initiallyExpanded = !value.reasoning, largeText = !value.reasoning).also {
            timeline.addSpaced(it.view, R.dimen.space_xs)
        }
        streamRows[value.id] = value to entry
        val title = context.getString(if (value.reasoning) R.string.agent_reasoning else R.string.agent_response)
        val notes = listOfNotNull(if (value.incomplete) context.getString(R.string.agent_stream_partial) else null,
            if (value.truncated) context.getString(R.string.agent_stream_truncated) else null)
        entry.render((listOf(title) + notes).joinToString(" · "), value.text)
        refreshStreamAnswer()
        afterActivityAdded()
    }

    private fun refreshStreamAnswer() {
        // A completed final reply is shown once. Keep earlier commentary in its original place.
        val bodies = streamRows.values.filter { !it.first.reasoning }
        val lastScope = bodies.lastOrNull()?.first?.id?.substringBefore(':')
        val finalParts = bodies.filter { it.first.id.substringBefore(':') == lastScope }
        val preview = finalParts.joinToString("") { it.first.text }
        val identical = finalAnswer.isNotEmpty() && preview == finalAnswer && finalParts.all { !it.first.incomplete }
        answer.visibility = if (finalAnswer.isEmpty() || identical) View.GONE else View.VISIBLE
        finalParts.forEach { (value, entry) -> entry.view.isVisible = !(finalAnswer.isNotEmpty() && value.truncated && finalAnswer.startsWith(preview)) }
    }

    fun appendReasoning(value: String) {
        val entry = AgentActivityEntry(context, R.color.agent_reasoning_accent)
        entry.render(context.getString(R.string.agent_reasoning), value)
        timeline.addSpaced(entry.view, R.dimen.space_xs)
        afterActivityAdded()
    }

    fun appendUsage(usage: AgentModelUsage) {
        fun format(value: Long?) = value?.toString() ?: "—"
        usageRows += context.getString(R.string.agent_model_usage, usageRows.size + 1, format(usage.input),
            format(usage.output), format(usage.reasoning), format(usage.cachedInput), usage.elapsedMs)
        disclosure.visibility = View.VISIBLE
        if (expanded) refreshDetails()
    }

    fun markLocal() {
        usageDetails.setText(R.string.agent_local_no_model)
        usageDetails.visibility = View.VISIBLE
    }

    fun updateTool(event: AgentToolEvent) {
        val row = toolRows.getOrPut(event.callIndex) {
            AgentActivityEntry(context, R.color.agent_tool_accent).also {
                timeline.addSpaced(it.view, R.dimen.space_xs)
            }
        }
        val status = when {
            event.failure != null -> context.getString(R.string.agent_tool_failed, event.failure)
            event.stage == AgentToolStage.APPROVAL -> context.getString(R.string.agent_tool_awaiting, event.name)
            event.stage == AgentToolStage.SUCCESS -> context.getString(R.string.agent_tool_success, event.name)
            event.stage == AgentToolStage.CANCELLED -> context.getString(R.string.agent_tool_cancelled, event.name)
            event.readOnly -> context.getString(R.string.agent_tool_read, event.name)
            else -> context.getString(R.string.agent_tool_write, event.name)
        }
        val label = listOfNotNull(event.name.takeIf { event.failure != null && it.isNotEmpty() }, status)
            .joinToString(" · ")
        val details = listOfNotNull(
            event.path.takeIf(String::isNotEmpty),
            event.resultCount?.let { context.getString(R.string.agent_tool_result_items, it) },
            event.resultLabel,
        ).joinToString("\n")
        row.render(label, details, event.failure != null)
        afterActivityAdded()
    }

    fun trimActivity() {
        while (timeline.childCount > 96) { timeline.removeViewAt(0); truncated.isVisible = true }
        toolRows.entries.removeAll { it.value.view.parent == null }
        streamRows.entries.removeAll { it.value.second.view.parent == null }
        refreshProcess()
    }
    private fun refreshDetails() {
        if (usageRows.isEmpty()) return
        usageDetails.visibility = if (expanded) View.VISIBLE else View.GONE
        if (expanded) usageDetails.text = usageRows.joinToString("\n")
    }

    private fun line(size: Int, color: Int) = TextView(context).apply {
        setTextSize(android.util.TypedValue.COMPLEX_UNIT_PX, resources.getDimension(size))
        setTextColor(context.getColor(color))
    }
}

private class AgentActivityEntry(private val context: Context, private val accent: Int,
    initiallyExpanded: Boolean = false, largeText: Boolean = false) {
    private val header = UuActionRow(context)
    private val body = TextView(context).apply {
        setTextSize(android.util.TypedValue.COMPLEX_UNIT_PX, resources.getDimension(if (largeText) R.dimen.text_lg else R.dimen.text_sm))
        setTextColor(context.getColor(if (largeText) R.color.text_primary else R.color.text_secondary))
        setTextIsSelectable(true)
        val inset = context.dp(16)
        setPadding(inset, 0, inset, context.dp(12))
        visibility = View.GONE
    }
    private var expanded = initiallyExpanded

    val view = LinearLayout(context).apply {
        orientation = LinearLayout.VERTICAL
        val surface = context.getColor(R.color.bg_surface)
        val tint = ColorUtils.blendARGB(surface, context.getColor(accent), 0.08f)
        val stroke = context.getColor(R.color.hairline)
        background = roundedBg(UuMetrics.px(context, R.dimen.corner_input), tint, context.dp(1), stroke)
        addView(header)
        addView(body)
    }

    fun render(label: String, details: String, failed: Boolean = false) {
        val hasDetails = details.isNotEmpty()
        if (!hasDetails) expanded = false
        val indicator = when {
            !hasDetails -> ""
            expanded -> "−  "
            else -> "+  "
        }
        val toggle: (() -> Unit)? = if (!hasDetails) null else {
            {
                expanded = !expanded
                render(label, details, failed)
            }
        }
        header.bind(indicator + label, onClick = toggle)
        header.isEnabled = true
        header.isClickable = hasDetails
        header.isFocusable = hasDetails
        header.contentDescription = label
        header.setTextSize(android.util.TypedValue.COMPLEX_UNIT_PX, context.resources.getDimension(R.dimen.text_sm))
        header.setTextColor(context.getColor(if (failed) R.color.state_error else accent))
        ViewCompat.setStateDescription(header, if (!hasDetails) null else context.getString(
            if (expanded) R.string.agent_step_expanded else R.string.agent_step_collapsed))
        body.visibility = if (hasDetails && expanded) View.VISIBLE else View.GONE
        body.text = if (expanded) details else ""
    }
}
