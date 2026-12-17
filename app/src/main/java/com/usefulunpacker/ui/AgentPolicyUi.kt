package com.usefulunpacker

import android.app.AlertDialog
import android.text.InputType
import android.widget.LinearLayout
import android.widget.TextView
import android.widget.Toast
import java.io.File
import java.nio.file.Files
import java.nio.file.StandardCopyOption

/** View the machine-readable Agent policy, inspect overrides and edit the workspace policy file. */
internal fun MainActivity.showAgentToolPolicyDialog() {
    val workspace = WorkspaceProject.findFor(activeTab.currentDir)?.root ?: activeTab.currentDir
    val policyFile = File(workspace, AgentToolPolicy.POLICY_FILE_NAME)
    lateinit var dialog: AlertDialog
    val body = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
    val docView = TextView(this).apply {
        UuMetrics.text(this)
        setTextIsSelectable(true)
    }
    val fileView = TextView(this).apply {
        UuMetrics.text(this)
        setTextIsSelectable(true)
    }
    fun render() {
        docView.text = AgentToolPolicy.document(workspace).toString(2)
        fileView.text = getString(R.string.agent_policy_workspace_file, policyFile.absolutePath,
            if (policyFile.isFile) getString(R.string.agent_policy_file_present) else getString(R.string.agent_policy_file_absent))
    }
    fun editPolicy() {
        val existing = if (policyFile.isFile) policyFile.readText(Charsets.UTF_8) else
            "{\n  \"schema\": 1,\n  \"forbid\": [],\n  \"approvalTiers\": {},\n  \"quotas\": {}\n}"
        val input = UuTextField(this).apply {
            setSingleLine(false)
            inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_FLAG_MULTI_LINE
            maxLines = 12
            setText(existing)
        }
        UuDialogBuilder(this, keepChainOpen = false).setTitle(R.string.agent_policy_edit)
            .setMessage(R.string.agent_policy_tighten_notice)
            .setView(UuScrollView(this).apply { addView(input) })
            .setNegativeButton(R.string.action_cancel, null)
            .setPositiveButton(R.string.action_confirm) { _, _ ->
                val raw = input.text?.toString().orEmpty().trim()
                val error = try {
                    if (policyFile.exists() && Files.isSymbolicLink(policyFile.toPath())) {
                        throw IllegalArgumentException("Policy file cannot be a symbolic link")
                    }
                    if (raw.isEmpty()) {
                        if (policyFile.exists() && !deleteOutputChecked(policyFile)) throw IllegalStateException("Delete failed")
                    } else {
                        val json = org.json.JSONObject(raw)
                        val allowed = setOf("schema", "forbid", "approvalTiers", "quotas")
                        if (json.keys().asSequence().any { it !in allowed }) throw IllegalArgumentException("Unknown policy key")
                        if (json.optInt("schema", 1) != AgentToolPolicy.SCHEMA_VERSION) throw IllegalArgumentException("Unsupported schema")
                        if (raw.toByteArray(Charsets.UTF_8).size > 64 * 1024) throw IllegalArgumentException("Policy is too large")
                        val temp = Files.createTempFile(workspace.toPath(), ".uu-policy-", ".tmp")
                        try {
                            temp.toFile().writeText(json.toString(2), Charsets.UTF_8)
                            Files.move(temp, policyFile.toPath(), StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING)
                        } finally {
                            Files.deleteIfExists(temp)
                        }
                        AgentToolPolicy.invalidate(workspace)
                    }
                    null
                } catch (e: Exception) {
                    e.message ?: e.javaClass.simpleName
                }
                if (error == null) {
                    toast(getString(R.string.agent_policy_saved))
                    render()
                } else {
                    toast(getString(R.string.agent_policy_save_failed, error))
                }
            }
            .show().also { it.keepTabsTappable() }
    }
    body.addView(fileView)
    body.addView(docView)
    body.addView(UuActionBar(this).apply {
        addView(UuButton(this@showAgentToolPolicyDialog).apply {
            actionStyle = ActionStyle.TEXT
            setText(R.string.agent_policy_copy)
            setOnClickListener {
                copyToClipboard(this@showAgentToolPolicyDialog, docView.text.toString())
                toast(getString(R.string.agent_policy_copied))
            }
        })
        addView(UuButton(this@showAgentToolPolicyDialog).apply {
            actionStyle = ActionStyle.TEXT
            setText(R.string.agent_policy_edit)
            setOnClickListener { editPolicy() }
        })
        addView(UuButton(this@showAgentToolPolicyDialog).apply {
            actionStyle = ActionStyle.TEXT
            setText(R.string.agent_policy_reset)
            setOnClickListener {
                UuDialogBuilder(this@showAgentToolPolicyDialog, keepChainOpen = false).setTitle(R.string.agent_policy_reset)
                    .setMessage(R.string.agent_policy_reset_confirm)
                    .setNegativeButton(R.string.action_cancel, null)
                    .setPositiveButton(R.string.action_confirm) { _, _ ->
                        if (policyFile.exists() && deleteOutputChecked(policyFile)) {
                            AgentToolPolicy.invalidate(workspace)
                            toast(getString(R.string.agent_policy_reset_done))
                            render()
                        } else if (!policyFile.exists()) {
                            render()
                        } else {
                            toast(getString(R.string.agent_policy_save_failed, "IO"))
                        }
                    }
                    .show().also { it.keepTabsTappable() }
            }
        })
    })
    render()
    dialog = UuDialogBuilder(this, keepChainOpen = false).setTitle(R.string.agent_policy_title)
        .setView(UuScrollView(this).apply { addView(body) })
        .setNegativeButton(R.string.action_close, null)
        .create()
    dialog.window?.decorView?.setTag(R.id.taskCenterPanel, true)
    rootDialogToTab(dialog, activeTab.tabId)
    dialog.keepTabsTappable()
    dialog.show()
}
