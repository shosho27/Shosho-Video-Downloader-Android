package com.shosho.videodownloader

import java.io.File
import java.nio.file.Files
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class SiteRulesAndStoreTest {

    @Test fun customDownloadNameReplacesSourceTitleAndId() {
        assertEquals("Practice.%(ext)s", Engine.downloadOutputTemplate("Practice"))
        assertEquals("Practice.%(ext)s", Engine.downloadOutputTemplate(" Practice.MP4 "))
        assertEquals("Drill 1.5.%(ext)s", Engine.downloadOutputTemplate("Drill 1.5"))
        assertEquals("100%% effort.%(ext)s", Engine.downloadOutputTemplate("100% effort"))
        assertEquals("bad_name.%(ext)s", Engine.downloadOutputTemplate("bad/name"))
        assertEquals("%(title,description,uploader).140B [%(id)s].%(ext)s", Engine.downloadOutputTemplate(" "))
    }

    @Test fun validatesSupportedSitesAndNormalizesLinkedIn() {
        assertEquals("https://youtu.be/abc123", SiteRules.validateUrl("https://youtu.be/abc123"))
        assertEquals(
            "https://www.linkedin.com/posts/demo",
            SiteRules.validateUrl("https://pt.linkedin.com/posts/demo"),
        )
        assertEquals(
            "https://example.com/watch?v=1",
            SiteRules.extractUrl("Check this out: https://example.com/watch?v=1."),
        )
    }

    @Test(expected = SiteRules.InvalidUrlException::class)
    fun rejectsUnsupportedHost() {
        SiteRules.validateUrl("https://example.com/video.mp4")
    }

    @Test fun nextAvailableFileNeverOverwritesExisting() {
        val dir = Files.createTempDirectory("shosho_out").toFile()
        try {
            val first = OutputStore.nextAvailableFile(dir, "drill.mp4")
            assertEquals("drill.mp4", first.name)
            first.writeText("original")

            val second = OutputStore.nextAvailableFile(dir, "drill.mp4")
            assertEquals("drill (2).mp4", second.name)
            assertNotEquals(first.absolutePath, second.absolutePath)
            second.writeText("copy")

            val third = OutputStore.nextAvailableFile(dir, "drill.mp4")
            assertEquals("drill (3).mp4", third.name)
            assertEquals("original", first.readText())
        } finally {
            dir.deleteRecursively()
        }
    }

    @Test fun resolvesExpectedMimeTypesAndSanitizesNames() {
        assertEquals("video/mp4", OutputStore.mimeTypeFor("clip.mp4"))
        assertEquals("application/pdf", OutputStore.mimeTypeFor("frames.pdf"))
        val safe = OutputStore.sanitizeFileName("bad:name/here?.mp4")
        assertTrue(!safe.contains(':') && !safe.contains('/') && !safe.contains('?'))
        assertTrue(safe.endsWith(".mp4"))
    }
}
