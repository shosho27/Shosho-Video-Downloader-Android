package com.shosho.videodownloader

import android.content.Context
import android.graphics.Bitmap
import android.media.MediaMetadataRetriever
import android.net.Uri
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.util.LruCache
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicInteger

/**
 * Asynchronous, bounded-memory thumbnail strip extractor.
 * - Uses Android MediaMetadataRetriever directly on content:// URIs (no upfront file copy).
 * - Reuses cached strips within the current session via an LruCache capped at 6 strips (~3 MB max).
 * - Cancels obsolete requests immediately via a generation token when switching videos.
 */
object ThumbnailStripLoader {
    private const val MAX_CACHED_STRIPS = 6
    private const val THUMB_MAX_DIM = 180

    sealed class State {
        data object Idle : State()
        data class Loading(val partial: List<Bitmap>) : State()
        data class Ready(val bitmaps: List<Bitmap>) : State()
        data class Error(val message: String) : State()
    }

    private val cache = object : LruCache<String, List<Bitmap>>(MAX_CACHED_STRIPS) {}
    private val executor = Executors.newSingleThreadExecutor { r ->
        Thread(r, "shosho-thumbnails").apply { isDaemon = true }
    }
    private val mainHandler = Handler(Looper.getMainLooper())
    private val generation = AtomicInteger(0)

    fun cancelPending() {
        generation.incrementAndGet()
    }

    fun load(
        context: Context,
        uri: Uri,
        durationMs: Long,
        count: Int = 10,
        onState: (State) -> Unit,
    ) {
        val safeCount = count.coerceIn(4, 16)
        val key = "${uri}#${safeCount}"
        val cached = cache.get(key)
        if (cached != null && cached.isNotEmpty() && cached.none { it.isRecycled }) {
            mainHandler.post { onState(State.Ready(cached)) }
            return
        }

        val token = generation.incrementAndGet()
        mainHandler.post { onState(State.Loading(emptyList())) }
        val appContext = context.applicationContext

        executor.execute {
            if (generation.get() != token) return@execute
            val retriever = MediaMetadataRetriever()
            val results = mutableListOf<Bitmap>()
            try {
                retriever.setDataSource(appContext, uri)
                val durUs = if (durationMs > 0L) {
                    durationMs * 1000L
                } else {
                    (retriever.extractMetadata(MediaMetadataRetriever.METADATA_KEY_DURATION)?.toLongOrNull() ?: 0L) * 1000L
                }
                if (durUs <= 0L) {
                    if (generation.get() == token) {
                        mainHandler.post { onState(State.Error("Could not read video timeline for thumbnails.")) }
                    }
                    return@execute
                }

                for (i in 0 until safeCount) {
                    if (generation.get() != token) return@execute
                    val fraction = (i + 0.5) / safeCount.toDouble()
                    val timeUs = (durUs * fraction).toLong().coerceIn(0L, (durUs - 1000L).coerceAtLeast(0L))
                    val frame = extractScaledFrame(retriever, timeUs)
                    if (frame != null) {
                        results += frame
                        val snapshot = results.toList()
                        if (generation.get() == token) {
                            mainHandler.post { onState(State.Loading(snapshot)) }
                        }
                    }
                }

                if (generation.get() != token) return@execute
                if (results.isEmpty()) {
                    mainHandler.post { onState(State.Error("Thumbnails unavailable for this video format.")) }
                } else {
                    val finalList = results.toList()
                    cache.put(key, finalList)
                    mainHandler.post { onState(State.Ready(finalList)) }
                }
            } catch (e: SecurityException) {
                if (generation.get() == token) {
                    mainHandler.post { onState(State.Error("Video permission expired — please re-open the video.")) }
                }
            } catch (e: Exception) {
                if (generation.get() == token) {
                    mainHandler.post { onState(State.Error("Could not decode thumbnails: ${e.message ?: "unsupported format"}")) }
                }
            } finally {
                runCatching { retriever.release() }
            }
        }
    }

    private fun extractScaledFrame(retriever: MediaMetadataRetriever, timeUs: Long): Bitmap? {
        return if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O_MR1) {
            retriever.getScaledFrameAtTime(
                timeUs,
                MediaMetadataRetriever.OPTION_CLOSEST_SYNC,
                THUMB_MAX_DIM,
                THUMB_MAX_DIM,
            )
        } else {
            val raw = retriever.getFrameAtTime(timeUs, MediaMetadataRetriever.OPTION_CLOSEST_SYNC) ?: return null
            val scale = THUMB_MAX_DIM.toFloat() / maxOf(raw.width, raw.height).coerceAtLeast(1)
            if (scale >= 1f) {
                raw
            } else {
                val w = (raw.width * scale).toInt().coerceAtLeast(1)
                val h = (raw.height * scale).toInt().coerceAtLeast(1)
                val scaled = Bitmap.createScaledBitmap(raw, w, h, true)
                if (scaled !== raw) raw.recycle()
                scaled
            }
        }
    }
}
