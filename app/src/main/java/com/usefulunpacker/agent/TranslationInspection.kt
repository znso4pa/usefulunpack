package com.usefulunpacker

/** Findings contain metadata only; no document text enters diagnostics or a model request. */
internal enum class TranslationFindingCode(val blocking: Boolean) {
    LINE_BREAK(true), PROTECTED_TEXT_CHANGED(true), TARGET_UNMAPPABLE(true), NOT_TEXT(true),
    ARGUMENTS_CHANGED(false), UNSUPPORTED_GRAMMAR(false), PROJECT_TERM(false),
}
internal data class TranslationFinding(val row: Int, val code: TranslationFindingCode)
internal enum class TranslationRowTarget {
    NEEDS_REVIEW, UNPROCESSED;
    fun matches(state: TranslationRowState) = when(this) {
        NEEDS_REVIEW -> state==TranslationRowState.AI_DRAFT || state==TranslationRowState.DRAFT
        UNPROCESSED -> state==TranslationRowState.UNPROCESSED
    }
}
internal data class TranslationInspection(val revision: Long, val profile: String, val findings: List<TranslationFinding>,
    val total: Int, val errors: Int, val skipped: Int, val progress: TranslationProgress) {
    val limited get() = findings.size < total
}

/** Same encoding, field and printf rules as LocalizationChecker, plus the editor's literal guards. */
internal class TranslationValidator(private val document: LineEditDocument, encoding: LineEditEncoding, private val profile: String) {
    private val encoder = encoding.charset.newEncoder()
    fun check(row: Int, text: String, active: () -> Unit = {}): List<TranslationFindingCode> {
        active()
        val found = linkedSetOf<TranslationFindingCode>()
        if ('\u0000' in text) found += TranslationFindingCode.NOT_TEXT
        document.validateRow(row, text, encoder)?.let {
            found += when (it.problem) {
                LineEditProblem.LINE_BREAK -> TranslationFindingCode.LINE_BREAK
                LineEditProblem.PLACEHOLDER_MISMATCH -> TranslationFindingCode.PROTECTED_TEXT_CHANGED
                LineEditProblem.UNMAPPABLE_TEXT -> TranslationFindingCode.TARGET_UNMAPPABLE
            }
        }
        val result = LocalizationChecker.checkRow(document.original(row), text, encoder, profile, active)
        for (rule in result.rules) found += when (rule) {
            LocalizationRule.PLACEHOLDERS_CHANGED -> TranslationFindingCode.ARGUMENTS_CHANGED
            LocalizationRule.TARGET_UNMAPPABLE -> TranslationFindingCode.TARGET_UNMAPPABLE
        }
        if (result.skippedSide != null) found += TranslationFindingCode.UNSUPPORTED_GRAMMAR
        return found.toList()
    }
}
