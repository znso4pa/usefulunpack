package com.usefulunpacker

import com.usefulunpacker.skills.AppSkillDefinition
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test

class AgentToolPolicyTest {
    @Test fun policyDocumentIsMachineReadableAndForbidListIsEnforced() {
        val doc = AgentToolPolicy.document()
        assertEquals(1, doc.getInt("schemaVersion"))
        val forbid = doc.getJSONArray("forbid")
        assertTrue((0 until forbid.length()).any { forbid.getString(it) == "RUN_SHELL" })
        assertTrue(doc.getJSONObject("approvalTiers").has("DESTRUCTIVE"))
        assertTrue(doc.getJSONObject("permissions").has("READ_ONLY"))
        assertFalse(AgentToolPolicy.allows(AgentPermission.FULL_LOCAL, AgentTaskMode.GENERAL, "RUN_SHELL"))
        assertTrue(AgentToolPolicy.allows(AgentPermission.ARCHIVES, AgentTaskMode.ARCHIVES, "PLUGIN_SAMPLE"))
        assertFalse(AgentToolPolicy.allows(AgentPermission.READ_ONLY, AgentTaskMode.ARCHIVES, "PLUGIN_SAMPLE"))
        assertTrue(AgentToolPolicy.allows(AgentPermission.EDIT_FILES, AgentTaskMode.GENERAL, "WORKFLOW_WORKSPACE_OVERVIEW"))
        assertFalse(AgentToolPolicy.allows(AgentPermission.ARCHIVES, AgentTaskMode.GENERAL, "WORKFLOW_X"))

        assertEquals(AgentApprovalTier.DESTRUCTIVE, agentApprovalTier("DELETE_FILE", JSONObject()))
        assertEquals(AgentApprovalTier.DESTRUCTIVE, agentApprovalTier("RUN_UU", JSONObject()))
        assertEquals(AgentApprovalTier.DESTRUCTIVE, agentApprovalTier("WRITE_TEXT", JSONObject().put("overwrite", true)))
        assertEquals(AgentApprovalTier.PLUGIN_EXEC, agentApprovalTier("PLUGIN_SAMPLE", JSONObject()))
        assertEquals(AgentApprovalTier.PLUGIN_EXEC, agentApprovalTier("WORKFLOW", JSONObject()))
        assertEquals(AgentApprovalTier.WORKSPACE_WRITE, agentApprovalTier("WRITE_TEXT", JSONObject()))
    }

    @Test fun dynamicPluginAndWorkflowSkillsArePermissionAndModeGated() {
        val pluginSchema = JSONObject().put("type", "object")
            .put("properties", JSONObject().put("action", JSONObject().put("type", "string")))
            .put("required", JSONArray().put("action")).put("additionalProperties", false)
        val workflowSchema = JSONObject().put("type", "object").put("properties", JSONObject())
            .put("required", JSONArray()).put("additionalProperties", false)
        val skills = listOf(
            AppSkillDefinition("PLUGIN_SAMPLE", "plugin", pluginSchema),
            AppSkillDefinition("WORKFLOW_DEMO", "workflow", workflowSchema),
        )
        val readOnly = AgentPermission.READ_ONLY.tools(skills, AgentTaskMode.GENERAL)
        val archives = AgentPermission.ARCHIVES.tools(skills, AgentTaskMode.ARCHIVES)
        val edit = AgentPermission.EDIT_FILES.tools(skills, AgentTaskMode.GENERAL)
        assertFalse(readOnly.containsKey("PLUGIN_SAMPLE"))
        assertTrue(archives.containsKey("PLUGIN_SAMPLE"))
        assertTrue(archives.getValue("PLUGIN_SAMPLE").accepts(JSONObject().put("action", "list")))
        assertTrue(edit.containsKey("PLUGIN_SAMPLE"))
        assertTrue(edit.containsKey("WORKFLOW_DEMO"))
        assertFalse(archives.containsKey("WORKFLOW_DEMO"))
        assertNotNull(AgentPermission.FULL_LOCAL.tools(skills, AgentTaskMode.SCRIPTS)["WORKFLOW_DEMO"])
    }
}
