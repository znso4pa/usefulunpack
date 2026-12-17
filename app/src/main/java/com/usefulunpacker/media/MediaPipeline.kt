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

internal data class MediaProviderInfo(val id: String, val kind: String, val detail: String)

/**
 * Decouples preview/transcode UI from concrete engines. Built-in providers wrap
 * the existing image/audio/video/text paths; external plugins or optional
 * codec modules can register additional providers without changing callers.
 */
internal object MediaPipeline {
    private val lock = Any()
    private val previewProviders = CopyOnWriteArrayList<MediaPreviewProvider>()
    private val transcodeProviders = CopyOnWriteArrayList<MediaTranscodeProvider>()
    private var builtinsInstalled = false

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

    internal fun previewProviderFor(file: File): MediaPreviewProvider? = synchronized(lock) {
        ensureBuiltinsLocked()
        previewProviders.firstOrNull { it.supports(file) }
    }

    internal fun transcodeProviderFor(file: File, target: String): MediaTranscodeProvider? = synchronized(lock) {
        ensureBuiltinsLocked()
        transcodeProviders.firstOrNull { target in it.targets(file) }
    }

    internal fun transcodeTargets(file: File): List<String> = synchronized(lock) {
        ensureBuiltinsLocked()
        transcodeProviders.flatMap { it.targets(file) }.distinct()
    }

    fun previewOrText(activity: AppCompatActivity, file: File) {
        val scope = AppDiagnostics.enterIntent("media_preview")
        try {
            val provider = previewProviderFor(file)
            if (provider != null) provider.preview(activity, file) else showTextPreview(activity, file)
        } catch (e: Exception) {
            scope.trace.fail(FailureCode.IO, "Media preview failed (${e.javaClass.simpleName})", e)
            throw e
        } finally {
            AppDiagnostics.leaveIntent(scope)
        }
    }

    fun transcode(activity: MainActivity, file: File, target: String): Boolean {
        val provider = transcodeProviderFor(file, target) ?: return false
        return provider.transcode(activity, file, target)
    }

    fun descriptors(): List<MediaProviderInfo> = synchronized(lock) {
        ensureBuiltinsLocked()
        previewProviders.map { MediaProviderInfo(it.id, it.kind, it.extensions?.joinToString(",") ?: "fallback") } +
            transcodeProviders.map { MediaProviderInfo(it.id, it.kind, it.targets(File("sample.mp3")).joinToString(",")) }
    }

    internal fun resetForTests() {
        synchronized(lock) {
            previewProviders.clear()
            transcodeProviders.clear()
            builtinsInstalled = false
        }
    }
}
