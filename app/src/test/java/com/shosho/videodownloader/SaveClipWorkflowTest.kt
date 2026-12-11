package com.shosho.videodownloader

import com.shosho.videodownloader.core.CompressSettings
import com.shosho.videodownloader.core.TrimRange
import com.shosho.videodownloader.core.VideoInfo
import java.io.File
import java.io.IOException
import java.nio.file.Files
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test

class SaveClipWorkflowTest {

    private val sampleInfo = VideoInfo(
        width = 1920,
        height = 1080,
        fps = 30.0,
        durationSec = 30.0,
        hasAudio = true,
    )

    @Test fun cancelDuringCompressionPreservesPublishedClipAndNeverDoublePublishes() {
        val dir = Files.createTempDirectory("shosho_workflow_cancel").toFile()
        try {
            val clipFile = File(dir, "clip.mp4")
            val compressedFile = File(dir, "compressed.mp4")
            val publishedNames = mutableListOf<String>()
            val snapshots = mutableListOf<SavedClipSnapshot<String>>()
            var cancelled = false
            var compressFailed = false

            try {
                SaveClipWorkflow.runSaveClipItem(
                    sourceItemId = 42L,
                    sourceUri = "content://source/original.mp4",
                    displayName = "Original.mp4",
                    info = sampleInfo,
                    trimRange = TrimRange(5_000L, 12_000L),
                    clipOutFile = clipFile,
                    clipOutName = "My Clip.mp4",
                    alsoCompress = true,
                    compressedOutFile = compressedFile,
                    isCancelled = { cancelled },
                    encodeClip = { clipFile.writeText("high-quality-clip") },
                    publishFile = { file, name ->
                        assertTrue("Temp file must exist during publication", file.exists())
                        publishedNames += name
                        name
                    },
                    onClipPublished = { _, snapshot -> snapshots += snapshot },
                    encodeCompressed = {
                        // Clip must already be published before compression begins.
                        assertEquals(listOf("My Clip.mp4"), publishedNames)
                        compressedFile.writeText("partial-compressed")
                        cancelled = true
                        throw CancelledException()
                    },
                    onCompressedPublished = { fail("Cancelled compression must not publish") },
                    onCompressionFailed = { compressFailed = true },
                )
                fail("Expected CancelledException")
            } catch (_: CancelledException) {
                // Expected
            }

            assertFalse("Cancellation should not be recorded as a compression error", compressFailed)
            assertEquals(listOf("My Clip.mp4"), publishedNames)
            assertEquals(1, snapshots.size)
            assertEquals("content://source/original.mp4", snapshots.single().sourceUri)
            assertEquals(TrimRange(5_000L, 12_000L), snapshots.single().trimRange)
            assertFalse("Temp clip should be deleted after publishing", clipFile.exists())
            assertFalse("Partial compressed file should be deleted on cancel", compressedFile.exists())
        } finally {
            dir.deleteRecursively()
        }
    }

    @Test fun compressionFailureAfterSavingPreservesClipAndReportsCompressedFailure() {
        val dir = Files.createTempDirectory("shosho_workflow_fail").toFile()
        try {
            val clipFile = File(dir, "clip.mp4")
            val compressedFile = File(dir, "compressed.mp4")
            val publishedNames = mutableListOf<String>()
            val snapshots = mutableListOf<SavedClipSnapshot<String>>()
            var failureMessage: String? = null

            SaveClipWorkflow.runSaveClipItem(
                sourceItemId = 7L,
                sourceUri = "content://source/game.mp4",
                displayName = "Game.mp4",
                info = sampleInfo,
                trimRange = TrimRange(1_000L, 15_000L),
                clipOutFile = clipFile,
                clipOutName = "Drill.mp4",
                alsoCompress = true,
                compressedOutFile = compressedFile,
                isCancelled = { false },
                encodeClip = { clipFile.writeText("high-quality-clip") },
                publishFile = { _, name ->
                    publishedNames += name
                    name
                },
                onClipPublished = { _, snapshot -> snapshots += snapshot },
                encodeCompressed = {
                    compressedFile.writeText("oversized-attempt")
                    throw IOException("Could not get under 9.5 MB")
                },
                onCompressedPublished = { fail("Failed compression must not publish") },
                onCompressionFailed = { e -> failureMessage = e.message },
            )

            assertEquals(listOf("Drill.mp4"), publishedNames)
            assertEquals("Could not get under 9.5 MB", failureMessage)
            assertEquals(1, snapshots.size)
            assertEquals(TrimRange(1_000L, 15_000L), snapshots.single().trimRange)
            assertFalse(clipFile.exists())
            assertFalse(compressedFile.exists())
        } finally {
            dir.deleteRecursively()
        }
    }

    @Test fun saveAndCompressPublishesEachOutputOnceInOrder() {
        val dir = Files.createTempDirectory("shosho_workflow_ok").toFile()
        try {
            val clipFile = File(dir, "clip.mp4")
            val compressedFile = File(dir, "compressed.mp4")
            val publishedOrder = mutableListOf<String>()
            val snapshots = mutableListOf<SavedClipSnapshot<String>>()

            SaveClipWorkflow.runSaveClipItem(
                sourceItemId = 1L,
                sourceUri = "content://source/a.mp4",
                displayName = "A.mp4",
                info = sampleInfo,
                trimRange = TrimRange(900L, 1_400L),
                clipOutFile = clipFile,
                clipOutName = "Short.mp4",
                alsoCompress = true,
                compressedOutFile = compressedFile,
                isCancelled = { false },
                encodeClip = { clipFile.writeText("clip") },
                publishFile = { _, name ->
                    publishedOrder += name
                    name
                },
                onClipPublished = { _, snapshot -> snapshots += snapshot },
                encodeCompressed = {
                    assertEquals(listOf("Short.mp4"), publishedOrder)
                    compressedFile.writeText("compressed")
                    "Short C2C 30fps.mp4"
                },
                onCompressedPublished = { },
                onCompressionFailed = { fail("Unexpected compression failure: ${it.message}") },
            )

            assertEquals(listOf("Short.mp4", "Short C2C 30fps.mp4"), publishedOrder)
            assertEquals(1, snapshots.size)
            assertFalse(clipFile.exists())
            assertFalse(compressedFile.exists())
        } finally {
            dir.deleteRecursively()
        }
    }

    @Test fun compressShortcutUsesSavedSnapshotsAcrossTrimEditsAndPartialBatch() {
        val dir = Files.createTempDirectory("shosho_workflow_batch").toFile()
        try {
            data class FakeQueueItem(val id: Long, val uri: String, val trim: TrimRange)

            val savedSnapshots = mutableListOf<SavedClipSnapshot<String>>()
            val items = listOf(
                Triple(10L, "content://source/one.mp4", TrimRange(1_000L, 5_000L)),
                Triple(11L, "content://source/two.mp4", TrimRange(3_000L, 8_000L)),
                Triple(12L, "content://source/three.mp4", TrimRange(2_000L, 7_000L)),
            )

            items.forEachIndexed { idx, (id, uri, trim) ->
                val clipFile = File(dir, "clip_$idx.mp4")
                val compFile = File(dir, "comp_$idx.mp4")
                runCatching {
                    SaveClipWorkflow.runSaveClipItem(
                        sourceItemId = id,
                        sourceUri = uri,
                        displayName = "Video$idx.mp4",
                        info = sampleInfo,
                        trimRange = trim,
                        clipOutFile = clipFile,
                        clipOutName = "Video$idx.mp4",
                        alsoCompress = false,
                        compressedOutFile = compFile,
                        isCancelled = { false },
                        encodeClip = {
                            if (idx == 1) throw IOException("Damaged video")
                            clipFile.writeText("ok")
                        },
                        publishFile = { _, name -> name },
                        onClipPublished = { _, snap -> savedSnapshots += snap },
                        encodeCompressed = { throw AssertionError("Should not compress") },
                        onCompressedPublished = { },
                        onCompressionFailed = { },
                    )
                }
            }

            // Partial batch captured only the 2 successfully saved clips (items 0 and 2).
            assertEquals(2, savedSnapshots.size)

            // Even if the user edits the current trim or queue afterward, restoring from snapshots
            // uses the original source URIs and exact saved trim ranges.
            val restored = SaveClipWorkflow.buildCompressQueueFromSnapshots(savedSnapshots) { snap ->
                FakeQueueItem(snap.sourceItemId, snap.sourceUri, snap.trimRange)
            }
            assertEquals(
                listOf(
                    FakeQueueItem(10L, "content://source/one.mp4", TrimRange(1_000L, 5_000L)),
                    FakeQueueItem(12L, "content://source/three.mp4", TrimRange(2_000L, 7_000L)),
                ),
                restored,
            )

            // When every save fails, no snapshots are captured (shortcut stays hidden).
            val emptyRestored = SaveClipWorkflow.buildCompressQueueFromSnapshots(emptyList<SavedClipSnapshot<String>>()) {
                FakeQueueItem(it.sourceItemId, it.sourceUri, it.trimRange)
            }
            assertTrue(emptyRestored.isEmpty())
        } finally {
            dir.deleteRecursively()
        }
    }

    @Test fun halfSecondBoundaryPassesAt500MsAndFailsAt499MsInBothModes() {
        val exact500 = TrimRange(900L, 1_400L)
        val short499 = TrimRange(900L, 1_399L)
        val durationMs = 10_000L
        val durationSec = 10.0

        val compress500 = CompressSettings(9.5, exact500.startSec, exact500.endSec, 720, null, true)
        val compress499 = CompressSettings(9.5, short499.startSec, short499.endSec, 720, null, true)

        // Compress MP4 & Save + Compress: 900..1400 ms passes both TrimRange and CompressSettings
        assertNull(exact500.problem(durationMs))
        assertNull(compress500.problem(durationSec, exact500, durationMs))
        assertNull(compress500.problem(durationSec))

        // 900..1399 ms fails both TrimRange and CompressSettings
        assertNotNull(short499.problem(durationMs))
        assertNotNull(compress499.problem(durationSec, short499, durationMs))
        assertNotNull(compress499.problem(durationSec))
    }
}
