package com.usefulunpacker

import androidx.appcompat.app.AppCompatActivity
import java.io.File
import java.util.concurrent.CopyOnWriteArrayList

internal interface MediaPreviewProvider {
    val id: String
    val kind: String
    val extensions: Set<String>?
    fun supports(file: File): Boolean
    fun preview(activity: AppCompatActivity, file: File)
}

internal interface MediaTranscodeProvider {
    val id: String
    val kind: String
    fun targets(file: File): List<String>
    fun transcode(activity: MainActivity, file: File, target: String): Boolean
}

/** External media providers registered for a plugin id; gated by media-preview/transcode grants. */
internal interface PluginMediaPreviewProvider : MediaPreviewProvider {
    val pluginId: String
}

internal interface PluginMediaTranscodeProvider : MediaTranscodeProvider {
    val pluginId: String
}

internal data class MediaProviderInfo(
    val id: String,
    val kind: String,
    val detail: String,
    val engine: String = "external",
)

/**
 * Decouples preview/transcode UI from concrete engines. Built-in providers wrap
 * the existing image/audio/video/text and ffmpeg + MediaCodec/v2v paths;
 * external modules or plugins can register additional providers through
 * [registerPreviewProvider]/[registerTranscodeProvider] or the plugin-scoped
 * wrappers [registerPluginPreviewProvider]/[registerPluginTranscodeProvider].
 * Providers are tried in registration order with safe fallback to the next one.
 */
internal object MediaPipeline {
    private val lock = Any()
    private val previewProviders = CopyOnWriteArrayList<MediaPreviewProvider>()
    private val transcodeProviders = CopyOnWriteArrayList<MediaTranscodeProvider>()
    private var builtinsInstalled = false
    @Volatile private var capabilityOracle: ((String, PluginCapability) -> Boolean)? = null

    private val imageProvider = object : MediaPreviewProvider {
        override val id = "builtin-image"; override val kind = "preview"
        override val extensions: Set<String> = setOf("jpg", "jpeg", "png", "gif", "webp", "bmp")
        override fun supports(file: File) = file.extension.lowercase() in extensions
        override fun preview(activity: AppCompatActivity, file: File) { showImagePreview(activity, file) }
    }
    private val audioProvider = object : MediaPreviewProvider {
        override val id = "builtin-audio"; override val kind = "preview"
        override val extensions: Set<String> = setOf("mp3", "ogg", "wav", "aac", "flac", "aif", "aiff", "m4a")
        override fun supports(file: File) = file.extension.lowercase() in extensions
        override fun preview(activity: AppCompatActivity, file: File) { playAudio(activity, file) }
    }
    private val videoProvider = object : MediaPreviewProvider {
        override val id = "builtin-video"; override val kind = "preview"
        override val extensions: Set<String> = setOf("mp4", "mkv", "avi", "mov", "webm")
        override fun supports(file: File) = file.extension.lowercase() in extensions
        override fun preview(activity: AppCompatActivity, file: File) { playVideo(activity, file) }
    }
    private val textProvider = object : MediaPreviewProvider {
        override val id = "builtin-text"; override val kind = "preview"
        override val extensions: Set<String>? = null
        override fun supports(file: File) = true
        override fun preview(activity: AppCompatActivity, file: File) { showTextPreview(activity, file) }
    }
    private val builtinTranscode = object : MediaTranscodeProvider {
        override val id = "builtin-media"; override val kind = "transcode"
        override fun targets(file: File): List<String> =
            mediaColumnsFor(file).flatMap { it.second }.filter { it.available }.map { it.fmt }
        override fun transcode(activity: MainActivity, file: File, target: String): Boolean {
            if (target !in targets(file)) return false
            convertMedia(activity, file, target)
            return true
        }
    }

    private fun ensureBuiltinsLocked() {
        if (builtinsInstalled) return
        previewProviders.add(imageProvider)
        previewProviders.add(audioProvider)
        previewProviders.add(videoProvider)
        previewProviders.add(textProvider)
        transcodeProviders.add(builtinTranscode)
        builtinsInstalled = true
    }

    private class PluginPreviewAdapter(
        override val pluginId: String,
        private val delegate: MediaPreviewProvider,
    ) : PluginMediaPreviewProvider {
        override val id: String = delegate.id
        override val kind: String = delegate.kind
        override val extensions: Set<String>? = delegate.extensions
        override fun supports(file: File): Boolean = delegate.supports(file)
        override fun preview(activity: AppCompatActivity, file: File) = delegate.preview(activity, file)
    }

    private class PluginTranscodeAdapter(
        override val pluginId: String,
        private val delegate: MediaTranscodeProvider,
    ) : PluginMediaTranscodeProvider {
        override val id: String = delegate.id
        override val kind: String = delegate.kind
        override fun targets(file: File): List<String> = delegate.targets(file)
        override fun transcode(activity: MainActivity, file: File, target: String): Boolean =
            delegate.transcode(activity, file, target)
    }

    fun registerPreviewProvider(provider: MediaPreviewProvider) {
        synchronized(lock) {
            ensureBuiltinsLocked()
            previewProviders.removeAll { it.id == provider.id }
            previewProviders.add(0, provider)
        }
    }

    fun registerTranscodeProvider(provider: MediaTranscodeProvider) {
        synchronized(lock) {
            ensureBuiltinsLocked()
            transcodeProviders.removeAll { it.id == provider.id }
            transcodeProviders.add(0, provider)
        }
    }

    /** Expose a plugin-provided preview provider, gated by the MEDIA_PREVIEW capability. */
    fun registerPluginPreviewProvider(pluginId: String, provider: MediaPreviewProvider) {
        registerPreviewProvider(PluginPreviewAdapter(pluginId, provider))
    }

    /** Expose a plugin-provided transcode provider, gated by the TRANSCODE capability. */
    fun registerPluginTranscodeProvider(pluginId: String, provider: MediaTranscodeProvider) {
        registerTranscodeProvider(PluginTranscodeAdapter(pluginId, provider))
    }

    private fun capabilityAllowed(pluginId: String, capability: PluginCapability): Boolean {
        capabilityOracle?.let { return it(pluginId, capability) }
        val app = App.instanceOrNull()
        return if (app != null) capability in PluginStore.allowedCapabilities(app, pluginId)
        else PluginRegistry.can(pluginId, capability)
    }

    private fun previewAllowed(provider: MediaPreviewProvider): Boolean =
        provider !is PluginMediaPreviewProvider || capabilityAllowed(provider.pluginId, PluginCapability.MEDIA_PREVIEW)

    private fun transcodeAllowed(provider: MediaTranscodeProvider): Boolean =
        provider !is PluginMediaTranscodeProvider || capabilityAllowed(provider.pluginId, PluginCapability.TRANSCODE)

    internal fun previewProviderFor(file: File): MediaPreviewProvider? = synchronized(lock) {
        ensureBuiltinsLocked()
        previewProviders.firstOrNull { previewAllowed(it) && it.supports(file) }
    }

    internal fun transcodeProviderFor(file: File, target: String): MediaTranscodeProvider? = synchronized(lock) {
        ensureBuiltinsLocked()
        transcodeProviders.firstOrNull { transcodeAllowed(it) && target in it.targets(file) }
    }

    internal fun transcodeTargets(file: File): List<String> = synchronized(lock) {
        ensureBuiltinsLocked()
        transcodeProviders.filter(::transcodeAllowed).flatMap { it.targets(file) }.distinct()
    }

    fun previewOrText(activity: AppCompatActivity, file: File) {
        val scope = AppDiagnostics.enterIntent("media_preview")
        try {
            val candidates = synchronized(lock) {
                ensureBuiltinsLocked()
                previewProviders.filter { previewAllowed(it) && it.supports(file) }
            }
            for (provider in candidates) {
                try {
                    provider.preview(activity, file)
                    return
                } catch (e: Exception) {
                    scope.trace.fail(FailureCode.IO, "Media preview provider ${provider.id} failed (${e.javaClass.simpleName})", e)
                }
            }
            showTextPreview(activity, file)
        } catch (e: Exception) {
            scope.trace.fail(FailureCode.IO, "Media preview failed (${e.javaClass.simpleName})", e)
            throw e
        } finally {
            AppDiagnostics.leaveIntent(scope)
        }
    }

    fun transcode(activity: MainActivity, file: File, target: String): Boolean {
        val candidates = synchronized(lock) {
            ensureBuiltinsLocked()
            transcodeProviders.filter { transcodeAllowed(it) && target in it.targets(file) }
        }
        for (provider in candidates) {
            try {
                if (provider.transcode(activity, file, target)) return true
            } catch (e: Exception) {
                AppDiagnostics.begin("media_transcode").fail(FailureCode.IO,
                    "Media transcoder ${provider.id} failed (${e.javaClass.simpleName})", notifyUser = false)
            }
        }
        return false
    }

    fun descriptors(): List<MediaProviderInfo> = synchronized(lock) {
        ensureBuiltinsLocked()
        previewProviders.map {
            MediaProviderInfo(it.id, it.kind, it.extensions?.joinToString(",") ?: "fallback", engineOf(it.id))
        } + transcodeProviders.map {
            MediaProviderInfo(it.id, it.kind, it.targets(File("sample.mp3")).joinToString(","), engineOf(it.id))
        }
    }

    private fun engineOf(id: String): String = when (id) {
        "builtin-media" -> "ffmpeg+mediacodec/v2v"
        "builtin-image", "builtin-audio", "builtin-video", "builtin-text" -> "android"
        else -> "external"
    }

    internal fun setCapabilityOracleForTests(oracle: ((String, PluginCapability) -> Boolean)?) {
        capabilityOracle = oracle
    }

    internal fun resetForTests() {
        synchronized(lock) {
            previewProviders.clear()
            transcodeProviders.clear()
            builtinsInstalled = false
        }
        capabilityOracle = null
    }
}
