package com.usefulunpacker

import android.content.Context
import android.view.View
import android.widget.LinearLayout
import android.widget.TextView

/** A read-only physical-line preview. Only the selected rows are retained while it is open. */
@android.annotation.SuppressLint("ViewConstructor") // Created by the workbench with its return-to-table action.
internal class TranslationSectionReader(context: Context, edit: (Int) -> Unit) : LinearLayout(context) {
    private val position = lineLabel(context, "", R.color.text_secondary).apply {
        accessibilityLiveRegion = View.ACCESSIBILITY_LIVE_REGION_POLITE
    }
    private val progress = UuProgressBar(context, null, android.R.attr.progressBarStyleHorizontal).apply {
        max = 1
        progress = 0
        importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_NO
    }
    private val passage = TextView(context).apply {
        UuMetrics.text(this, title = true)
        setTextIsSelectable(true)
        setLineSpacing(0f, 1.22f)
        val p = UuMetrics.px(context, R.dimen.space_md)
        setPadding(p, p, p, p)
        background = roundedBg(UuMetrics.px(context, R.dimen.corner_card),
            context.getColor(R.color.bg_surface), context.dp(1), context.getColor(R.color.hairline))
    }
    private val scroll = UuScrollView(context).apply { addView(passage) }
    private fun control(label: Int, style: ActionStyle = ActionStyle.TEXT, action: () -> Unit) = UuButton(context).apply {
        actionStyle = style
        setText(label)
        setOnClickListener { action() }
    }
    private val previous = control(R.string.translation_reader_previous) { showRow(index - 1) }
    private val next = control(R.string.translation_reader_next) { showRow(index + 1) }
    private var lines = emptyList<String>()
    private var first = 0
    private var index = 0

    val currentRow: Int? get() = if (index in lines.indices) first + index else null

    init {
        orientation = VERTICAL
        val gap = UuMetrics.px(context, R.dimen.space_md)
        setPadding(gap, gap, gap, 0)
        addView(position)
        addView(progress, LayoutParams(MATCH, UuMetrics.px(context, R.dimen.space_sm)).apply { topMargin = gap / 2; bottomMargin = gap / 2 })
        addView(scroll, LayoutParams(MATCH, 0, 1f))
        addView(UuActionBar(context).apply {
            addView(control(R.string.translation_reader_edit, ActionStyle.PRIMARY) { currentRow?.let(edit) })
            addView(View(context), LayoutParams(0, 1, 1f))
            addView(previous)
            addView(next)
        })
    }

    fun open(start: Int, selected: List<String>) {
        first = start
        lines = selected
        showRow(0)
    }

    fun clear() {
        lines = emptyList()
        passage.text = ""
    }

    private fun showRow(target: Int) {
        if (target !in lines.indices) return
        index = target
        position.text = context.getString(R.string.translation_reader_position, first + target + 1, target + 1, lines.size)
        progress.max = lines.size.coerceAtLeast(1)
        progress.progress = target + 1
        val line = lines[target]
        passage.text = line.ifEmpty { context.getString(R.string.line_edit_blank) }
        passage.setTextColor(context.getColor(if (line.isEmpty()) R.color.text_secondary else R.color.text_primary))
        previous.isEnabled = target > 0
        next.isEnabled = target < lines.lastIndex
        scroll.scrollTo(0, 0)
    }
}
