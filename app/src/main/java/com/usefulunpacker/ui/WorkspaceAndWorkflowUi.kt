package com.usefulunpacker

import android.app.AlertDialog
import android.text.InputType
import android.view.View
import android.widget.LinearLayout
import android.widget.TextView
import android.widget.Toast
import java.io.File

/** Project workspace management: status, config edit/import/export, artifacts, chains and workflows. */
internal fun MainActivity.showWorkspaceProjectDialog(root: File? = activeTab.currentDir) {
    val start = if (root != null && root.isDirectory) root else activeTab.currentDir
    val initial = WorkspaceProject.open(start) ?: WorkspaceProject.findFor(start)
    val projectRoot = initial?.root ?: start
    lateinit var dialog: AlertDialog
    val body = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }

    fun textRow(value: String) = TextView(this).apply {
        UuMetrics.text(this)
        setTextIsSelectable(true)
        text = value
        setPadding(UuMetrics.px(this@showWorkspaceProjectDialog, R.dimen.space_lg), UuMetrics.px(this@showWorkspaceProjectDialog, R.dimen.space_sm),
            UuMetrics.px(this@showWorkspaceProjectDialog, R.dimen.space_lg), UuMetrics.px(this@showWorkspaceProjectDialog, R.dimen.space_sm))
    }

    fun editConfig(project: WorkspaceProject) {
        val encoding = UuTextField(this).apply { setSingleLine(true); setText(project.config.encoding) }
        val dictionary = UuTextField(this).apply { setSingleLine(true); setText(project.config.dictionary); setHint(R.string.workspace_project_dictionary_hint) }
        val parallel = UuTextField(this).apply {
            inputType = InputType.TYPE_CLASS_NUMBER; setSingleLine(true); setText(project.config.parallel.toString())
        }
        val whitelist = UuTextField(this).apply {
            setSingleLine(true); setText(project.config.pluginWhitelist.joinToString(","))
            setHint(R.string.workspace_project_plugins_hint)
        }
        fun field(label: Int, input: View) = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            addView(TextView(this@showWorkspaceProjectDialog).apply {
                UuMetrics.text(this); text = getString(label)
            })
            addView(input)
        }
        val form = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            addView(field(R.string.settings_text_encoding, encoding))
            addView(field(R.string.workspace_project_dictionary_label, dictionary))
            addView(field(R.string.settings_parallel_threads, parallel))
            addView(field(R.string.workspace_project_plugins_label, whitelist))
        }
        UuDialogBuilder(this, keepChainOpen = false).setTitle(R.string.workspace_project_edit)
            .setView(UuScrollView(this).apply { addView(form) })
            .setNegativeButton(R.string.action_cancel, null)
            .setPositiveButton(R.string.action_confirm) { _, _ ->
                val parallelValue = parallel.text?.toString()?.trim()?.toIntOrNull()
                val ids = whitelist.text?.toString().orEmpty().split(',').map { it.trim() }.filter { it.isNotEmpty() }
                featureThread(trace = null) {
                    val error = try {
                        project.replaceConfig(WorkspaceProjectConfig(
                            encoding = encoding.text?.toString()?.trim().orEmpty(),
                            dictionary = dictionary.text?.toString()?.trim().orEmpty(),
                            parallel = parallelValue ?: -1,
                            pluginWhitelist = ids,
                        ))
                        WorkspaceProject.applyRuntimeSettings(projectRoot, prefs)
                        null
                    } catch (e: Exception) {
                        e.message ?: e.javaClass.simpleName
                    }
                    runFeatureOnUiThread {
                        if (isFinishing || isDestroyed) return@runFeatureOnUiThread
                        if (error == null) {
                            toast(getString(R.string.workspace_project_saved))
                            dialog.dismiss()
                            showWorkspaceProjectDialog(projectRoot)
                        } else {
                            toast(getString(R.string.workspace_project_save_failed, error))
                        }
                    }
                }
            }
            .show().also { it.keepTabsTappable() }
    }

    fun importConfig(project: WorkspaceProject) {
        val input = UuTextField(this).apply {
            setSingleLine(false)
            inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_FLAG_MULTI_LINE
            maxLines = 10
            setText(project.exportConfig())
            setHint(R.string.workspace_project_import_hint)
        }
        UuDialogBuilder(this, keepChainOpen = false).setTitle(R.string.workspace_project_import)
            .setMessage(R.string.workspace_project_import_hint)
            .setView(UuScrollView(this).apply { addView(input) })
            .setNegativeButton(R.string.action_cancel, null)
            .setPositiveButton(R.string.action_confirm) { _, _ ->
                featureThread(trace = null) {
                    val error = try { project.importConfig(input.text?.toString().orEmpty()); null }
                    catch (e: Exception) { e.message ?: e.javaClass.simpleName }
                    runFeatureOnUiThread {
                        if (isFinishing || isDestroyed) return@runFeatureOnUiThread
                        if (error == null) {
                            toast(getString(R.string.workspace_project_imported))
                            dialog.dismiss()
                            showWorkspaceProjectDialog(projectRoot)
                        } else {
                            toast(getString(R.string.workspace_project_import_failed, error))
                        }
                    }
                }
            }
            .show().also { it.keepTabsTappable() }
    }

    fun showChains(project: WorkspaceProject) {
        val records = project.chainRecords(60)
        val text = if (records.isEmpty()) getString(R.string.task_center_empty)
        else records.joinToString("\n") { record ->
            val id = record.optString("id")
            val state = record.optString("state")
            val feature = record.optString("feature")
            "${id} · ${state} · ${feature} · ${record.optLong("recordedAt")}"
        }
        UuDialogBuilder(this, keepChainOpen = false).setTitle(R.string.workspace_project_chains_action)
            .setView(UuScrollView(this).apply { addView(textRow(text)) })
            .setNegativeButton(R.string.action_close, null)
            .show().also { it.keepTabsTappable() }
    }

    fun refreshBody() {
        body.removeAllViews()
        val project = WorkspaceProject.open(projectRoot)
        if (project == null) {
            body.addView(textRow(getString(R.string.workspace_project_uninitialized, projectRoot.absolutePath)))
            body.addView(UuActionRow(this).apply {
                bind(getString(R.string.workspace_project_init), navigation = true) {
                    featureThread(trace = null) {
                        val error = try { WorkspaceProject.initialize(projectRoot); null }
                        catch (e: Exception) { e.message ?: e.javaClass.simpleName }
                        runFeatureOnUiThread {
                            if (isFinishing || isDestroyed) return@runFeatureOnUiThread
                            if (error == null) {
                                toast(getString(R.string.workspace_project_initialized))
                                WorkspaceProject.applyRuntimeSettings(projectRoot, prefs)
                                refreshBody()
                            } else {
                                toast(getString(R.string.workspace_project_failed, error))
                            }
                        }
                    }
                }
            })
        } else {
            body.addView(textRow(buildString {
                append(getString(R.string.workspace_project_status, project.name, project.id, project.schema))
                append("\n").append(getString(R.string.workspace_project_encoding, project.config.encoding))
                append("\n").append(getString(R.string.workspace_project_parallel, project.config.parallel))
                append("\n").append(getString(R.string.workspace_project_dictionary,
                    project.config.dictionary.ifEmpty { "-" }, project.dictionaryTerms().size))
                append("\n").append(getString(R.string.workspace_project_plugins,
                    project.config.pluginWhitelist.joinToString(", ").ifEmpty { getString(R.string.workspace_project_plugins_all) }))
                append("\n").append(getString(R.string.workspace_project_artifacts, project.artifactsDir.absolutePath))
                append("\n").append(getString(R.string.workspace_project_chains_count, project.chainRecords().size))
                if (project.schema < WorkspaceProject.SCHEMA) append("\n").append(getString(R.string.workspace_project_needs_migration))
            }))
            if (project.schema < WorkspaceProject.SCHEMA) {
                body.addView(UuActionRow(this).apply {
                    bind(getString(R.string.workspace_project_migrate), navigation = true) {
                        val migrated = project.migrate()
                        toast(getString(if (migrated) R.string.workspace_project_migrated else R.string.workspace_project_migrate_noop))
                        refreshBody()
                    }
                })
            }
            body.addView(UuActionRow(this).apply {
                bind(getString(R.string.workspace_project_edit), navigation = true) { editConfig(project) }
            })
            body.addView(UuActionRow(this).apply {
                bind(getString(R.string.workspace_project_open_artifacts), navigation = true) {
                    val dir = project.artifactsDir
                    if (!dir.isDirectory) dir.mkdirs()
                    dialog.dismiss()
                    if (dir.isDirectory) enterBrowserAt(activeTab, dir)
                    else toast(getString(R.string.workspace_project_artifacts_missing))
                }
            })
            body.addView(UuActionRow(this).apply {
                bind(getString(R.string.workspace_project_export), navigation = true) {
                    copyToClipboard(this@showWorkspaceProjectDialog, project.exportConfig())
                    toast(getString(R.string.workspace_project_exported))
                }
            })
            body.addView(UuActionRow(this).apply {
                bind(getString(R.string.workspace_project_import), navigation = true) { importConfig(project) }
            })
            body.addView(UuActionRow(this).apply {
                bind(getString(R.string.workflow_manager_title), navigation = true) {
                    dialog.dismiss()
                    showWorkflowManager(project.root)
                }
            })
            body.addView(UuActionRow(this).apply {
                bind(getString(R.string.script_center_title), navigation = true) {
                    dialog.dismiss()
                    showScriptLocalizationCenter(project.sourcesDir.takeIf { it.isDirectory } ?: project.root)
                }
            })
            body.addView(UuActionRow(this).apply {
                bind(getString(R.string.workspace_project_chains_action), navigation = true) { showChains(project) }
            })
        }
    }

    dialog = UuDialogBuilder(this, keepChainOpen = false).setTitle(R.string.workspace_project_title)
        .setView(UuScrollView(this).apply { addView(body) })
        .setNegativeButton(R.string.action_close, null)
        .create()
    dialog.window?.decorView?.setTag(R.id.taskCenterPanel, true)
    rootDialogToTab(dialog, activeTab.tabId)
    dialog.keepTabsTappable()
    refreshBody()
    dialog.show()
}

internal fun MainActivity.showWorkflowManager(workspace: File = activeTab.currentDir) {
    val root = if (workspace.isDirectory) workspace else activeTab.currentDir
    lateinit var dialog: AlertDialog
    val body = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }

    fun installDialog() {
        val input = UuTextField(this).apply {
            setSingleLine(false)
            inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_FLAG_MULTI_LINE
            maxLines = 8
            setHint(R.string.workflow_install_hint)
        }
        UuDialogBuilder(this, keepChainOpen = false).setTitle(R.string.workflow_install)
            .setMessage(R.string.workflow_install_hint)
            .setView(UuScrollView(this).apply { addView(input) })
            .setNegativeButton(R.string.action_cancel, null)
            .setPositiveButton(R.string.action_confirm) { _, _ ->
                val raw = input.text?.toString().orEmpty().trim()
                if (raw.isEmpty()) return@setPositiveButton
                featureThread(trace = null) {
                    val error = try {
                        if (raw.startsWith("{")) WorkflowRepository.install(raw)
                        else {
                            val file = UuText.resolve(root, raw)
                            if (!file.isFile) throw McpInputException("Workflow file not found: $raw")
                            WorkflowRepository.installFile(file)
                        }
                        null
                    } catch (e: Exception) { e.message ?: e.javaClass.simpleName }
                    runFeatureOnUiThread {
                        if (isFinishing || isDestroyed) return@runFeatureOnUiThread
                        if (error == null) {
                            toast(getString(R.string.workflow_installed))
                            dialog.dismiss()
                            showWorkflowManager(root)
                        } else {
                            toast(getString(R.string.workflow_install_failed, error))
                        }
                    }
                }
            }
            .show().also { it.keepTabsTappable() }
    }

    fun runDialog(pkg: WorkflowPackage) {
        val fields = LinkedHashMap<String, UuTextField>()
        val form = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        for ((key, default) in pkg.parameters) {
            val field = UuTextField(this).apply {
                setSingleLine(true); setText(default); setHint(key)
            }
            fields[key] = field
            form.addView(TextView(this).apply { UuMetrics.text(this); text = key })
            form.addView(field)
        }
        if (pkg.parameters.isEmpty()) form.addView(TextView(this).apply {
            UuMetrics.text(this); setText(R.string.workflow_no_parameters)
        })
        UuDialogBuilder(this, keepChainOpen = false).setTitle(getString(R.string.workflow_run_title, pkg.name))
            .setView(UuScrollView(this).apply { addView(form) })
            .setNegativeButton(R.string.action_cancel, null)
            .setPositiveButton(R.string.workflow_run) { _, _ ->
                val variables = fields.mapValues { it.value.text?.toString().orEmpty() }
                featureThread(trace = null) {
                    val current = WorkflowRepository.get(pkg.id)
                    val result = if (current == null) null
                    else WorkflowRunner.runPackage(current, root, source = TaskSource.UI, variables = variables)
                    runFeatureOnUiThread {
                        if (isFinishing || isDestroyed) return@runFeatureOnUiThread
                        if (result == null) {
                            toast(getString(R.string.workflow_not_found, pkg.id))
                        } else {
                            val state = result.optString("state", "FAILED")
                            val taskId = result.optString("taskId")
                            toast(getString(R.string.workflow_run_result, pkg.name, state, taskId))
                        }
                    }
                }
            }
            .show().also { it.keepTabsTappable() }
    }

    fun detail(pkg: WorkflowPackage) {
        val params = pkg.parameters.entries.joinToString(", ") { (k, v) -> "$k=${v.ifEmpty { "<empty>" }}" }.ifEmpty { "-" }
        val steps = pkg.steps.mapIndexed { index, step ->
            val condition = step.condition.takeIf { it.isNotEmpty() }?.let { " [if $it]" }.orEmpty()
            val retries = step.retries.takeIf { it > 0 }?.let { " [retries=$it]" }.orEmpty()
            "${index + 1}. ${step.name}: ${step.command}$condition$retries"
        }.joinToString("\n")
        val info = TextView(this).apply {
            UuMetrics.text(this)
            setTextIsSelectable(true)
            text = buildString {
                append(pkg.name).append(" (").append(pkg.id).append(" v").append(pkg.version).append(")\n")
                if (pkg.description.isNotBlank()) append(pkg.description).append('\n')
                append(getString(R.string.workflow_parameters, params)).append('\n')
                append(steps)
            }
        }
        val buttons = UuActionBar(this)
        buttons.addView(UuButton(this).apply {
            actionStyle = ActionStyle.TEXT
            setText(R.string.workflow_run)
            setOnClickListener { runDialog(pkg) }
        })
        buttons.addView(UuButton(this).apply {
            actionStyle = ActionStyle.TEXT
            setText(R.string.workflow_export)
            setOnClickListener {
                val text = WorkflowRepository.exportText(pkg.id)
                if (text == null) toast(getString(R.string.workflow_not_found, pkg.id))
                else {
                    copyToClipboard(this@showWorkflowManager, text)
                    toast(getString(R.string.workflow_exported))
                }
            }
        })
        buttons.addView(UuButton(this).apply {
            actionStyle = ActionStyle.TEXT
            setText(R.string.workflow_remove)
            setOnClickListener {
                UuDialogBuilder(this@showWorkflowManager, keepChainOpen = false).setTitle(R.string.workflow_remove)
                    .setMessage(R.string.workflow_remove_confirm)
                    .setNegativeButton(R.string.action_cancel, null)
                    .setPositiveButton(R.string.action_confirm) { _, _ ->
                        if (WorkflowRepository.remove(pkg.id)) {
                            toast(getString(R.string.workflow_removed))
                            dialog.dismiss()
                            showWorkflowManager(root)
                        } else {
                            toast(getString(R.string.workflow_not_found, pkg.id))
                        }
                    }
                    .show().also { it.keepTabsTappable() }
            }
        })
        val content = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            addView(UuScrollView(this@showWorkflowManager).apply { addView(info) })
            addView(buttons)
        }
        UuDialogBuilder(this, keepChainOpen = false).setTitle(R.string.workflow_detail)
            .setView(content)
            .setNegativeButton(R.string.action_close, null)
            .show().also { it.keepTabsTappable() }
    }

    fun refreshBody() {
        body.removeAllViews()
        val packages = WorkflowRepository.list()
        body.addView(TextView(this).apply {
            UuMetrics.text(this)
            text = getString(R.string.workflow_manager_intro, root.absolutePath)
            setPadding(UuMetrics.px(this@showWorkflowManager, R.dimen.space_lg), UuMetrics.px(this@showWorkflowManager, R.dimen.space_sm),
                UuMetrics.px(this@showWorkflowManager, R.dimen.space_lg), UuMetrics.px(this@showWorkflowManager, R.dimen.space_sm))
        })
        body.addView(UuActionRow(this).apply {
            bind(getString(R.string.workflow_install), navigation = true) { installDialog() }
        })
        if (packages.isEmpty()) body.addView(TextView(this).apply {
            UuMetrics.text(this); text = getString(R.string.workflow_empty)
        })
        for (pkg in packages) {
            val paramSummary = if (pkg.parameters.isEmpty()) "" else " · ${pkg.parameters.keys.joinToString(",")}"
            body.addView(UuActionRow(this).apply {
                bind(pkg.name, "${pkg.id} v${pkg.version} · ${pkg.steps.size} steps$paramSummary", navigation = true) {
                    detail(pkg)
                }
            })
        }
    }

    dialog = UuDialogBuilder(this, keepChainOpen = false).setTitle(R.string.workflow_manager_title)
        .setView(UuScrollView(this).apply { addView(body) })
        .setNegativeButton(R.string.action_close, null)
        .create()
    dialog.window?.decorView?.setTag(R.id.taskCenterPanel, true)
    rootDialogToTab(dialog, activeTab.tabId)
    dialog.keepTabsTappable()
    refreshBody()
    dialog.show()
}
