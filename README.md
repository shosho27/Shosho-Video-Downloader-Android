# Video Boss for Android

(Formerly Shosho Video Downloader; renamed in 0.8.0. The Android sibling of [Video Boss for Mac](https://github.com/shosho27/Video_Boss).)

Current Android release: **0.8.0 (19)**, installed on Shane's Samsung phone on 2026-12-12.

An Android app for one complete video workflow:

1. **Download** public videos from YouTube, X/Twitter, Facebook, Instagram, TikTok, and LinkedIn (paste a link or share directly from any of those apps).
2. **Visually trim** downloaded or local videos on your phone using an interactive thumbnail timeline, live playback preview, and exact start/end controls, then **Save new clip** without modifying the original.
3. **Prepare for Claude or other apps:** size-targeted **Compress MP4** (auto or manual quality planning, editable MB budget) or timestamped **Frames PNG** images (configurable FPS/resolution, Full quality option), including multi-video batches.

Sideloaded only. Not on the Play Store.

Free, open source, no account, no ads, no tracking. This is a general-purpose
tool, the same category as yt-dlp, NewPipe, and Seal — it doesn't host or
index anyone's content. What you download and what you do with it is your
own call: respect copyright, respect the platforms' terms of service, and
use it responsibly.

## Installing

1. Download the `.apk` file to your phone.
2. Tap it. Android will say it's not allowed to install unknown apps from
   that source — tap **Settings** in that prompt, turn on **Allow from this
   source**, then go back and tap **Install**.
3. You may see a one-time "Android App Compatibility" warning. It's
   harmless — tap **OK**.
4. Open the app to **Download** a link, or switch to **Trim & Prepare** (or share one or more local videos into the app) to trim, compress, or save frames as PNG without downloading anything.

No broad storage permissions are requested on Android 10+; Android 8–9 requests legacy storage access only when saving to Downloads.

## Using it

### Download tab
- **Quality:** Best available, Up to 1080p, or Up to 720p.
- **Custom file name:** optional field — leave it blank and the app picks
  the video's title (falling back to its description or uploader if the
  title is empty), or type a replacement name. A custom name saves as `Your name.mp4` without the source title or video ID; an optional `.mp4` suffix is not duplicated. Invalid filename characters are made safe and existing-file collisions still receive a numeric suffix.
- **Cancel:** stops both an active download and any MKV→MP4 conversion.
- **Trim / Compress:** sends the just-downloaded video directly into the visual trimmer workspace.
- **Share / Folder:** share the saved file through Android's share sheet or jump straight to Downloads.
- **Update Downloader:** pulls the latest yt-dlp release (checksum-verified)
  without needing a new APK, and also checks for a newer app release.
- **Transcript:** paste or share a link and tap **Get transcript** to get the
  video's captions as text, without downloading the video. YouTube uses a
  direct request first (near-instant) and falls back to the bundled yt-dlp;
  the other sites use yt-dlp. Human-written English captions are preferred
  over auto-generated ones. **Timestamps** switches between one paragraph and
  `[m:ss]` lines instantly; **Copy transcript** sits above the text; **Share**
  sends it to another app. Videos without captions are transcribed with Whisper (below).
- **Transcribe on the phone (Whisper, 0.5.0):** **Transcribe a file…** picks any
  audio or video file, and **Transcribe download** uses the video you just
  downloaded. Speech is turned into text on the phone with whisper.cpp
  (English, offline once the model is downloaded). Choose **Standard** (57 MB)
  or **Higher accuracy** (181 MB); the model downloads on first use from
  whisper.cpp's model page and is checked by SHA-256. Progress shows in the
  status line and the notification, and Cancel stops it. Timestamps, Copy and
  Share work the same as for captions. Same engine and models as Video Boss on Mac.
  Tested 2026-12-12 on Shane's Samsung (SM-S948U) over USB: Transcribe a file
  downloaded the Standard model and transcribed a 1-minute podcast clip correctly
  in a few seconds. Confirmed by Shane on his phone 2026-12-12: Transcribe a file and
  Transcribe download work.
- **Video Boss name and icon (0.8.0):** the app is now called Video Boss on the
  phone (home screen, header, log) with Shane's Video Boss artwork as its icon,
  the same as the Mac app. The package ID is unchanged, so it installs over the
  old app and keeps its settings; the GitHub repo keeps its name. The unused
  PDF-building code is removed. Confirmed by Shane on his phone 2026-12-12.
- **Frames PNG (0.7.1):** the Frames mode (was Frames PDF, now Frames PNG; Shane
  doesn't want PDFs) saves each sampled frame as a PNG named by its time in the
  source ("name 0001 00-00-12.png") in its own folder in Downloads. Presets, FPS
  and Max side work as before; Full quality keeps the video's own resolution.
  Not yet tried on the phone.
- **Combine (0.7.0):** with two or more videos in Trim & Prepare, the queue bar
  has ◀ Earlier / Later ▶ to reorder the current video and "Combine all (N)",
  which joins every video in order, each with its own trim, into one MP4 in
  Downloads. Every part is scaled to fit the first video's frame (black bars),
  and a video without sound is silent. The ffmpeg command was checked on the Mac
  (landscape + portrait-without-audio test clips); confirmed by Shane on his
  phone 2026-12-12.
- **Split at markers (0.6.4):** on Trim & Prepare, Add marker puts a cut point at
  the playhead; Split saves one MP4 per part inside the trim range to Downloads
  (named "… part 1.mp4", "… part 2.mp4"). Markers closer than half a second to a
  cut or the end are ignored, as on Mac. Markers are listed under the buttons, not
  drawn on the timeline yet. Confirmed by Shane on his phone 2026-12-12.
- **H.264 + AAC downloads (0.6.3):** downloads ask for H.264 video and AAC audio
  first, then any codecs, then a single file (as on Video Boss for Mac), so files
  play everywhere and need no MKV conversion. On YouTube, Best now tops out at
  1080p, the highest H.264 there (it was 4K AV1). Checked with a yt-dlp dry run
  2026-12-12; confirmed by Shane on his phone 2026-12-12.
- **Compress recommendations (0.6.2):** Compress MP4 shows Small (480p24),
  Good (720p30) and Sharp (1080p30) buttons with the MB each needs for the
  current trim, only those that fit the source (never upscaled). Tapping one sets
  the MB, long side and frame rate; the MB follows later trim and audio changes.
  Same tiers and math as Video Boss on Mac. Confirmed by Shane on his phone 2026-12-12.
- **Save frame (0.6.1):** on Trim & Prepare, "Save this frame (PNG)" under the
  timeline saves the frame at the playhead to Downloads at the video's full
  resolution. Confirmed by Shane on his phone 2026-12-12.
- **Podcasts (0.6.0):** paste a Spotify or Apple Podcasts episode link, a direct
  audio link, or a podcast's own web page (Libsyn, Buzzsprout, a show's site) and
  tap Get transcript. The app finds the episode's public audio (for Spotify, the
  same episode in the show's public feed, since Spotify's own audio is
  DRM-protected), saves it to Downloads and transcribes it with Whisper. A show
  page opens a list of its episodes with a filter box; tap one to transcribe it.
  Same rules as Video Boss on Mac. Parsing checked against live Libsyn and
  Buzzsprout pages; confirmed by Shane on his phone 2026-12-12.
- **Videos with no captions (0.5.1):** when Get transcript finds no captions, the
  app downloads just the video's audio (M4A when offered) into its cache, runs
  Whisper on it, and deletes the audio afterwards. Confirmed by Shane on his phone 2026-12-12.
- **Update app:** appears at the top when a newer release is published here.
  It downloads the APK, verifies its SHA-256 and opens Android's installer
  (the first time, Android asks you to allow this app to install updates).
  The app checks quietly each time it opens.

### Trim & Prepare workspace
- **Open videos / + Add:** pick one or multiple local videos using Android's document picker (preserving original filenames), or share single/multiple videos into the app.
- **Visual trimmer:** drag the left/right trim handles on the thumbnail strip, scrub the playhead, preview playback strictly within the selected range, or tap **Start** / **End** to type exact times with ±0.1s / ±1s nudges.
- **Save clip:** exports the selected interval as a separate high-quality MP4 (original resolution/orientation and audio preserved, collision-safe filename). Never modifies the original video.
- **Compress MP4:** shrinks the selected interval directly from the source (no lossy intermediate) to fit an editable MB target (default 9.5 MB), with **Auto** quality planning (lowers frame rate before resolution, never upscales) or manual resolution/FPS cap and optional mono audio. The FPS cap never raises the decoder-reported source frame rate.
- **Frames PNG (was Frames PDF before 0.7.1):** extracts sampled frames strictly within the selected interval as PNG images named by original source time (5,000-frame safety cap).
- **Review fixes (0.2.1):** rotation no longer replays incoming video shares over existing trims/results; PDF packaging checks cancellation while writing frames and cleans up partial parts; background service timeouts cancel active work and stop the service. These lifecycle changes still need live installed-app verification.
- **Batch queue:** each queued video keeps its own trim range (untouched videos default to full duration); exports run serially with separate overall/item progress, per-item failure reporting, and clean cancellation.
- **Diagnostics on both tabs:** running app version is displayed in the header. Tap **▸ Session log** to expand it and **▾ Session log** to collapse it; it starts closed and keeps its state across tab changes/rotation. **Copy log** stays visible and copies the full sanitized log even when collapsed.

## Releasing an update (0.4.0+)

1. Bump `versionCode` and `versionName` in `app/build.gradle.kts`.
2. Run `./release.sh "What changed"`. It runs the unit tests, builds the
   signed APK and publishes GitHub release `v<versionName>` on this repo with
   the APK and a `version.json` (`versionCode`, `versionName`, `apk`,
   `sha256`). The commit must be pushed first.

The in-app updater only considers releases that carry `version.json` and
compares `versionCode`, never the tag: older tags don't match their builds
(release `v0.3.0` contains versionCode 1). Releases must be signed with the
release key (see Rebuilding from source) or Android refuses the update.

## Latest interface refinements — 0.2.3

- Rectangular buttons with consistent corners, heights and spacing; horizontal rows no longer align different-length labels by their text baselines.
- Equal-width Download / Trim & Prepare tabs and Save clip / Compress MP4 / Frames PNG choices, with controlled label wrapping and text sizing.
- Equal-width Trim / Compress, Share and Folder buttons on the download page.
- Matching playback buttons and Start / End controls; selected duration has its own line.
- Collapsible session log on both pages, with Copy log always accessible.
- Custom download names replace all original-title/ID fields instead of appending an ID.

The signed APK is generated at `app/build/outputs/apk/release/app-release.apk` (build output is Git-ignored).

## How it works

Real `yt-dlp` running under a bundled Python 3.14 interpreter, QuickJS for
YouTube player challenges, a single bundled `ffmpeg` 7.0.1 (`libx264`/`aac`/`mjpeg`,
`arm64-v8a`) for merging, precise trimming, compression, and frame extraction,
and AndroidX Media3 ExoPlayer for local/URI preview playback. All bundled
binaries are prebuilt Android ARM64 builds extracted from
[ytdlnis](https://github.com/deniscerri/ytdlnis)'s open-source release artifacts.

## Status

- **Core logic & unit tests (`:core` + `:app`):** Passing via `./gradlew :core:test :app:testDebugUnitTest`.
- **Bundled FFmpeg 7.0.1 engine proof:** Verified natively on connected Samsung SM_S948U (Android 17 / API 37) for precise trimming with `-progress pipe:1`, size-targeted compression, JPEG frame extraction, probing, and SIGTERM subprocess cancellation.
- **Combined app installation:** Release-signed `0.2.3` / versionCode `5` installed successfully as an in-place upgrade on Samsung SM_S948U on 2026-12-05. Running UI version verified. Shane reviewed the combined interface and requested the refinements below; final visual confirmation of these refinements and the full feature/device matrix remain pending.

**Known gaps / limitations:**

- **No sign-in / cookies support.** Only public videos work for downloading.
- **No scheduled/background update check.** Update Downloader is manual only.
- **Exact trimming re-encodes** with `libx264` (CRF 18) / AAC so arbitrary start/end cuts stay accurate; lossless stream-copy trimming is not promised.
- **HDR / 10-bit sources** are converted to 8-bit `yuv420p` H.264 during re-encoding; advanced HDR tone-mapping is not implemented.
- **ARM64-only bundled runtime:** `jniLibs` bundles `arm64-v8a` binaries (covers modern Android phones; x86/32-bit ARM devices are not supported).

## iOS/iPadOS version

Discussed, not started - no code written, no repo created yet. Shane has
no iPhone; testing would happen on his iPads instead (same iOS platform
and constraints). This section is the plan as discussed, kept here so it
isn't lost between sessions.

**Technically possible**, and one piece is actually easier than Android:
iOS ships JavaScriptCore system-wide, so the YouTube-challenge-solver role
QuickJS plays here wouldn't need a separate bundled engine at all. The
rest of the engine (Python, yt-dlp, ffmpeg) would need to be embedded as
linked frameworks rather than exec'd as standalone binaries the way
Android's `ProcessBuilder` + `jniLibs` trick works - no equivalent
subprocess-exec model on iOS, so this part is a real rewrite, not a port.

**Distribution is the actual blocker, and the reason it's not the App
Store:** Apple's review consistently rejects apps that download video from
other platforms. Shane already has a paid Apple Developer Program
membership, so the real path is **ad-hoc distribution**: build an `.ipa`,
register each recipient's device UDID in the developer account (up to 100
devices/year), install directly via Xcode - no App Store review at all,
which sidesteps the policy entirely. TestFlight was considered and ruled
out as the default path: it's more convenient (email invite, up to 10,000
testers, no UDID collection) but goes through a lighter "Beta App Review"
that still risks rejecting a downloader-type app.

**Scope:** would be its own from-scratch project - separate repo, Swift,
Xcode - not a port of this codebase. The only things carried over are the
site rules/selector logic (same reasoning as `SiteRules.kt` here) and the
distribution lessons above.

## Rebuilding from source

Clone this repo - the bundled Python/yt-dlp/QuickJS/ffmpeg binaries are
already checked in under `app/src/main/jniLibs/` and `app/src/main/assets/`,
so no separate download or extraction step is needed for those.

Toolchain setup (macOS, Homebrew) - each of these is a one-line install,
nothing to keep backed up:

```
brew install openjdk@21
brew install --cask android-commandlinetools
brew install gradle

export JAVA_HOME=/opt/homebrew/opt/openjdk@21
export ANDROID_HOME=/opt/homebrew/share/android-commandlinetools
export PATH="$JAVA_HOME/bin:$ANDROID_HOME/cmdline-tools/latest/bin:$ANDROID_HOME/platform-tools:$PATH"

yes | sdkmanager --licenses
sdkmanager "platform-tools" "platforms;android-35" "build-tools;35.0.0"
```

Then from this directory: `gradle wrapper --gradle-version 8.13` (one time,
to recreate `gradlew`), then `./gradlew assembleDebug` to build.

The Whisper speech engine (`libvbwhisper.so`) is compiled during the build by
`Scripts/build_native.sh` (Gradle runs it before each build; it skips work when
nothing changed). It needs **CMake** (`brew install cmake`) and downloads
Google's Android NDK r28c once into `.toolchain/` (gitignored, checked by
SHA-1) and whisper.cpp v1.9.2 source (checked by SHA-256). Neither is kept in Git.

**The one thing that can't be recreated** is the release signing keystore
(`keystore/release.keystore` + `signing.properties`, both gitignored on
purpose since they're the real signing credential). Android requires the
same signing key to ship an update to people who already installed a build,
so losing it means any future release needs a new keystore and everyone
who installed v0.1.0 has to uninstall/reinstall instead of updating in
place. Keep a copy of the `keystore/` folder and `signing.properties`
somewhere safe outside this Mac - that's the only genuinely irreplaceable
part of this project's local setup.

The original signing files were restored on 2026-12-05 from the private
[Android signing backup in Google Drive](https://drive.google.com/drive/folders/1HcCli38LBHkjIFMta3nv_fDRzSXSHRQA).
This folder contains `release.keystore`, `signing.properties`, and backup instructions.
The restored files remain local and Git-ignored; the release certificate matches the installed app.

## License

This app's own source is in this repository. The bundled runtime binaries
(Python, ffmpeg, QuickJS) come from ytdlnis, licensed
[GPL-3.0](https://github.com/deniscerri/ytdlnis/blob/master/LICENSE) — ffmpeg
in that build includes libx264, which is itself GPL. Per GPL's
source-availability requirement, this repository is public so anyone who
receives the APK can get the corresponding source.

The Whisper speech engine is built from [whisper.cpp](https://github.com/ggml-org/whisper.cpp)
(MIT); its notice ships in the app at `assets/licenses/whisper.cpp-MIT.txt`.
