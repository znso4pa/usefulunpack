package com.usefulunpacker

import android.app.AlertDialog
import android.widget.LinearLayout
import java.io.File

/** Explicit editing and reuse. Opening a project never silently imports or sends saved rules. */
internal fun MainActivity.showTranslationRules(draft: TranslationDraft, editable: () -> Boolean, changed: () -> Unit) {
    var current=draft.rules
    val revision=draft.revision
    val project=checkNotNull(draft.source.parentFile)
    val store=TranslationProjectStore(File(noBackupFilesDir,"translation-projects"))
    var savedRevision: Long?=null
    val enabled=UuSwitch(this).apply { isChecked=current.enabled }
    val body=UuActionPanel(this)
    val list=LinearLayout(this).apply {orientation=LinearLayout.VERTICAL}
    val status=lineLabel(this,"",R.color.state_error)
    fun failure(e: Exception) {
        val reason=(e as? TranslationProblem)?.reason ?: "PROJECT_STORAGE_FAILED"
        val f=AppDiagnostics.begin("translation_project_rules").fail(FailureCode.INVALID_RESULT,reason,notifyUser=false)
        status.text=getString(R.string.translation_failed,reason,f.logId)
    }
    fun guarded(block: () -> Unit) { try {
        if(!editable() || revision!=draft.revision) throw TranslationProblem("STALE_DRAFT")
        block()
    } catch(e: Exception) {failure(e)} }
    fun field(label: Int, max: Int, value: String) = agentField(label,max,value)
    lateinit var render: () -> Unit
    fun edit(index: Int?, character: Boolean) {
        val term=index?.takeUnless {character}?.let {current.terms[it]}
        val person=index?.takeIf {character}?.let {current.characters[it]}
        val key=field(if(character) R.string.translation_character_name else R.string.translation_term_source,80,term?.source ?: person?.name.orEmpty())
        val value=field(if(character) R.string.translation_character_notes else R.string.translation_term_target,
            if(character) 480 else 120,term?.target ?: person?.notes.orEmpty())
        val error=lineLabel(this,"",R.color.state_error)
        val form=agentForm().apply {addView(key);addView(value);addView(error)}
        val dialog=UuDialogBuilder(this,keepChainOpen=false).setTitle(if(character) R.string.translation_character_add else R.string.translation_term_add)
            .setView(UuScrollView(this).apply {addView(form)}).setNegativeButton(R.string.action_cancel,null)
            .setPositiveButton(R.string.action_save,null).apply {if(index!=null) setNeutralButton(R.string.action_delete,null)}.create()
        dialog.setOnShowListener {
            dialog.getButton(AlertDialog.BUTTON_POSITIVE).setOnClickListener {
                guarded {
                    try {
                        val k=key.text.toString().trim(); val v=value.text.toString().trim()
                        current=if(character) current.copy(characters=current.characters.toMutableList().apply {
                            if(index==null) add(TranslationCharacter(k,v)) else set(index,TranslationCharacter(k,v)) })
                        else current.copy(terms=current.terms.toMutableList().apply {
                            if(index==null) add(TranslationTerm(k,v)) else set(index,TranslationTerm(k,v)) })
                        render();dialog.dismiss()
                    } catch(e: Exception) {error.setText(R.string.translation_rules_invalid);failure(e)}
                }
            }
            if(index!=null) dialog.getButton(AlertDialog.BUTTON_NEUTRAL).setOnClickListener {
                guarded {
                    current=if(character) current.copy(characters=current.characters.filterIndexed {i,_->i!=index})
                        else current.copy(terms=current.terms.filterIndexed {i,_->i!=index})
                    render();dialog.dismiss()
                }
            }
        }
        dialog.show()
    }
    render={
        list.removeAllViews()
        current.terms.forEachIndexed { i,t -> list.addView(UuActionRow(this).apply {bind(t.source,t.target,navigation=true) {edit(i,false)}}) }
        list.addView(UuActionRow(this).apply {bind(getString(R.string.translation_term_add),navigation=true) {edit(null,false)}})
        current.characters.forEachIndexed {i,c->list.addView(UuActionRow(this).apply {bind(c.name,c.notes,navigation=true) {edit(i,true)}})}
        list.addView(UuActionRow(this).apply {bind(getString(R.string.translation_character_add),navigation=true) {edit(null,true)}})
    }
    fun padded(view: android.widget.TextView) = view.apply {
        val p = UuMetrics.px(this@showTranslationRules, R.dimen.space_lg)
        setPadding(p, UuMetrics.px(this@showTranslationRules, R.dimen.space_xs), p, UuMetrics.px(this@showTranslationRules, R.dimen.space_xs))
    }
    body.addView(padded(lineLabel(this,getString(R.string.translation_project_notice),R.color.text_secondary)))
    body.addView(UuToggleRow(this).apply {bind(getString(R.string.translation_project_enable),enabled)})
    body.addView(list)
    body.addView(UuActionRow(this).apply {bind(getString(R.string.translation_project_load),navigation=true) {
        guarded { val saved=store.load(project);savedRevision=saved.revision;current=saved.rules;enabled.isChecked=current.enabled;render() }
    }})
    body.addView(UuActionRow(this).apply {bind(getString(R.string.translation_project_save),navigation=true) {
        guarded {
            // Read before the confirmation, then CAS at publication: another editor cannot be overwritten.
            val expected=savedRevision ?: store.load(project).revision
            UuDialogBuilder(this@showTranslationRules,keepChainOpen=false).setTitle(R.string.translation_project_save)
                .setMessage(R.string.translation_project_replace).setNegativeButton(R.string.action_cancel,null)
                .setPositiveButton(R.string.action_save) {_,_->guarded {
                    savedRevision=store.save(project,expected,current.copy(enabled=enabled.isChecked)).revision
                    status.setText(R.string.translation_project_saved)
                }}.show()
        }
    }})
    fun exportRules(csv: Boolean) {
        val snapshot = current.copy(enabled = enabled.isChecked)
        copyToClipboard(this@showTranslationRules, if (csv) TranslationExchange.rulesToCsv(snapshot) else TranslationExchange.rulesToJson(snapshot))
        status.setText(R.string.translation_project_exported)
    }
    body.addView(UuActionRow(this).apply { bind(getString(R.string.translation_project_export_json), navigation = true) { exportRules(false) } })
    body.addView(UuActionRow(this).apply { bind(getString(R.string.translation_project_export_csv), navigation = true) { exportRules(true) } })
    body.addView(UuActionRow(this).apply { bind(getString(R.string.translation_project_import), navigation = true) {
        val input = UuTextField(this@showTranslationRules).apply {
            setSingleLine(false)
            inputType = android.text.InputType.TYPE_CLASS_TEXT or android.text.InputType.TYPE_TEXT_FLAG_MULTI_LINE
            minLines = 6
            maxLines = 12
            setHint(R.string.translation_project_import_hint)
        }
        val importDialog = UuDialogBuilder(this@showTranslationRules, keepChainOpen = false)
            .setTitle(R.string.translation_project_import)
            .setMessage(R.string.translation_project_import_hint)
            .setView(UuScrollView(this@showTranslationRules).apply { addView(input) })
            .setNegativeButton(R.string.action_cancel, null)
            .setPositiveButton(R.string.action_confirm, null)
            .create()
        importDialog.setOnShowListener {
            importDialog.getButton(AlertDialog.BUTTON_POSITIVE).setOnClickListener {
                guarded {
                    try {
                        current = TranslationExchange.importRules(input.text?.toString().orEmpty())
                        enabled.isChecked = current.enabled
                        render()
                        status.setText(R.string.translation_project_imported)
                        importDialog.dismiss()
                    } catch (e: Exception) {
                        input.error = getString(R.string.translation_rules_invalid)
                        failure(e)
                    }
                }
            }
        }
        importDialog.show()
        importDialog.keepTabsTappable()
    } })
    body.addView(padded(status))
    val dialog=UuDialogBuilder(this,keepChainOpen=false).setTitle(R.string.translation_project_title)
        .setView(UuScrollView(this).apply {addView(body)}).setNegativeButton(R.string.action_cancel,null)
        .setPositiveButton(R.string.action_save,null).create()
    dialog.setOnShowListener {dialog.getButton(AlertDialog.BUTTON_POSITIVE).setOnClickListener {
        guarded { draft.setRules(current.copy(enabled=enabled.isChecked));changed();dialog.dismiss() }
    }}
    render();dialog.show()
}
