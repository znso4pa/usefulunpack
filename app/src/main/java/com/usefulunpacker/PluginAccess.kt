package com.usefulunpacker

/**
 * Separates explicit user-driven plugin actions (file preview/extract from UI,
 * manual terminal commands) from automated callers (Agent, MCP, UUT/workflows).
 * Automated callers additionally require the user to opt the plugin in under
 * Settings -> Local plugins for the specific capability being used and, when
 * the workspace is a project, to keep the plugin id in the project's whitelist.
 */
internal object PluginAccess {
    private val automated = ThreadLocal<Boolean>()

    fun isAutomated(): Boolean = automated.get() == true

    fun <T> automated(block: () -> T): T {
        val previous = automated.get()
        automated.set(true)
        try { return block() } finally { automated.set(previous) }
    }

    fun requirePlugin(id: String, capability: PluginCapability = PluginCapability.LIST) {
        if (!isAutomated()) return
        if (!PluginRegistry.canAutomate(id) || !PluginRegistry.can(id, capability)) {
            throw McpInputException("PLUGIN_PERMISSION_REQUIRED: enable the plugin and allow ${capability.key} for Agent/MCP/UU access in Settings")
        }
        val workspace = WorkspaceContext.current() ?: return
        val project = WorkspaceProject.open(workspace)
        if (project != null && !project.pluginAllowed(id)) {
            throw McpInputException("PLUGIN_NOT_ALLOWED_IN_WORKSPACE")
        }
    }

    fun requireFormat(format: String, capability: PluginCapability = PluginCapability.LIST) {
        if (!format.startsWith("plugin:")) return
        requirePlugin(format.removePrefix("plugin:"), capability)
    }
}
