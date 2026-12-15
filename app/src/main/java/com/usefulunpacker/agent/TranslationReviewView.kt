package com.usefulunpacker

import android.view.View
import android.view.ViewGroup
import android.widget.BaseAdapter
import android.widget.LinearLayout
import android.widget.ListView
import android.widget.TextView

/** Review shares the table's viewport; a finding returns directly to its physical row. */
@android.annotation.SuppressLint("ViewConstructor") // Runtime session callbacks; never inflated from XML.
internal class TranslationReviewView(private val activity: MainActivity,
    private val onProfile: (String) -> Unit, private val onRecheck: () -> Unit, private val onLine: (Int) -> Unit,
) : LinearLayout(activity) {
    private val profiles = listOf("encoding", "named", "printf")
    private var profile = "encoding"
    private val rules = UuButton(activity).apply { actionStyle = ActionStyle.TEXT; setOnClickListener { chooseProfile() } }
    private val recheck = UuButton(activity).apply {
        actionStyle = ActionStyle.TEXT; setText(R.string.translation_recheck); setOnClickListener { onRecheck() }
    }
    private val findings = ListView(activity).apply { isVerticalScrollBarEnabled = false; isHorizontalScrollBarEnabled = false }
    init {
        orientation = VERTICAL
        addView(UuActionBar(activity).apply {
            addView(rules, LayoutParams(0, WRAP, 1f)); addView(recheck)
        })
        addView(findings, LayoutParams(MATCH, 0, 1f))
    }
    fun running(selected: String) {
        profile = selected; bindRules(); rules.isEnabled = false; recheck.isEnabled = false
        showRows(activity.getString(R.string.translation_check_running), emptyList())
    }
    fun show(result: TranslationInspection) {
        profile = result.profile; bindRules(); rules.isEnabled = true; recheck.isEnabled = true
        val p = result.progress
        val text = listOf(activity.getString(R.string.translation_progress, p.unprocessed, p.ai, p.draft, p.confirmed),
            activity.getString(R.string.translation_check_counts, result.errors, result.total - result.errors - result.skipped, result.skipped),
            activity.getString(R.string.translation_check_scope),
            if (result.total == 0) activity.getString(R.string.localization_no_findings) else activity.getString(R.string.translation_check_jump),
            if (result.limited) activity.getString(R.string.localization_limited) else "").filter { it.isNotEmpty() }.joinToString("\n\n")
        showRows(text, result.findings)
    }
    fun failed() {
        rules.isEnabled = true; recheck.isEnabled = true
        showRows(activity.getString(R.string.localization_failed), emptyList())
    }
    private fun bindRules() { rules.text = activity.getString(R.string.translation_rules, activity.getString(profileLabel(profile))) }
    private fun chooseProfile() {
        UuDialogBuilder(activity).setTitle(R.string.localization_profile_confirm)
            .setItems(profiles.map { activity.getString(profileLabel(it)) }.toTypedArray()) { _, index ->
                val selected = profiles[index]
                if (selected == profile) return@setItems
                if (selected == "encoding") onProfile(selected)
                else UuDialogBuilder(activity).setTitle(R.string.localization_profile_confirm)
                    .setMessage(R.string.translation_rules_notice).setNegativeButton(R.string.action_cancel, null)
                    .setPositiveButton(R.string.action_confirm) { _, _ -> onProfile(selected) }.show()
            }.setNegativeButton(R.string.action_cancel, null).show()
    }
    private fun showRows(summary: String, rows: List<TranslationFinding>) {
        findings.adapter = object : BaseAdapter() {
            override fun getCount() = rows.size + 1
            override fun getItem(position: Int): Any = if (position == 0) summary else rows[position - 1]
            override fun getItemId(position: Int) = position.toLong()
            override fun getViewTypeCount() = 2
            override fun getItemViewType(position: Int) = if (position == 0) 0 else 1
            override fun areAllItemsEnabled() = false
            override fun isEnabled(position: Int) = position > 0
            override fun getView(position: Int, convertView: View?, parent: ViewGroup?): View {
                if (position == 0) return (convertView as? TextView ?: lineLabel(activity, "", R.color.text_secondary)).apply {
                    text = summary
                    val pad = UuMetrics.px(activity, R.dimen.space_md)
                    setPadding(pad, pad, pad, pad)
                    setLineSpacing(0f, 1.25f)
                }
                val finding = rows[position - 1]
                return (convertView as? UuActionRow ?: UuActionRow(activity)).apply {
                    bind(activity.getString(R.string.line_edit_row_error, finding.row + 1,
                        activity.getString(finding.code.label())), navigation = true) { onLine(finding.row) }
                }
            }
        }
    }
}

internal fun TranslationFindingCode.label(): Int = when (this) {
    TranslationFindingCode.LINE_BREAK -> R.string.line_edit_line_break
    TranslationFindingCode.PROTECTED_TEXT_CHANGED -> R.string.line_edit_marker_error
    TranslationFindingCode.TARGET_UNMAPPABLE -> R.string.line_edit_unmappable
    TranslationFindingCode.NOT_TEXT -> R.string.translation_not_text
    TranslationFindingCode.ARGUMENTS_CHANGED -> R.string.localization_rule_placeholders
    TranslationFindingCode.UNSUPPORTED_GRAMMAR -> R.string.translation_unsupported
    TranslationFindingCode.PROJECT_TERM -> R.string.translation_term_hint
}
private fun profileLabel(profile: String): Int = when (profile) {
    "named" -> R.string.translation_rules_named
    "printf" -> R.string.translation_rules_printf
    else -> R.string.translation_rules_encoding
}
