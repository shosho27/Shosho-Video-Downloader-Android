package com.shosho.videodownloader

import android.Manifest
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.content.res.ColorStateList
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.view.View
import android.view.WindowManager
import android.widget.ArrayAdapter
import android.widget.Button
import android.widget.EditText
import android.widget.LinearLayout
import android.widget.TextView
import android.widget.Toast
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AlertDialog
import androidx.appcompat.app.AppCompatActivity
import androidx.core.content.ContextCompat
import androidx.core.view.ViewCompat
import androidx.core.view.WindowInsetsCompat
import androidx.core.widget.doAfterTextChanged
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.lifecycleScope
import androidx.lifecycle.repeatOnLifecycle
import androidx.media3.common.MediaItem
import androidx.media3.common.PlaybackException
import androidx.media3.common.Player
import androidx.media3.exoplayer.ExoPlayer
import com.shosho.videodownloader.core.AutoPlan
import com.shosho.videodownloader.core.FeedItem
import com.shosho.videodownloader.core.Markers
import com.shosho.videodownloader.core.QualityTier
import com.shosho.videodownloader.core.Preset
import com.shosho.videodownloader.core.TrimRange
import com.shosho.videodownloader.core.formatTimeMs
import com.shosho.videodownloader.core.parseTimeMs
import com.shosho.videodownloader.databinding.ActivityMainBinding
import kotlinx.coroutines.launch
import java.util.Locale

class MainActivity : AppCompatActivity() {

    private lateinit var binding: ActivityMainBinding

    private data class QualityOption(val label: String, val height: Int?)

    private val qualityOptions = listOf(
        QualityOption("Best available", null),
        QualityOption("Up to 1080p", 1080),
        QualityOption("Up to 720p", 720),
    )

    private var player: ExoPlayer? = null
    private var loadedVideoId: Long? = null
    private var loadedThumbKey: String? = null
    private var queueSummaryExpanded = false
    private var isProgrammaticEdit = false
    private var lastSeekDispatchMs = 0L
    private var pendingLegacyAction: (() -> Unit)? = null
    /** Update APK waiting while the user allows "Install unknown apps" in Settings. */
    private var apkAwaitingPermission: java.io.File? = null
    private var renderedTranscript: Pair<List<com.shosho.videodownloader.core.CaptionLine>, Boolean>? = null

    private val mainHandler = Handler(Looper.getMainLooper())
    private val playbackTicker = object : Runnable {
        override fun run() {
            val p = player ?: return
            val active = WorkspaceController.state.value.activeVideo
            val trim = active?.effectiveTrimRange
            val dur = active?.info?.durationMs ?: p.duration.coerceAtLeast(0L)
            val pos = p.currentPosition.coerceAtLeast(0L)

            if (trim != null && trim.endMs > trim.startMs && p.isPlaying && pos >= trim.endMs) {
                p.pause()
                p.seekTo(trim.endMs)
                binding.trimTimelineView.setPlayheadMs(trim.endMs)
                updatePlayheadLabel(trim.endMs, dur)
                updatePlayPauseButton(false)
                return
            }

            binding.trimTimelineView.setPlayheadMs(pos)
            updatePlayheadLabel(pos, dur)
            if (p.isPlaying) {
                mainHandler.postDelayed(this, 50L)
            }
        }
    }

    private val replaceVideosPicker = registerForActivityResult(ActivityResultContracts.OpenMultipleDocuments()) { uris ->
        if (uris.isNotEmpty()) {
            persistReadGrants(uris)
            WorkspaceController.openVideos(this, uris, append = false, switchToWorkspace = true)
        }
    }

    private val transcribeFilePicker = registerForActivityResult(ActivityResultContracts.OpenDocument()) { uri ->
        if (uri != null) WorkspaceController.startFileTranscript(this, uri, displayNameOf(uri))
    }
    private val addVideosPicker = registerForActivityResult(ActivityResultContracts.OpenMultipleDocuments()) { uris ->
        if (uris.isNotEmpty()) {
            persistReadGrants(uris)
            WorkspaceController.openVideos(this, uris, append = true, switchToWorkspace = true)
        }
    }

    private val legacyStoragePermissionLauncher =
        registerForActivityResult(ActivityResultContracts.RequestPermission()) { granted ->
            val action = pendingLegacyAction
            pendingLegacyAction = null
            if (granted) {
                action?.invoke()
            } else {
                Toast.makeText(
                    this,
                    "Storage permission is required on Android 8–9 to save files to Downloads.",
                    Toast.LENGTH_LONG,
                ).show()
            }
        }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        binding = ActivityMainBinding.inflate(layoutInflater)
        setContentView(binding.root)

        WorkspaceController.initVersion(this)

        // Keep layout clear of Android 15+ system bars and IME keyboard
        ViewCompat.setOnApplyWindowInsetsListener(binding.rootContainer) { v, insets ->
            val bars = insets.getInsets(WindowInsetsCompat.Type.systemBars() or WindowInsetsCompat.Type.ime())
            v.setPadding(bars.left, bars.top, bars.right, bars.bottom)
            insets
        }

        setupDownloadControls()
        setupWorkspaceControls()
        setupDiagnosticsControls()

        lifecycleScope.launch {
            repeatOnLifecycle(Lifecycle.State.STARTED) {
                WorkspaceController.state.collect { render(it) }
            }
        }

        // Rotation restores the existing application-scoped queue and trim state.
        // Replaying ACTION_SEND here would replace it with fresh, untrimmed items.
        if (savedInstanceState == null) {
            handleIncomingIntent(intent)
            WorkspaceController.checkAppUpdate(this, quiet = true)
        }
    }

    override fun onResume() {
        super.onResume()
        // Back from the "Install unknown apps" screen: carry on with the install.
        val apk = apkAwaitingPermission
        if (apk != null && AppUpdater.canInstall(this)) {
            apkAwaitingPermission = null
            startActivity(AppUpdater.installIntent(this, apk))
        }
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        setIntent(intent)
        handleIncomingIntent(intent)
    }

    override fun onStart() {
        super.onStart()
        ensurePlayer()
        val active = WorkspaceController.state.value.activeVideo
        if (active != null) {
            bindVideoToPlayerAndThumbnails(active, forceReloadPlayer = true)
        }
    }

    override fun onStop() {
        super.onStop()
        mainHandler.removeCallbacks(playbackTicker)
        releasePlayer()
    }

    override fun onDestroy() {
        super.onDestroy()
        if (isFinishing) {
            ThumbnailStripLoader.cancelPending()
        }
    }

    private fun ensurePlayer(): ExoPlayer {
        player?.let { return it }
        val p = ExoPlayer.Builder(this).build().apply {
            addListener(object : Player.Listener {
                override fun onIsPlayingChanged(isPlaying: Boolean) {
                    updatePlayPauseButton(isPlaying)
                    mainHandler.removeCallbacks(playbackTicker)
                    if (isPlaying) {
                        mainHandler.post(playbackTicker)
                    }
                }

                override fun onPlaybackStateChanged(playbackState: Int) {
                    if (playbackState == Player.STATE_ENDED) {
                        pause()
                        updatePlayPauseButton(false)
                    }
                }

                override fun onPlayerError(error: PlaybackException) {
                    WorkspaceController.appendLog("Preview player error: ${error.errorCodeName} (${error.message})")
                    Toast.makeText(
                        this@MainActivity,
                        "Preview could not play this video (${error.errorCodeName}). Export may still work.",
                        Toast.LENGTH_LONG,
                    ).show()
                }
            })
        }
        player = p
        binding.playerView.player = p
        return p
    }

    private fun releasePlayer() {
        binding.playerView.player = null
        player?.release()
        player = null
    }

    private fun setupDownloadControls() {
        binding.tabDownloadButton.setOnClickListener { WorkspaceController.selectTab(AppTab.DOWNLOAD) }
        binding.tabWorkspaceButton.setOnClickListener { WorkspaceController.selectTab(AppTab.WORKSPACE) }

        binding.qualitySpinner.adapter = ArrayAdapter(
            this,
            android.R.layout.simple_spinner_dropdown_item,
            qualityOptions.map { it.label },
        )

        binding.pasteButton.setOnClickListener { pasteFromClipboard() }
        binding.downloadButton.setOnClickListener {
            withLegacyStoragePermissionIfNeeded {
                val raw = binding.urlInput.text?.toString().orEmpty()
                val heightCap = qualityOptions[binding.qualitySpinner.selectedItemPosition].height
                val customName = binding.customNameInput.text?.toString()?.trim()?.takeIf { it.isNotEmpty() }
                WorkspaceController.startDownload(this, raw, heightCap, customName)
            }
        }
        binding.downloadCancelButton.setOnClickListener { WorkspaceController.cancelActiveJob() }
        binding.openDownloadsButton.setOnClickListener { openFolder(null) }
        binding.downloadShareButton.setOnClickListener {
            val uri = WorkspaceController.state.value.lastDownloadUri ?: return@setOnClickListener
            shareUris(listOf(uri), contentResolver.getType(uri) ?: "video/mp4")
        }
        binding.trimDownloadedButton.setOnClickListener {
            val uri = WorkspaceController.state.value.lastDownloadUri ?: return@setOnClickListener
            WorkspaceController.openVideos(this, listOf(uri), append = false, switchToWorkspace = true)
        }
        binding.quickOpenVideosButton.setOnClickListener {
            replaceVideosPicker.launch(arrayOf("video/*"))
        }
        binding.updateButton.setOnClickListener {
            WorkspaceController.startUpdateYtDlp(this)
        }
        binding.appUpdateButton.setOnClickListener { WorkspaceController.startAppUpdate(this) }

        refreshSpeechModelLabels()
        binding.speechModelSpinner.setSelection(WorkspaceController.state.value.speechModel.ordinal)
        binding.speechModelSpinner.onItemSelectedListener = object : android.widget.AdapterView.OnItemSelectedListener {
            override fun onItemSelected(p: android.widget.AdapterView<*>?, v: View?, pos: Int, id: Long) {
                WorkspaceController.setSpeechModel(SpeechModel.values()[pos])
            }
            override fun onNothingSelected(p: android.widget.AdapterView<*>?) {}
        }
        binding.transcribeFileButton.setOnClickListener { transcribeFilePicker.launch(arrayOf("audio/*", "video/*")) }
        binding.transcribeDownloadButton.setOnClickListener {
            val s = WorkspaceController.state.value
            val uri = s.lastDownloadUri ?: return@setOnClickListener
            WorkspaceController.startFileTranscript(this, uri, s.lastDownloadName)
        }
        binding.transcriptButton.setOnClickListener {
            WorkspaceController.startTranscript(this, binding.urlInput.text?.toString().orEmpty())
        }
        binding.timestampsCheck.setOnCheckedChangeListener { _, checked ->
            WorkspaceController.setTranscriptTimestamps(checked)
        }
        binding.copyTranscriptButton.setOnClickListener {
            val text = WorkspaceController.state.value.transcriptText
            val clipboard = getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
            clipboard.setPrimaryClip(ClipData.newPlainText("Transcript", text))
            Toast.makeText(this, "Transcript copied. Paste it anywhere.", Toast.LENGTH_SHORT).show()
        }
        binding.shareTranscriptButton.setOnClickListener {
            val s = WorkspaceController.state.value
            val send = Intent(Intent.ACTION_SEND).setType("text/plain")
                .putExtra(Intent.EXTRA_TEXT, s.transcriptText)
                .putExtra(Intent.EXTRA_SUBJECT, s.transcriptTitle ?: "Transcript")
            startActivity(Intent.createChooser(send, "Share transcript"))
        }
    }

    private fun renderTranscriptAndUpdate(state: WorkspaceUiState) {
        binding.transcriptButton.isEnabled = !state.isAnyJobRunning
        binding.transcribeFileButton.isEnabled = !state.isAnyJobRunning
        binding.transcribeDownloadButton.isEnabled = !state.isAnyJobRunning && state.lastDownloadUri != null
        binding.speechModelSpinner.isEnabled = !state.isAnyJobRunning
        if (!state.transcriptRunning) refreshSpeechModelLabels()
        if (state.episodes.isNotEmpty() && state.episodes !== shownEpisodes) showEpisodePicker(state.episodesShow, state.episodes)
        if (binding.timestampsCheck.isChecked != state.transcriptTimestamps) {
            binding.timestampsCheck.isChecked = state.transcriptTimestamps
        }
        binding.transcriptStatusText.visibility = if (state.transcriptStatus.isEmpty()) View.GONE else View.VISIBLE
        binding.transcriptStatusText.text = state.transcriptStatus
        val hasTranscript = state.transcriptLines.isNotEmpty()
        binding.transcriptResultGroup.visibility = if (hasTranscript) View.VISIBLE else View.GONE
        val key = state.transcriptLines to state.transcriptTimestamps
        if (renderedTranscript?.first !== key.first || renderedTranscript?.second != key.second) {
            renderedTranscript = key
            binding.transcriptText.text = state.transcriptText
        }
        binding.transcriptTitleText.text = state.transcriptTitle.orEmpty()
        binding.transcriptMetaText.text = state.transcriptMeta

        val update = state.appUpdate
        binding.appUpdateButton.visibility = if (update != null) View.VISIBLE else View.GONE
        binding.appUpdateButton.isEnabled = !state.isAnyJobRunning
        if (update != null) binding.appUpdateButton.text = getString(R.string.update_app) + " to v" + update.versionName

        val apk = state.pendingInstallApk
        if (apk != null) {
            WorkspaceController.consumePendingInstall()
            if (AppUpdater.canInstall(this)) {
                startActivity(AppUpdater.installIntent(this, apk))
            } else {
                apkAwaitingPermission = apk
                Toast.makeText(this, "Allow this app to install updates, then come back.", Toast.LENGTH_LONG).show()
                startActivity(AppUpdater.installPermissionIntent(this))
            }
        }
    }

    private fun setupWorkspaceControls() {
        binding.openVideosButton.setOnClickListener { replaceVideosPicker.launch(arrayOf("video/*")) }
        binding.addVideosButton.setOnClickListener { addVideosPicker.launch(arrayOf("video/*")) }
        binding.prevVideoButton.setOnClickListener {
            val idx = WorkspaceController.state.value.activeIndex
            WorkspaceController.setActiveVideoIndex(idx - 1)
        }
        binding.nextVideoButton.setOnClickListener {
            val idx = WorkspaceController.state.value.activeIndex
            WorkspaceController.setActiveVideoIndex(idx + 1)
        }
        binding.toggleQueueSummaryButton.setOnClickListener {
            queueSummaryExpanded = !queueSummaryExpanded
            render(WorkspaceController.state.value)
        }
        binding.removeVideoButton.setOnClickListener {
            val idx = WorkspaceController.state.value.activeIndex
            WorkspaceController.removeVideoAt(idx)
        }

        binding.playPauseButton.setOnClickListener { toggleSelectionPlayback() }
        binding.resetTrimButton.setOnClickListener {
            WorkspaceController.resetActiveTrim()
            val startMs = WorkspaceController.state.value.activeVideo?.effectiveTrimRange?.startMs ?: 0L
            seekPreview(startMs, immediate = true)
        }

        binding.saveFrameButton.setOnClickListener {
            val pos = player?.currentPosition ?: WorkspaceController.state.value.activeVideo?.effectiveTrimRange?.startMs ?: 0L
            player?.takeIf { it.isPlaying }?.pause()
            binding.saveFrameButton.isEnabled = false
            WorkspaceController.saveFrame(this, pos) { msg ->
                runOnUiThread {
                    binding.saveFrameButton.isEnabled = true
                    Toast.makeText(this, msg, Toast.LENGTH_LONG).show()
                }
            }
        }

        binding.moveEarlierButton.setOnClickListener { WorkspaceController.moveActive(-1) }
        binding.moveLaterButton.setOnClickListener { WorkspaceController.moveActive(+1) }
        binding.combineButton.setOnClickListener {
            player?.takeIf { it.isPlaying }?.pause()
            WorkspaceController.startCombine(this)
        }
        binding.addMarkerButton.setOnClickListener {
            val pos = player?.currentPosition ?: return@setOnClickListener
            player?.takeIf { it.isPlaying }?.pause()
            Toast.makeText(this, WorkspaceController.addMarker(pos), Toast.LENGTH_SHORT).show()
        }
        binding.clearMarkersButton.setOnClickListener { WorkspaceController.clearMarkers() }
        binding.splitButton.setOnClickListener {
            player?.takeIf { it.isPlaying }?.pause()
            WorkspaceController.startSplit(this)
        }

        binding.trimTimelineView.listener = object : TrimTimelineView.Listener {
            override fun onTrimChanging(range: TrimRange, previewPositionMs: Long) {
                player?.takeIf { it.isPlaying }?.pause()
                WorkspaceController.updateActiveTrim(range, customized = true)
                seekPreview(previewPositionMs, immediate = false)
            }

            override fun onTrimChanged(range: TrimRange) {
                WorkspaceController.updateActiveTrim(range, customized = true)
                val pos = player?.currentPosition ?: range.startMs
                seekPreview(pos.coerceIn(range.startMs, range.endMs), immediate = true)
            }

            override fun onScrubbing(positionMs: Long) {
                player?.takeIf { it.isPlaying }?.pause()
                seekPreview(positionMs, immediate = false)
                val dur = WorkspaceController.state.value.activeVideo?.info?.durationMs ?: 0L
                updatePlayheadLabel(positionMs, dur)
            }

            override fun onScrubFinished(positionMs: Long) {
                seekPreview(positionMs, immediate = true)
            }
        }

        binding.startMinus1sButton.setOnClickListener { nudgeTrim(editingStart = true, deltaMs = -1_000L) }
        binding.startMinusTenthsButton.setOnClickListener { nudgeTrim(editingStart = true, deltaMs = -100L) }
        binding.startTimeButton.setOnClickListener { showTimeEditDialog(editingStart = true) }
        binding.startPlusTenthsButton.setOnClickListener { nudgeTrim(editingStart = true, deltaMs = 100L) }
        binding.startPlus1sButton.setOnClickListener { nudgeTrim(editingStart = true, deltaMs = 1_000L) }

        binding.endMinus1sButton.setOnClickListener { nudgeTrim(editingStart = false, deltaMs = -1_000L) }
        binding.endMinusTenthsButton.setOnClickListener { nudgeTrim(editingStart = false, deltaMs = -100L) }
        binding.endTimeButton.setOnClickListener { showTimeEditDialog(editingStart = false) }
        binding.endPlusTenthsButton.setOnClickListener { nudgeTrim(editingStart = false, deltaMs = 100L) }
        binding.endPlus1sButton.setOnClickListener { nudgeTrim(editingStart = false, deltaMs = 1_000L) }

        binding.modeSaveClipButton.setOnClickListener { WorkspaceController.selectOutputMode(OutputMode.SAVE_CLIP) }
        binding.modeCompressButton.setOnClickListener { WorkspaceController.selectOutputMode(OutputMode.COMPRESS_MP4) }
        binding.modePdfButton.setOnClickListener { WorkspaceController.selectOutputMode(OutputMode.FRAMES_PDF) }

        binding.workspaceCustomNameInput.doAfterTextChanged {
            if (!isProgrammaticEdit) WorkspaceController.updateCustomOutputName(it?.toString().orEmpty())
        }
        binding.saveClipCompressCheckbox.setOnCheckedChangeListener { _, isChecked ->
            if (!isProgrammaticEdit) WorkspaceController.setSaveClipAlsoCompress(isChecked)
        }

        // Compress settings listeners
        binding.compressTargetMbInput.doAfterTextChanged {
            if (!isProgrammaticEdit) WorkspaceController.updateCompressSettings(targetMbText = it?.toString().orEmpty())
        }
        binding.compressMaxSideInput.doAfterTextChanged {
            if (!isProgrammaticEdit) WorkspaceController.updateCompressSettings(maxSideText = it?.toString().orEmpty())
        }
        binding.compressFpsInput.doAfterTextChanged {
            if (!isProgrammaticEdit) WorkspaceController.updateCompressSettings(fpsText = it?.toString().orEmpty())
        }
        binding.compressAutoCheckbox.setOnCheckedChangeListener { _, isChecked ->
            if (!isProgrammaticEdit) WorkspaceController.updateCompressSettings(auto = isChecked)
        }
        binding.compressAudioCheckbox.setOnCheckedChangeListener { _, isChecked ->
            if (!isProgrammaticEdit) WorkspaceController.updateCompressSettings(includeAudio = isChecked)
        }

        // PDF settings listeners
        binding.presetTinyButton.setOnClickListener { WorkspaceController.applyPdfPreset(Preset.TINY) }
        binding.presetBalancedButton.setOnClickListener { WorkspaceController.applyPdfPreset(Preset.BALANCED) }
        binding.presetDetailedButton.setOnClickListener { WorkspaceController.applyPdfPreset(Preset.DETAILED) }
        binding.presetMotionButton.setOnClickListener { WorkspaceController.applyPdfPreset(Preset.MOTION) }
        binding.pdfFpsInput.doAfterTextChanged {
            if (!isProgrammaticEdit) WorkspaceController.updatePdfSettings(fpsText = it?.toString().orEmpty())
        }
        binding.pdfMaxSideInput.doAfterTextChanged {
            if (!isProgrammaticEdit) WorkspaceController.updatePdfSettings(maxSideText = it?.toString().orEmpty())
        }
        binding.framesFullQualityCheck.setOnCheckedChangeListener { _, on -> WorkspaceController.setFramesFullQuality(on) }
        binding.pdfQualityInput.doAfterTextChanged {
            if (!isProgrammaticEdit) WorkspaceController.updatePdfSettings(jpegQualityText = it?.toString().orEmpty())
        }

        // Export / Cancel / Results
        binding.exportActionButton.setOnClickListener {
            withLegacyStoragePermissionIfNeeded {
                player?.pause()
                WorkspaceController.startExport(this)
            }
        }
        binding.exportCancelButton.setOnClickListener { WorkspaceController.cancelActiveJob() }
        binding.resultsShareButton.setOnClickListener {
            val outputs = WorkspaceController.state.value.publishedOutputs
            if (outputs.isEmpty()) return@setOnClickListener
            val mime = outputs.map { it.mimeType }.distinct().singleOrNull() ?: "*/*"
            shareUris(outputs.map { it.uri }, mime)
        }
        binding.resultsFolderButton.setOnClickListener {
            openFolder(WorkspaceController.state.value.exportSummaryFolder)
        }
        binding.resultsBackButton.setOnClickListener {
            WorkspaceController.clearPublishedResults()
        }
        binding.resultsCompressButton.setOnClickListener {
            WorkspaceController.goToCompressAfterSave()
            val restoredStart = WorkspaceController.state.value.activeVideo?.effectiveTrimRange?.startMs
            if (restoredStart != null) {
                seekPreview(restoredStart, immediate = true)
            }
            binding.mainScroll.post { scrollToView(binding.modeCompressButton) }
        }
    }

    private fun setupDiagnosticsControls() {
        binding.toggleLogButton.setOnClickListener { WorkspaceController.toggleLog() }
        binding.copyLogButton.setOnClickListener {
            val clipboard = getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
            clipboard.setPrimaryClip(ClipData.newPlainText("Shosho Video Log", WorkspaceController.buildCopyableLog()))
            Toast.makeText(this, "Session log copied.", Toast.LENGTH_SHORT).show()
        }
    }

    private fun render(state: WorkspaceUiState) {
        binding.versionText.text = state.appVersionLabel

        if (state.isAnyJobRunning) {
            window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        } else {
            window.clearFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        }

        // Top tabs
        binding.tabWorkspaceButton.text = getString(R.string.tab_workspace)
        styleToggleButton(binding.tabDownloadButton, state.activeTab == AppTab.DOWNLOAD)
        styleToggleButton(binding.tabWorkspaceButton, state.activeTab == AppTab.WORKSPACE)

        binding.downloadSection.visibility = if (state.activeTab == AppTab.DOWNLOAD) View.VISIBLE else View.GONE
        binding.workspaceSection.visibility = if (state.activeTab == AppTab.WORKSPACE) View.VISIBLE else View.GONE

        // Download section
        binding.downloadProgressBar.progress = state.downloadProgress
        binding.downloadStatusText.text = state.downloadStatus
        binding.downloadButton.isEnabled = !state.isAnyJobRunning
        binding.downloadCancelButton.isEnabled = state.downloadRunning || state.transcriptRunning
        renderTranscriptAndUpdate(state)
        binding.updateButton.isEnabled = !state.isAnyJobRunning
        val hasDownload = state.lastDownloadUri != null
        binding.downloadShareButton.isEnabled = hasDownload && !state.downloadRunning
        binding.trimDownloadedButton.isEnabled = hasDownload && !state.downloadRunning

        // Workspace section
        val active = state.activeVideo
        binding.workspaceEmptyText.visibility = if (active == null) View.VISIBLE else View.GONE
        binding.editorContentGroup.visibility = if (active != null) View.VISIBLE else View.GONE
        binding.addVideosButton.visibility = if (state.queue.isNotEmpty()) View.VISIBLE else View.GONE
        binding.openVideosButton.isEnabled = !state.exportRunning
        binding.addVideosButton.isEnabled = !state.exportRunning

        if (active == null) {
            if (loadedVideoId != null) {
                loadedVideoId = null
                loadedThumbKey = null
                player?.stop()
                player?.clearMediaItems()
                ThumbnailStripLoader.cancelPending()
                binding.trimTimelineView.setThumbnailState(ThumbnailStripLoader.State.Idle)
            }
        } else {
            renderActiveWorkspace(state, active)
        }

        // Shared diagnostic log: preserve its toggle across rotation and tab changes.
        binding.logScrollView.visibility = if (state.logExpanded) View.VISIBLE else View.GONE
        binding.toggleLogButton.setText(
            if (state.logExpanded) R.string.session_log_expanded else R.string.session_log_collapsed,
        )
        binding.toggleLogButton.contentDescription = getString(
            if (state.logExpanded) R.string.log_collapse else R.string.log_expand,
        )
        val logBody = state.logLines.joinToString("\n")
        if (binding.logText.text.toString() != logBody) {
            binding.logText.text = logBody
            binding.logScrollView.post { binding.logScrollView.fullScroll(View.FOCUS_DOWN) }
        }
    }

    private fun renderActiveWorkspace(state: WorkspaceUiState, active: VideoQueueItem) {
        // Multi-video queue bar
        val multi = state.queue.size > 1
        binding.queueBar.visibility = if (multi) View.VISIBLE else View.GONE
        if (multi) {
            binding.queueCounterText.text = "Video ${state.activeIndex + 1} of ${state.queue.size}"
            binding.prevVideoButton.isEnabled = state.activeIndex > 0 && !state.exportRunning
            binding.nextVideoButton.isEnabled = state.activeIndex < state.queue.lastIndex && !state.exportRunning
            binding.toggleQueueSummaryButton.text = if (queueSummaryExpanded) "Hide" else "Queue"
            binding.moveEarlierButton.isEnabled = state.activeIndex > 0 && !state.isAnyJobRunning
            binding.moveLaterButton.isEnabled = state.activeIndex < state.queue.lastIndex && !state.isAnyJobRunning
            binding.combineButton.isEnabled = !state.isAnyJobRunning && state.queue.all { it.info != null }
            binding.combineButton.text = "Combine all (${state.queue.size})"
            binding.queueSummaryText.visibility = if (queueSummaryExpanded) View.VISIBLE else View.GONE
            if (queueSummaryExpanded) {
                binding.queueSummaryText.text = state.queue.mapIndexed { i, item ->
                    val marker = if (i == state.activeIndex) ">" else " "
                    val rangeStr = when {
                        item.probeError != null -> "unreadable"
                        item.info == null -> "probing…"
                        item.isTrimCustomized -> "${formatTimeMs(item.effectiveTrimRange.startMs)}–${formatTimeMs(item.effectiveTrimRange.endMs)}"
                        else -> "full (${formatTimeMs(item.info.durationMs)})"
                    }
                    "$marker ${i + 1}. ${item.displayName} [$rangeStr]"
                }.joinToString("\n")
            }
        }

        binding.activeVideoNameText.text = active.displayName
        binding.removeVideoButton.isEnabled = !state.exportRunning
        binding.activeVideoMetaText.text = when {
            active.probeError != null -> "Error: ${active.probeError}"
            active.info != null -> active.info.summary()
            else -> "Reading video metadata…"
        }
        binding.activeVideoMetaText.setTextColor(
            ContextCompat.getColor(
                this,
                if (active.probeError != null) R.color.shosho_error else R.color.shosho_text_secondary,
            ),
        )

        bindVideoToPlayerAndThumbnails(active, forceReloadPlayer = false)

        val durMs = active.info?.durationMs ?: 0L
        val trim = active.effectiveTrimRange
        val curPlayhead = (player?.currentPosition ?: trim.startMs).coerceIn(0L, durMs)
        binding.trimTimelineView.isEnabled = durMs > 0L && !state.exportRunning
        binding.trimTimelineView.setTimelineData(durMs, trim, curPlayhead)
        binding.startTimeButton.text = "Start\n${formatTimeMs(trim.startMs)}"
        binding.endTimeButton.text = "End\n${formatTimeMs(trim.endMs)}"
        binding.selectedDurationText.text = "Selected duration  ${formatTimeMs(trim.durationMs)}"
        val canEditTrim = durMs > 0L && !state.exportRunning
        val minSpan = minOf(TrimRange.MIN_DURATION_MS, durMs)
        val canMoveStartEarlier = canEditTrim && trim.startMs > 0L
        val canShrinkSelection = canEditTrim && trim.durationMs > minSpan
        val canMoveEndLater = canEditTrim && trim.endMs < durMs
        binding.startTimeButton.isEnabled = canEditTrim
        binding.endTimeButton.isEnabled = canEditTrim
        binding.startMinus1sButton.isEnabled = canMoveStartEarlier
        binding.startMinusTenthsButton.isEnabled = canMoveStartEarlier
        binding.startPlusTenthsButton.isEnabled = canShrinkSelection
        binding.startPlus1sButton.isEnabled = canShrinkSelection
        binding.endMinus1sButton.isEnabled = canShrinkSelection
        binding.endMinusTenthsButton.isEnabled = canShrinkSelection
        binding.endPlusTenthsButton.isEnabled = canMoveEndLater
        binding.endPlus1sButton.isEnabled = canMoveEndLater
        binding.resetTrimButton.isEnabled = canEditTrim && active.isTrimCustomized
        binding.playPauseButton.isEnabled = durMs > 0L
        updatePlayheadLabel(curPlayhead, durMs)

        // Output mode buttons
        styleToggleButton(binding.modeSaveClipButton, state.outputMode == OutputMode.SAVE_CLIP)
        styleToggleButton(binding.modeCompressButton, state.outputMode == OutputMode.COMPRESS_MP4)
        styleToggleButton(binding.modePdfButton, state.outputMode == OutputMode.FRAMES_PDF)

        val showCompressOptions = state.outputMode == OutputMode.COMPRESS_MP4 ||
            (state.outputMode == OutputMode.SAVE_CLIP && state.saveClipAlsoCompress)
        binding.saveClipOptionsGroup.visibility = if (state.outputMode == OutputMode.SAVE_CLIP) View.VISIBLE else View.GONE
        binding.compressOptionsGroup.visibility = if (showCompressOptions) View.VISIBLE else View.GONE
        binding.pdfOptionsGroup.visibility = if (state.outputMode == OutputMode.FRAMES_PDF) View.VISIBLE else View.GONE
        binding.compressManualGroup.visibility = if (state.compressAuto) View.GONE else View.VISIBLE
        renderTiers(state)
        renderMarkers(state)

        // Sync inputs without moving user cursor
        isProgrammaticEdit = true
        try {
            syncEditText(binding.workspaceCustomNameInput, state.customOutputName)
            if (binding.saveClipCompressCheckbox.isChecked != state.saveClipAlsoCompress) {
                binding.saveClipCompressCheckbox.isChecked = state.saveClipAlsoCompress
            }
            syncEditText(binding.compressTargetMbInput, state.compressTargetMbText)
            syncEditText(binding.compressMaxSideInput, state.compressMaxSideText)
            syncEditText(binding.compressFpsInput, state.compressFpsText)
            if (binding.compressAutoCheckbox.isChecked != state.compressAuto) {
                binding.compressAutoCheckbox.isChecked = state.compressAuto
            }
            if (binding.compressAudioCheckbox.isChecked != state.compressIncludeAudio) {
                binding.compressAudioCheckbox.isChecked = state.compressIncludeAudio
            }
            syncEditText(binding.pdfFpsInput, state.pdfFpsText)
            syncEditText(binding.pdfMaxSideInput, state.pdfMaxSideText)
            syncEditText(binding.pdfQualityInput, state.pdfJpegQualityText)
            if (binding.framesFullQualityCheck.isChecked != state.framesFullQuality) binding.framesFullQualityCheck.isChecked = state.framesFullQuality
            binding.pdfMaxSideInput.isEnabled = !state.framesFullQuality
        } finally {
            isProgrammaticEdit = false
        }

        // Live hint / validation
        val problem = WorkspaceController.validateCurrentExport()
        binding.outputHintText.text = problem ?: buildOutputHint(state, active)
        binding.outputHintText.setTextColor(
            ContextCompat.getColor(
                this,
                if (problem != null) R.color.shosho_error else R.color.shosho_text,
            ),
        )

        // Primary export button label & state
        val count = state.queue.size
        binding.exportActionButton.text = when (state.outputMode) {
            OutputMode.SAVE_CLIP -> when {
                state.saveClipAlsoCompress && count > 1 -> "Save & compress $count clips"
                state.saveClipAlsoCompress -> "Save & compress clip"
                count > 1 -> "Save $count clips"
                else -> "Save new clip"
            }
            OutputMode.COMPRESS_MP4 -> if (count > 1) "Compress $count MP4s" else "Compress MP4"
            OutputMode.FRAMES_PDF -> if (count > 1) "Save frames for $count videos" else "Save frames (PNG)"
        }
        binding.exportActionButton.isEnabled = !state.isAnyJobRunning && problem == null
        binding.exportCancelButton.isEnabled = state.exportRunning

        // Progress bars
        binding.exportOverallProgressBar.visibility = if (state.exportRunning && count > 1) View.VISIBLE else View.GONE
        binding.exportItemProgressBar.visibility = if (state.exportRunning) View.VISIBLE else View.GONE
        binding.exportOverallProgressBar.progress = state.exportOverallProgress
        binding.exportItemProgressBar.progress = state.exportItemProgress
        binding.exportStatusText.text = state.exportStatus

        // Published results card
        val showResults = !state.exportRunning && (state.publishedOutputs.isNotEmpty() || state.exportFailures.isNotEmpty())
        binding.resultsCard.visibility = if (showResults) View.VISIBLE else View.GONE
        if (showResults) {
            val totalMb = state.publishedOutputs.sumOf { it.sizeBytes } / 1_048_576.0
            binding.resultsSummaryText.text = if (state.publishedOutputs.isNotEmpty()) {
                String.format(
                    Locale.ROOT,
                    "Published %d file(s) (%.2f MB) in %s",
                    state.publishedOutputs.size,
                    totalMb,
                    state.exportSummaryFolder ?: "Downloads",
                )
            } else {
                "Export finished with errors"
            }
            binding.resultsSummaryText.setTextColor(
                ContextCompat.getColor(
                    this,
                    if (state.publishedOutputs.isNotEmpty()) R.color.shosho_success else R.color.shosho_error,
                ),
            )
            binding.resultsListText.text = buildString {
                state.publishedOutputs.forEach { f ->
                    appendLine(String.format(Locale.ROOT, "• %s (%.2f MB)", f.displayName, f.sizeBytes / 1_048_576.0))
                }
                state.exportFailures.forEach { fail ->
                    appendLine("✗ ${fail.sourceName}: ${fail.reason}")
                }
            }.trimEnd()
            binding.resultsShareButton.isEnabled = state.publishedOutputs.isNotEmpty()
            binding.resultsFolderButton.isEnabled = state.publishedOutputs.isNotEmpty()
            val showCompressShortcut = state.lastExportMode == OutputMode.SAVE_CLIP && state.savedClipTargets.isNotEmpty()
            binding.resultsCompressButton.visibility = if (showCompressShortcut) View.VISIBLE else View.GONE
            binding.resultsCompressButton.text = if (state.savedClipTargets.size > 1) {
                "Compress ${state.savedClipTargets.size} saved clips"
            } else {
                getString(R.string.compress_saved_clip)
            }
            binding.resultsCompressButton.isEnabled = !state.isAnyJobRunning
        }
    }

    private fun buildOutputHint(state: WorkspaceUiState, active: VideoQueueItem): String {
        val count = state.queue.size
        val info = active.info
        val trim = active.effectiveTrimRange
        return when (state.outputMode) {
            OutputMode.SAVE_CLIP -> {
                val baseHint = if (count > 1) {
                    val customCount = state.queue.count { it.isTrimCustomized }
                    "Batch of $count videos ($customCount trimmed, ${count - customCount} full-length). Each saves as a separate MP4."
                } else if (info != null) {
                    "Selected ${formatTimeMs(trim.durationMs)} (${formatTimeMs(trim.startMs)} → ${formatTimeMs(trim.endMs)})."
                } else {
                    "Reading video details…"
                }
                if (!state.saveClipAlsoCompress) {
                    baseHint
                } else {
                    val c = WorkspaceController.currentCompressTemplate(trim)
                    val compressHint = if (count > 1) {
                        String.format(Locale.ROOT, "Also compresses each to fit %.1f MB.", c.targetMb)
                    } else if (info != null) {
                        if (state.compressAuto) {
                            val plan = AutoPlan.choose(info, c, FfmpegProcessor.QUALITY_BPP_THRESHOLD)
                            "Also saves compressed MP4: Auto ${plan.describe()}." +
                                if (plan.meetsQualityTarget) "" else "\nTight budget — trim more or raise MB target."
                        } else {
                            c.qualityWarning(info.durationSec)
                                ?: String.format(Locale.ROOT, "Also saves compressed MP4 (~%.1f Mbps).", c.videoBitrate(info.durationSec) / 1e6)
                        }
                    } else {
                        "Also creates compressed MP4."
                    }
                    "$baseHint\n$compressHint"
                }
            }

            OutputMode.COMPRESS_MP4 -> {
                val c = WorkspaceController.currentCompressTemplate(trim)
                if (count > 1) {
                    String.format(
                        Locale.ROOT,
                        "Applies to all %d videos (each uses its own trim range, sized to fit %.1f MB).",
                        count,
                        c.targetMb,
                    )
                } else if (info != null) {
                    val clipSec = c.clipSeconds(info.durationSec)
                    val detail = if (state.compressAuto) {
                        val plan = AutoPlan.choose(info, c, FfmpegProcessor.QUALITY_BPP_THRESHOLD)
                        "Auto: ${plan.describe()}." +
                            if (plan.meetsQualityTarget) "" else "\nTight budget — trim more or raise MB target."
                    } else {
                        c.qualityWarning(info.durationSec)
                            ?: String.format(Locale.ROOT, "About %.1f Mbps video.", c.videoBitrate(info.durationSec) / 1e6)
                    }
                    String.format(Locale.ROOT, "%.1f s clip. %s", clipSec, detail)
                } else {
                    "Reading video details…"
                }
            }

            OutputMode.FRAMES_PDF -> {
                val pdf = WorkspaceController.currentSamplingSettings()
                if (count > 1) {
                    "Applies to all $count videos (each uses its own trim range and gets its own folder of PNGs)."
                } else if (info != null) {
                    val frames = pdf.expectedFrames(trim.durationSec)
                    val srcMax = maxOf(info.displayWidth, info.displayHeight).coerceAtLeast(1)
                    val side = if (state.framesFullQuality) srcMax else minOf(pdf.maxSide, srcMax)
                    val px = side.toDouble() * side * minOf(info.displayWidth, info.displayHeight) / srcMax
                    val mb = frames * px * 1.2 / 1_048_576
                    String.format(Locale.ROOT, "About %d PNG frames, roughly %.0f MB, in a folder in Downloads.", frames, mb)
                } else {
                    String.format(Locale.ROOT, "One frame every %.2f s.", pdf.intervalSec)
                }
            }
        }
    }

    private fun bindVideoToPlayerAndThumbnails(item: VideoQueueItem, forceReloadPlayer: Boolean) {
        val videoChanged = loadedVideoId != item.id
        if (videoChanged || forceReloadPlayer) {
            loadedVideoId = item.id
            val p = ensurePlayer()
            p.pause()
            p.setMediaItem(MediaItem.fromUri(item.uri))
            p.prepare()
            val startPos = item.effectiveTrimRange.startMs
            if (startPos > 0L) p.seekTo(startPos)
            updatePlayPauseButton(false)
        }

        val durMs = item.info?.durationMs ?: 0L
        val thumbKey = "${item.id}#${durMs > 0L}"
        if (durMs > 0L && loadedThumbKey != thumbKey) {
            loadedThumbKey = thumbKey
            ThumbnailStripLoader.load(this, item.uri, durMs, count = 10) { thumbState ->
                if (WorkspaceController.state.value.activeVideo?.id == item.id) {
                    binding.trimTimelineView.setThumbnailState(thumbState)
                }
            }
        } else if (durMs <= 0L && videoChanged) {
            loadedThumbKey = null
            binding.trimTimelineView.setThumbnailState(
                if (item.probeError != null) ThumbnailStripLoader.State.Error(item.probeError)
                else ThumbnailStripLoader.State.Loading(emptyList()),
            )
        }
    }

    private fun toggleSelectionPlayback() {
        val p = ensurePlayer()
        val active = WorkspaceController.state.value.activeVideo ?: return
        val trim = active.effectiveTrimRange
        if (p.isPlaying) {
            p.pause()
            updatePlayPauseButton(false)
        } else {
            val pos = p.currentPosition
            if (pos < trim.startMs || pos >= (trim.endMs - 60L).coerceAtLeast(trim.startMs)) {
                p.seekTo(trim.startMs)
            }
            p.play()
            updatePlayPauseButton(true)
        }
    }

    private fun seekPreview(positionMs: Long, immediate: Boolean) {
        val now = System.currentTimeMillis()
        if (!immediate && now - lastSeekDispatchMs < 60L) return
        lastSeekDispatchMs = now
        player?.seekTo(positionMs.coerceAtLeast(0L))
    }

    private fun updatePlayPauseButton(isPlaying: Boolean) {
        binding.playPauseButton.text = getString(if (isPlaying) R.string.pause else R.string.play)
    }

    private fun updatePlayheadLabel(posMs: Long, durMs: Long) {
        binding.playheadTimeText.text = "${formatTimeMs(posMs)} / ${formatTimeMs(durMs)}"
    }

    private fun scrollToView(target: View) {
        val scrollChild = binding.mainScroll.getChildAt(0) ?: return
        var y = 0
        var current: View? = target
        while (current != null && current !== scrollChild) {
            y += current.top
            current = current.parent as? View
        }
        binding.mainScroll.smoothScrollTo(0, (y - 24).coerceAtLeast(0))
    }

    private fun nudgeTrim(editingStart: Boolean, deltaMs: Long) {
        val active = WorkspaceController.state.value.activeVideo ?: return
        val durMs = active.info?.durationMs?.takeIf { it > 0L } ?: return
        val current = active.effectiveTrimRange
        val updated = if (editingStart) {
            current.nudgeStart(deltaMs, durMs)
        } else {
            current.nudgeEnd(deltaMs, durMs)
        }
        val previewPos = if (editingStart) updated.startMs else updated.endMs
        player?.takeIf { it.isPlaying }?.pause()
        seekPreview(previewPos, immediate = true)
        WorkspaceController.updateActiveTrim(updated, customized = true)
        binding.trimTimelineView.setPlayheadMs(previewPos)
        updatePlayheadLabel(previewPos, durMs)
    }

    private fun showTimeEditDialog(editingStart: Boolean) {
        val active = WorkspaceController.state.value.activeVideo ?: return
        val durMs = active.info?.durationMs ?: return
        if (durMs <= 0L) return
        val currentRange = active.effectiveTrimRange
        var workingMs = if (editingStart) currentRange.startMs else currentRange.endMs

        val pad = (16 * resources.displayMetrics.density).toInt()
        val container = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(pad, pad / 2, pad, 0)
        }
        val helper = TextView(this).apply {
            text = "Format: MM:SS.t or seconds (0.0 to ${formatTimeMs(durMs)})"
            textSize = 12f
        }
        val input = EditText(this).apply {
            setSingleLine()
            setText(formatTimeMs(workingMs))
            setSelection(text.length)
        }
        val errorText = TextView(this).apply {
            textSize = 12f
            setTextColor(ContextCompat.getColor(this@MainActivity, R.color.shosho_error))
        }

        val nudges = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL }
        listOf("-1s" to -1000L, "-0.1s" to -100L, "+0.1s" to 100L, "+1s" to 1000L).forEach { (label, delta) ->
            val btn = Button(this).apply {
                text = label
                isAllCaps = false
                setOnClickListener {
                    val cur = parseTimeMs(input.text.toString()) ?: workingMs
                    workingMs = (cur + delta).coerceIn(0L, durMs)
                    input.setText(formatTimeMs(workingMs))
                    errorText.text = ""
                }
            }
            nudges.addView(btn, LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f))
        }

        container.addView(helper)
        container.addView(input)
        container.addView(nudges)
        container.addView(errorText)

        val dialog = AlertDialog.Builder(this)
            .setTitle(if (editingStart) "Set trim start" else "Set trim end")
            .setView(container)
            .setNegativeButton("Cancel", null)
            .setPositiveButton("Apply", null)
            .create()

        dialog.setOnShowListener {
            dialog.getButton(AlertDialog.BUTTON_POSITIVE).setOnClickListener {
                val parsed = parseTimeMs(input.text.toString())
                if (parsed == null) {
                    errorText.text = "Enter a valid time like 00:05.5 or 5.5"
                    return@setOnClickListener
                }
                val proposed = if (editingStart) {
                    TrimRange(parsed, currentRange.endMs)
                } else {
                    TrimRange(currentRange.startMs, parsed)
                }
                val err = proposed.problem(durMs)
                if (err != null) {
                    errorText.text = err
                    return@setOnClickListener
                }
                player?.pause()
                WorkspaceController.updateActiveTrim(proposed, customized = true)
                seekPreview(if (editingStart) proposed.startMs else proposed.endMs, immediate = true)
                dialog.dismiss()
            }
        }
        dialog.show()
    }

    @Suppress("DEPRECATION")
    private fun handleIncomingIntent(intent: Intent?) {
        if (intent == null) return
        when (intent.action) {
            Intent.ACTION_SEND -> {
                val type = intent.type.orEmpty()
                if (type.startsWith("video/")) {
                    val uri = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                        intent.getParcelableExtra(Intent.EXTRA_STREAM, Uri::class.java)
                    } else {
                        intent.getParcelableExtra(Intent.EXTRA_STREAM)
                    }
                    if (uri != null) {
                        WorkspaceController.openVideos(this, listOf(uri), append = false, switchToWorkspace = true)
                    }
                } else {
                    val sharedText = intent.getStringExtra(Intent.EXTRA_TEXT) ?: return
                    val url = SiteRules.extractUrl(sharedText) ?: return
                    binding.urlInput.setText(url)
                    WorkspaceController.selectTab(AppTab.DOWNLOAD)
                }
            }
            Intent.ACTION_SEND_MULTIPLE -> {
                val uris = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                    intent.getParcelableArrayListExtra(Intent.EXTRA_STREAM, Uri::class.java)
                } else {
                    intent.getParcelableArrayListExtra(Intent.EXTRA_STREAM)
                }
                if (!uris.isNullOrEmpty()) {
                    WorkspaceController.openVideos(this, uris, append = false, switchToWorkspace = true)
                }
            }
        }
    }

    private fun persistReadGrants(uris: List<Uri>) {
        uris.forEach { uri ->
            runCatching {
                contentResolver.takePersistableUriPermission(uri, Intent.FLAG_GRANT_READ_URI_PERMISSION)
            }
        }
    }

    private fun withLegacyStoragePermissionIfNeeded(action: () -> Unit) {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            action()
            return
        }
        val granted = ContextCompat.checkSelfPermission(this, Manifest.permission.WRITE_EXTERNAL_STORAGE) ==
            PackageManager.PERMISSION_GRANTED
        if (granted) {
            action()
        } else {
            pendingLegacyAction = action
            legacyStoragePermissionLauncher.launch(Manifest.permission.WRITE_EXTERNAL_STORAGE)
        }
    }

    private fun shareUris(uris: List<Uri>, mimeType: String) {
        if (uris.isEmpty()) return
        val intent = if (uris.size == 1) {
            Intent(Intent.ACTION_SEND).apply {
                type = mimeType
                putExtra(Intent.EXTRA_STREAM, uris.single())
                addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
            }
        } else {
            Intent(Intent.ACTION_SEND_MULTIPLE).apply {
                type = mimeType
                putParcelableArrayListExtra(Intent.EXTRA_STREAM, ArrayList(uris))
                addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
            }
        }
        startActivity(Intent.createChooser(intent, "Share output"))
    }

    private fun openFolder(relativeFolder: String?) {
        val candidates = OutputStore.openFolderIntent(relativeFolder)
        for (intent in candidates) {
            if (runCatching { startActivity(intent) }.isSuccess) return
        }
        val target = relativeFolder ?: "Downloads"
        Toast.makeText(this, "Open the Files app and look in $target", Toast.LENGTH_LONG).show()
    }

    private fun pasteFromClipboard() {
        val clipboard = getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
        val clip = clipboard.primaryClip ?: return
        if (clip.itemCount == 0) return
        val text = clip.getItemAt(0).text?.toString()?.trim() ?: return
        binding.urlInput.setText(text)
    }

    private fun syncEditText(editText: EditText, value: String) {
        if (editText.text?.toString() != value) {
            editText.setText(value)
        }
    }

    private fun styleToggleButton(button: Button, selected: Boolean) {
        val bg = ContextCompat.getColor(
            this,
            if (selected) R.color.shosho_accent else R.color.shosho_surface,
        )
        button.backgroundTintList = ColorStateList.valueOf(bg)
        button.setTextColor(ContextCompat.getColor(this, R.color.shosho_text))
    }

    private fun displayNameOf(uri: android.net.Uri): String? =
        runCatching {
            contentResolver.query(uri, arrayOf(android.provider.OpenableColumns.DISPLAY_NAME), null, null, null)?.use { c ->
                if (c.moveToFirst()) c.getString(0) else null
            }
        }.getOrNull()


    private var speechModelLabels: List<String> = emptyList()

    /** Shows "(downloads on first use)" only for models that aren't on the phone yet. */
    private fun refreshSpeechModelLabels() {
        val labels = SpeechModel.values().map { it.label + if (it.isInstalled(this)) "" else " (downloads on first use)" }
        if (labels == speechModelLabels) return
        speechModelLabels = labels
        val selected = binding.speechModelSpinner.selectedItemPosition.takeIf { it >= 0 } ?: WorkspaceController.state.value.speechModel.ordinal
        binding.speechModelSpinner.adapter = ArrayAdapter(this, android.R.layout.simple_spinner_dropdown_item, labels)
        binding.speechModelSpinner.setSelection(selected)
    }


    private var shownEpisodes: List<FeedItem>? = null

    /** A podcast show page's episodes: filter by typing, tap one to transcribe it (Video Boss on Mac's episode list). */
    private fun showEpisodePicker(show: String, items: List<FeedItem>) {
        shownEpisodes = items
        val dates = java.text.SimpleDateFormat("MMM d, yyyy", java.util.Locale.getDefault())
        fun label(i: FeedItem) = i.title + (i.date?.let { "\n" + dates.format(java.util.Date(it)) } ?: "")
        var shown = items
        val pad = (16 * resources.displayMetrics.density).toInt()
        val filter = EditText(this).apply { hint = "Filter episodes"; isSingleLine = true }
        val list = android.widget.ListView(this)
        val adapter = ArrayAdapter(this, android.R.layout.simple_list_item_1, ArrayList(items.map(::label)))
        list.adapter = adapter
        val box = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(pad, pad / 2, pad, 0)
            addView(filter)
            addView(list, LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, (360 * resources.displayMetrics.density).toInt()))
        }
        val dialog = AlertDialog.Builder(this)
            .setTitle("$show · ${items.size} episodes")
            .setView(box)
            .setNegativeButton("Close", null)
            .setOnDismissListener { WorkspaceController.clearEpisodes(); shownEpisodes = null }
            .create()
        filter.doAfterTextChanged { text ->
            val words = text?.toString().orEmpty().lowercase().split(' ').filter { it.isNotBlank() }
            shown = items.filter { item -> words.all { it in item.title.lowercase() } }
            adapter.clear(); adapter.addAll(shown.map(::label))
        }
        list.setOnItemClickListener { _, _, position, _ ->
            val item = shown.getOrNull(position) ?: return@setOnItemClickListener
            val keepShow = show
            dialog.setOnDismissListener(null)
            dialog.dismiss()
            shownEpisodes = null
            WorkspaceController.startEpisodeTranscript(this, item.copy(), keepShow)
        }
        dialog.show()
    }


    /** The tier the user tapped and the MB text it set, so the size follows later trim and audio changes. */
    private var chosenTier: QualityTier? = null
    private var chosenTierMbText: String? = null

    private fun tierMbText(mb: Double) = String.format(Locale.ROOT, "%.1f", mb)

    /** Small / Good / Sharp buttons with the MB each needs for the current trim (Video Boss on Mac's recommendations). */
    private fun renderTiers(state: WorkspaceUiState) {
        val video = state.activeVideo
        val info = video?.info
        val buttons = listOf(binding.tierButton1, binding.tierButton2, binding.tierButton3)
        if (info == null || state.queue.size > 1 || info.durationSec <= 0) {
            binding.tierGroup.visibility = View.GONE
            return
        }
        binding.tierGroup.visibility = View.VISIBLE
        val w = info.displayWidth; val h = info.displayHeight
        val clipSec = video.effectiveTrimRange.durationMs / 1000.0
        fun mb(t: QualityTier) = t.targetMb(w, h, info.fps, clipSec, state.compressIncludeAudio)
        val active = chosenTier?.takeIf {
            !state.compressAuto && state.compressMaxSideText.trim() == it.longSide.toString() &&
                state.compressTargetMbText.trim() == chosenTierMbText
        }
        if (active != null) {
            val now = tierMbText(mb(active))
            if (now != chosenTierMbText) {   // trim or audio changed: keep the chosen tier's size in step
                chosenTierMbText = now
                WorkspaceController.updateCompressSettings(targetMbText = now)
            }
        }
        val tiers = QualityTier.available(w, h, info.fps)
        buttons.forEachIndexed { i, b ->
            val t = tiers.getOrNull(i)
            b.visibility = if (t == null) View.GONE else View.VISIBLE
            if (t == null) return@forEachIndexed
            val mark = if (t == active) "✓ " else ""
            b.text = "$mark${t.name}\n${t.label(w, h, info.fps)} · ${tierMbText(mb(t))} MB"
            b.isEnabled = !state.isAnyJobRunning
            b.setOnClickListener {
                val text = tierMbText(mb(t))
                val f = t.effectiveFps(info.fps)
                chosenTier = t
                chosenTierMbText = text
                WorkspaceController.updateCompressSettings(
                    targetMbText = text,
                    auto = false,
                    maxSideText = t.longSide.toString(),
                    fpsText = if (f == Math.rint(f)) f.toInt().toString() else String.format(Locale.ROOT, "%.2f", f),
                )
            }
        }
    }


    /** Marker list, part count and the Split button (Video Boss on Mac's Split at markers). */
    private fun renderMarkers(state: WorkspaceUiState) {
        val v = state.activeVideo
        val parts = v?.takeIf { it.info != null }?.let { Markers.splitRanges(it.effectiveTrimRange, it.markers).size } ?: 0
        val markers = v?.markers.orEmpty()
        binding.markersText.text = if (markers.isEmpty()) {
            "Markers: none. Play or scrub to a cut point and tap Add marker, then Split saves one MP4 per part."
        } else {
            "Markers: " + markers.joinToString(", ") { formatTimeMs(it) } + " · $parts parts inside the trim"
        }
        binding.addMarkerButton.isEnabled = v?.info != null && !state.isAnyJobRunning
        binding.clearMarkersButton.isEnabled = markers.isNotEmpty() && !state.isAnyJobRunning
        binding.splitButton.isEnabled = parts >= 2 && !state.isAnyJobRunning
        binding.splitButton.text = if (parts >= 2) "Split into $parts" else getString(R.string.split_at_markers)
    }

}
