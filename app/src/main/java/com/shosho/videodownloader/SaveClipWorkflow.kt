package com.shosho.videodownloader

import com.shosho.videodownloader.core.TrimRange
import com.shosho.videodownloader.core.VideoInfo
import java.io.File

/**
 * Snapshot of a successfully published clip from a Save-clip export, capturing its original
 * source reference and exact trim selection so "Compress this clip" encodes directly from the
 * original source using the saved range even if the user later edits the trim or queue.
 */
data class SavedClipSnapshot<TUri>(
    val sourceItemId: Long,
    val sourceUri: TUri,
    val displayName: String,
    val info: VideoInfo,
    val trimRange: TrimRange,
)

/**
 * Runs the Save-clip pipeline (with optional follow-up compression directly from the original
 * source), publishing the high-quality clip as soon as its encode completes so cancellation or
 * failure during compression never discards the finished clip, and ensuring no file is published
 * more than once.
 */
internal object SaveClipWorkflow {

    fun <TUri, TPublished> runSaveClipItem(
        sourceItemId: Long,
        sourceUri: TUri,
        displayName: String,
        info: VideoInfo,
        trimRange: TrimRange,
        clipOutFile: File,
        clipOutName: String,
        alsoCompress: Boolean,
        compressedOutFile: File,
        isCancelled: () -> Boolean,
        encodeClip: () -> Unit,
        publishFile: (file: File, desiredName: String) -> TPublished,
        onClipPublished: (published: TPublished, snapshot: SavedClipSnapshot<TUri>) -> Unit,
        encodeCompressed: () -> String,
        onCompressedPublished: (published: TPublished) -> Unit,
        onCompressionFailed: (error: Exception) -> Unit,
    ) {
        if (isCancelled()) throw CancelledException()

        encodeClip()
        if (isCancelled()) {
            clipOutFile.delete()
            throw CancelledException()
        }

        val publishedClip = try {
            publishFile(clipOutFile, clipOutName)
        } finally {
            clipOutFile.delete()
        }
        val snapshot = SavedClipSnapshot(
            sourceItemId = sourceItemId,
            sourceUri = sourceUri,
            displayName = displayName,
            info = info,
            trimRange = trimRange,
        )
        onClipPublished(publishedClip, snapshot)

        if (!alsoCompress) return
        if (isCancelled()) throw CancelledException()

        try {
            val compressedOutName = encodeCompressed()
            if (isCancelled()) {
                compressedOutFile.delete()
                throw CancelledException()
            }
            val publishedCompressed = try {
                publishFile(compressedOutFile, compressedOutName)
            } finally {
                compressedOutFile.delete()
            }
            onCompressedPublished(publishedCompressed)
        } catch (e: CancelledException) {
            compressedOutFile.delete()
            throw e
        } catch (e: InterruptedException) {
            compressedOutFile.delete()
            throw e
        } catch (e: Exception) {
            compressedOutFile.delete()
            onCompressionFailed(e)
        }
    }

    fun <TUri, TQueueItem> buildCompressQueueFromSnapshots(
        snapshots: List<SavedClipSnapshot<TUri>>,
        toQueueItem: (SavedClipSnapshot<TUri>) -> TQueueItem,
    ): List<TQueueItem> = snapshots.map(toQueueItem)
}
