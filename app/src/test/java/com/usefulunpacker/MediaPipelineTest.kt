package com.usefulunpacker

import androidx.appcompat.app.AppCompatActivity
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

class MediaPipelineTest {
    @After fun cleanup() { MediaPipeline.resetForTests() }

    @Test fun builtInProvidersRouteExistingExtensionsAndTargets() {
        MediaPipeline.resetForTests()
        val ids = MediaPipeline.descriptors().map { it.id }
        assertTrue(ids.containsAll(listOf("builtin-image", "builtin-audio", "builtin-video", "builtin-text", "builtin-media")))
        assertEquals("builtin-image", MediaPipeline.previewProviderFor(File("a.PNG"))!!.id)
        assertEquals("builtin-audio", MediaPipeline.previewProviderFor(File("a.mp3"))!!.id)
        assertEquals("builtin-video", MediaPipeline.previewProviderFor(File("a.mp4"))!!.id)
        assertEquals("builtin-text", MediaPipeline.previewProviderFor(File("a.unknown"))!!.id)
        assertTrue(MediaPipeline.transcodeTargets(File("a.mp3")).containsAll(listOf("mp3", "ogg", "wav", "aac")))
        assertEquals("builtin-media", MediaPipeline.transcodeProviderFor(File("a.mp3"), "ogg")!!.id)
        assertEquals(null, MediaPipeline.transcodeProviderFor(File("a.png"), "mp3"))
    }

    @Test fun externalProvidersCanRegisterAndTakePrecedence() {
        MediaPipeline.resetForTests()
        val custom = object : MediaPreviewProvider {
            override val id = "test-provider"
            override val kind = "preview"
            override val extensions: Set<String> = setOf("xyz")
            override fun supports(file: File) = file.extension.lowercase() in extensions
            override fun preview(activity: AppCompatActivity, file: File) = Unit
        }
        MediaPipeline.registerPreviewProvider(custom)
        assertEquals("test-provider", MediaPipeline.previewProviderFor(File("sample.xyz"))!!.id)
        // Registering the same id replaces rather than duplicates.
        MediaPipeline.registerPreviewProvider(custom)
        assertEquals(1, MediaPipeline.descriptors().count { it.id == "test-provider" })
        val customTranscode = object : MediaTranscodeProvider {
            override val id = "test-transcode"
            override val kind = "transcode"
            override fun targets(file: File) = listOf("custom")
            override fun transcode(activity: MainActivity, file: File, target: String) = true
        }
        MediaPipeline.registerTranscodeProvider(customTranscode)
        assertNotNull(MediaPipeline.transcodeProviderFor(File("x.txt"), "custom"))
        assertTrue(MediaPipeline.transcodeTargets(File("x.txt")).contains("custom"))
        assertFalse(MediaPipeline.descriptors().none { it.id == "test-transcode" })
    }
}
