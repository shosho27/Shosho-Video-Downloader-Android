# Combined Android video app — implementation and handoff outline

Last updated: 2026-12-05 by Codex.

## 1. Purpose and current status

Combine three functions in the existing Shosho Video Downloader Android app:

1. Download a video from a supported public URL.
2. Visually trim a downloaded or local video using thumbnails and playback, then save a new clip.
3. Prepare videos for sharing with Claude or other apps: size-targeted MP4 compression or timestamped frame PDFs, including batches.

One installed app should handle the complete workflow. Users must also be able to open videos already on their phone without downloading anything.

**This file is a plan, not an implementation report.** No combined interface, thumbnail trimmer, or imported Clip to Claude feature has been implemented as part of writing it. Earlier time estimates were informal; re-estimate after the engine and device checkpoints below.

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

- [ ] Read applicable AGENTS instructions and recheck both source trees, branches and changes.
- [ ] Record exact source commit IDs and runtime/dependency versions; preserve unrelated changes.
- [ ] Run `havetool` searches for existing video/trim helpers and inspect likely script folders as directed by global instructions. If unavailable, record that limitation rather than claiming the catalog is clear.
- [ ] Add a start note through `worklog`, prefixed `Codex:` or the actual agent name.
- [ ] Build the existing downloader; record the command/toolchain and any baseline failures.
- [ ] Run Clip to Claude's core tests and build on its inspected branch before porting.
- [ ] Identify a connected test device and installed package/version/signing state without uninstalling anything.
- [ ] Resolve scope/name and any required product decisions; retain existing identity/assets unless changed explicitly.
- [ ] Create an implementation branch and record its name; no destructive changes to either source project.

**Exit evidence:** reproducible baseline results, source hashes, known existing failures and agreed scope. Documentation creation alone does not pass this checkpoint.

### Checkpoint 1 — engine and compatibility proof

- [ ] Inventory bundled FFmpeg capabilities, ABI support and Android compatibility; verify actual probe availability.
- [ ] Prototype reading a picker URI, using an app-owned cache copy only where required.
- [ ] Produce a precise short MP4 trim, a target-size compressed MP4 and sampled frames with the proposed common engine.
- [ ] Prove cancellation reaches the active subprocess/session and leaves no published partial file.
- [ ] Prove machine-readable progress, readable errors and queue-safe operation ownership.
- [ ] Audit Android 8–9 versus Android 10+ storage/API requirements from the source app.
- [ ] Record selected engine/player/thumbnail approaches and dependency versions, with license notices and source obligations.

**Exit evidence:** a documented engine decision backed by representative device exports. If minimum SDK, signing or dependency compatibility remains unresolved, do not start a large UI integration that assumes it away.

### Checkpoint 2 — shared input, state, output safety and diagnostics

- [ ] Add local single/multiple video picking and incoming video shares while preserving text URL shares.
- [ ] Introduce source/trim/export models and lifecycle-owned operation state.
- [ ] Implement collision-safe output publication, source protection and cleanup.
- [ ] Add visible running version and Copy log to main/editor interfaces.
- [ ] Preserve URL paste, quality/custom filename options, Update Downloader, status and Downloads access.
- [ ] Display useful errors for unreadable, unsupported, missing or revoked inputs.

**Exit evidence:** downloaded and local videos enter one workspace; duplicate names cannot overwrite originals; diagnostics can be copied from the installed build.

### Checkpoint 3 — visual trimmer and new-clip export

- [ ] Add player preview, play/pause, playhead/scrubbing and selected-range playback.
- [ ] Generate thumbnail strip asynchronously with bounded memory, loading state and caching.
- [ ] Implement draggable start/end handles, immediate boundary preview and readable exact timing.
- [ ] Add precise time entry with validation and consistent selection state.
- [ ] Preserve trim state on rotation and switching between videos; define behavior when the app process is killed.
- [ ] Implement Save new clip with progress/cancel and a fresh output name.
- [ ] Verify exported start/end against preview, audio sync, orientation and source preservation.
- [ ] Leave the installed app open with a representative source, thumbnails and saved result for Shane to inspect.
- [ ] Record Shane's feedback/approval separately from internal checks.

**Exit evidence:** Shane can visually choose a range, preview it, save it as a distinct playable clip and locate/share it. Do not label approved until Shane confirms.

### Checkpoint 4 — compression integration

- [ ] Port settings validation and `AutoPlan` with existing relevant tests.
- [ ] Port size-targeted encoding/retry selection to the common processing adapter.
- [ ] Expose editable size, automatic/manual quality settings and optional audio.
- [ ] Apply the editor selection directly to compression without an extra lossy intermediate.
- [ ] Verify final byte size before publication; report inability to meet the target clearly.
- [ ] Keep ordinary Save new clip settings independent from compression presets.
- [ ] Show actual result size/settings and test sharing the final MP4.
- [ ] Show a representative result to Shane and record his response.

**Exit evidence:** compressed output stays within the configured budget or fails explicitly, and existing quality planning behavior remains accounted for.

### Checkpoint 5 — frame PDF integration

- [ ] Port sampling presets, JPEG handling, PDF writer and package splitting with their tests.
- [ ] Extract only the selected interval; implement the recorded timestamp convention.
- [ ] Preserve configurable sampling rate, longest side, JPEG quality and frame-count validation.
- [ ] Validate each part's byte/page limits before publication; handle a single oversized frame explicitly.
- [ ] Use readable names and part numbering with no source/output collisions.
- [ ] Verify PDF pages visually, timestamp ordering, rotation and final-frame boundary behavior.
- [ ] Share one PDF and a multi-part result through Android's share sheet.
- [ ] Show a representative PDF result to Shane and record his response.

**Exit evidence:** selected content produces readable timestamped PDFs with validated limits and correct splitting.

### Checkpoint 6 — batch processing and lifecycle robustness

- [ ] Integrate multi-source queue with per-video ranges and explicit settings application.
- [ ] Keep UI responsive during thumbnail loading, playback and export.
- [ ] Show current item/overall progress, output list and individual failures.
- [ ] Test cancellation during trim, compression retries, frame extraction and PDF packaging; stop queued work.
- [ ] Verify screen rotation, app switching, screen lock and returning from share/file pickers.
- [ ] Implement the agreed foreground/background behavior with required notifications if applicable.
- [ ] Retain successful earlier outputs after later failure/cancellation; no stale callbacks update a new job.
- [ ] Bound temporary disk use and cleanup; handle storage exhaustion with a useful error.

**Exit evidence:** one bad/cancelled item cannot corrupt originals, successful outputs, queue state or the next operation.

### Checkpoint 7 — regression, distribution and Shane's final review

- [ ] Run meaningful core tests and Android build/lint checks appropriate to the final changes; record exact commands/results.
- [ ] Smoke-test all six existing downloader sites with available public samples; record any externally blocked cases without marking them passed.
- [ ] Verify updater, cancellation, naming, Downloads and sharing still behave correctly.
- [ ] Complete the device matrix in section 8; document unsupported formats and untested devices.
- [ ] Increment version name/code and verify the UI reports the installed build's actual version.
- [ ] Verify release signing/in-place upgrade with existing downloader installation; preserve installed data.
- [ ] Check required license notices, bundled source references and dependency documentation.
- [ ] Update README with combined workflow, real limitations, build/install steps and evidence-based status.
- [ ] Produce an appropriately signed installable APK; record its location and build commit.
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
