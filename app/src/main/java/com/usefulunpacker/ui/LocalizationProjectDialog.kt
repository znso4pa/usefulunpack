package com.usefulunpacker

import android.app.AlertDialog
import android.view.View
import android.widget.LinearLayout
import android.widget.FrameLayout
import android.widget.ListView
import android.widget.BaseAdapter
import android.view.ViewGroup
import androidx.appcompat.app.AppCompatActivity
import java.io.File
import java.util.concurrent.CancellationException

internal fun showLocalizationProject(activity: AppCompatActivity, initialSource: File, initialTarget: File?=null) {
    val scope=AppDiagnostics.enterIntent("localization_project_setup",newChain=true)
    try {createLocalizationProject(activity,initialSource,initialTarget)} catch(e:Exception) {
        scope.trace.fail(FailureCode.IO,"PROJECT_SETUP_FAILED",notifyUser=false)
        UuNotice.failure(activity,activity.getString(R.string.localization_failed),android.widget.Toast.LENGTH_LONG).show()
    } finally {AppDiagnostics.leaveIntent(scope)}
}

private fun createLocalizationProject(activity: AppCompatActivity, initialSource: File, initialTarget: File?) {
    var source=initialSource.canonicalFile;var target=initialTarget?.canonicalFile
    var sourceEncoding="auto";var translationEncoding="auto";var targetEncoding="translation";var profile="encoding"
    var closed=false;var busy=false;var exporting=false;var result: LocalizationProjectReport?=null
    var activeRun:LocalInspectionRun?=null
    val body=LinearLayout(activity).apply {orientation=LinearLayout.VERTICAL}
    val setup=LinearLayout(activity).apply {orientation=LinearLayout.VERTICAL}
    val list=ListView(activity).apply {isVerticalScrollBarEnabled=false;isHorizontalScrollBarEnabled=false;visibility=View.GONE}
    val setupScroll=UuScrollView(activity).apply {addView(setup)}
    val status=lineLabel(activity,"",R.color.text_secondary)
    val settings=UuButton(activity).apply {actionStyle=ActionStyle.TEXT;setText(R.string.localization_inputs)
        setOnClickListener {if(!busy) {setupScroll.visibility=if(setupScroll.visibility==View.VISIBLE) View.GONE else View.VISIBLE;list.visibility=if(setupScroll.visibility==View.VISIBLE) View.GONE else View.VISIBLE}} }
    lateinit var dialog: AlertDialog
    lateinit var renderSetup: ()->Unit
    fun error(reason:String) {
        val f=AppDiagnostics.begin("localization_project").fail(FailureCode.IO,reason,notifyUser=false)
        status.text=activity.getString(R.string.translation_failed,reason,f.logId)
    }
    fun choose(title:Int, options:List<String>, set:(String)->Unit) {
        if(busy) return
        UuDialogBuilder(activity,keepChainOpen=false).setTitle(title).setItems(options.toTypedArray()) {_,i->
            if(!closed && !busy) {set(options[i]);renderSetup()}
        }.setNegativeButton(R.string.action_cancel,null).show()
    }
    fun row(title:String,value:String,click:()->Unit) = UuActionRow(activity).apply {bind(title,value,navigation=true,onClick=click)}
    renderSetup={
        result=null;list.adapter=null;list.visibility=View.GONE;setupScroll.visibility=View.VISIBLE;dialog.getButton(AlertDialog.BUTTON_NEUTRAL)?.isEnabled=false
        status.setText(R.string.localization_start_hint)
        setup.removeAllViews()
        setup.addView(row(activity.getString(R.string.localization_source,""),visibleAgentText(source.path)) {
            if(!busy) showFolderPicker(activity,source,onPick={if(!closed && !busy) {source=it.canonicalFile;renderSetup()}})
        })
        setup.addView(row(activity.getString(R.string.directory_target,""),target?.path?.let(::visibleAgentText) ?: activity.getString(R.string.localization_choose)) {
            if(!busy) showFolderPicker(activity,target ?: source,onPick={if(!closed && !busy) {target=it.canonicalFile;renderSetup()}})
        })
        setup.addView(row(activity.getString(R.string.localization_project_source_encoding),sourceEncoding) {
            choose(R.string.localization_project_source_encoding,listOf("auto")+LOCALIZATION_ENCODINGS) {sourceEncoding=it}
        })
        setup.addView(row(activity.getString(R.string.localization_project_translation_encoding),translationEncoding) {
            choose(R.string.localization_project_translation_encoding,listOf("auto")+LOCALIZATION_ENCODINGS) {translationEncoding=it}
        })
        setup.addView(row(activity.getString(R.string.localization_project_target_encoding),targetEncoding) {
            choose(R.string.localization_project_target_encoding,listOf("translation","source")+LOCALIZATION_ENCODINGS) {targetEncoding=it}
        })
        setup.addView(row(activity.getString(R.string.translation_rules,profile),profile) {
            choose(R.string.localization_project_profile,listOf("encoding","named","printf")) {profile=it}
        })
    }
    fun buttons() {
        settings.isEnabled=!busy
        dialog.getButton(AlertDialog.BUTTON_POSITIVE).apply {setText(if(exporting) R.string.msg_loading else if(busy) R.string.action_cancel else R.string.localization_run);isEnabled=!exporting && (activeRun?.isCancelled()!=true || !busy)}
        dialog.getButton(AlertDialog.BUTTON_NEUTRAL).isEnabled=!busy && result!=null
    }
    fun renderResult(report:LocalizationProjectReport) {
        status.text=activity.getString(R.string.localization_project_summary,activity.getString(projectStatusLabel(report.status)),report.entries.size,report.ignored)
        list.adapter=object: BaseAdapter() {
            override fun getCount()=report.entries.size
            override fun getItem(position:Int)=report.entries[position]
            override fun getItemId(position:Int)=position.toLong()
            override fun getView(position:Int,convertView:View?,parent:ViewGroup):View {
                val item=getItem(position)
                return ((convertView as? UuActionRow) ?: UuActionRow(activity)).apply {
                    maxLines=2;ellipsize=android.text.TextUtils.TruncateAt.END
                    val label=activity.getString(projectStatusLabel(item.status))
                    bind(visibleAgentText(item.path),if(item.reason.isBlank()) label else "$label · ${item.reason}",navigation=item.report!=null,
                        onClick=if(item.report==null) null else {{
                            if(!busy && !closed) try {showLocalizationCheck(activity,DirectoryComparator.safeFile(source,item.path),DirectoryComparator.safeFile(checkNotNull(target),item.path),
                                sourceEncoding,translationEncoding,targetEncoding,profile)} catch(_:Exception) {error("PROJECT_CHANGED")}
                        }})
                }
            }
        }
    }
    fun run() {
        if(busy) {activeRun?.cancel();buttons();return}
        val right=target ?: run {status.setText(R.string.localization_choose);return}
        val left=source;val se=sourceEncoding;val te=translationEncoding;val output=targetEncoding;val grammar=profile
        val request=LocalInspectionRun();activeRun=request
        busy=true;result=null;status.setText(R.string.msg_loading);list.adapter=null;setupScroll.visibility=View.GONE;list.visibility=View.VISIBLE
        buttons()
        val scope=AppDiagnostics.enterIntent("localization_project",newChain=true)
        executeFeature(TranslationProjectIo.executor) {
            fun deliver(report:LocalizationProjectReport?=null, reason:String?=null) {
                activity.runFeatureOnUiThread(onUnavailable={request.cancel();scope.trace.cancelled()}) {
                    if(activity.isFinishing || activity.isDestroyed) return@runFeatureOnUiThread
                    if(closed || activeRun!==request) {request.cancel();scope.trace.cancelled();return@runFeatureOnUiThread}
                    busy=false
                    if(!request.publish()) {
                        scope.trace.cancelled();status.setText(R.string.msg_cancelled)
                    } else if(reason!=null) {
                        val f=scope.trace.fail(FailureCode.IO,reason,notifyUser=false)
                        status.text=activity.getString(R.string.translation_failed,reason,f.logId)
                    } else {
                        val value=checkNotNull(report)
                        if(!value.complete) scope.trace.fail(FailureCode.PARTIAL_FAILURE,"PROJECT_CHECK_INCOMPLETE",notifyUser=false) else scope.trace.success()
                        result=value;renderResult(value)
                    }
                    buttons()
                }
            }
            try {
                deliver(LocalizationProject.check(left,right,se,te,output,grammar,request::isCancelled))
            } catch(_:CancellationException) {
                request.cancel();deliver()
            } catch(e:Exception) {
                deliver(reason=(e as? LocalizationCheckException)?.reason ?: "PROJECT_CHECK_IO")
            }
        }
        AppDiagnostics.leaveIntent(scope)
    }
    body.addView(UuActionRow(activity).apply {maxLines=2;ellipsize=android.text.TextUtils.TruncateAt.END
        bind(activity.getString(R.string.localization_project_scope),activity.getString(R.string.localization_project_scope_short),navigation=true) {
            UuDialogBuilder(activity,keepChainOpen=false).setTitle(R.string.localization_project_scope)
                .setMessage(R.string.localization_project_notice).setPositiveButton(R.string.action_close,null).show()
        }
    })
    body.addView(settings);body.addView(status)
    body.addView(FrameLayout(activity).apply {
        addView(setupScroll,FrameLayout.LayoutParams(MATCH,MATCH));addView(list,FrameLayout.LayoutParams(MATCH,MATCH))
    },LinearLayout.LayoutParams(MATCH,0,1f))
    dialog=UuDialogBuilder(activity,keepChainOpen=false).setTitle(R.string.localization_project_title)
        .setView(body).setPositiveButton(R.string.localization_run,null)
        .setNeutralButton(R.string.localization_project_export,null).setNegativeButton(R.string.action_close,null).create()
    dialog.belowTabs(fillViewport=true)
    dialog.setOnDismissListener {closed=true;activeRun?.cancel()}
    dialog.setOnShowListener {
        buttons()
        dialog.getButton(AlertDialog.BUTTON_POSITIVE).setOnClickListener {run()}
        dialog.getButton(AlertDialog.BUTTON_NEUTRAL).setOnClickListener {
            val report=result ?: return@setOnClickListener
            val root=target?.parentFile ?: return@setOnClickListener
            if(busy) return@setOnClickListener
            busy=true;exporting=true;buttons()
            val scope=AppDiagnostics.enterIntent("localization_project_export",newChain=true)
            executeFeature(TranslationProjectIo.executor) {
                try {
                    requireProjectPath(root)
                    val out=uniqueFile(root,"localization-report.json")
                    writeOutputAtomically(out,replaceExisting=false) {it.writeText(report.deliveryJson().toString(2));true}
                    scope.trace.success()
                    activity.runFeatureOnUiThread {
                        if(activity.isFinishing || activity.isDestroyed || closed) return@runFeatureOnUiThread
                        busy=false;exporting=false;status.setText(R.string.localization_project_exported);buttons()
                    }
                } catch(_:Exception) {
                    val f=scope.trace.fail(FailureCode.IO,"PROJECT_REPORT_WRITE_FAILED",notifyUser=false)
                    activity.runFeatureOnUiThread {
                        if(activity.isFinishing || activity.isDestroyed || closed) return@runFeatureOnUiThread
                        busy=false;exporting=false;status.text=activity.getString(R.string.translation_failed,"PROJECT_REPORT_WRITE_FAILED",f.logId);buttons()
                    }
                }
            }
            AppDiagnostics.leaveIntent(scope)
        }
    }
    renderSetup();dialog.show()
}

internal fun projectStatusLabel(status: String): Int = when(status) {
    "NO_FINDINGS" -> R.string.localization_project_clean
    "ERRORS_FOUND" -> R.string.localization_error
    "REVIEW_REQUIRED" -> R.string.localization_warning
    "MISSING_TRANSLATION" -> R.string.localization_project_missing
    "EXTRA_TRANSLATION" -> R.string.localization_project_extra
    "UNREADABLE" -> R.string.directory_unreadable
    "NOT_COVERED" -> R.string.localization_project_not_covered
    else -> R.string.localization_project_incomplete
}
