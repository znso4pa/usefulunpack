package com.usefulunpacker

import android.content.Context

/** Enabled plugin extensions for the pure `formatOfName` lookup. Refreshed on app start and plugin changes. */
internal object PluginRegistry {
    @Volatile private var byExtension: Map<String, String> = emptyMap()
    @Volatile private var byId: Map<String, LocalPlugin> = emptyMap()

    @Synchronized
    fun refresh(context: Context) {
        val enabled = PluginStore.enabledIds(context)
        val plugins = PluginStore.installed(context).filter { it.id in enabled && it.canList }
        byId = plugins.associateBy { it.id }
        byExtension = buildMap {
            for (plugin in plugins) for (extension in plugin.extensions) {
                put(extension.lowercase(), plugin.id)
            }
        }
    }

    fun formatFor(name: String): String? {
        val extension = name.substringAfterLast('.', "").lowercase()
        if (extension.isEmpty()) return null
        return byExtension[extension]?.let { "plugin:$it" }
    }

    fun plugin(id: String): LocalPlugin? = byId[id]
}
