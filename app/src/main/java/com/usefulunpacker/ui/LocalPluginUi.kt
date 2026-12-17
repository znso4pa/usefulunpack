package com.usefulunpacker

import android.app.AlertDialog
import android.content.Context
import android.net.Uri
import android.os.Environment
import android.view.View
import android.widget.LinearLayout
import android.widget.TextView
import org.json.JSONArray
import org.json.JSONObject
import java.io.File

/** Install a user-selected `.zip` package after an explicit same-process/no-sandbox acknowledgement. */
internal fun MainActivity.installLocalPlugin(uri: Uri) {
    val ownerTabId = activeTab.tabId
    val confirm = UuDialogBuilder(this, keepChainOpen = false)
        .setTitle(R.string.plugins_title)
        .setMessage(R.string.plugins_warning)
        .setNegativeButton(R.string.action_cancel, null)
        .setPositiveButton(R.string.plugins_install) { _, _ -> installLocalPluginConfirmed(uri) }
        .create()
    rootDialogToTab(confirm, ownerTabId)
    confirm.keepTabsTappable()
    confirm.show()
}

private fun MainActivity.installLocalPluginConfirmed(uri: Uri) {
    val progress = UuProgressDialog(this).apply {
        setMessage(getString(R.string.plugins_installing))
        setCancelable(false)
        show()
    }
    progress.keepTabsTappable()
    featureThread {
        var failure: AppFailure? = null
        var hostMissing = false
        val plugin = try {
            PluginStore.install(this, uri)
        } catch (_: LinkageError) {
            hostMissing = true
            null
        } catch (e: Exception) {
            failure = AppDiagnostics.begin("local_plugin_install").fail(FailureCode.IO, "Plugin install failed (${e.javaClass.simpleName})", notifyUser = false)
            null
        }
        runFeatureOnUiThread {
            if (isFinishing || isDestroyed) return@runFeatureOnUiThread
            progress.dismiss()
            if (hostMissing) {
                UuNotice.failure(this, getString(R.string.plugins_host_missing), android.widget.Toast.LENGTH_LONG).show()
            } else if (plugin == null) {
                UuNotice.failure(this, getString(R.string.plugins_install_failed, failure?.logId.orEmpty()), android.widget.Toast.LENGTH_LONG).show()
            } else {
                UuNotice.makeText(this, getString(R.string.plugins_installed_ok, plugin.name), android.widget.Toast.LENGTH_LONG).show()
                showLocalPlugins()
            }
        }
    }
}

internal fun MainActivity.showLocalPlugins() {
    val installed = PluginStore.installed(this)
    val enabled = PluginStore.enabledIds(this)
    lateinit var dialog: AlertDialog
    val body = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
    fun text(value: CharSequence) = TextView(this).apply {
        UuMetrics.text(this)
        setText(value)
        setPadding(UuMetrics.px(this@showLocalPlugins, R.dimen.space_lg), UuMetrics.px(this@showLocalPlugins, R.dimen.space_sm),
            UuMetrics.px(this@showLocalPlugins, R.dimen.space_lg), UuMetrics.px(this@showLocalPlugins, R.dimen.space_sm))
    }
    body.addView(text(getString(R.string.plugins_warning)))
    body.addView(UuActionRow(this).apply {
        bind(getString(R.string.plugins_install), navigation = true) {
            dialog.dismiss()
            pluginLauncher?.launch(arrayOf("application/zip", "application/x-zip-compressed", "application/x-zip", "application/octet-stream"))
        }
    })
    if (installed.isEmpty()) {
        body.addView(text(getString(R.string.plugins_empty)))
    } else {
        for (plugin in installed) {
            val state = getString(if (plugin.id in enabled) R.string.plugins_enabled else R.string.plugins_disabled)
            body.addView(UuActionRow(this).apply {
                bind(plugin.name, navigation = true) { showPluginDetail(plugin) }
                valueText = "${plugin.version} · ${plugin.extensions.joinToString()} · ${plugin.abi} · $state"
            })
        }
    }
    dialog = UuDialogBuilder(this).setTitle(R.string.plugins_title)
        .setView(UuScrollView(this).apply { addView(body) })
        .setNegativeButton(R.string.action_close, null)
        .create()
    rootDialogToTab(dialog, activeTab.tabId)
    dialog.belowTabs(fitContent = true)
    dialog.show()
}

private fun MainActivity.showPluginDetail(plugin: LocalPlugin) {
    lateinit var detail: AlertDialog
    val listButton = UuButton(this).apply {
        actionStyle = ActionStyle.TEXT
        setText(R.string.plugins_test_list)
        isEnabled = plugin.canList && plugin.id in PluginStore.enabledIds(this@showPluginDetail)
        setOnClickListener { choosePluginArchive(plugin) }
    }
    val capabilitySwitches = LinkedHashMap<PluginCapability, UuSwitch>()
    var syncing = false
    for (capability in PluginCapability.entries) {
        val sw = UuSwitch(this).apply {
            isChecked = capability in PluginStore.allowedCapabilities(this@showPluginDetail, plugin.id)
            isEnabled = plugin.id in PluginStore.enabledIds(this@showPluginDetail)
        }
        sw.setOnCheckedChangeListener { _, value ->
            if (syncing) return@setOnCheckedChangeListener
            if (value) {
                syncing = true
                sw.isChecked = false
                syncing = false
                confirmPluginCapability(plugin, capability) {
                    syncing = true
                    sw.isChecked = capability in PluginStore.allowedCapabilities(this@showPluginDetail, plugin.id)
                    syncing = false
                }
            } else {
                PluginStore.setCapabilityAllowed(this@showPluginDetail, plugin.id, capability, false)
            }
        }
        capabilitySwitches[capability] = sw
    }
    fun syncCapabilitySwitches() {
        val caps = PluginStore.allowedCapabilities(this, plugin.id)
        val isEnabled = plugin.id in PluginStore.enabledIds(this)
        syncing = true
        for ((cap, sw) in capabilitySwitches) {
            sw.isChecked = cap in caps
            sw.isEnabled = isEnabled
        }
        syncing = false
    }
    val enabled = UuSwitch(this).apply {
        isChecked = plugin.id in PluginStore.enabledIds(this@showPluginDetail)
        setOnCheckedChangeListener { _, value ->
            PluginStore.setEnabled(this@showPluginDetail, plugin.id, value)
            listButton.isEnabled = plugin.canList && value
            syncCapabilitySwitches()
        }
    }
    val info = TextView(this).apply {
        UuMetrics.text(this)
        text = buildString {
            append(getString(R.string.plugins_abi, plugin.abi)).append('\n')
            if (plugin.sha256.length == 64) append("SHA-256  ").append(plugin.sha256.take(16)).append("…\n")
            append(getString(R.string.plugins_extensions, plugin.extensions.joinToString(", "))).append('\n')
            append(getString(R.string.plugins_capabilities,
                if (plugin.canList) getString(R.string.plugins_yes) else getString(R.string.plugins_no),
                if (plugin.canExtract) getString(R.string.plugins_yes) else getString(R.string.plugins_no),
                if (plugin.canPack) getString(R.string.plugins_yes) else getString(R.string.plugins_no),
                if (plugin.canProgress) getString(R.string.plugins_yes) else getString(R.string.plugins_no)))
        }
        setPadding(UuMetrics.px(this@showPluginDetail, R.dimen.space_lg), UuMetrics.px(this@showPluginDetail, R.dimen.space_sm),
            UuMetrics.px(this@showPluginDetail, R.dimen.space_lg), UuMetrics.px(this@showPluginDetail, R.dimen.space_sm))
    }
    val body = LinearLayout(this).apply {
        orientation = LinearLayout.VERTICAL
        addView(UuToggleRow(this@showPluginDetail).apply { bind(getString(R.string.plugins_enabled), enabled) })
        for (capability in PluginCapability.entries) {
            addView(UuToggleRow(this@showPluginDetail).apply {
                bind(getString(R.string.plugins_cap_row, getString(capability.labelRes)), capabilitySwitches.getValue(capability))
            })
        }
        addView(info)
        addView(UuActionBar(this@showPluginDetail).apply {
            addView(listButton)
            addView(UuButton(this@showPluginDetail).apply {
                actionStyle = ActionStyle.DANGER
                setText(R.string.plugins_remove)
                setOnClickListener {
                    UuDialogBuilder(this@showPluginDetail).setTitle(R.string.plugins_remove)
                        .setMessage(R.string.plugins_remove_confirm)
                        .setNegativeButton(R.string.action_cancel, null)
                        .setPositiveButton(R.string.plugins_remove) { _, _ ->
                            val progress = UuProgressDialog(this@showPluginDetail).apply {
                                setMessage(getString(R.string.plugins_removing))
                                setCancelable(false)
                                show()
                            }
                            progress.keepTabsTappable()
                            featureThread {
                                var failure: AppFailure? = null
                                val removed = try {
                                    PluginStore.remove(this@showPluginDetail, plugin)
                                } catch (e: Exception) {
                                    failure = AppDiagnostics.begin("plugin_remove").fail(FailureCode.IO, "Plugin removal failed (${e.javaClass.simpleName})", notifyUser = false)
                                    false
                                }
                                runFeatureOnUiThread {
                                    if (isFinishing || isDestroyed) return@runFeatureOnUiThread
                                    progress.dismiss()
                                    if (removed) {
                                        UuNotice.makeText(this@showPluginDetail, getString(R.string.plugins_removed), android.widget.Toast.LENGTH_SHORT).show()
                                        detail.dismiss()
                                        showLocalPlugins()
                                    } else {
                                        val f = failure ?: AppDiagnostics.begin("plugin_remove").fail(FailureCode.IO, "Plugin removal failed", notifyUser = false)
                                        UuNotice.failure(this@showPluginDetail, getString(R.string.plugins_remove_failed, f.logId), android.widget.Toast.LENGTH_LONG).show()
                                    }
                                }
                            }
                        }.show().keepTabsTappable()
                }
            })
        })
    }
    detail = UuDialogBuilder(this).setTitle(R.string.plugins_detail)
        .setView(UuScrollView(this).apply { addView(body) })
        .setNegativeButton(R.string.action_close, null)
        .create()
    detail.show()
    detail.keepTabsTappable()
}

private fun MainActivity.confirmPluginCapability(plugin: LocalPlugin, capability: PluginCapability, onResult: () -> Unit) {
    UuDialogBuilder(this, keepChainOpen = false).setTitle(R.string.plugins_tools_confirm)
        .setMessage(getString(R.string.plugins_tools_confirm_body) + "\n\n" + getString(capability.labelRes))
        .setNegativeButton(R.string.action_cancel) { _, _ -> onResult() }
        .setPositiveButton(R.string.action_confirm) { _, _ ->
            PluginStore.setCapabilityAllowed(this, plugin.id, capability, true)
            onResult()
        }
        .show().also { it.keepTabsTappable() }
}

private fun MainActivity.choosePluginArchive(plugin: LocalPlugin) {
    if (plugin.id !in PluginStore.enabledIds(this)) {
        UuNotice.makeText(this, R.string.plugins_enable_first, android.widget.Toast.LENGTH_SHORT).show()
        return
    }
    showFolderPicker(this, Environment.getExternalStorageDirectory(), allowFiles = true) { picked ->
        if (picked.isFile) listPluginArchive(plugin, picked)
    }
}

private fun MainActivity.listPluginArchive(plugin: LocalPlugin, archive: File) {
    val progress = UuProgressDialog(this).apply {
        setMessage(getString(R.string.plugins_listing))
        setCancelable(false)
        show()
    }
    progress.keepTabsTappable()
    featureThread {
        var failure: AppFailure? = null
        var hostMissing = false
        val result = try {
            PluginCore.pluginCall(PluginStore.verifiedLibrary(plugin).absolutePath, "list",
                JSONObject().put("archive", archive.absolutePath).toString())
        } catch (_: LinkageError) {
            hostMissing = true
            null
        } catch (e: Exception) {
            failure = AppDiagnostics.begin("local_plugin_list").fail(FailureCode.IO, "Plugin list failed (${e.javaClass.simpleName})", notifyUser = false)
            null
        }
        runFeatureOnUiThread {
            if (isFinishing || isDestroyed) return@runFeatureOnUiThread
            progress.dismiss()
            if (hostMissing) {
                UuNotice.failure(this, getString(R.string.plugins_host_missing), android.widget.Toast.LENGTH_LONG).show()
                return@runFeatureOnUiThread
            }
            if (result == null) {
                UuNotice.failure(this, getString(R.string.plugins_list_failed, failure?.logId.orEmpty()), android.widget.Toast.LENGTH_LONG).show()
                return@runFeatureOnUiThread
            }
            val json = try { JSONObject(result) } catch (_: Exception) { null }
            val error = json?.optString("error").orEmpty()
            if (json == null || error.isNotEmpty()) {
                UuNotice.failure(this, getString(R.string.plugins_list_failed, error.ifEmpty { result }), android.widget.Toast.LENGTH_LONG).show()
                return@runFeatureOnUiThread
            }
            val entries = json.optJSONArray("entries")
            if (entries == null) {
                UuNotice.failure(this, getString(R.string.plugins_list_failed, "missing entries"), android.widget.Toast.LENGTH_LONG).show()
                return@runFeatureOnUiThread
            }
            showPluginEntries(plugin, archive, entries)
        }
    }
}

private fun MainActivity.showPluginEntries(plugin: LocalPlugin, archive: File, entries: JSONArray) {
    val shown = minOf(entries.length(), 200)
    val lines = buildString {
        for (index in 0 until shown) {
            val entry = entries.optJSONObject(index) ?: continue
            append(visibleAgentText(entry.optString("n")))
            append("  ·  ").append(entry.optLong("s", 0)).append(" B")
            if (entry.optBoolean("d")) append("  ·  ").append(getString(R.string.plugins_entry_dir))
            append('\n')
        }
        if (entries.length() > shown) append(getString(R.string.plugins_entries_more, shown))
    }
    val content = TextView(this).apply {
        UuMetrics.text(this)
        setTextIsSelectable(true)
        text = lines.ifBlank { getString(R.string.plugins_empty) }
        setPadding(UuMetrics.px(this@showPluginEntries, R.dimen.space_lg), UuMetrics.px(this@showPluginEntries, R.dimen.space_md),
            UuMetrics.px(this@showPluginEntries, R.dimen.space_lg), UuMetrics.px(this@showPluginEntries, R.dimen.space_md))
    }
    val builder = UuDialogBuilder(this)
        .setTitle(getString(R.string.plugins_entries, entries.length()))
        .setView(UuScrollView(this).apply { addView(content) })
        .setNegativeButton(R.string.action_close, null)
    if (plugin.canExtract) {
        builder.setPositiveButton(R.string.plugins_test_extract) { _, _ -> choosePluginOutput(plugin, archive) }
    }
    val dialog = builder.create()
    dialog.show()
    dialog.keepTabsTappable()
}

private fun MainActivity.choosePluginOutput(plugin: LocalPlugin, archive: File) {
    if (plugin.id !in PluginStore.enabledIds(this)) {
        UuNotice.makeText(this, R.string.plugins_enable_first, android.widget.Toast.LENGTH_SHORT).show()
        return
    }
    val parent = archive.parentFile ?: Environment.getExternalStorageDirectory()
    val base = File(parent, "${archive.nameWithoutExtension}-extracted")
    var output = base
    var suffix = 2
    while (output.exists()) { output = File(parent, "${base.name}-$suffix"); suffix++ }
    if (!output.mkdirs()) {
        UuNotice.failure(this, getString(R.string.plugins_extract_failed, "OUTPUT_DIR"), android.widget.Toast.LENGTH_LONG).show()
        return
    }
    runPluginExtract(plugin, archive, output)
}

private fun MainActivity.runPluginExtract(plugin: LocalPlugin, archive: File, output: File) {
    if (plugin.id !in PluginStore.enabledIds(this)) {
        UuNotice.makeText(this, R.string.plugins_enable_first, android.widget.Toast.LENGTH_SHORT).show()
        return
    }
    val progress = UuProgressDialog(this).apply {
        setMessage(getString(R.string.plugins_extracting))
        setCancelable(false)
        show()
    }
    progress.keepTabsTappable()
    featureThread {
        var failure: AppFailure? = null
        var hostMissing = false
        val result = try {
            PluginCore.pluginCall(PluginStore.verifiedLibrary(plugin).absolutePath, "extract",
                JSONObject().put("archive", archive.absolutePath).put("output", output.absolutePath).toString())
        } catch (_: LinkageError) {
            hostMissing = true
            null
        } catch (e: Exception) {
            failure = AppDiagnostics.begin("local_plugin_extract").fail(FailureCode.IO, "Plugin extract failed (${e.javaClass.simpleName})", notifyUser = false)
            null
        }
        runFeatureOnUiThread {
            if (isFinishing || isDestroyed) return@runFeatureOnUiThread
            progress.dismiss()
            if (hostMissing) {
                UuNotice.failure(this, getString(R.string.plugins_host_missing), android.widget.Toast.LENGTH_LONG).show()
                return@runFeatureOnUiThread
            }
            if (result == null) {
                deleteOutputChecked(output, recursive = true)
                UuNotice.failure(this, getString(R.string.plugins_extract_failed, failure?.logId.orEmpty()), android.widget.Toast.LENGTH_LONG).show()
                return@runFeatureOnUiThread
            }
            val json = try { JSONObject(result) } catch (_: Exception) { null }
            val error = json?.optString("error").orEmpty()
            if (json == null || error.isNotEmpty()) {
                deleteOutputChecked(output, recursive = true)
                UuNotice.failure(this, getString(R.string.plugins_extract_failed, error.ifEmpty { result }), android.widget.Toast.LENGTH_LONG).show()
            } else if (!json.has("extracted") || json.optInt("extracted", -1) < 0) {
                deleteOutputChecked(output, recursive = true)
                UuNotice.failure(this, getString(R.string.plugins_extract_failed, "missing extracted count"), android.widget.Toast.LENGTH_LONG).show()
            } else {
                UuNotice.makeText(this, getString(R.string.plugins_extract_done,
                    json.optInt("extracted", 0), json.optInt("errors", 0)), android.widget.Toast.LENGTH_LONG).show()
            }
        }
    }
}
