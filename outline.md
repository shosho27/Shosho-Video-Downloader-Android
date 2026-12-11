# Combined Android video app — implementation and handoff outline

Last updated: 2026-12-05 by Codex.

## 1. Purpose and current status

Combine three functions in the existing Shosho Video Downloader Android app:

1. Download a video from a supported public URL.
2. Visually trim a downloaded or local video using thumbnails and playback, then save a new clip.
3. Prepare videos for sharing with Claude or other apps: size-targeted MP4 compression or timestamped frame PDFs, including batches.

One installed app should handle the complete workflow. Users must also be able to open videos already on their phone without downloading anything.

**Current status:** the combined app is implemented and release-signed **0.2.3 (5)** is installed on Shane's Samsung phone. Shane has reviewed the initial interface; follow-up button alignment, custom naming and collapsible logs are implemented and installed for his confirmation. The detailed device matrix and remaining unchecked acceptance items still apply. Earlier source baselines and dated handoff records below are historical evidence; use the latest handoff for the next action.

### Status legend

- `[x]` means the specific item has been completed with evidence.
- `[ ]` means outstanding; it does not imply a failure.
- Code, build, device verification, and Shane's approval are separate states.
- Passing tests establishes that a result is ready for review. Do not call a visible feature finished until Shane has seen it live and confirmed it.

### Confirmed requirements and planning assumptions

- [x] Shane requested front and back trimming that saves a separate clip.
- [x] Shane required timeline thumbnails and playback to see what is being trimmed.
- [x] Shane requested one product covering downloader, trimmer, and Clip to Claude functions.
- [x] Shane requested this detailed outline and cross-agent handoff in this repository.
- [ ] Confirm the combined product's display name if it will change. Until then, retain Shosho Video Downloader and its existing assets.
- [ ] Confirm implementation scope and unresolved product choices in section 5 before treating this plan as a fully approved specification.

Working repository recommendation: extend this existing repository and Android application identity. No new repo or fork is needed for this approach. Do not create a successor app, rename the product, change its application ID, delete the old project, or archive either remote as an incidental part of implementation.

## 2. Verified starting point

These observations come from local source inspection, not fresh builds or device tests.

| Project | Inspected baseline | Relevant contents |
|---|---|---|
| `/Users/shaneshornock/Github/Shosho-Video-Downloader-Android` | `main`, `c4c1a09`; clean working tree before this document | Existing Android app, bundled downloader/runtime, save/share flow |
| `/Users/shaneshornock/Github/clip-to-claude` | `phase1-compression`, `db14dd4`; clean working tree at inspection | MP4 compression, frame PDFs, batches, pure Kotlin core and tests |

Recheck branches and working trees on resume. Do not assume Clip to Claude's default branch contains the inspected features.

### Downloader source map

- `app/build.gradle.kts`: application ID `com.shosho.videodownloader`, min SDK 26, target/compile SDK 35, version `0.1.0` / code 1; optional local release signing configuration.
- `app/src/main/java/com/shosho/videodownloader/MainActivity.kt`: URL sharing, paste, quality selection, download, cancellation, status/log display, last-download sharing, opening Downloads, downloader update action.
- `app/src/main/java/com/shosho/videodownloader/Engine.kt`: bundled Python/yt-dlp/QuickJS/FFmpeg setup, download execution, MP4 conversion, saving to Downloads.
- `app/src/main/java/com/shosho/videodownloader/SiteRules.kt`: supported URLs and quality selectors.
- `app/src/main/res/layout/activity_main.xml`: current single-screen View-based layout; contains a status label and log area, but no Copy log control or build-version binding.
- `app/src/main/AndroidManifest.xml`: currently accepts shared text URLs, not incoming video streams; includes a FileProvider.
- `README.md`: supported sites, installation, runtime details, known gaps, signing and distribution notes.

The downloader already uses a bundled FFmpeg executable with H.264/AAC re-encoding fallback. Its current conversion is not cancellable through the UI. Its save path deletes the temporary input after publication; Android 8–9's legacy save branch uses overwrite behavior. Do not reuse these details blindly for a non-destructive editor.

### Clip to Claude source map

Paths below are relative to `/Users/shaneshornock/Github/clip-to-claude`.

- `app/src/main/kotlin/dev/shosho/cliptoclaude/MainActivity.kt`: multi-video picker/share input, mode/settings UI, sequential batch execution, cancellation, saving, folder opening, sharing.
- `app/src/main/kotlin/dev/shosho/cliptoclaude/VideoCompressor.kt`: encoder selection and up to four bitrate-adjusted attempts to fit the requested size.
- `app/src/main/kotlin/dev/shosho/cliptoclaude/FrameExtractor.kt`: probing and frame extraction using FFmpegKit/FFprobeKit.
- `app/src/main/kotlin/dev/shosho/cliptoclaude/FfmpegProgress.kt`: progress integration for its existing engine.
- `core/src/main/kotlin/dev/shosho/cliptoclaude/core/`: `CompressSettings`, `AutoPlan`, `SamplingSettings`/`Preset`, `PackageBuilder`, `Jpeg`, and `PdfWriter`.
- `core/src/test/kotlin/dev/shosho/cliptoclaude/core/CoreTest.kt`: existing settings, compression planning, naming, PDF structure and splitting tests.
- `app/build.gradle.kts`: min SDK 29, version `0.1.0`, CI-derived version code, FFmpegKit community dependency and fixed debug signing setup.

Existing behavior to preserve unless explicitly changed:

- Small MP4: configurable maximum size, default 9.5 MB; automatic quality planning or manual resolution/frame-rate settings; optional audio.
- Auto mode favors reduced frame rate before reduced resolution, never upscales, and accounts for encoder quality.
- Frames PDF: configurable frame sampling, resolution and JPEG quality; timestamp caption per page; split outputs for page/size limits.
- Existing PDF limits: 100 pages and 28 MB per part; 5,000-frame run limit. Verify actual oversized-frame handling before promising a strict byte limit.
- Batch inputs processed sequentially; a failed video does not stop unrelated remaining items; cancellation stops further work.
- Original names retained with meaningful output tags, collision avoidance and separate run folders; output folder and share actions.

Default size settings are product presets, not guaranteed current limits for Claude, Google Drive or any other service. Label them as editable sizes; verify any external limit before making a compatibility claim.

## 3. Proposed user workflow

### Entry and navigation

Provide clear **Download** and **Open videos** entry actions. A downloaded result offers **Trim / prepare** and **Share**. Incoming URL shares enter Download; incoming video shares enter the video workspace. Accept both single and multiple video shares.

Keep existing downloading straightforward. Do not force users to visit compression/PDF settings to download a video or save a normal trimmed clip.

### Video workspace

For the selected video, show:

- Name, duration and useful source details.
- A large video preview with play/pause.
- A thumbnail strip spanning the source, with draggable start and end handles.
- A separate playhead for seeking/scrubbing inside the selected range.
- Readable start time, end time and selected duration; editable time values for precise adjustments.
- Output choices: **Save new clip**, **Compress MP4**, and **Frames PDF**.
- Progress, cancellation, readable session status/log and **Copy log**.
- Product version visible without opening settings or a separate file.

Changing a trim handle updates the displayed boundary frame and selection duration. Pressing Play starts within the selection and stops at its end. Pressing Play after reaching the end restarts from the selected start. Scrubbing moves the preview without exporting anything. Range handles cannot cross or create an invalid interval.

Thumbnail loading must be asynchronous and bounded in memory. Reuse cached frames within the current session, cancel obsolete requests when switching videos, and show useful loading/error states. A thumbnail represents a nearby decoded frame; the export must use the actual selected times, not a thumbnail index.

### Outputs

**Save new clip** exports the selected interval as a separate MP4, with audio retained by default when present. It must not impose the compression preset's size, resolution, frame-rate or mono-audio reductions. Exact trim times may require re-encoding; do not promise both arbitrary frame-accurate cuts and lossless stream copying.

**Compress MP4** applies the same selected interval plus the chosen file-size/quality/audio settings. Export directly from the source in one operation rather than making a trimmed intermediate and recompressing it.

**Frames PDF** samples the selected interval and writes timestamped frame pages, splitting into numbered parts when necessary. Proposed caption convention: timestamps refer to the original source timeline so a page can be traced back to the source.

After successful publication, show output names, size(s), destination, **Share**, **Open folder**, and a way to return to the source. Never report success for an unpublished cache file or a cancelled output.

### Batch behavior

Retain multi-video processing. Proposed model: one selected video at a time in the workspace, per-video trim ranges, shared output settings with explicit batch application, and a queue summary before processing. Untouched videos default to their full duration. Do not silently copy one video's trim interval onto differently sized videos.

Process one heavy export at a time. Show item progress and overall queue progress separately, preserve successful outputs if a later item fails/cancels, and list failures per source. Avoid nesting an uncontrolled batch inside another operation.

## 4. Non-negotiable implementation rules

- Original local or downloaded videos remain unchanged after edits, failure or cancellation.
- Every published output gets a fresh, collision-safe name/URI. Never use a source path as an export target.
- Cleanup removes only app-owned temporary files, never selected source files or previously published results.
- Never publish a partial MP4/PDF as a successful output. Clean up pending MediaStore rows and temporary exports after errors/cancellation.
- No broad storage permission is needed just to select videos; use Android picker/URI grants. Handle revoked and expired grants gracefully.
- Keep the existing downloader's application ID and release signing identity for in-place upgrades. A debug APK is not proof of upgrade compatibility with an installed release.
- Keep version/status/log/Copy log readable in every primary interface. Derive the displayed version from the running package/build.
- A user-triggered Cancel must stop the active export process/session as well as queued work, not merely change a label.
- Keep network operations and decoding/encoding off the UI thread. Release players, metadata readers and process resources.
- No automatic sharing, uploading or sending to Claude; sharing is an explicit user action through the Android share sheet.
- Do not claim the old products can be retired until feature parity has been demonstrated and Shane confirms it.

## 5. Decisions and technical gates

Resolve the technical gates through inspection and small prototypes. Ask Shane only for product choices that cannot be established from existing requirements; continue independent work where possible.

| Decision | Proposed direction | Required resolution |
|---|---|---|
| Repository and app identity | Extend downloader repo and existing package; retain name/assets initially | Record any requested rename separately; no new standalone app by default |
| Android minimum version | Preserve downloader's Android 8+ support if feasible | Clip to Claude requires Android 10+ today; audit imported APIs and storage paths, then adapt or explicitly agree on raising minimum SDK |
| FFmpeg integration | One processing engine; first evaluate downloader's bundled executable | Prove probing, progress, cancellation, compression, frame extraction and device compatibility before removing either integration |
| Player | Evaluate Media3 ExoPlayer for preview and clipped playback | Check current stable dependencies, min SDK support, URI handling and seek behavior before choosing versions |
| Thumbnail extraction | Background extraction with sampling/cache independent of the player | Prototype rotation handling, long videos and memory bounds; pick Android metadata APIs or shared FFmpeg after measurement |
| Ordinary trim quality | Precise MP4 export, preserve dimensions/orientation/audio where supported | Record encoder, quality, frame-rate and HDR/color behavior; expose format limitations instead of silently degrading |
| Batch trim UX | Per-video ranges; explicit shared settings | Confirm with Shane before finalizing the batch editor; existing Clip to Claude uses one start/end setting for the batch |
| PDF timestamps | Original source times | Confirm if Shane wants clip-relative timestamps instead |
| File naming/destination | Keep Downloads; collision-safe run folders and readable operation tags | Retain a recognizable C2C tag for preparation outputs initially; record final naming and folder convention |
| Background behavior | Robust lifecycle-owned jobs; evaluate foreground service for long user-started work | Document notification/foreground-service requirements for the targeted Android versions; do not assume Activity threads survive navigation |
| Distribution/licensing | Preserve existing distribution until reviewed | Downloader README describes GPL components/public source; importing a differently licensed FFmpegKit build needs a license/notice/source audit. Do not change repository visibility automatically |

Do not bundle both FFmpeg engines as the final design merely to avoid integration work. A temporary comparison spike is acceptable; document and remove redundant runtime artifacts once the chosen path passes the gate.

## 6. Proposed internal structure

Use the existing View-based Android app unless there is a concrete reason to migrate. A full UI framework rewrite is not required for these features.

- **Download feature:** retain site rules, downloader update verification, quality selection and source download behavior.
- **Media input/repository:** owns picker/share URIs, metadata, optional cache copies and published output records.
- **Editor:** owns source metadata, trim range and preview/thumbnail state; UI never constructs FFmpeg commands directly.
- **Processing adapter:** one execution interface for probe, precise trim, compression and frame extraction, with progress, bounded logs and targeted cancellation.
- **Preparation core:** port pure Kotlin settings, quality planning, naming and PDF packaging with their meaningful existing tests. A local `:core` module is reasonable; no separate shared repository is required for a single combined app.
- **Job coordinator:** serial queue, operation IDs, lifecycle/background handling, per-item results, cancellation and publication/cleanup boundaries.
- **Output store:** MediaStore/legacy storage handling, unique names, atomic publication and shareable URIs.
- **Diagnostics:** version, current operation/settings summary, progress and useful error messages; copyable session log without credentials or sensitive URL query values.

Suggested data contracts, to refine before code: `VideoSource`, `VideoInfo`, `TrimRange(startMs, endMs)`, `ExportRequest`, `OperationProgress`, and `ExportResult`. Define one time unit at boundaries and convert explicitly for FFmpeg/PDF commands. Trim end is exclusive; PDF frame enumeration must not accidentally include a frame beyond the selected interval.

## 7. Checkpoint plan

### Checkpoint 0 — baseline, scope and recovery

- [x] Read applicable AGENTS instructions and recheck both source trees, branches and changes. (`Shosho-Video-Downloader-Android` `main` `7dead9e`, `clip-to-claude` `phase1-compression` `db14dd4`; no `AGENTS.md` files found in workspace or parent paths.)
- [x] Record exact source commit IDs and runtime/dependency versions; preserve unrelated changes.
- [ ] Run `havetool` searches for existing video/trim helpers and inspect likely script folders as directed by global instructions. (`havetool` not installed on shell PATH; limitation recorded.)
- [ ] Add a start note through `worklog`, prefixed `Codex:` or the actual agent name. (`worklog` not installed on shell PATH; limitation recorded.)
- [x] Build the existing downloader; record the command/toolchain and any baseline failures. (`JAVA_HOME=/opt/homebrew/opt/openjdk@17 ANDROID_HOME=/Users/shaneshornock/Library/Android/sdk ./gradlew assembleDebug --no-daemon` succeeded cleanly.)
- [x] Run Clip to Claude's core tests and build on its inspected branch before porting. (`./gradlew :core:test assembleDebug --no-daemon` on `phase1-compression` `db14dd4` passed cleanly.)
- [x] Identify a connected test device and installed package/version/signing state without uninstalling anything. (Connected USB device `R3GL70E0HYK` — Samsung `SM_S948U`, Android 17 / API 37, `arm64-v8a`; `com.shosho.videodownloader` installed at `0.1.0` / versionCode `1`, non-debuggable release signature `[396111be]`; `signing.properties` / `keystore/` absent from workspace.)
- [ ] Resolve scope/name and any required product decisions; retain existing identity/assets unless changed explicitly. (Retained existing app identity, application ID `com.shosho.videodownloader`, display name `Video Downloader`, and assets; open product confirmations listed in handoff.)
- [x] Create an implementation branch and record its name; no destructive changes to either source project. (Branch `feat/combined-video-editor` created from `main` `7dead9e`.)

**Exit evidence:** reproducible baseline results, source hashes, known existing failures and agreed scope. Documentation creation alone does not pass this checkpoint.

### Checkpoint 1 — engine and compatibility proof

- [x] Inventory bundled FFmpeg capabilities, ABI support and Android compatibility; verify actual probe availability. (Bundled `libffmpeg.so` + `libffmpeg.zip.so` verified on `SM_S948U` Android 17: FFmpeg 7.0.1 `arm64-v8a` GPL-3.0 with `libx264`, `libx265`, `aac`, `mjpeg`, `scale`, `fps`, `pad`, `-progress pipe:1`, and `ffmpeg -i` probe fallback; zero-copy `MediaMetadataRetriever` + `MediaExtractor` used as primary URI probe.)
- [x] Prototype reading a picker URI, using an app-owned cache copy only where required. (Implemented in `FfmpegProcessor.copyUriToWorkFile` for FFmpeg exports while preview/thumbnails/probing read `content://` URIs directly.)
- [x] Produce a precise short MP4 trim, a target-size compressed MP4 and sampled frames with the proposed common engine. (Verified on `SM_S948U`: 6.0s 720p test video -> exact 2.50s trim with `-progress pipe:1`, 284 KB compressed MP4, and 3 sampled JPEG frames.)
- [x] Prove cancellation reaches the active subprocess/session and leaves no published partial file. (Verified SIGTERM termination of active FFmpeg encode on `SM_S948U` with immediate exit code 255; `CancellationHandle` + `OutputStore` pending-row / `.part` cleanup implemented.)
- [x] Prove machine-readable progress, readable errors and queue-safe operation ownership. (`FfmpegProgressParser` unit-tested; `-progress pipe:1` verified on device; `WorkspaceController` uses monotonic `activeOpId` guards.)
- [x] Audit Android 8–9 versus Android 10+ storage/API requirements from the source app. (Retained `minSdk = 26`; `OutputStore` splits API 29+ MediaStore `IS_PENDING` vs API 26–28 atomic `.part` + collision-safe `nextAvailableFile`; verified via `:app:lintDebug` with 0 errors.)
- [x] Record selected engine/player/thumbnail approaches and dependency versions, with license notices and source obligations. (Unified FFmpeg 7.0.1 GPL-3.0 from ytdlnis; Media3 ExoPlayer `1.5.1` Apache-2.0; `MediaMetadataRetriever` bounded `LruCache` thumbnail strip; no FFmpegKit bundled.)

**Exit evidence:** a documented engine decision backed by representative device exports. If minimum SDK, signing or dependency compatibility remains unresolved, do not start a large UI integration that assumes it away.

### Checkpoint 2 — shared input, state, output safety and diagnostics

- [x] Add local single/multiple video picking and incoming video shares while preserving text URL shares. (Code complete in `AndroidManifest.xml` & `MainActivity.kt`.)
- [x] Introduce source/trim/export models and lifecycle-owned operation state. (Code complete in `:core` & `WorkspaceController.kt`.)
- [x] Implement collision-safe output publication, source protection and cleanup. (Code complete in `OutputStore.kt` & unit-tested.)
- [x] Add visible running version and Copy log to main/editor interfaces. (Installed 0.2.3; shared collapsible session log on both tabs, closed by default, Copy log remains visible.)
- [x] Preserve URL paste, quality/custom filename options, Update Downloader, status and Downloads access. (Code complete; MKV→MP4 conversion now cancellable too.)
- [x] Display useful errors for unreadable, unsupported, missing or revoked inputs. (Code complete in `FfmpegProcessor.kt` & `WorkspaceController.kt`.)

**Exit evidence:** downloaded and local videos enter one workspace; duplicate names cannot overwrite originals; diagnostics can be copied from the installed build. (Code/build/unit-test complete; installed; full device verification remains outstanding.)

### Checkpoint 3 — visual trimmer and new-clip export

- [x] Add player preview, play/pause, playhead/scrubbing and selected-range playback. (Code complete via Media3 ExoPlayer `1.5.1`.)
- [x] Generate thumbnail strip asynchronously with bounded memory, loading state and caching. (Code complete in `ThumbnailStripLoader.kt`.)
- [x] Implement draggable start/end handles, immediate boundary preview and readable exact timing. (Code complete in `TrimTimelineView.kt` & `MainActivity.kt`.)
- [x] Add precise time entry with validation and consistent selection state. (Code complete with tap-to-edit dialog & ±0.1s/±1s nudges.)
- [x] Preserve trim state on rotation and switching between videos; define behavior when the app process is killed. (Code complete in Application-scoped `WorkspaceController`.)
- [x] Implement Save new clip with progress/cancel and a fresh output name. (Code complete in `FfmpegProcessor.exportTrimmedClip` & `PackageBuilder.trimmedFileName`.)
- [ ] Verify exported start/end against preview, audio sync, orientation and source preservation. (Pending live installed-app verification on device.)
- [x] Leave the installed app open with a representative source and thumbnails for Shane to inspect. (Signed upgrade installed; Shane reviewed the interface and supplied a screenshot and refinement requests. Export accuracy checks remain separate.)
- [x] Record Shane's feedback/approval separately from internal checks. (Initial interface feedback: "This is really good"; subsequent button/naming/log requests recorded in latest handoff. Final acceptance remains open.)

**Exit evidence:** Shane can visually choose a range, preview it, save it as a distinct playable clip and locate/share it. Do not label approved until Shane confirms.

### Checkpoint 4 — compression integration

- [x] Port settings validation and `AutoPlan` with existing relevant tests. (Ported to `:core` and passing.)
- [x] Port size-targeted encoding/retry selection to the common processing adapter. (Implemented in `FfmpegProcessor.compressMp4` with 4 bitrate-adjusted attempts on bundled `libx264`.)
- [x] Expose editable size, automatic/manual quality settings and optional audio. (Implemented in `activity_main.xml` & `MainActivity.kt`.)
- [x] Apply the editor selection directly to compression without an extra lossy intermediate. (Direct `-ss`/`-t` single encode from source.)
- [x] Verify final byte size before publication; report inability to meet the target clearly. (Enforced in `FfmpegProcessor.compressMp4`.)
- [x] Keep ordinary Save new clip settings independent from compression presets. (Separate `exportTrimmedClip` CRF 18 path.)
- [ ] Show actual result size/settings and test sharing the final MP4. (UI implemented; live device verification pending full device checks.)
- [ ] Show a representative result to Shane and record his response.

**Exit evidence:** compressed output stays within the configured budget or fails explicitly, and existing quality planning behavior remains accounted for.

### Checkpoint 5 — frame PDF integration

- [x] Port sampling presets, JPEG handling, PDF writer and package splitting with their tests. (Ported to `:core` and passing.)
- [x] Extract only the selected interval; implement the recorded timestamp convention. (Implemented with `startOffsetSec = trimRange.startSec` for original source timeline timestamps and exclusive end-frame capping.)
- [x] Preserve configurable sampling rate, longest side, JPEG quality and frame-count validation. (Implemented in UI + `SamplingSettings`.)
- [x] Validate each part's byte/page limits before publication; handle a single oversized frame explicitly. (Enforced via `strictByteLimit = true` and `PdfLimitExceededException`, unit-tested.)
- [x] Use readable names and part numbering with no source/output collisions. (Implemented via `PackageBuilder` + `OutputStore`.)
- [ ] Verify PDF pages visually, timestamp ordering, rotation and final-frame boundary behavior. (Unit-tested; live device visual verification pending full device checks.)
- [ ] Share one PDF and a multi-part result through Android's share sheet. (Implemented; live device verification pending full device checks.)
- [ ] Show a representative PDF result to Shane and record his response.

**Exit evidence:** selected content produces readable timestamped PDFs with validated limits and correct splitting.

### Checkpoint 6 — batch processing and lifecycle robustness

- [x] Integrate multi-source queue with per-video ranges and explicit settings application. (Implemented in `WorkspaceController` & `MainActivity`.)
- [x] Keep UI responsive during thumbnail loading, playback and export. (Dedicated background executors for probing, thumbnails, and serial exports.)
- [x] Show current item/overall progress, output list and individual failures. (Implemented in UI & `WorkspaceController`.)
- [ ] Test cancellation during trim, compression retries, frame extraction and PDF packaging; stop queued work. (Implemented + FFmpeg SIGTERM verified on device; full UI cancellation matrix pending full device checks.)
- [ ] Verify screen rotation, app switching, screen lock and returning from share/file pickers. (Lifecycle architecture + `ExportForegroundService` implemented; live device verification pending full device checks.)
- [x] Implement the agreed foreground/background behavior with required notifications if applicable. (`ExportForegroundService` with `dataSync` type, progress notification, Cancel action, and safe fallback.)
- [x] Retain successful earlier outputs after later failure/cancellation; no stale callbacks update a new job. (Implemented in `WorkspaceController` with per-item try/catch and `activeOpId` guards.)
- [x] Bound temporary disk use and cleanup; handle storage exhaustion with a useful error. (Per-item temp dirs deleted in `finally`, `StatFs` free-space guard in `FfmpegProcessor`.)

**Exit evidence:** one bad/cancelled item cannot corrupt originals, successful outputs, queue state or the next operation.

### Checkpoint 7 — regression, distribution and Shane's final review

- [x] Run meaningful core tests and Android build/lint checks appropriate to the final changes; record exact commands/results. (36 core tests previously passed; app suite now 5 tests including custom-name regression; signed release build/lint pass, 0 errors / 80 warnings.)
- [ ] Smoke-test all six existing downloader sites with available public samples; record any externally blocked cases without marking them passed.
- [ ] Verify updater, cancellation, naming, Downloads and sharing still behave correctly.
- [ ] Complete the device matrix in section 8; document unsupported formats and untested devices.
- [x] Increment version name/code and verify the UI reports the installed build's actual version. (0.2.3 / 5, observed in phone UI.)
- [x] Verify release signing/in-place upgrade with existing downloader installation; preserve installed data. (Original key recovered from Drive; certificate matched, adb install -r succeeded without uninstall.)
- [ ] Check required license notices, bundled source references and dependency documentation.
- [x] Update README with combined workflow, real limitations, build/install steps and evidence-based status. (0.2.3 workflows and remaining review requirements documented.)
- [x] Produce an appropriately signed installable APK; record its location and build commit. (`app/build/outputs/apk/release/app-release.apk`; see current attributed interface/naming/log commit.)
- [ ] Install/open the intended build and leave representative results available for Shane.
- [ ] Record Shane's final acceptance; unresolved feedback remains open.
- [ ] Stage only intended source/docs; exclude signing secrets, generated APKs/builds and unrelated files.
- [ ] Commit completed milestones with `Agent: <name>` in the commit message body.
- [ ] Push the working branch/end-of-session changes to the existing remote and verify branch parity. Do not claim an off-machine copy is current until verified.
- [ ] Add the closing attributed worklog note and update the handoff record.

**Exit evidence:** reproducible build and real-device results, Shane's confirmation, clear limitations, and verified remote parity. Keep Clip to Claude's original repo intact pending any separate retirement decision.

## 8. Acceptance and device test matrix

Use small controlled media fixtures for cut timing and representative real videos for usability. Add tests for contracts and failure boundaries, not tests that merely repeat implementation code.

| Scenario | Expected result | Status/evidence |
|---|---|---|
| Open local MP4 | Metadata, thumbnails and playable preview appear | Not run |
| Download then trim | Saved download opens directly in workspace | Not run |
| Incoming URL vs video shares | Routed to correct workflow; multi-video input retained | Not run |
| Trim front/back | Preview and exported interval agree within documented frame/seek tolerance | Not run |
| Scrub/drag handles | Correct boundary preview, valid range, no UI freeze | Not run |
| Selection playback | Starts in range, stops at end, replay starts at selection start | Not run |
| Duplicate names/repeated save | Separate outputs; original bytes unchanged | Not run |
| Portrait/landscape/rotation metadata | Thumbnails, preview, MP4 and PDF have consistent orientation | Not run |
| Silent/audio/VFR video | Valid output; audio sync where applicable; useful unsupported-format errors | Not run |
| HEVC/HDR/other containers | Verified behavior or explicit limitation; no silent color/rotation corruption | Not run |
| Very short/long/large video | Valid timing, bounded memory and temporary storage; clear resource errors | Not run |
| Compression budgets | Actual bytes under requested target or explicit failure; short/long clips covered | Not run |
| PDF split and dense sampling | Page/byte limits, frame cap and timestamps verified | Not run |
| Batch mixed success/failure | Remaining items continue; results traceable to each source | Not run |
| Cancel every processing stage | Active work stops; no partial publication; earlier successes retained | Not run |
| URI revoked/file missing/low storage | Useful error, recoverable UI, no source deletion | Not run |
| Rotation/background/lock | State retained and behavior matches documented job policy | Not run |
| Android 8–9 if retained | Picker/save/share works with legacy storage rules | Not run |
| Android 10+ and current phone | MediaStore publication, picker grants, sharing and runtime compatibility verified | Not run |
| Install update over downloader | Correct signature/version, existing app identity and files preserved | Not run |
| Version/log accessibility | Running version visible, log readable, Copy log works at normal size/font scaling | Not run |

For every executed row, record device/Android version, installed app version, input characteristics, expected/actual result and evidence location. A source README's historical success claim does not count as a new regression test.

## 9. Handoff protocol for every agent

1. Read this file and applicable AGENTS instructions before editing. Inspect `git status`, current branch and recent commits in both repos.
2. Read the latest handoff record below. Reuse verified work; do not restart completed checkpoints or overwrite another agent's changes.
3. Resolve outstanding decisions from evidence/session instructions. If a product answer is required, ask it specifically while continuing independent work.
4. Work on the next unmet checkpoint. Update checkboxes only when the stated evidence exists, and distinguish implementation, verification and Shane's approval.
5. At each meaningful checkpoint, record what changed, the exact build/test evidence, known failures and next step. Keep a live visible result available for Shane.
6. Before ending a substantive session, review/stage intended files, create attributed commits, push and verify local/remote parity. If blocked, retain local work and state precisely which copy is current.
7. Add start/end notes using `worklog note "<Agent>: ..."`. Do not rewrite historical notes or invent prior attribution.

### Handoff record — 2026-12-05 / Codex

- **Session scope:** planning and source inspection only; created this outline at Shane's request.
- **Verified:** downloader source architecture and existing save/share/runtime flow; Clip to Claude features on `phase1-compression`; source baselines listed in section 2.
- **Changed:** `outline.md`; no app source or runtime behavior changed in this planning session.
- **Implementation progress:** checkpoints 0–7 remain open. Source inspection does not establish build/device readiness.
- **Open decisions:** section 5; especially engine consolidation, Android minimum version, batch UX and exact export quality behavior.
- **Next action:** begin checkpoint 0 if Shane authorizes implementation; establish reproducible builds and device baseline before porting.
- **Environment limitations:** `worklog` and `havetool` were not found on the shell PATH in this session. A targeted filename search did not locate them; tool-catalog coverage has not been established. Restore/find the commands before marking those checks complete.
- **Builds/tests/device checks:** none run during outline creation; documentation-only change.
- **Shane review:** outline delivered for review; no combined-app approval or live feature confirmation recorded.
- **Git handoff:** see the planning commit that adds this file; verify current branch status and remote parity when resuming rather than relying on a stale status line here.

### Handoff record — 2026-12-05 / Antigravity

```text
Date / agent: 2026-12-05 / Antigravity
Branch and starting commit: feat/combined-video-editor (branched from main @ 7dead9e; clip-to-claude inspected @ phase1-compression db14dd4)
Scope and checkpoint: Completed Checkpoint 0 baseline builds, Checkpoint 1 on-device FFmpeg 7.0.1 engine proof, and code/unit-test/lint implementation across Checkpoints 2–6 (shared workspace, visual thumbnail trimmer, Media3 ExoPlayer selected-range playback, Save new clip, Compress MP4, Frames PDF, multi-video batch queue, foreground service, and copyable diagnostics).
Files/features changed:
  - settings.gradle.kts, build.gradle.kts, app/build.gradle.kts (added :core module, Media3 ExoPlayer 1.5.1, ViewModel/Coroutines, versionCode 2 / versionName 0.2.0, kept minSdk 26 & applicationId com.shosho.videodownloader)
  - core/ (VideoModels.kt, CompressSettings.kt, AutoPlan.kt, Preset.kt, Jpeg.kt, PdfWriter.kt, PackageBuilder.kt, FfmpegProgressParser.kt, CoreTest.kt)
  - app/src/main/java/com/shosho/videodownloader/: OutputStore.kt, FfmpegProcessor.kt, Engine.kt (cancellable download + MKV->MP4), ThumbnailStripLoader.kt, TrimTimelineView.kt, ExportForegroundService.kt, WorkspaceController.kt, MainActivity.kt
  - app/src/main/AndroidManifest.xml, res/layout/activity_main.xml, res/values/{colors,strings,themes}.xml
  - app/src/test/java/com/shosho/videodownloader/SiteRulesAndStoreTest.kt
  - README.md, outline.md
Build/test commands and results:
  - Baseline downloader: JAVA_HOME=/opt/homebrew/opt/openjdk@17 ANDROID_HOME=/Users/shaneshornock/Library/Android/sdk ./gradlew assembleDebug --no-daemon -> PASS
  - Baseline clip-to-claude: ./gradlew :core:test assembleDebug --no-daemon -> PASS
  - Combined app: JAVA_HOME=/opt/homebrew/opt/openjdk@17 ANDROID_HOME=/Users/shaneshornock/Library/Android/sdk ./gradlew :core:test :app:testDebugUnitTest :app:lintDebug assembleDebug --no-daemon -> PASS (CoreTest: 33/33 passed, SiteRulesAndStoreTest: 4/4 passed, lintDebug: 0 errors, APK: app/build/outputs/apk/debug/app-debug.apk, 61 MB)
  - On-device bundled FFmpeg 7.0.1 proof on SM_S948U (Android 17 / API 37): verified libx264/aac/mjpeg/scale/fps/pad, exact 2.50s trim with -progress pipe:1, 284 KB compressed MP4, 3 sampled JPEGs, ffmpeg -i probe, and immediate SIGTERM cancellation (exit 255).
Device / Android / installed version: Connected USB device R3GL70E0HYK (Samsung SM_S948U, Android 17 / API 37, arm64-v8a). Existing com.shosho.videodownloader 0.1.0 (versionCode 1) is release-signed (signature [396111be]) and was intentionally left untouched. Local Android emulator binary is not installed.
Visible result left for Shane: Not yet installed on phone because signing.properties + keystore/release.keystore are absent from the workspace and debug signing cannot upgrade over the installed release build without uninstalling it.
Shane feedback or approval: Pending live installation and Shane's visual review/confirmation.
Open issues and decisions:
  1. Release signing: place signing.properties + keystore/release.keystore to build/install an in-place release upgrade on SM_S948U, or confirm whether a debug install (replacing existing app) or installing the emulator binary is preferred for testing.
  2. Product confirmations from Section 5: app display name (retained "Video Downloader"), per-video trim ranges in batch mode (implemented), and original source-timeline timestamps in Frame PDFs (implemented).
Next exact action: Once signing/install approach is confirmed, install v0.2.0 (2) on SM_S948U, execute the Section 8 live device matrix (download -> trim -> Save clip -> Compress MP4 -> Frames PDF -> batch -> cancel -> rotation -> share), and leave live results open for Shane's review.
Commit(s), push result and parity evidence: Recorded in git log on feat/combined-video-editor.
Worklog start/end recorded or specific blocker: worklog and havetool were not found on shell PATH; recorded as environment limitation.
```

### Handoff record — 2026-12-05 / Codex review fixes

```text
Date / agent: 2026-12-05 / Codex
Branch and starting commit: feat/combined-video-editor @ 8b49ef6
Scope and checkpoint: Addressed the four review findings; no claim of final live-device acceptance.
Files/features changed:
  - MainActivity: consume initial share intent only on fresh Activity creation; onNewIntent still handles new shares. Rotation preserves the application-scoped queue, trim ranges and published results. Process-death workspace persistence remains out of scope.
  - PackageBuilder/PdfWriter/WorkspaceController: cancellation checks during metadata scanning, part creation and streamed JPEG/PDF writes; track current part before writing so cancellation removes both completed temporary parts and the current partial part.
  - CompressSettings/WorkspaceController/FfmpegProcessor: clamp requested FPS to known source metadata and enforce decoder source_fps ceiling in FFmpeg, with requested-cap fallback when decoder rate is unknown; output naming uses the resolved metadata-based rate.
  - ExportForegroundService: Android 15+ onTimeout cancels work and immediately stops the service; cleanup uses stopService instead of starting a service just to stop it. Cancelled jobs stop reporting progress notifications.
  - app version 0.2.1 / versionCode 3; README and this handoff updated.
Build/test commands and results:
  - JAVA_HOME=/opt/homebrew/opt/openjdk@17/libexec/openjdk.jdk/Contents/Home ANDROID_HOME=/Users/shaneshornock/Library/Android/sdk ./gradlew :core:test :app:testDebugUnitTest :app:lintDebug :app:assembleDebug :app:assembleRelease --offline -> PASS
  - 36 core + 4 app unit tests passed; 3 added regressions cover FPS resolution, cancellation during an active PDF frame write (including completed/current part cleanup), and cancellation before packaging starts.
  - lintDebug: 0 errors, 80 warnings (same count as reviewed baseline).
  - Local FFmpeg synthetic 15 FPS source with requested 30 FPS cap -> 15 output frames / 15 FPS; validates the actual filter expression, not only settings logic. Local FFmpeg is not the bundled Android build.
Device / installed app: Connected Samsung SM_S948U; installed signer SHA-256 differs from new debug APK. No install/uninstall or device settings changes performed.
Visible artifact: app/build/outputs/apk/debug/app-debug.apk (0.2.1 / 3). app/build/outputs/apk/release/app-release-unsigned.apk is unsigned because local release signing configuration is absent.
Shane feedback or approval: Pending live phone review. Builds and tests are internal verification only.
Open issue: signing.properties is absent; debug APK cannot update installed release-signed app in place. Restore the original signing configuration/key to make an upgrade build; do not uninstall the current app as a workaround without Shane's instruction.
Next exact action: Build/sign an in-place upgrade when original signing assets are available; verify shared video -> trim -> rotate retains selection/results, cancel during PDF packaging, and shortened Android service timeout behavior; leave live result for Shane.
Commit(s), push result and parity evidence: See attributed review-fix commit in git log; verify local/remote branch parity on resume.
Worklog start/end: command not found on PATH; attempts failed, no diary entry recorded.
```

### Handoff record — 2026-12-05 / Codex signing recovery and installation

- Found the original signing backup in the private Google Drive folder: https://drive.google.com/drive/folders/1HcCli38LBHkjIFMta3nv_fDRzSXSHRQA (Shosho Video Downloader (Android)).
- Restored `signing.properties` and `keystore/release.keystore` locally with owner-only file permissions; confirmed both remain Git-ignored. Do not commit them or copy their secret contents into logs/docs.
- Signed release build passed with `:app:assembleRelease --offline`; verified certificate SHA-256 exactly matches the installed release certificate.
- `adb install -r app/build/outputs/apk/release/app-release.apk` succeeded on Samsung SM_S948U, preserving the application identity without uninstalling it.
- Opened MainActivity and verified installed versionName `0.2.1`, versionCode `3`; UI exposes `v0.2.1 (3)` and `Copy log`. Left the app open for Shane.
- Signing/installation blocker in earlier entries is resolved. The full functional device test matrix and Shane's acceptance remain pending; installation alone does not establish all feature correctness.
- Next action: Shane's visual review, then the outstanding rotation/share, export/cancel, FPS and service-timeout device checks listed above.

### Handoff record — 2026-12-05 / Codex interface, naming and log refinements

- User requests: symmetrical rectangular buttons; custom download name must replace the original name/ID; align Trim / Compress with Share and Folder; twirl-down session logs on both Download and Trim & Prepare; update all documentation and push.
- Implemented: 8dp button corners; fixed 48dp/56dp row heights; equal tab/output/action-row weights; disabled horizontal baseline alignment; deliberate line breaks and bounded text auto-sizing; matching playback controls; duration moved beneath equal Start/End controls. Download-result action renamed Trim / Compress.
- Implemented: `Engine.downloadOutputTemplate` excludes all original title/ID fields when a custom name is supplied, accepts an optional video extension, escapes literal percent signs and sanitizes invalid filename characters. Default naming and collision safety remain intact. App unit regression covers custom names, extensions, decimal names, percent signs, unsafe paths and blank fallback.
- Implemented: shared Session log toggle on both tabs, default collapsed; arrow and accessibility label change with state; Copy log always visible; expanded state lives in WorkspaceController so rotation/tab switches retain it.
- Installed signed 0.2.3 / versionCode 5 in place on Samsung SM_S948U. Running UI version observed; representative workspace/thumbnail/control layout visually inspected. Earlier 0.2.2 was an intermediate installed preview, superseded by 0.2.3.
- Validation: `:app:testDebugUnitTest` PASS (5 app tests); existing 36 core tests passed in preceding review-fix session and core logic did not change here. `:app:assembleRelease :app:lintDebug --offline` PASS; lint 0 errors / 80 warnings. `git diff --check` PASS.
- Visual evidence: `/private/tmp/shosho-023-download.png` captured installed workspace 0.2.3 with rectangular aligned controls and readable Reset; earlier 0.2.2 screenshots are intermediate and should not be used as final evidence.
- Shane is actively testing on the phone. Avoid fighting his navigation while doing UI automation. Final confirmation of button appearance and log expand/collapse remains his review; do not mark the full acceptance matrix complete.
- README and current checkpoint status updated; historical handoff entries preserved. Signing assets remain local/Git-ignored; no secrets or APKs should be staged.
- Next action: collect Shane's visual feedback, verify twirl-down interactions on both pages and the remaining functional device matrix when the phone is available. Do not reinstall again merely for unrelated documentation changes.
- Commit/push: current attributed interface/naming/log commit on feat/combined-video-editor; check local/remote parity on resume.
- Worklog: command unavailable on PATH; start attempt failed, no diary entry recorded.

### Handoff record — 2026-12-11 / Claude Code (Opus 5.5): Transcript and app self-update

```text
Date / agent: 2026-12-11 / Claude Code (Opus 5.5)
Branch and starting commit: feat/transcript-self-update, branched from feat/combined-video-editor @ 95b0a0e, in a separate worktree
  (../Shosho-Video-Downloader-Android-transcript). The main checkout's uncommitted work (10 modified files, SaveClipWorkflow.kt and its test,
  version 0.2.4/6) was left untouched at Shane's direction; it is NOT in this branch.
Scope and checkpoint: Shane-requested additions outside checkpoints 0-7: (1) Transcript feature folding in the YouScribe app's function,
  (2) whole-app self-update from GitHub releases.
Files/features changed:
  - core/Captions.kt (+CaptionsTest): VTT/SRT parsing, YouTube rolling auto-caption dedupe, subtitle file choice, plain/timestamped formatting.
  - app/TranscriptEngine.kt (+TranscriptEngineTest): YouTube direct player request (ported from YouScribe) with yt-dlp fallback; JSON3 parsing.
  - Engine.fetchSubtitles: yt-dlp --skip-download --write-subs --write-auto-subs. YouTube is asked for exact codes only
    (en,en-orig,en-US,en-GB): "en.*" also matches machine-translated tracks and YouTube answers HTTP 429 (seen on device).
  - app/AppUpdater.kt: candidate releases must carry version.json; compares versionCode, not tags (tag v0.3.0 holds versionCode 1).
    Quiet check at launch and whenever Update Downloader runs; Update app button downloads, verifies SHA-256, opens the installer via
    the existing FileProvider (new cache-path updates/), requesting REQUEST_INSTALL_PACKAGES permission when needed.
  - WorkspaceController/MainActivity/activity_main.xml/strings: Transcript section on the Download tab, Update app header button,
    Cancel also stops a transcript run. release.sh publishes a signed release with version.json. Version 0.4.0 / versionCode 8.
Build/test commands and results:
  - ./gradlew test assembleRelease (Android Studio JBR 21, ANDROID_HOME=/opt/homebrew/share/android-commandlinetools) -> PASS.
    core 36 + 6 Captions tests; app 5 + 2 TranscriptEngine tests; signed with the release key (cert SHA-256 b0cc73fc...78c9).
Device / Android / installed version: Samsung SM_S948U. Installed a 0.3.9 / versionCode 7 test build over 0.2.4 (data kept), then
  published v0.4.0 (8) to exercise the updater.
  - Verified in the installed app: YouTube transcript via direct path (TED talk, 12,360 chars, punctuated); yt-dlp fallback path forced with an
    attribution_link URL ("Me at the zoo", via yt-dlp, ~3 s); Timestamps toggles formatting without refetch; Copy transcript placed above text.
  - Verified updater: launch check found v0.4.0 and ignored older tag-mislabeled releases; download + checksum OK (~4 s for 61 MB);
    Android's Install unknown apps screen opened. Final install depends on Shane's taps.
  - Not yet verified: TikTok / Instagram / X / Facebook / LinkedIn transcripts in-app (need real public links).
Visible result left for Shane: app open on the phone mid-update; GitHub release v0.4.0.
Open issues and decisions: merging this branch with the main checkout's uncommitted 0.2.4 work; both touch app/build.gradle.kts,
  MainActivity, WorkspaceController, activity_main.xml and strings.xml, so expect conflicts. Keep versionCode >= 9 for the next release.
Next exact action: test non-YouTube transcripts with links from Shane; after the 0.2.4 work is committed, merge it with this branch and release.
Commit(s), push result and parity evidence: pushed feat/transcript-self-update to origin; release v0.4.0 targets 72c465a.
Worklog start/end recorded or specific blocker: worklog not found on PATH; no entry recorded.
```

### Template for the next session entry

```text
Date / agent:
Branch and starting commit:
Scope and checkpoint:
Files/features changed:
Build/test commands and results:
Device / Android / installed version:
Visible result left for Shane:
Shane feedback or approval:
Open issues and decisions:
Next exact action:
Commit(s), push result and parity evidence:
Worklog start/end recorded or specific blocker:
```

## 10. Out of scope unless separately requested

- Desktop/iOS editions, a new app/repo, rebranding or replacement logos/icons.
- Multi-track editing, transitions, captions, music mixing or a general-purpose editing suite.
- Claude/API integration, automatic uploads, account sign-in or downloader cookies support.
- On-device transcription/Whisper, which is a Clip to Claude roadmap item rather than an existing implemented feature.
- Deleting/archiving old repositories, changing remote visibility or silently migrating another installed app's data.

Keep scope centered on a dependable single Android workflow: **download or open → visually trim and preview → save a clip, compress, or create frame PDFs → explicitly share**.
