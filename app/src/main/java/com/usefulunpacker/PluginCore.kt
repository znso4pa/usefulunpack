package com.usefulunpacker

/**
 * Thin JNI bridge to the built-in plugin host. It only loads app-private
 * libraries that the user explicitly installed; nothing here is reachable from
 * an archive, the Agent, MCP or UU/UUT.
 */
object PluginCore {
    init { System.loadLibrary("archive_plugin_core") }

    /** Returns `{abi,id,name,version,extensions,capabilities}` or throws IOException. */
    external fun pluginProbe(path: String): String?

    /** `operation` is `list`, `extract` or `pack`; both strings are UTF-8 JSON. */
    external fun pluginCall(path: String, operation: String, request: String): String?

    /** Drop a cached library before its file is replaced on update. */
    external fun pluginForget(path: String)

    /** Cooperative ABI v2 progress/cancel state for the active plugin call. */
    external fun pluginProgressCount(): Long
    external fun pluginProgressTotal(): Long
    external fun pluginProgressName(): String?
    external fun pluginCancel()
}
