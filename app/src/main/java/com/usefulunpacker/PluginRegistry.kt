package com.usefulunpacker

import android.content.Context

/** Enabled plugin extensions for the pure `formatOfName` lookup. Refreshed on app start and plugin changes. */
internal object PluginRegistry {
    @Volatile private var byExtension: Map<String, String> = emptyMap()
    @Volatile private var byId: Map<String, LocalPlugin> = emptyMap()
    @Volatile private var enabledPlugins: List<LocalPlugin> = emptyList()
    @Volatile private var allowedCaps: Map<String, Set<PluginCapability>> = emptyMap()

    @Synchronized
    fun refresh(context: Context) {
        val enabled = PluginStore.enabledIds(context)
        val plugins = PluginStore.installed(context).filter { it.id in enabled }
        enabledPlugins = plugins
        val capMap = PluginStore.allowedCapabilitiesMap(context)
        val enabledIds = plugins.map { it.id }.toSet()
        allowedCaps = capMap.filterKeys { it in enabledIds }
        byId = plugins.associateBy { it.id }
        byExtension = buildMap {
            for (plugin in plugins.filter { it.canList }) for (extension in plugin.extensions) {
                val key = extension.lowercase()
                if (key !in this) put(key, plugin.id)
            }
        }
    }

    fun listablePlugins(): List<LocalPlugin> = enabledPlugins.filter { it.canList }
    fun canAutomate(id: String): Boolean = allowedCaps[id]?.isNotEmpty() == true
    fun can(id: String, capability: PluginCapability): Boolean = capability in allowedCaps[id].orEmpty()
    fun allowedCapabilities(id: String): Set<PluginCapability> = allowedCaps[id].orEmpty()
    fun automationPlugins(): List<LocalPlugin> = enabledPlugins.filter { it.id in allowedCaps }
    fun enabledPluginsSnapshot(): List<LocalPlugin> = enabledPlugins
    fun extractablePlugins(): List<LocalPlugin> = enabledPlugins.filter { it.canList && it.canExtract }
    fun packablePlugins(): List<LocalPlugin> = enabledPlugins.filter { it.canPack }
    fun mergeablePlugins(): List<LocalPlugin> = enabledPlugins.filter { it.canList && it.canExtract && it.canPack }
    fun extensionFor(id: String): String? = byId[id]?.extensions?.firstOrNull()
    fun labelFor(id: String): String? = byId[id]?.let { plugin ->
        val extension = plugin.extensions.firstOrNull()
        if (extension.isNullOrEmpty()) plugin.name else "${plugin.name} (.$extension)"
    }

    fun formatFor(name: String): String? {
        val extension = name.substringAfterLast('.', "").lowercase()
        if (extension.isEmpty()) return null
        return byExtension[extension]?.let { "plugin:$it" }
    }

    fun plugin(id: String): LocalPlugin? = byId[id]
}
