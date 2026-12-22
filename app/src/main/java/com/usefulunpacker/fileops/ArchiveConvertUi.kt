package com.usefulunpacker

import android.app.AlertDialog
import android.text.InputType
import android.view.View
import android.widget.LinearLayout
import android.widget.TextView
import android.widget.Toast
import java.io.File
import java.util.Locale
import java.util.concurrent.CancellationException
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicReference

internal fun MainActivity.showArchiveConvertDialog(source: File) {
    val sourceFormat = ArchiveConverter.sourceFormatOf(source)
    if (sourceFormat == null) {
        toast(getString(R.string.archive_convert_unsupported))
        return
    }
    val targets = ArchiveConverter.targetsFor(sourceFormat)
    val labels = targets.map { it.uppercase(Locale.ROOT) }.toTypedArray()
    UuDialogBuilder(this, keepChainOpen = false)
        .setTitle(R.string.archive_convert_title)
        .setSingleChoiceItems(labels, 0) { picker, index ->
            picker.dismiss()
            if (index in targets.indices) showArchiveConvertOptions(source, sourceFormat, targets[index])
        }
        .setNegativeButton(R.string.action_cancel, null)
        .show().also { it.keepTabsTappable() }
}

private fun MainActivity.showArchiveConvertOptions(source: File, sourceFormat: String, targetFormat: String) {
    val ext = ArchiveConverter.extensionFor(targetFormat)
    val pad = UuMetrics.px(this, R.dimen.space_lg)
    val nameField = UuTextField(this).apply {
        setSingleLine(true)
        setText(ArchiveConverter.defaultOutputBase(source, targetFormat))
        setHint(ext)
    }
    val needsPassword = (sourceFormat == "zip" || sourceFormat == "7z") && isPasswordProtected(source)
    val passwordField = if (needsPassword) {
        UuTextField(this).apply {
            setSingleLine(true)
            inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_PASSWORD
            setHint(R.string.archive_convert_source_password)
        }
    } else null
    val form = LinearLayout(this).apply {
        orientation = LinearLayout.VERTICAL
        setPadding(pad, 0, pad, 0)
        addView(TextView(this@showArchiveConvertOptions).apply {
            UuMetrics.text(this)
            text = getString(R.string.archive_convert_hint, source.name, sourceFormat.uppercase(Locale.ROOT), ext)
            setPadding(0, 0, 0, UuMetrics.px(this@showArchiveConvertOptions, R.dimen.space_sm))
        })
        addView(TextView(this@showArchiveConvertOptions).apply {
            UuMetrics.text(this)
            text = getString(R.string.archive_convert_name, ext)
            setPadding(0, 0, 0, UuMetrics.px(this@showArchiveConvertOptions, R.dimen.space_xs))
        })
        addView(nameField)
        if (passwordField != null) {
            addView(TextView(this@showArchiveConvertOptions).apply {
                UuMetrics.text(this)
                text = getString(R.string.archive_convert_source_password)
                setPadding(0, UuMetrics.px(this@showArchiveConvertOptions, R.dimen.space_sm), 0, UuMetrics.px(this@showArchiveConvertOptions, R.dimen.space_xs))
            })
            addView(passwordField)
        }
        addView(TextView(this@showArchiveConvertOptions).apply {
            UuMetrics.text(this)
            text = getString(R.string.archive_convert_note)
            setPadding(0, UuMetrics.px(this@showArchiveConvertOptions, R.dimen.space_sm), 0, 0)
        })
    }
    val dialog = UuDialogBuilder(this, keepChainOpen = false)
        .setTitle(R.string.archive_convert_title)
        .setView(UuScrollView(this).apply { addView(form) })
        .setNegativeButton(R.string.action_cancel, null)
        .setPositiveButton(R.string.archive_convert_start, null)
        .create()
    dialog.setOnShowListener {
        dialog.getButton(AlertDialog.BUTTON_POSITIVE).setOnClickListener {
            val base = ArchiveConverter.sanitizeBaseName(nameField.text?.toString().orEmpty(), targetFormat)
            if (base == null) {
                nameField.error = getString(R.string.archive_convert_bad_name)
                return@setOnClickListener
            }
            val directory = source.parentFile ?: activeTab.currentDir
            val output = ArchiveConverter.outputFile(directory, base, targetFormat)
            val sourcePassword = passwordField?.text?.toString().orEmpty()
            dialog.dismiss()
            startArchiveConversion(source, sourceFormat, targetFormat, output, sourcePassword)
        }
    }
    dialog.show()
    dialog.keepTabsTappable()
}

private fun MainActivity.startArchiveConversion(
    source: File,
    sourceFormat: String,
    targetFormat: String,
    output: File,
    sourcePassword: String,
) {
    val level = defaultCompressLevel(prefs, targetFormat)
    val targetPassword = if (prefs.getBoolean("compress_password_enabled", false) &&
        targetFormat in setOf("zip", "7z")) {
        prefs.getString("compress_password", "") ?: ""
    } else ""
    val extractAccessors = extractAccessors(sourceFormat)
    val compressAccessors = compressAccessors(targetFormat)
    val activeAccessors = AtomicReference(extractAccessors)
    val accessors = ProgressAccessors(
        { activeAccessors.get().getCount() },
        { activeAccessors.get().getTotal() },
        { activeAccessors.get().getFileCount() },
        { activeAccessors.get().getFileTotal() },
        { activeAccessors.get().getName() },
        { activeAccessors.get().cancel() },
    )
    val scope = AppDiagnostics.enterIntent("archive_convert", newChain = true)
    val trace = scope.trace
    try {
        val owner = tryStartCompositeOperation(sourceFormat, targetFormat)
        var cancelled = false
        val pd = PollingProgressDialog(
            this,
            getString(R.string.archive_convert_progress, source.name, targetFormat.uppercase(Locale.ROOT)),
            accessors,
            { n, b, t -> compressProgressMessage(this, n, b, t) },
            getString(R.string.action_cancel),
            { cancelled = true; activeAccessors.get().cancel() },
            owner,
            activeTab,
        )
        pd.start()
        featureThread(trace = trace) {
            if (!owner.await()) return@featureThread
            var error: String? = null
            try {
                error = ArchiveConverter.convert(
                    tempRoot = cacheDir,
                    source = source,
                    sourceFormat = sourceFormat,
                    targetFormat = targetFormat,
                    output = output,
                    prefs = prefs,
                    sourcePassword = sourcePassword,
                    targetPassword = targetPassword,
                    level = level,
                    isCancelled = { cancelled || AppDiagnostics.isCancellationRequested() },
                    onStage = { stage ->
                        activeAccessors.set(if (stage == "extract") extractAccessors else compressAccessors)
                    },
                )
                if (error == null && !cancelled) recordPackedTaskOutput(output)
            } catch (e: CancellationException) {
                if (!cancelled) error = "CANCELLED"
            } catch (e: Exception) {
                error = e.message ?: e.javaClass.simpleName
            } finally {
                owner.release()
            }
            runFeatureOnUiThread {
                if (isFinishing || isDestroyed) return@runFeatureOnUiThread
                pd.dismiss()
                if (cancelled || error == "CANCELLED") {
                    toast(getString(R.string.msg_cancelled))
                } else if (error == null) {
                    toast(getString(R.string.archive_convert_done, output.name))
                    navTab(activeTab, activeTab.currentDir)
                } else {
                    failureNotice(getString(R.string.archive_convert_failed, friendlyExtractError(this, error)))
                }
            }
        }
    } finally {
        AppDiagnostics.leaveIntent(scope)
    }
}
