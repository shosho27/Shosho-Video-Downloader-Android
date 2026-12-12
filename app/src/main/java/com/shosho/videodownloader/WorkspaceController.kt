package com.shosho.videodownloader

import android.content.Context
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Build
import android.provider.OpenableColumns
import com.shosho.videodownloader.core.AutoPlan
import com.shosho.videodownloader.core.CaptionLine
import com.shosho.videodownloader.core.Captions
import com.shosho.videodownloader.core.CompressSettings
import com.shosho.videodownloader.core.FeedItem
import com.shosho.videodownloader.core.Markers
import com.shosho.videodownloader.core.Podcast
import com.shosho.videodownloader.core.PodcastEpisode
import com.shosho.videodownloader.core.PackageBuilder
import com.shosho.videodownloader.core.PdfLimitExceededException
import com.shosho.videodownloader.core.Preset
import com.shosho.videodownloader.core.SamplingSettings
import com.shosho.videodownloader.core.TrimRange
import com.shosho.videodownloader.core.VideoInfo
import com.shosho.videodownloader.core.formatTimeMs
import com.shosho.videodownloader.core.timestampDecimals
import com.shosho.videodownloader.core.formatTimestamp
import com.shosho.videodownloader.core.sanitizeLogText
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import java.io.File
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicLong

enum class AppTab { DOWNLOAD, WORKSPACE }

enum class OutputMode { SAVE_CLIP, COMPRESS_MP4, FRAMES_PDF }

data class VideoQueueItem(
    val id: Long,
    val uri: Uri,
    val displayName: String,
    val info: VideoInfo? = null,
    val probeError: String? = null,
    val trimRange: TrimRange = TrimRange(0L, 0L),
    val isTrimCustomized: Boolean = false,
    /** Split points (ms) for Split at markers, sorted. */
    val markers: List<Long> = emptyList(),
) {
    val effectiveTrimRange: TrimRange
        get() {
            val dur = info?.durationMs ?: return trimRange
            return if (trimRange.endMs > 0L) trimRange.clampedTo(dur) else TrimRange.full(dur)
        }
}

data class ExportItemFailure(val sourceName: String, val reason: String)

data class WorkspaceUiState(
    val activeTab: AppTab = AppTab.DOWNLOAD,
    val appVersionLabel: String = "",
    // Download tab state
    val downloadRunning: Boolean = false,
    val downloadProgress: Int = 0,
    val downloadStatus: String = "Ready",
    val lastDownloadName: String? = null,
    val lastDownloadUri: Uri? = null,
    val lastDownloadSizeBytes: Long = 0L,
    val updatingYtDlp: Boolean = false,

    val transcriptRunning: Boolean = false,
    val transcriptStatus: String = "",
    val transcriptTitle: String? = null,
    val transcriptMeta: String = "",
    val transcriptLines: List<CaptionLine> = emptyList(),
    val transcriptTimestamps: Boolean = false,
    val speechModel: SpeechModel = SpeechModel.STANDARD,
    /** A podcast show page's episodes, for the episode picker; empty when there's nothing to pick. */
    val episodes: List<FeedItem> = emptyList(),
    val episodesShow: String = "",

    val appUpdate: AppUpdater.Update? = null,
    val appUpdating: Boolean = false,
    /** A verified update APK waiting for the Activity to open the installer. */
    val pendingInstallApk: java.io.File? = null,
    // Video workspace state
    val queue: List<VideoQueueItem> = emptyList(),
    val activeIndex: Int = 0,
    val outputMode: OutputMode = OutputMode.SAVE_CLIP,
    val customOutputName: String = "",
    val saveClipAlsoCompress: Boolean = false,
    // Compression settings (defaults preserved from Clip to Claude)
    val compressTargetMbText: String = "9.5",
    val compressAuto: Boolean = true,
    val compressMaxSideText: String = "720",
    val compressFpsText: String = "",
    val compressIncludeAudio: Boolean = true,
    // Frames PDF settings (defaults preserved from Clip to Claude DETAILED preset)
    val pdfFpsText: String = "1",
    val pdfMaxSideText: String = "1600",
    val pdfJpegQualityText: String = "3",
    /** Frames at the video's own resolution (Max side ignored). */
    val framesFullQuality: Boolean = false,
    // Active export job state
    val exportRunning: Boolean = false,
    val exportOverallProgress: Int = 0,
    val exportItemProgress: Int = 0,
    val exportStatus: String = "",
    val exportSummaryFolder: String? = null,
    val lastExportMode: OutputMode? = null,
    val savedClipTargets: List<SavedClipSnapshot<Uri>> = emptyList(),
    val savedClipCustomName: String = "",
    val publishedOutputs: List<OutputStore.PublishedFile> = emptyList(),
    val exportFailures: List<ExportItemFailure> = emptyList(),
    val exportCancelled: Boolean = false,
    // Diagnostics
    val logLines: List<String> = emptyList(),
    val logExpanded: Boolean = false,
) {
    val activeVideo: VideoQueueItem? get() = queue.getOrNull(activeIndex)
    val isAnyJobRunning: Boolean get() = downloadRunning || exportRunning || updatingYtDlp || transcriptRunning || appUpdating
    val transcriptText: String get() = Captions.format(transcriptLines, transcriptTimestamps)
}

/**
 * Application-scoped, lifecycle-safe state and serial job coordinator.
 * Survives screen rotation, app switching, and picker returns.
 */
object WorkspaceController {
    private const val MAX_LOG_LINES = 300
    private const val C2C_FOLDER = "ClipToClaude"
    private const val CLIPS_FOLDER = "ShoshoClips"

    private val _state = MutableStateFlow(WorkspaceUiState())
    val state: StateFlow<WorkspaceUiState> = _state.asStateFlow()

    private val jobExecutor = Executors.newSingleThreadExecutor { r ->
        Thread(r, "shosho-worker").apply { isDaemon = true }
    }
    private val probeExecutor = Executors.newSingleThreadExecutor { r ->
        Thread(r, "shosho-probe").apply { isDaemon = true }
    }

    private val nextItemId = AtomicLong(1L)
    private val nextOpId = AtomicLong(1L)
    @Volatile private var activeOpId: Long = 0L
    @Volatile private var activeCancelHandle: CancellationHandle? = null

    fun initVersion(context: Context) {
        if (_state.value.appVersionLabel.isNotEmpty()) return
        val label = resolveVersionLabel(context)
        _state.update { it.copy(appVersionLabel = label) }
        appendLog("App started: $label (Android ${Build.VERSION.RELEASE} / API ${Build.VERSION.SDK_INT})")
    }

    private fun resolveVersionLabel(context: Context): String {
        return try {
            val pm = context.packageManager
            val pi = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                pm.getPackageInfo(context.packageName, PackageManager.PackageInfoFlags.of(0))
            } else {
                @Suppress("DEPRECATION")
                pm.getPackageInfo(context.packageName, 0)
            }
            val code = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) pi.longVersionCode else {
                @Suppress("DEPRECATION")
                pi.versionCode.toLong()
            }
            "v${pi.versionName ?: BuildConfig.VERSION_NAME} ($code)"
        } catch (_: Exception) {
            "v${BuildConfig.VERSION_NAME} (${BuildConfig.VERSION_CODE})"
        }
    }

    fun toggleLog() {
        _state.update { it.copy(logExpanded = !it.logExpanded) }
    }

    fun selectTab(tab: AppTab) {
        _state.update { it.copy(activeTab = tab) }
    }

    fun selectOutputMode(mode: OutputMode) {
        _state.update { it.copy(outputMode = mode) }
    }

    fun updateCustomOutputName(name: String) {
        _state.update { it.copy(customOutputName = name) }
    }

    fun setSaveClipAlsoCompress(enabled: Boolean) {
        _state.update { it.copy(saveClipAlsoCompress = enabled) }
    }

    fun goToCompressAfterSave() {
        _state.update { s ->
            if (s.savedClipTargets.isEmpty()) return@update s
            val restoredQueue = SaveClipWorkflow.buildCompressQueueFromSnapshots(s.savedClipTargets) { target ->
                VideoQueueItem(
                    id = target.sourceItemId,
                    uri = target.sourceUri,
                    displayName = target.displayName,
                    info = target.info,
                    probeError = null,
                    trimRange = target.trimRange,
                    isTrimCustomized = true,
                )
            }
            s.copy(
                queue = restoredQueue,
                activeIndex = 0,
                outputMode = OutputMode.COMPRESS_MP4,
                customOutputName = s.savedClipCustomName,
                publishedOutputs = emptyList(),
                exportFailures = emptyList(),
                exportCancelled = false,
                exportStatus = "",
                lastExportMode = null,
                savedClipTargets = emptyList(),
                savedClipCustomName = "",
            )
        }
    }

    fun updateCompressSettings(
        targetMbText: String? = null,
        auto: Boolean? = null,
        maxSideText: String? = null,
        fpsText: String? = null,
        includeAudio: Boolean? = null,
    ) {
        _state.update { s ->
            s.copy(
                compressTargetMbText = targetMbText ?: s.compressTargetMbText,
                compressAuto = auto ?: s.compressAuto,
                compressMaxSideText = maxSideText ?: s.compressMaxSideText,
                compressFpsText = fpsText ?: s.compressFpsText,
                compressIncludeAudio = includeAudio ?: s.compressIncludeAudio,
            )
        }
    }

    fun updatePdfSettings(
        fpsText: String? = null,
        maxSideText: String? = null,
        jpegQualityText: String? = null,
    ) {
        _state.update { s ->
            s.copy(
                pdfFpsText = fpsText ?: s.pdfFpsText,
                pdfMaxSideText = maxSideText ?: s.pdfMaxSideText,
                pdfJpegQualityText = jpegQualityText ?: s.pdfJpegQualityText,
            )
        }
    }

    fun setFramesFullQuality(on: Boolean) {
        _state.update { it.copy(framesFullQuality = on) }
    }

    fun applyPdfPreset(preset: Preset) {
        val s = preset.settings
        val fpsStr = s.fps.toBigDecimal().stripTrailingZeros().toPlainString()
        updatePdfSettings(
            fpsText = fpsStr,
            maxSideText = s.maxSide.toString(),
            jpegQualityText = s.jpegQuality.toString(),
        )
    }

    fun clearPublishedResults() {
        _state.update {
            it.copy(
                publishedOutputs = emptyList(),
                exportFailures = emptyList(),
                exportCancelled = false,
                exportStatus = "",
                lastExportMode = null,
                savedClipTargets = emptyList(),
                savedClipCustomName = "",
            )
        }
    }

    fun setActiveVideoIndex(index: Int) {
        _state.update { s ->
            if (s.queue.isEmpty()) s
            else s.copy(activeIndex = index.coerceIn(0, s.queue.lastIndex))
        }
    }

    fun removeVideoAt(index: Int) {
        if (_state.value.exportRunning) return
        _state.update { s ->
            if (index !in s.queue.indices) return@update s
            val updated = s.queue.toMutableList().apply { removeAt(index) }
            val newIdx = if (updated.isEmpty()) 0 else s.activeIndex.coerceIn(0, updated.lastIndex)
            s.copy(queue = updated, activeIndex = newIdx)
        }
    }

    fun updateActiveTrim(range: TrimRange, customized: Boolean = true) {
        _state.update { s ->
            val idx = s.activeIndex
            if (idx !in s.queue.indices) return@update s
            val item = s.queue[idx]
            val dur = item.info?.durationMs
            val clamped = if (dur != null && dur > 0L) range.clampedTo(dur) else range
            val updatedList = s.queue.toMutableList()
            updatedList[idx] = item.copy(trimRange = clamped, isTrimCustomized = customized)
            s.copy(queue = updatedList)
        }
    }

    fun resetActiveTrim() {
        val item = _state.value.activeVideo ?: return
        val dur = item.info?.durationMs ?: return
        updateActiveTrim(TrimRange.full(dur), customized = false)
    }

    fun openVideos(context: Context, uris: List<Uri>, append: Boolean = false, switchToWorkspace: Boolean = true) {
        if (uris.isEmpty()) return
        val appContext = context.applicationContext
        val newItems = uris.map { uri ->
            VideoQueueItem(
                id = nextItemId.getAndIncrement(),
                uri = uri,
                displayName = resolveDisplayName(appContext, uri),
            )
        }
        _state.update { s ->
            val combined = if (append) s.queue + newItems else newItems
            val newActiveIdx = if (append && s.queue.isNotEmpty()) s.queue.size else 0
            s.copy(
                activeTab = if (switchToWorkspace) AppTab.WORKSPACE else s.activeTab,
                queue = combined,
                activeIndex = newActiveIdx.coerceIn(0, combined.lastIndex),
                customOutputName = if (append) s.customOutputName else "",
                publishedOutputs = if (append) s.publishedOutputs else emptyList(),
                exportFailures = if (append) s.exportFailures else emptyList(),
                exportCancelled = false,
                exportStatus = if (append) s.exportStatus else "",
                lastExportMode = if (append) s.lastExportMode else null,
                savedClipTargets = if (append) s.savedClipTargets else emptyList(),
                savedClipCustomName = if (append) s.savedClipCustomName else "",
            )
        }
        appendLog("Loaded ${newItems.size} video(s): ${newItems.joinToString(", ") { it.displayName }}")

        // Probe asynchronously in background
        probeExecutor.execute {
            for (item in newItems) {
                val probed = runCatching { FfmpegProcessor.probeUri(appContext, item.uri) }
                val info = probed.getOrNull()
                val err = if (info == null) {
                    probed.exceptionOrNull()?.message
                        ?: "Could not read video metadata (unsupported format or expired file permission)."
                } else {
                    null
                }
                _state.update { s ->
                    val idx = s.queue.indexOfFirst { it.id == item.id }
                    if (idx == -1) return@update s
                    val current = s.queue[idx]
                    val updatedItem = if (info != null) {
                        val full = TrimRange.full(info.durationMs)
                        val keepRange = if (current.isTrimCustomized) current.trimRange.clampedTo(info.durationMs) else full
                        current.copy(info = info, probeError = null, trimRange = keepRange)
                    } else {
                        current.copy(probeError = err)
                    }
                    val copy = s.queue.toMutableList()
                    copy[idx] = updatedItem
                    s.copy(queue = copy)
                }
                if (info != null) {
                    appendLog("Probed ${item.displayName}: ${info.summary()}")
                } else {
                    appendLog("Probe failed for ${item.displayName}: $err")
                }
            }
        }
    }

    fun startDownload(context: Context, rawUrl: String, heightCap: Int?, customName: String?) {
        if (_state.value.isAnyJobRunning) return
        val url = try {
            SiteRules.validateUrl(rawUrl)
        } catch (e: SiteRules.InvalidUrlException) {
            _state.update { it.copy(downloadStatus = e.message ?: "Invalid URL.") }
            return
        }

        val appContext = context.applicationContext
        val opId = nextOpId.getAndIncrement()
        val handle = CancellationHandle()
        activeOpId = opId
        activeCancelHandle = handle

        _state.update {
            it.copy(
                downloadRunning = true,
                downloadProgress = 0,
                downloadStatus = "Preparing download…",
            )
        }
        appendLog("Starting download: ${sanitizeLogText(url)} (cap=${heightCap ?: "best"})")
        ExportForegroundService.update(appContext, "Downloading video", "Preparing…", -1)

        jobExecutor.execute {
            try {
                val result = Engine.download(
                    context = appContext,
                    url = url,
                    heightCap = heightCap,
                    customName = customName,
                    cancelHandle = handle,
                    onProgress = { progress ->
                        if (activeOpId != opId || handle.isCancelled) return@download
                        val pct = progress.percent ?: _state.value.downloadProgress
                        val status = "Downloading… ${progress.statusLine.trim()}"
                        _state.update { it.copy(downloadProgress = pct, downloadStatus = status) }
                        ExportForegroundService.update(appContext, "Downloading video", status, pct)
                    },
                    onLog = { line -> appendLog(line) },
                )
                if (activeOpId != opId) return@execute
                when {
                    result.cancelled || handle.isCancelled -> {
                        _state.update {
                            it.copy(downloadRunning = false, downloadProgress = 0, downloadStatus = "Cancelled.")
                        }
                        appendLog("Download cancelled.")
                    }
                    result.success && result.savedUri != null -> {
                        val sizeMb = result.savedSizeBytes / 1_048_576.0
                        val msg = String.format(
                            Locale.ROOT,
                            "Saved to Downloads: %s (%.1f MB)",
                            result.savedFileName,
                            sizeMb,
                        )
                        _state.update {
                            it.copy(
                                downloadRunning = false,
                                downloadProgress = 100,
                                downloadStatus = msg,
                                lastDownloadName = result.savedFileName,
                                lastDownloadUri = result.savedUri,
                                lastDownloadSizeBytes = result.savedSizeBytes,
                            )
                        }
                        appendLog(msg)
                    }
                    else -> {
                        _state.update {
                            it.copy(
                                downloadRunning = false,
                                downloadProgress = 0,
                                downloadStatus = "Download failed. See log below.",
                            )
                        }
                        appendLog("Download failed.")
                    }
                }
            } catch (e: Exception) {
                if (activeOpId != opId) return@execute
                val msg = if (handle.isCancelled) "Cancelled." else "Error: ${e.message ?: "Download failed."}"
                _state.update { it.copy(downloadRunning = false, downloadProgress = 0, downloadStatus = msg) }
                appendLog(msg)
            } finally {
                if (activeOpId == opId) {
                    activeCancelHandle = null
                    ExportForegroundService.stop(appContext)
                }
            }
        }
    }

    fun startTranscript(context: Context, rawUrl: String) {
        if (_state.value.isAnyJobRunning) return
        val raw = rawUrl.trim()
        val isPodcast = Podcast.isPodcastLink(raw)
        val video = runCatching { SiteRules.validateUrl(raw) }
        val isWebPage = !isPodcast && video.isFailure && Regex("(?i)^https?://\\S+$").matches(raw)
        if (!isPodcast && !isWebPage && video.isFailure) {
            _state.update { it.copy(transcriptStatus = video.exceptionOrNull()?.message ?: "Invalid URL.") }
            return
        }
        val url = video.getOrNull() ?: raw
        val appContext = context.applicationContext
        val opId = nextOpId.getAndIncrement()
        val handle = CancellationHandle()
        activeOpId = opId
        activeCancelHandle = handle
        _state.update {
            it.copy(
                transcriptRunning = true,
                transcriptStatus = "Getting transcript…",
                transcriptTitle = null,
                transcriptMeta = "",
                transcriptLines = emptyList(),
            )
        }
        appendLog("Transcript requested: ${sanitizeLogText(url)}")
        _state.update { it.copy(episodes = emptyList(), episodesShow = "") }
        jobExecutor.execute {
            try {
                if (isPodcast) {
                    _state.update { it.copy(transcriptStatus = "Finding the episode…") }
                    transcribeEpisode(appContext, PodcastNet.resolve(url) { appendLog(it) }, opId, handle)
                    return@execute
                }
                if (isWebPage) {
                    _state.update { it.copy(transcriptStatus = "Looking for a podcast on that page…") }
                    when (val page = PodcastNet.inspectPage(url) { appendLog(it) }) {
                        is Podcast.PageResult.Episode -> transcribeEpisode(appContext, page.episode, opId, handle)
                        is Podcast.PageResult.Show -> if (activeOpId == opId) _state.update {
                            it.copy(
                                transcriptRunning = false,
                                transcriptStatus = "Pick an episode of ${page.name} (${page.items.size} episodes).",
                                episodes = page.items,
                                episodesShow = page.name,
                            )
                        }
                        Podcast.PageResult.Nothing -> if (activeOpId == opId) _state.update {
                            it.copy(
                                transcriptRunning = false,
                                transcriptStatus = "No podcast episode found on that page. Paste a YouTube, X, Facebook, Instagram, TikTok or LinkedIn video, or a podcast link.",
                            )
                        }
                    }
                    return@execute
                }
                val r = TranscriptEngine.fetch(appContext, url, handle) { appendLog(it) }
                if (activeOpId != opId) return@execute
                val kind = when (r.auto) { true -> " (auto-generated)"; false -> ""; null -> "" }
                val chars = Captions.format(r.lines, false).length
                val meta = String.format(Locale.ROOT, "%s%s · %,d characters · via %s", r.language, kind, chars, r.method)
                _state.update {
                    it.copy(
                        transcriptRunning = false,
                        transcriptStatus = "Transcript ready.",
                        transcriptTitle = r.title,
                        transcriptMeta = meta,
                        transcriptLines = r.lines,
                    )
                }
            } catch (e: TranscriptEngine.NoCaptionsException) {
                if (activeOpId != opId) return@execute
                appendLog("No captions; downloading the audio for Whisper")
                val work = File(appContext.cacheDir, "audio_${System.nanoTime()}")
                try {
                    val audio = Engine.fetchAudio(appContext, url, work, handle, onProgress = { pct ->
                        if (activeOpId == opId) _state.update { it.copy(transcriptStatus = "No captions. Downloading the audio… $pct%") }
                    }, onLog = { appendLog(it) })
                    runWhisper(appContext, Uri.fromFile(audio.file), audio.title, opId, handle)
                } catch (e2: Throwable) {
                    if (activeOpId == opId) {
                        val msg = if (handle.isCancelled || e2 is CancelledException) "Cancelled." else "Couldn't transcribe: ${e2.message ?: e2.javaClass.simpleName}"
                        _state.update { it.copy(transcriptRunning = false, transcriptStatus = msg) }
                        appendLog("Whisper fallback: $msg")
                    }
                } finally {
                    work.deleteRecursively()
                    ExportForegroundService.stop(appContext)
                }
            } catch (e: Exception) {
                if (activeOpId != opId) return@execute
                val msg = when {
                    handle.isCancelled || e is CancelledException -> "Cancelled."
                    e is TranscriptEngine.NoTranscriptException -> e.message ?: "No transcript."
                    else -> "Couldn't get a transcript: ${friendlyError(e)}"
                }
                _state.update { it.copy(transcriptRunning = false, transcriptStatus = msg) }
                appendLog("Transcript: $msg")
            } finally {
                if (activeOpId == opId) activeCancelHandle = null
            }
        }
    }

    /** Transcribes one episode picked from a show page's list. */
    fun startEpisodeTranscript(context: Context, item: FeedItem, show: String) {
        if (_state.value.isAnyJobRunning) return
        clearEpisodes()
        val appContext = context.applicationContext
        val opId = nextOpId.getAndIncrement()
        val handle = CancellationHandle()
        activeOpId = opId
        activeCancelHandle = handle
        _state.update {
            it.copy(transcriptRunning = true, transcriptStatus = "Starting…", transcriptTitle = null, transcriptMeta = "", transcriptLines = emptyList())
        }
        jobExecutor.execute {
            try {
                transcribeEpisode(appContext, PodcastEpisode(show, item.title, item.audio, item.date), opId, handle)
            } catch (e: Throwable) {
                if (activeOpId != opId) return@execute
                val msg = if (handle.isCancelled || e is CancelledException) "Cancelled." else "Couldn't transcribe: ${e.message ?: e.javaClass.simpleName}"
                _state.update { it.copy(transcriptRunning = false, transcriptStatus = msg) }
                appendLog("Podcast: $msg")
            } finally {
                if (activeOpId == opId) activeCancelHandle = null
            }
        }
    }

    fun clearEpisodes() {
        _state.update { it.copy(episodes = emptyList(), episodesShow = "") }
    }

    /**
     * Downloads a podcast episode, saves it to Downloads (like a video download, so Transcribe download and
     * Share work on it), then runs Whisper on it. Runs on the job thread; throws on failure.
     */
    private fun transcribeEpisode(appContext: Context, ep: PodcastEpisode, opId: Long, handle: CancellationHandle) {
        val name = Podcast.fileName(ep)
        val work = File(appContext.cacheDir, "podcast_${System.nanoTime()}").apply { mkdirs() }
        try {
            val file = File(work, name)
            appendLog("Podcast: downloading ${sanitizeLogText(ep.audio)}")
            var lastNotify = 0L
            PodcastNet.download(ep.audio, file, handle) { pct ->
                if (activeOpId != opId) return@download
                _state.update { it.copy(transcriptStatus = "Downloading the episode… $pct%") }
                val now = System.currentTimeMillis()
                if (now - lastNotify > 1000) { lastNotify = now; ExportForegroundService.update(appContext, "Downloading episode", ep.title, pct) }
            }
            val saved = OutputStore.publishToDownloads(appContext, file, name, null) { handle.isCancelled }
            appendLog("Podcast: saved ${saved.displayName} (${file.length() / 1_000_000} MB)")
            _state.update { it.copy(lastDownloadName = saved.displayName, lastDownloadUri = saved.uri, lastDownloadSizeBytes = saved.sizeBytes) }
            runWhisper(appContext, android.net.Uri.fromFile(file), ep.title, opId, handle)
        } finally {
            work.deleteRecursively()
            ExportForegroundService.stop(appContext)
        }
    }

    /**
     * Saves the frame at [positionMs] of the active video to Downloads as a full-resolution PNG
     * (Video Boss on Mac's Save frame). [done] gets a short message, on the job thread.
     */
    fun saveFrame(context: Context, positionMs: Long, done: (String) -> Unit) {
        val video = _state.value.activeVideo ?: return done("Pick a video first.")
        val appContext = context.applicationContext
        Thread {
            val r = android.media.MediaMetadataRetriever()
            val work = File(appContext.cacheDir, "frame_${System.nanoTime()}").apply { mkdirs() }
            try {
                r.setDataSource(appContext, video.uri)
                val bmp = r.getFrameAtTime(positionMs * 1000, android.media.MediaMetadataRetriever.OPTION_CLOSEST)
                    ?: throw java.io.IOException("Android couldn't read a frame at that point.")
                val base = video.displayName.substringBeforeLast('.').take(120)
                val stamp = formatTimeMs(positionMs).replace(':', '.')
                val file = File(work, "$base frame $stamp.png")
                file.outputStream().use { bmp.compress(android.graphics.Bitmap.CompressFormat.PNG, 100, it) }
                val saved = OutputStore.publishToDownloads(appContext, file, file.name, null)
                appendLog("Saved frame ${bmp.width}×${bmp.height} at ${formatTimeMs(positionMs)}: ${saved.displayName}")
                bmp.recycle()
                done("Saved ${saved.displayName} to Downloads.")
            } catch (e: Exception) {
                appendLog("Save frame failed: ${e.message}")
                done("Couldn't save the frame: ${e.message ?: e.javaClass.simpleName}")
            } finally {
                runCatching { r.release() }
                work.deleteRecursively()
            }
        }.start()
    }

    private fun updateActiveVideo(change: (VideoQueueItem) -> VideoQueueItem) {
        _state.update { s ->
            val i = s.activeIndex
            if (i !in s.queue.indices) s else s.copy(queue = s.queue.toMutableList().also { it[i] = change(it[i]) })
        }
    }

    /** Adds a split marker at [positionMs] of the active video; returns a short message. */
    fun addMarker(positionMs: Long): String {
        val v = _state.value.activeVideo ?: return "Pick a video first."
        if (v.markers.any { kotlin.math.abs(it - positionMs) < TrimRange.MIN_DURATION_MS }) return "There's already a marker here."
        updateActiveVideo { it.copy(markers = (it.markers + positionMs).sorted()) }
        val parts = Markers.splitRanges(_state.value.activeVideo!!.effectiveTrimRange, _state.value.activeVideo!!.markers).size
        appendLog("Marker at ${formatTimeMs(positionMs)} (${parts} parts)")
        return "Marker at ${formatTimeMs(positionMs)} · $parts parts"
    }

    fun clearMarkers() = updateActiveVideo { it.copy(markers = emptyList()) }

    /** Moves the active video one place earlier (-1) or later (+1) in the queue, for Combine's order. */
    fun moveActive(delta: Int) {
        _state.update { s ->
            val i = s.activeIndex; val j = i + delta
            if (s.isAnyJobRunning || i !in s.queue.indices || j !in s.queue.indices) s
            else s.copy(queue = s.queue.toMutableList().also { java.util.Collections.swap(it, i, j) }, activeIndex = j)
        }
    }

    /**
     * Joins every queued video in order, each trimmed, into one MP4 in Downloads (Video Boss on Mac's Combine):
     * scaled to fit the first video's frame, silent where a video has no audio.
     */
    fun startCombine(context: Context) {
        val snap = _state.value
        if (snap.isAnyJobRunning || snap.queue.size < 2) return
        if (snap.queue.any { it.info == null }) {
            _state.update { it.copy(exportStatus = "Wait until every video has been read, or remove unreadable ones.") }
            return
        }
        val items = snap.queue.toList()
        val appContext = context.applicationContext
        val opId = nextOpId.getAndIncrement()
        val handle = CancellationHandle()
        activeOpId = opId
        activeCancelHandle = handle
        val label = "Combining ${items.size} videos"
        _state.update {
            it.copy(
                exportRunning = true, exportOverallProgress = 0, exportItemProgress = 0, exportStatus = "$label…",
                exportSummaryFolder = null, lastExportMode = null, savedClipTargets = emptyList(),
                publishedOutputs = emptyList(), exportFailures = emptyList(), exportCancelled = false,
            )
        }
        appendLog("$label: " + items.joinToString(" + ") { "${it.displayName} [${formatTimeMs(it.effectiveTrimRange.startMs)}–${formatTimeMs(it.effectiveTrimRange.endMs)}]" })
        ExportForegroundService.update(appContext, label, "Starting…", 0)
        jobExecutor.execute {
            val work = File(appContext.cacheDir, "combine_$opId").apply { mkdirs() }
            var status: String
            val published = mutableListOf<OutputStore.PublishedFile>()
            try {
                val pieces = items.mapIndexed { i, item ->
                    if (activeOpId == opId) _state.update { it.copy(exportStatus = "Preparing video ${i + 1} of ${items.size}…", exportOverallProgress = i * 10 / items.size) }
                    val local = FfmpegProcessor.copyUriToWorkFile(appContext, item.uri, File(work, "in_$i"), item.displayName, handle)
                    com.shosho.videodownloader.core.CombinePiece(local.absolutePath, item.effectiveTrimRange, item.info!!)
                }
                val out = File(work, "combined.mp4")
                FfmpegProcessor.combine(appContext, pieces, out, handle, onProgress = { f ->
                    if (activeOpId != opId) return@combine
                    val overall = 10 + (f.coerceIn(0.0, 1.0) * 90).toInt()
                    val line = "Combining… ${(f * 100).toInt()}%"
                    _state.update { it.copy(exportOverallProgress = overall, exportItemProgress = (f * 100).toInt(), exportStatus = line) }
                    ExportForegroundService.update(appContext, label, line, overall)
                }, onLog = { appendLog(it) })
                val stem = items[0].displayName.substringBeforeLast('.').take(120)
                published += OutputStore.publishToDownloads(appContext, out, "$stem combined.mp4", null) { handle.isCancelled }
                status = "Saved ${published[0].displayName} to Downloads."
            } catch (e: Throwable) {
                status = if (handle.isCancelled || e is CancelledException) "Cancelled. Nothing saved." else "Combine failed: ${e.message ?: e.javaClass.simpleName}"
            } finally {
                work.deleteRecursively()
                ExportForegroundService.stop(appContext)
            }
            if (activeOpId == opId) {
                activeCancelHandle = null
                _state.update {
                    it.copy(
                        exportRunning = false,
                        exportOverallProgress = if (published.isNotEmpty()) 100 else it.exportOverallProgress,
                        exportStatus = status,
                        exportSummaryFolder = "Downloads",
                        publishedOutputs = published.toList(),
                        exportCancelled = handle.isCancelled,
                    )
                }
                appendLog(status)
            }
        }
    }

    /** Saves one MP4 per section between the active video's markers, inside its trim range (Video Boss on Mac). */
    fun startSplit(context: Context) {
        val snap = _state.value
        if (snap.isAnyJobRunning) return
        val item = snap.activeVideo ?: return
        val info = item.info ?: return
        val ranges = Markers.splitRanges(item.effectiveTrimRange, item.markers)
        if (ranges.size < 2) {
            _state.update { it.copy(exportStatus = "Add a marker inside the trimmed range to split.") }
            return
        }
        val appContext = context.applicationContext
        val opId = nextOpId.getAndIncrement()
        val handle = CancellationHandle()
        activeOpId = opId
        activeCancelHandle = handle
        val label = "Splitting into ${ranges.size} parts"
        _state.update {
            it.copy(
                exportRunning = true, exportOverallProgress = 0, exportItemProgress = 0, exportStatus = "$label…",
                exportSummaryFolder = null, lastExportMode = null, savedClipTargets = emptyList(),
                publishedOutputs = emptyList(), exportFailures = emptyList(), exportCancelled = false,
            )
        }
        appendLog("Split ${item.displayName} into ${ranges.size} parts")
        ExportForegroundService.update(appContext, label, "Starting…", 0)
        jobExecutor.execute {
            val work = File(appContext.cacheDir, "split_$opId").apply { mkdirs() }
            val published = mutableListOf<OutputStore.PublishedFile>()
            var error: String? = null
            try {
                val local = FfmpegProcessor.copyUriToWorkFile(appContext, item.uri, work, item.displayName, handle)
                val stem = item.displayName.substringBeforeLast('.').take(120)
                for ((i, r) in ranges.withIndex()) {
                    if (handle.isCancelled) break
                    val out = File(work, "part_${i + 1}.mp4")
                    FfmpegProcessor.exportTrimmedClip(appContext, local, r, info, out, handle, onProgress = { f ->
                        if (activeOpId != opId) return@exportTrimmedClip
                        val overall = (((i + f.coerceIn(0.0, 1.0)) / ranges.size) * 100).toInt()
                        val line = "Part ${i + 1} of ${ranges.size} (${formatTimeMs(r.startMs)}–${formatTimeMs(r.endMs)})"
                        _state.update { it.copy(exportOverallProgress = overall, exportItemProgress = (f * 100).toInt(), exportStatus = line) }
                        ExportForegroundService.update(appContext, label, line, overall)
                    }, onLog = { appendLog(it) })
                    val saved = OutputStore.publishToDownloads(appContext, out, "$stem part ${i + 1}.mp4", null) { handle.isCancelled }
                    published += saved
                    out.delete()
                    appendLog("Saved ${saved.displayName} (${formatTimeMs(r.startMs)}–${formatTimeMs(r.endMs)})")
                }
            } catch (e: Throwable) {
                if (!(handle.isCancelled || e is CancelledException)) error = e.message ?: e.javaClass.simpleName
            } finally {
                work.deleteRecursively()
                ExportForegroundService.stop(appContext)
                if (activeOpId == opId) {
                    activeCancelHandle = null
                    val cancelled = handle.isCancelled
                    val status = when {
                        error != null -> "Split failed: $error" + if (published.isNotEmpty()) " (${published.size} parts saved)" else ""
                        cancelled -> "Cancelled. ${published.size} of ${ranges.size} parts saved."
                        else -> "Saved ${published.size} parts to Downloads."
                    }
                    _state.update {
                        it.copy(
                            exportRunning = false,
                            exportOverallProgress = if (error == null && !cancelled) 100 else it.exportOverallProgress,
                            exportStatus = status,
                            exportSummaryFolder = "Downloads",
                            publishedOutputs = published.toList(),
                            exportCancelled = cancelled,
                        )
                    }
                    appendLog(status)
                }
            }
        }
    }

    fun setSpeechModel(model: SpeechModel) {
        _state.update { it.copy(speechModel = model) }
    }

    /** Transcribes a local audio or video file on the phone with Whisper. */
    fun startFileTranscript(context: Context, uri: Uri, displayName: String?) {
        if (_state.value.isAnyJobRunning) return
        val appContext = context.applicationContext
        val opId = nextOpId.getAndIncrement()
        val handle = CancellationHandle()
        val model = _state.value.speechModel
        val name = displayName ?: uri.lastPathSegment ?: "Audio"
        activeOpId = opId
        activeCancelHandle = handle
        _state.update {
            it.copy(
                transcriptRunning = true,
                transcriptStatus = "Starting…",
                transcriptTitle = null,
                transcriptMeta = "",
                transcriptLines = emptyList(),
            )
        }
        appendLog("Whisper transcript requested: ${sanitizeLogText(name)} (${model.id})")
        jobExecutor.execute {
            try {
                runWhisper(appContext, uri, name, opId, handle)
            } catch (e: Throwable) {
                if (activeOpId != opId) return@execute
                val msg = when {
                    handle.isCancelled || e is CancelledException -> "Cancelled."
                    e is UnsatisfiedLinkError -> "The speech engine is missing from this copy of the app."
                    else -> "Couldn't transcribe: ${e.message ?: e.javaClass.simpleName}"
                }
                _state.update { it.copy(transcriptRunning = false, transcriptStatus = msg) }
                appendLog("Whisper: $msg")
            } finally {
                if (activeOpId == opId) {
                    activeCancelHandle = null
                    ExportForegroundService.stop(appContext)
                }
            }
        }
    }

    /** Runs Whisper on [uri] on this thread and puts the transcript in the state. Throws on failure. */
    private fun runWhisper(appContext: Context, uri: Uri, name: String, opId: Long, handle: CancellationHandle) {
        val model = _state.value.speechModel
        val started = System.currentTimeMillis()
        var lastNotify = 0L
        val r = WhisperTranscriber.transcribe(appContext, uri, model, handle, status = { text, pct ->
            if (activeOpId != opId) return@transcribe
            val line = if (pct >= 0) "$text $pct%" else text
            _state.update { s -> if (s.transcriptStatus == line) s else s.copy(transcriptStatus = line) }
            val now = System.currentTimeMillis()
            if (now - lastNotify > 1000) {
                lastNotify = now
                ExportForegroundService.update(appContext, "Transcribing", "$name · $line", pct)
            }
        }, log = { appendLog(it) })
        if (activeOpId != opId) return
        val secs = (System.currentTimeMillis() - started) / 1000
        val status = if (r.words == 0) "Done: no speech found (only music or sounds)." else "Transcript ready."
        val meta = String.format(Locale.ROOT, "English · %,d words · Whisper %s on this phone · %d:%02d", r.words, model.id, secs / 60, secs % 60)
        _state.update {
            it.copy(
                transcriptRunning = false,
                transcriptStatus = status,
                transcriptTitle = name.replace(Regex("\\.[A-Za-z0-9]{2,4}$"), ""),
                transcriptMeta = meta,
                transcriptLines = r.lines,
            )
        }
        appendLog("Whisper: ${r.words} words in ${secs}s")
    }

    fun setTranscriptTimestamps(on: Boolean) {
        _state.update { it.copy(transcriptTimestamps = on) }
    }

    /** Looks for a newer app release. Quiet mode only logs; it never touches the status line. */
    fun checkAppUpdate(context: Context, quiet: Boolean, onDone: (() -> Unit)? = null) {
        if (!quiet) _state.update { it.copy(downloadStatus = "Checking for app updates…") }
        Thread({
            try {
                val update = AppUpdater.check(BuildConfig.VERSION_CODE.toLong())
                _state.update { it.copy(appUpdate = update) }
                if (update != null) {
                    appendLog("App update available: v${update.versionName} (${update.versionCode})")
                    if (!quiet) _state.update { it.copy(downloadStatus = "App v${update.versionName} is available. Tap Update app at the top.") }
                } else if (!quiet) {
                    appendLog("App is up to date (${_state.value.appVersionLabel}).")
                }
            } catch (e: Exception) {
                appendLog("App update check failed: ${friendlyError(e)}")
            }
            onDone?.invoke()
        }, "shosho-update-check").apply { isDaemon = true }.start()
    }

    fun startAppUpdate(context: Context) {
        val update = _state.value.appUpdate ?: return
        if (_state.value.isAnyJobRunning) return
        val appContext = context.applicationContext
        _state.update { it.copy(appUpdating = true, downloadStatus = "Downloading app v${update.versionName}…") }
        appendLog("Downloading app update v${update.versionName}…")
        jobExecutor.execute {
            try {
                val apk = AppUpdater.download(appContext, update) { pct ->
                    _state.update { it.copy(downloadStatus = "Downloading app v${update.versionName}… $pct%") }
                }
                appendLog("App update downloaded and verified.")
                _state.update { it.copy(appUpdating = false, downloadStatus = "Opening the installer…", pendingInstallApk = apk) }
            } catch (e: Exception) {
                val msg = "App update failed: ${friendlyError(e)}"
                _state.update { it.copy(appUpdating = false, downloadStatus = msg) }
                appendLog(msg)
            }
        }
    }

    fun consumePendingInstall() {
        _state.update { it.copy(pendingInstallApk = null) }
    }

    fun startUpdateYtDlp(context: Context) {
        if (_state.value.isAnyJobRunning) return
        val appContext = context.applicationContext
        // The same button also looks for a newer app build.
        checkAppUpdate(appContext, quiet = true)
        _state.update { it.copy(updatingYtDlp = true, downloadStatus = "Checking for yt-dlp updates…") }
        appendLog("Checking for yt-dlp updates…")
        jobExecutor.execute {
            val result = Engine.updateYtDlp(appContext) { msg ->
                _state.update { it.copy(downloadStatus = msg) }
                appendLog(msg)
            }
            val finalMsg = if (result.version != null) {
                "Downloader ${result.version} installed. Ready for your next download."
            } else {
                "Update failed: ${result.error}"
            }
            val appNote = _state.value.appUpdate?.let { " App v${it.versionName} is also available: tap Update app at the top." }.orEmpty()
            _state.update { it.copy(updatingYtDlp = false, downloadStatus = finalMsg + appNote) }
            appendLog(finalMsg)
        }
    }

    fun currentSamplingSettings(): SamplingSettings {
        val s = _state.value
        return SamplingSettings(
            fps = s.pdfFpsText.trim().toDoubleOrNull() ?: Double.NaN,
            maxSide = s.pdfMaxSideText.trim().toIntOrNull() ?: 0,
            jpegQuality = s.pdfJpegQualityText.trim().toIntOrNull() ?: 0,
        )
    }

    fun currentCompressTemplate(trim: TrimRange?): CompressSettings {
        val s = _state.value
        val maxSide = if (s.compressAuto) 720 else (s.compressMaxSideText.trim().toIntOrNull() ?: 0)
        val fps = if (s.compressAuto) null else s.compressFpsText.trim().let {
            if (it.isBlank()) null else (it.toDoubleOrNull() ?: Double.NaN)
        }
        return CompressSettings(
            targetMb = s.compressTargetMbText.trim().toDoubleOrNull() ?: Double.NaN,
            startSec = trim?.startSec ?: 0.0,
            endSec = trim?.endSec,
            maxSide = maxSide,
            fps = fps,
            includeAudio = s.compressIncludeAudio,
        )
    }

    fun validateCurrentExport(): String? {
        val s = _state.value
        if (s.queue.isEmpty()) return "Open at least one video first."
        val single = s.queue.singleOrNull()
        val singleInfo = single?.info
        val singleTrim = single?.effectiveTrimRange

        return when (s.outputMode) {
            OutputMode.SAVE_CLIP -> {
                val trimErr = when {
                    single != null && single.probeError != null -> single.probeError
                    singleInfo != null && singleTrim != null -> singleTrim.problem(singleInfo.durationMs)
                    else -> null
                }
                if (trimErr != null) {
                    trimErr
                } else if (s.saveClipAlsoCompress) {
                    currentCompressTemplate(singleTrim).problem(
                        videoDurationSec = singleInfo?.durationSec,
                        trimRange = singleTrim,
                        videoDurationMs = singleInfo?.durationMs,
                    )
                } else {
                    null
                }
            }
            OutputMode.COMPRESS_MP4 -> {
                val c = currentCompressTemplate(singleTrim)
                c.problem(
                    videoDurationSec = singleInfo?.durationSec,
                    trimRange = singleTrim,
                    videoDurationMs = singleInfo?.durationMs,
                )
            }
            OutputMode.FRAMES_PDF -> {
                val pdf = currentSamplingSettings()
                pdf.problem(singleTrim?.durationSec ?: singleInfo?.durationSec)
            }
        }
    }

    fun startExport(context: Context) {
        val snap = _state.value
        if (snap.isAnyJobRunning || snap.queue.isEmpty()) return
        val validationError = validateCurrentExport()
        if (validationError != null) {
            _state.update { it.copy(exportStatus = validationError) }
            return
        }

        val appContext = context.applicationContext
        val opId = nextOpId.getAndIncrement()
        val handle = CancellationHandle()
        activeOpId = opId
        activeCancelHandle = handle

        val batch = snap.queue.toList()
        val mode = snap.outputMode
        val customBaseInput = PackageBuilder.customBaseName(snap.customOutputName)
        val alsoCompress = mode == OutputMode.SAVE_CLIP && snap.saveClipAlsoCompress
        val compressAuto = snap.compressAuto
        val compressTemplate = currentCompressTemplate(null)
        val pdfSettings = currentSamplingSettings()
        val timestamp = SimpleDateFormat("yyyy-MM-dd_HH-mm-ss", Locale.US).format(Date())
        val subFolder: String? = when (mode) {
            OutputMode.SAVE_CLIP -> if (batch.size > 1) "$CLIPS_FOLDER/$timestamp" else null
            OutputMode.COMPRESS_MP4, OutputMode.FRAMES_PDF -> "$C2C_FOLDER/$timestamp"
        }
        val modeLabel = when (mode) {
            OutputMode.SAVE_CLIP -> if (alsoCompress) "Saving & compressing clip" else "Saving new clip"
            OutputMode.COMPRESS_MP4 -> "Compressing MP4"
            OutputMode.FRAMES_PDF -> "Saving frames as PNG"
        }

        _state.update {
            it.copy(
                exportRunning = true,
                exportOverallProgress = 0,
                exportItemProgress = 0,
                exportStatus = "$modeLabel…",
                exportSummaryFolder = if (subFolder != null) "Downloads/$subFolder" else "Downloads",
                lastExportMode = null,
                savedClipTargets = emptyList(),
                savedClipCustomName = "",
                publishedOutputs = emptyList(),
                exportFailures = emptyList(),
                exportCancelled = false,
            )
        }
        appendLog("Starting $modeLabel for ${batch.size} video(s) -> ${subFolder ?: "Downloads"}")
        ExportForegroundService.update(appContext, modeLabel, "Starting…", 0)

        jobExecutor.execute {
            val workRoot = File(appContext.cacheDir, "export_job_$opId").apply { mkdirs() }
            val published = mutableListOf<OutputStore.PublishedFile>()
            val failures = mutableListOf<ExportItemFailure>()
            val savedTargets = mutableListOf<SavedClipSnapshot<Uri>>()
            val usedTitles = mutableMapOf<String, Int>()

            try {
                for ((idx, item) in batch.withIndex()) {
                    if (handle.isCancelled || activeOpId != opId) break
                    val prefix = if (batch.size > 1) "Video ${idx + 1}/${batch.size}: ${item.displayName}" else item.displayName

                    fun reportProgress(itemFrac: Double, detail: String) {
                        if (activeOpId != opId || handle.isCancelled) return
                        val clamped = itemFrac.coerceIn(0.0, 1.0)
                        val overall = ((idx + clamped) / batch.size * 100.0).toInt().coerceIn(0, 100)
                        val itemPct = (clamped * 100.0).toInt().coerceIn(0, 100)
                        val statusLine = "$prefix · $detail ($itemPct%)"
                        _state.update {
                            it.copy(
                                exportOverallProgress = overall,
                                exportItemProgress = itemPct,
                                exportStatus = statusLine,
                            )
                        }
                        ExportForegroundService.update(appContext, modeLabel, statusLine, overall)
                    }

                    val itemWorkDir = File(workRoot, "item_$idx").apply { mkdirs() }
                    try {
                        reportProgress(0.02, "preparing source")
                        val localInput = FfmpegProcessor.copyUriToWorkFile(
                            appContext,
                            item.uri,
                            itemWorkDir,
                            item.displayName,
                            handle,
                        )
                        val info = item.info ?: FfmpegProcessor.probeUri(appContext, item.uri, localInput)
                            ?: throw IllegalStateException("Could not read video properties.")
                        val trimRange = if (item.isTrimCustomized) {
                            item.trimRange.clampedTo(info.durationMs)
                        } else {
                            TrimRange.full(info.durationMs)
                        }
                        trimRange.problem(info.durationMs)?.let { throw IllegalStateException(it) }

                        val hasCustomName = customBaseInput != null
                        val uniqueBase = if (customBaseInput != null) {
                            PackageBuilder.uniqueBaseName(customBaseInput, usedTitles)
                        } else {
                            PackageBuilder.uniqueTitle(item.displayName, usedTitles)
                        }
                        appendLog(
                            "[$prefix] range=${formatTimeMs(trimRange.startMs)}..${formatTimeMs(trimRange.endMs)} " +
                                "(${formatTimeMs(trimRange.durationMs)})",
                        )

                        val tempOutputs = mutableListOf<Pair<File, String>>() // tempFile to desiredDisplayName
                        var itemFolder: String? = subFolder
                        when (mode) {
                            OutputMode.SAVE_CLIP -> {
                                val outName = PackageBuilder.clipFileName(uniqueBase, hasCustomName, trimRange)
                                val outFile = File(itemWorkDir, "clip.mp4")
                                val compressedFile = File(itemWorkDir, "compressed.mp4")
                                val clipProgressSpan = if (alsoCompress) 0.41 else 0.87
                                SaveClipWorkflow.runSaveClipItem(
                                    sourceItemId = item.id,
                                    sourceUri = item.uri,
                                    displayName = item.displayName,
                                    info = info,
                                    trimRange = trimRange,
                                    clipOutFile = outFile,
                                    clipOutName = outName,
                                    alsoCompress = alsoCompress,
                                    compressedOutFile = compressedFile,
                                    isCancelled = { handle.isCancelled || activeOpId != opId },
                                    encodeClip = {
                                        FfmpegProcessor.exportTrimmedClip(
                                            context = appContext,
                                            inputFile = localInput,
                                            trimRange = trimRange,
                                            info = info,
                                            outFile = outFile,
                                            cancelHandle = handle,
                                            onProgress = { reportProgress(0.05 + it * clipProgressSpan, "exporting clip") },
                                            onLog = { appendLog(it) },
                                        )
                                    },
                                    publishFile = { file, desiredName ->
                                        val isClip = file == outFile
                                        reportProgress(
                                            if (isClip && alsoCompress) 0.48 else 0.96,
                                            if (isClip) "saving clip to Downloads" else "saving compressed MP4 to Downloads",
                                        )
                                        OutputStore.publishToDownloads(
                                            context = appContext,
                                            sourceFile = file,
                                            desiredName = desiredName,
                                            subFolder = subFolder,
                                            isCancelled = { handle.isCancelled || activeOpId != opId },
                                        )
                                    },
                                    onClipPublished = { pub, snapshot ->
                                        published += pub
                                        savedTargets += snapshot
                                        appendLog(
                                            String.format(
                                                Locale.ROOT,
                                                "Published %s (%.2f MB) -> %s",
                                                pub.displayName,
                                                pub.sizeBytes / 1_048_576.0,
                                                pub.relativeFolder,
                                            ),
                                        )
                                    },
                                    encodeCompressed = {
                                        val baseSettings = compressTemplate.copy(
                                            startSec = trimRange.startSec,
                                            endSec = trimRange.endSec,
                                            includeAudio = compressTemplate.includeAudio && info.hasAudio,
                                        )
                                        baseSettings.problem(info.durationSec, trimRange, info.durationMs)
                                            ?.let { throw IllegalStateException(it) }

                                        var planDesc = "manual settings"
                                        val resolved = if (compressAuto) {
                                            val plan = AutoPlan.choose(info, baseSettings, FfmpegProcessor.QUALITY_BPP_THRESHOLD)
                                            planDesc = plan.describe()
                                            appendLog("[$prefix] AutoPlan: $planDesc")
                                            baseSettings.copy(maxSide = plan.maxSide, fps = plan.fps)
                                        } else {
                                            baseSettings.cappedToSourceFps(info.fps)
                                        }
                                        val outFps = resolved.fps ?: info.fps.takeIf { it in 1.0..120.0 }
                                        val compressedOutName = uniqueBase + PackageBuilder.c2cSuffix(outFps) + ".mp4"

                                        FfmpegProcessor.compressMp4(
                                            context = appContext,
                                            inputFile = localInput,
                                            videoDurationSec = info.durationSec,
                                            settings = resolved,
                                            outFile = compressedFile,
                                            cancelHandle = handle,
                                            onProgress = { reportProgress(0.50 + it * 0.44, "compressing ($planDesc)") },
                                            onLog = { appendLog(it) },
                                        )
                                        compressedOutName
                                    },
                                    onCompressedPublished = { pub ->
                                        published += pub
                                        appendLog(
                                            String.format(
                                                Locale.ROOT,
                                                "Published %s (%.2f MB) -> %s",
                                                pub.displayName,
                                                pub.sizeBytes / 1_048_576.0,
                                                pub.relativeFolder,
                                            ),
                                        )
                                    },
                                    onCompressionFailed = { e ->
                                        val reason = friendlyError(e)
                                        failures += ExportItemFailure("${item.displayName} (compressed)", reason)
                                        appendLog("[$prefix] Compression failed (full clip kept): $reason")
                                    },
                                )
                            }

                            OutputMode.COMPRESS_MP4 -> {
                                val baseSettings = compressTemplate.copy(
                                    startSec = trimRange.startSec,
                                    endSec = trimRange.endSec,
                                    includeAudio = compressTemplate.includeAudio && info.hasAudio,
                                )
                                baseSettings.problem(info.durationSec, trimRange, info.durationMs)
                                    ?.let { throw IllegalStateException(it) }

                                var planDesc = "manual settings"
                                val resolved = if (compressAuto) {
                                    val plan = AutoPlan.choose(info, baseSettings, FfmpegProcessor.QUALITY_BPP_THRESHOLD)
                                    planDesc = plan.describe()
                                    appendLog("[$prefix] AutoPlan: $planDesc")
                                    baseSettings.copy(maxSide = plan.maxSide, fps = plan.fps)
                                } else {
                                    baseSettings.cappedToSourceFps(info.fps)
                                }
                                val outFps = resolved.fps ?: info.fps.takeIf { it in 1.0..120.0 }
                                val outName = uniqueBase + PackageBuilder.c2cSuffix(outFps) + ".mp4"
                                val outFile = File(itemWorkDir, "compressed.mp4")

                                FfmpegProcessor.compressMp4(
                                    context = appContext,
                                    inputFile = localInput,
                                    videoDurationSec = info.durationSec,
                                    settings = resolved,
                                    outFile = outFile,
                                    cancelHandle = handle,
                                    onProgress = { reportProgress(0.05 + it * 0.90, "compressing ($planDesc)") },
                                    onLog = { appendLog(it) },
                                )
                                tempOutputs += outFile to outName
                            }

                            OutputMode.FRAMES_PDF -> {
                                // Frames as PNG images named by their time in the source (Video Boss on Mac).
                                pdfSettings.problem(trimRange.durationSec)?.let { throw IllegalStateException(it) }
                                val framesDir = File(itemWorkDir, "frames")
                                val frames = FfmpegProcessor.extractFrames(
                                    context = appContext,
                                    inputFile = localInput,
                                    trimRange = trimRange,
                                    settings = pdfSettings,
                                    outDir = framesDir,
                                    cancelHandle = handle,
                                    onProgress = { reportProgress(0.05 + it * 0.85, "extracting frames") },
                                    onLog = { appendLog(it) },
                                    png = true,
                                    fullQuality = snap.framesFullQuality,
                                )
                                val startDecimals = if (trimRange.startMs % 1000L != 0L) 1 else 0
                                val decimals = maxOf(timestampDecimals(pdfSettings.intervalSec), startDecimals)
                                frames.forEachIndexed { n, f ->
                                    val t = trimRange.startSec + n * pdfSettings.intervalSec
                                    val stamp = formatTimestamp(t, decimals).replace(':', '-')
                                    tempOutputs += f to String.format(Locale.ROOT, "%s %04d %s.png", uniqueBase, n + 1, stamp)
                                }
                                itemFolder = listOfNotNull(subFolder, "$uniqueBase frames").joinToString("/")
                            }
                        }

                        if (handle.isCancelled || activeOpId != opId) throw CancelledException()
                        if (tempOutputs.isNotEmpty()) {
                            reportProgress(0.96, "saving to Downloads")
                            for ((tempFile, desiredName) in tempOutputs) {
                                val pub = OutputStore.publishToDownloads(
                                    context = appContext,
                                    sourceFile = tempFile,
                                    desiredName = desiredName,
                                    subFolder = itemFolder,
                                    isCancelled = { handle.isCancelled || activeOpId != opId },
                                )
                                published += pub
                                appendLog(
                                    String.format(
                                        Locale.ROOT,
                                        "Published %s (%.2f MB) -> %s",
                                        pub.displayName,
                                        pub.sizeBytes / 1_048_576.0,
                                        pub.relativeFolder,
                                    ),
                                )
                            }
                        }
                        reportProgress(1.0, "done")
                    } catch (_: CancelledException) {
                        appendLog("[$prefix] Cancelled.")
                        break
                    } catch (_: InterruptedException) {
                        appendLog("[$prefix] Cancelled.")
                        break
                    } catch (e: PdfLimitExceededException) {
                        val reason = e.message ?: "PDF exceeded size or page limits."
                        failures += ExportItemFailure(item.displayName, reason)
                        appendLog("[$prefix] Failed: $reason")
                    } catch (e: Exception) {
                        val reason = friendlyError(e)
                        failures += ExportItemFailure(item.displayName, reason)
                        appendLog("[$prefix] Failed: $reason")
                    } finally {
                        itemWorkDir.deleteRecursively()
                    }
                }
            } finally {
                workRoot.deleteRecursively()
                if (activeOpId == opId) {
                    activeCancelHandle = null
                    ExportForegroundService.stop(appContext)
                    val wasCancelled = handle.isCancelled
                    val totalMb = published.sumOf { it.sizeBytes } / 1_048_576.0
                    val folderLabel = published.firstOrNull()?.relativeFolder
                        ?: (if (subFolder != null) "Downloads/$subFolder" else "Downloads")
                    val finalStatus = buildString {
                        if (published.isNotEmpty()) {
                            append(
                                String.format(
                                    Locale.ROOT,
                                    "Saved %d file(s) (%.2f MB) to %s.",
                                    published.size,
                                    totalMb,
                                    folderLabel,
                                ),
                            )
                        } else if (wasCancelled) {
                            append("Cancelled. No files saved.")
                        } else {
                            append("No files saved.")
                        }
                        if (wasCancelled && published.isNotEmpty()) {
                            append(" Cancelled remaining work.")
                        }
                        if (failures.isNotEmpty()) {
                            append(" ${failures.size} failed.")
                        }
                    }
                    _state.update {
                        it.copy(
                            exportRunning = false,
                            exportOverallProgress = if (published.isNotEmpty() && !wasCancelled && failures.isEmpty()) 100 else it.exportOverallProgress,
                            exportItemProgress = if (!wasCancelled && failures.isEmpty()) 100 else 0,
                            exportStatus = finalStatus,
                            exportSummaryFolder = folderLabel,
                            lastExportMode = mode,
                            savedClipTargets = savedTargets.toList(),
                            savedClipCustomName = if (savedTargets.isNotEmpty()) snap.customOutputName else "",
                            publishedOutputs = published.toList(),
                            exportFailures = failures.toList(),
                            exportCancelled = wasCancelled,
                        )
                    }
                    appendLog("Export finished: $finalStatus")
                }
            }
        }
    }

    fun cancelActiveJob() {
        val handle = activeCancelHandle ?: return
        appendLog("Cancellation requested by user…")
        handle.cancel()
        _state.update { s ->
            s.copy(
                transcriptStatus = if (s.transcriptRunning) "Cancelling…" else s.transcriptStatus,
                downloadStatus = if (s.downloadRunning) "Cancelling…" else s.downloadStatus,
                exportStatus = if (s.exportRunning) "Cancelling…" else s.exportStatus,
            )
        }
    }

    fun buildCopyableLog(): String {
        val s = _state.value
        val header = buildString {
            appendLine("Shosho Video Downloader ${s.appVersionLabel}")
            appendLine("Android ${Build.VERSION.RELEASE} (API ${Build.VERSION.SDK_INT}), ${Build.MANUFACTURER} ${Build.MODEL}")
            appendLine("Tab=${s.activeTab}, Mode=${s.outputMode}, Queue=${s.queue.size}")
            appendLine("---")
        }
        return header + s.logLines.joinToString("\n")
    }

    fun appendLog(rawLine: String) {
        val clean = sanitizeLogText(rawLine.trim())
        if (clean.isEmpty()) return
        val ts = SimpleDateFormat("HH:mm:ss", Locale.US).format(Date())
        val entry = "[$ts] $clean"
        _state.update { s ->
            val updated = (s.logLines + entry).takeLast(MAX_LOG_LINES)
            s.copy(logLines = updated)
        }
    }

    private fun resolveDisplayName(context: Context, uri: Uri): String {
        val queried = runCatching {
            context.contentResolver.query(uri, arrayOf(OpenableColumns.DISPLAY_NAME), null, null, null)
                ?.use { c -> if (c.moveToFirst()) c.getString(0) else null }
        }.getOrNull()
        if (!queried.isNullOrBlank()) return queried
        return uri.lastPathSegment?.substringAfterLast('/')?.takeIf { it.isNotBlank() } ?: "video.mp4"
    }

    private fun friendlyError(e: Throwable): String {
        val m = e.message.orEmpty()
        return when {
            "moov atom not found" in m || "Invalid data found" in m ->
                "The video looks damaged or incomplete (missing readable video index). Check that it plays in your gallery."
            m.isBlank() -> e.javaClass.simpleName
            else -> m.lines().lastOrNull { it.isNotBlank() }?.take(220) ?: "Unknown error"
        }
    }
}
