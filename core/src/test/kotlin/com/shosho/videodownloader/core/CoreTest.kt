package com.shosho.videodownloader.core

import java.io.File
import java.nio.file.Files
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test

class CoreTest {
    private fun tmp(): File = Files.createTempDirectory("shosho_core").toFile()

    /** Minimal valid-looking JPEG header: SOI, APP0, SOF0 with the given size, then padding and EOI. */
    private fun fakeJpeg(dir: File, name: String, w: Int, h: Int, padding: Int = 100): File {
        val body = mutableListOf<Int>()
        body += listOf(0xFF, 0xD8)
        body += listOf(0xFF, 0xE0, 0x00, 0x06, 0x4A, 0x46, 0x49, 0x46)
        body += listOf(0xFF, 0xC0, 0x00, 0x11, 0x08, h shr 8, h and 0xFF, w shr 8, w and 0xFF, 0x03)
        body += List(9) { 0 }
        body += List(padding) { 0x11 }
        body += listOf(0xFF, 0xD9)
        return File(dir, name).also { f -> f.writeBytes(ByteArray(body.size) { body[it].toByte() }) }
    }

    @Test fun fpsCapNeverRaisesKnownSourceRate() {
        val settings = CompressSettings(9.5, 0.0, null, 720, 30.0, true)
        assertEquals(15.0, settings.cappedToSourceFps(15.0).fps!!, 0.0001)
        assertEquals(30.0, settings.cappedToSourceFps(60.0).fps!!, 0.0001)
        assertEquals(23.976, settings.cappedToSourceFps(23.976).fps!!, 0.0001)
        assertEquals(30.0, settings.cappedToSourceFps(0.0).fps!!, 0.0001)
        assertEquals(30.0, settings.cappedToSourceFps(Double.NaN).fps!!, 0.0001)
        assertNull(settings.copy(fps = null).cappedToSourceFps(15.0).fps)
    }

    @Test fun cancellationDuringPdfWriteRemovesPartialAndCompletedParts() {
        val dir = tmp()
        try {
            val first = fakeJpeg(dir, "first.jpg", 1280, 720)
            val second = fakeJpeg(dir, "second.jpg", 1280, 720, padding = 512 * 1024)
            val outDir = File(dir, "out")
            var cancelledMidWrite = false
            try {
                PackageBuilder.build(
                    listOf(first, second), 1.0, "clip", outDir, maxPages = 1,
                    checkCancelled = {
                        // Wait until part 1 finished and part 2 is actively copying JPEG bytes.
                        val parts = outDir.listFiles().orEmpty()
                        if (parts.size == 2 && parts.any { it.length() > 64 * 1024 }) {
                            cancelledMidWrite = true
                            throw InterruptedException("test cancellation")
                        }
                    },
                )
                fail("Expected cancellation during JPEG copying")
            } catch (_: InterruptedException) {
                assertTrue(cancelledMidWrite)
                assertTrue("No completed or partial PDF should remain", outDir.listFiles().orEmpty().isEmpty())
                assertTrue("Source JPEG must remain unchanged", second.exists())
            }
        } finally {
            dir.deleteRecursively()
        }
    }

    @Test fun alreadyCancelledPdfJobDoesNotCreateOutputFolder() {
        val dir = tmp()
        try {
            val source = fakeJpeg(dir, "frame.jpg", 1280, 720)
            val outDir = File(dir, "out")
            try {
                PackageBuilder.build(listOf(source), 1.0, "clip", outDir,
                    checkCancelled = { throw InterruptedException("already cancelled") })
                fail("Expected cancellation before packaging")
            } catch (_: InterruptedException) {
                assertFalse(outDir.exists())
                assertTrue(source.exists())
            }
        } finally {
            dir.deleteRecursively()
        }
    }

    @Test fun readsJpegSize() {
        val f = fakeJpeg(tmp(), "a.jpg", 1280, 720)
        assertEquals(JpegSize(1280, 720), readJpegSize(f))
    }

    @Test fun rejectsNonJpeg() {
        val f = File(tmp(), "x.jpg").also { it.writeText("not a jpeg at all") }
        assertEquals(null, readJpegSize(f))
    }

    @Test fun countsExpectedFrames() {
        assertEquals(35, SamplingSettings(1.0, 1280, 5).expectedFrames(35.0))
        assertEquals(70, SamplingSettings(2.0, 1280, 5).expectedFrames(35.0))
        assertEquals(30, SamplingSettings(0.5, 1280, 5).expectedFrames(60.0))
        assertEquals(1050, SamplingSettings(30.0, 1280, 5).expectedFrames(35.0))
        assertEquals(1, SamplingSettings(0.05, 1280, 5).expectedFrames(1.0))
        assertEquals(11, SamplingSettings(30.0, 1280, 5).expectedParts(35.0))
    }

    @Test fun validatesSettings() {
        assertEquals(null, SamplingSettings(2.0, 1280, 5).problem(35.0))
        assertTrue(SamplingSettings(0.0, 1280, 5).problem() != null)
        assertTrue(SamplingSettings(31.0, 1280, 5).problem() != null)
        assertTrue(SamplingSettings(Double.NaN, 1280, 5).problem() != null)
        assertTrue(SamplingSettings(2.0, 100, 5).problem() != null)
        assertTrue(SamplingSettings(2.0, 1280, 1).problem() != null)
        assertTrue(SamplingSettings(2.0, 1280, 32).problem() != null)
        assertTrue(SamplingSettings(30.0, 1280, 5).problem(600.0) != null)
    }

    @Test fun presetsAreValid() {
        Preset.entries.forEach { assertEquals(it.label, null, it.settings.problem()) }
    }

    @Test fun formatsTimestamps() {
        assertEquals("00:00:00", formatTimestamp(0.0))
        assertEquals("01:02:03", formatTimestamp(3723.0))
        assertEquals("00:00:01.5", formatTimestamp(1.5, 1))
        assertEquals("00:00:00.5", formatTimestamp(0.5, 1))
        assertEquals("00:00:01.03", formatTimestamp(31 / 30.0, 2))
        assertEquals("00:00:02.00", formatTimestamp(1.999, 2))
    }

    @Test fun captionDecimalsDependOnInterval() {
        assertEquals(0, timestampDecimals(5.0))
        assertEquals(0, timestampDecimals(1.0))
        assertEquals(1, timestampDecimals(0.5))
        assertEquals(1, timestampDecimals(1 / 3.0))
        assertEquals(2, timestampDecimals(1 / 30.0))
    }

    private fun compress(
        target: Double = 9.0, start: Double = 0.0, end: Double? = null, side: Int = 720,
        fps: Double? = null, audio: Boolean = true,
    ) = CompressSettings(target, start, end, side, fps, audio)

    @Test fun computesVideoBitrateForTargetSize() {
        val bps = compress().videoBitrate(30.0)
        assertTrue("bitrate $bps", bps in 2_200_000..2_300_000)
        assertTrue(compress(audio = false).videoBitrate(30.0) > bps)
        assertTrue(compress(end = 10.0).videoBitrate(30.0) > 3 * bps - 300_000)
    }

    @Test fun clipLengthRespectsTrimAndVideoEnd() {
        assertEquals(30.0, compress().clipSeconds(30.0), 1e-9)
        assertEquals(10.0, compress(start = 5.0, end = 15.0).clipSeconds(30.0), 1e-9)
        assertEquals(25.0, compress(start = 5.0, end = 99.0).clipSeconds(30.0), 1e-9)
    }

    @Test fun validatesCompressSettings() {
        assertEquals(null, compress().problem(30.0))
        assertTrue(compress(target = 0.1).problem() != null)
        assertTrue(compress(target = Double.NaN).problem() != null)
        assertTrue(compress(start = -1.0).problem() != null)
        assertTrue(compress(start = 5.0, end = 5.0).problem() != null)
        assertTrue(compress(side = 100).problem() != null)
        assertTrue(compress(fps = 0.5).problem() != null)
        assertTrue(compress(start = 40.0).problem(30.0) != null)
        assertTrue(compress(start = 29.8).problem(30.0) != null)
    }

    @Test fun compressValidationAcceptsExactHalfSecondAcrossFloatBoundaries() {
        val exact500 = TrimRange(900L, 1_400L)
        assertTrue(exact500.endSec - exact500.startSec < 0.5) // 1.4 - 0.9 == 0.4999999999999999
        val c500 = compress(start = exact500.startSec, end = exact500.endSec)
        assertNull(c500.problem(10.0))
        assertNull(c500.problem(1.4))
        assertNull(c500.problem(10.0, exact500, 10_000L))
        assertNull(c500.problem(1.4, exact500, 1_400L))

        // Other IEEE-754 decimal pairs that are exactly 500 ms apart
        listOf(100L to 600L, 200L to 700L, 10_900L to 11_400L, 59_900L to 60_400L).forEach { (s, e) ->
            val range = TrimRange(s, e)
            val settings = compress(start = range.startSec, end = range.endSec)
            assertNull("Expected $s..$e ms to pass seconds check", settings.problem(120.0))
            assertNull("Expected $s..$e ms to pass ms check", settings.problem(120.0, range, 120_000L))
        }

        // 499 ms must still be rejected in both seconds-based and millisecond-based checks
        val short499 = TrimRange(900L, 1_399L)
        val c499 = compress(start = short499.startSec, end = short499.endSec)
        assertNotNull(c499.problem(10.0))
        assertNotNull(c499.problem(10.0, short499, 10_000L))
        assertNotNull(c499.problem(1.399, short499, 1_399L))
    }

    @Test fun warnsWhenBitrateIsTooLowForThePicture() {
        assertEquals(null, compress().qualityWarning(30.0))
        assertTrue(compress(target = 1.0, side = 1920).qualityWarning(120.0) != null)
    }

    private fun auto(info: VideoInfo, clip: CompressSettings, bpp: Double = AutoPlan.BPP_X264) =
        AutoPlan.choose(info, clip, bpp)

    private val phone1080 = VideoInfo(1920, 1080, 30.0, 120.0)

    @Test fun autoKeepsFullResolutionAndRateForShortClips() {
        val plan = auto(phone1080, compress(target = 9.5, end = 10.0))
        assertEquals(1920, plan.maxSide)
        assertEquals(30.0, plan.fps, 0.0)
        assertTrue(plan.meetsQualityTarget)
    }

    @Test fun autoLowersFrameRateBeforeResolution() {
        val plan = auto(phone1080, compress(target = 9.5, end = 20.0))
        assertEquals(1920, plan.maxSide)
        assertEquals(15.0, plan.fps, 0.0)
    }

    @Test fun autoDropsResolutionWhenFifteenFpsIsNotEnough() {
        val plan = auto(phone1080, compress(target = 9.5, end = 60.0))
        assertEquals(1280, plan.maxSide)
        assertEquals(15.0, plan.fps, 0.0)
    }

    @Test fun autoNeverUpscalesOrExceedsSourceRate() {
        val small = VideoInfo(640, 360, 24.0, 10.0)
        val plan = auto(small, compress(target = 9.5))
        assertEquals(640, plan.maxSide)
        assertEquals(24.0, plan.fps, 0.0)
        assertEquals(15.0, auto(VideoInfo(1280, 720, 15.0, 10.0), compress()).fps, 0.0)
    }

    @Test fun autoHandlesPortraitRotatedAndUnknownSizes() {
        assertEquals(1920, auto(VideoInfo(1080, 1920, 30.0, 10.0), compress(target = 9.5)).maxSide)
        val rotated = VideoInfo(1920, 1080, 30.0, 10.0, rotationDegrees = 90)
        assertEquals(1080, rotated.displayWidth)
        assertEquals(1920, rotated.displayHeight)
        assertEquals(1920, auto(rotated, compress(target = 9.5)).maxSide)
        assertEquals(1280, auto(VideoInfo(0, 0, 0.0, 10.0), compress(target = 9.5)).maxSide)
    }

    @Test fun autoFallsBackAndFlagsAnImpossibleBudget() {
        val plan = auto(phone1080, compress(target = 9.5, end = 120.0).copy(startSec = 0.0), bpp = 0.5)
        assertEquals(480, plan.maxSide)
        assertEquals(15.0, plan.fps, 0.0)
        assertEquals(false, plan.meetsQualityTarget)
    }

    @Test fun hardwareEncodersNeedMoreBitsPerPixel() {
        val x264 = auto(phone1080, compress(target = 9.5, end = 20.0))
        val hw = auto(phone1080, compress(target = 9.5, end = 20.0), AutoPlan.BPP_OTHER)
        assertTrue(hw.maxSide < x264.maxSide || hw.fps < x264.fps)
    }

    @Test fun safeNameKeepsReadableNames() {
        assertEquals("Low hole stance and a charge", PackageBuilder.safeName("Low hole stance and a charge.mp4"))
        assertEquals("4v4  stagger begin", PackageBuilder.safeName("4v4  stagger begin.mp4"))
        assertEquals("Caf\u00e9 drill (2)", PackageBuilder.safeName("Caf\u00e9 drill (2).mp4"))
        assertEquals("a_b_c", PackageBuilder.safeName("a/b:c.mp4"))
        assertEquals("video", PackageBuilder.safeName("..."))
        assertEquals(120, PackageBuilder.safeName("x".repeat(300) + ".mp4").length)
    }

    @Test fun tagsFileNamesWithC2cAndFrameRate() {
        assertEquals("15", PackageBuilder.fpsLabel(15.0))
        assertEquals("0.5", PackageBuilder.fpsLabel(0.5))
        assertEquals("29.97", PackageBuilder.fpsLabel(29.97))
        assertEquals("0.2", PackageBuilder.fpsLabel(0.2))
        assertEquals(" C2C 15fps", PackageBuilder.c2cSuffix(15.0))
        assertEquals(" C2C 0.5fps", PackageBuilder.c2cSuffix(0.5))
        assertEquals(" C2C", PackageBuilder.c2cSuffix(null))
        assertEquals(" C2C", PackageBuilder.c2cSuffix(0.0))
    }

    @Test fun trimmedFileNameAvoidsSourceCollision() {
        val name = PackageBuilder.trimmedFileName("Practice clip.mp4", TrimRange(5_000L, 18_500L))
        assertEquals("Practice clip trimmed 0m05s-0m18s.mp4", name)
        val used = mutableMapOf<String, Int>()
        assertEquals("clip", PackageBuilder.uniqueTitle("clip.mp4", used))
        assertEquals("clip (2)", PackageBuilder.uniqueTitle("clip.mp4", used))
    }

    @Test fun customClipBaseNameSanitizesPreservesDecimalsAndDeduplicates() {
        assertNull(PackageBuilder.customBaseName(null))
        assertNull(PackageBuilder.customBaseName("   "))
        assertNull(PackageBuilder.customBaseName("..."))
        assertEquals("Passing drill", PackageBuilder.customBaseName("Passing drill"))
        assertEquals("Passing drill", PackageBuilder.customBaseName(" Passing drill.MP4 "))
        assertEquals("Drill 1.5", PackageBuilder.customBaseName("Drill 1.5"))
        assertEquals("Drill 1.5", PackageBuilder.customBaseName("Drill 1.5.mp4"))
        assertEquals("bad_name", PackageBuilder.customBaseName("bad/name"))

        val used = mutableMapOf<String, Int>()
        val first = PackageBuilder.uniqueBaseName(PackageBuilder.customBaseName("Drill 1.5")!!, used)
        val second = PackageBuilder.uniqueBaseName(PackageBuilder.customBaseName("Drill 1.5")!!, used)
        assertEquals("Drill 1.5.mp4", PackageBuilder.clipFileName(first, isCustomName = true, trim = TrimRange(5_000L, 18_000L)))
        assertEquals("Drill 1.5 (2).mp4", PackageBuilder.clipFileName(second, isCustomName = true, trim = TrimRange(5_000L, 18_000L)))
        assertEquals(
            "Practice clip trimmed 0m05s-0m18s.mp4",
            PackageBuilder.clipFileName("Practice clip", isCustomName = false, trim = TrimRange(5_000L, 18_000L)),
        )
    }

    @Test fun nudgeStartAndEndStepAccuratelyAndNeverCross() {
        val range = TrimRange(2_000L, 5_000L)
        assertEquals(TrimRange(2_100L, 5_000L), range.nudgeStart(100L, 10_000L))
        assertEquals(TrimRange(1_900L, 5_000L), range.nudgeStart(-100L, 10_000L))
        assertEquals(TrimRange(1_000L, 5_000L), range.nudgeStart(-1_000L, 10_000L))
        assertEquals(TrimRange(0L, 5_000L), range.nudgeStart(-5_000L, 10_000L))
        assertEquals(TrimRange(4_500L, 5_000L), range.nudgeStart(10_000L, 10_000L))

        assertEquals(TrimRange(2_000L, 5_100L), range.nudgeEnd(100L, 10_000L))
        assertEquals(TrimRange(2_000L, 4_900L), range.nudgeEnd(-100L, 10_000L))
        assertEquals(TrimRange(2_000L, 6_000L), range.nudgeEnd(1_000L, 10_000L))
        assertEquals(TrimRange(2_000L, 10_000L), range.nudgeEnd(20_000L, 10_000L))
        assertEquals(TrimRange(2_000L, 2_500L), range.nudgeEnd(-10_000L, 10_000L))
    }

    @Test fun pdfNamesCarryTheSuffix() {
        val dir = tmp()
        val frames = (0 until 5).map { fakeJpeg(dir, "f$it.jpg", 100, 100, padding = 5000) }
        val one = PackageBuilder.build(frames.take(2), 1.0, "Slow stance.mp4", File(dir, "a"), nameSuffix = " C2C 1fps")
        assertEquals("Slow stance C2C 1fps.pdf", one.single().name)
        val parts = PackageBuilder.build(frames, 1.0, "clip", File(dir, "b"), maxBytes = 12_000, nameSuffix = " C2C 1fps")
        assertEquals("clip C2C 1fps_part1of${parts.size}.pdf", parts[0].name)
    }

    @Test fun splitRespectsPageAndByteLimits() {
        val sizes = List(250) { 1000L }
        val byPages = PackageBuilder.split(sizes, maxBytes = 28L * 1024 * 1024, maxPages = 100)
        assertEquals(listOf(0 until 100, 100 until 200, 200 until 250), byPages)

        val big = List(10) { 10_000L }
        val byBytes = PackageBuilder.split(big, maxBytes = 25_000, maxPages = 100)
        assertEquals(listOf(0 until 2, 2 until 4, 4 until 6, 6 until 8, 8 until 10), byBytes)
    }

    @Test fun oversizedFrameStillGetsItsOwnPartInSplitButFailsStrictBuild() {
        val groups = PackageBuilder.split(listOf(50_000L, 100L), maxBytes = 10_000, maxPages = 100)
        assertEquals(listOf(0 until 1, 1 until 2), groups)

        val dir = tmp()
        val huge = fakeJpeg(dir, "huge.jpg", 640, 360, padding = 20_000)
        val outDir = File(dir, "strict_out")
        try {
            PackageBuilder.build(listOf(huge), 1.0, "clip", outDir, maxBytes = 10_000, strictByteLimit = true)
            fail("Expected PdfLimitExceededException for oversized frame")
        } catch (e: PdfLimitExceededException) {
            assertTrue(e.message!!.contains("Frame 1"))
            assertTrue(outDir.listFiles().orEmpty().isEmpty())
        }
    }

    @Test fun buildsPdfWithSourceOffsetTimestamps() {
        val dir = tmp()
        val frames = (0 until 3).map { fakeJpeg(dir, "f$it.jpg", 640, 360) }
        val pdfs = PackageBuilder.build(
            frames,
            intervalSec = 2.0,
            title = "My (clip).mp4",
            outDir = File(dir, "out"),
            startOffsetSec = 10.0,
        )
        assertEquals(1, pdfs.size)
        val text = String(pdfs[0].readBytes(), Charsets.ISO_8859_1)
        assertTrue(text.contains("My \\(clip\\).mp4 | 00:00:10 | frame 1 of 3"))
        assertTrue(text.contains("My \\(clip\\).mp4 | 00:00:12 | frame 2 of 3"))
        assertTrue(text.contains("My \\(clip\\).mp4 | 00:00:14 | frame 3 of 3"))
    }

    @Test fun buildsPdfWithOnePagePerFrame() {
        val dir = tmp()
        val frames = (0 until 3).map { fakeJpeg(dir, "f$it.jpg", 640, 360) }
        val pdfs = PackageBuilder.build(frames, intervalSec = 5.0, title = "My (clip).mp4", outDir = File(dir, "out"))
        assertEquals(1, pdfs.size)
        assertEquals("My (clip).pdf", pdfs[0].name)

        val text = String(pdfs[0].readBytes(), Charsets.ISO_8859_1)
        assertTrue(text.startsWith("%PDF-1.4"))
        assertTrue(text.trimEnd().endsWith("%%EOF"))
        assertTrue(text.contains("/Count 3"))
        assertTrue(text.contains("/Filter /DCTDecode"))
        assertTrue(text.contains("My \\(clip\\).mp4 | 00:00:10 | frame 3 of 3"))
    }

    @Test fun subSecondFramesGetFractionalCaptions() {
        val dir = tmp()
        val frames = (0 until 3).map { fakeJpeg(dir, "f$it.jpg", 100, 100) }
        val pdf = PackageBuilder.build(frames, 0.5, "t", File(dir, "out")).single()
        val text = String(pdf.readBytes(), Charsets.ISO_8859_1)
        assertTrue(text.contains("t | 00:00:01.0 | frame 3 of 3"))
    }

    @Test fun xrefOffsetsPointAtObjects() {
        val dir = tmp()
        val frames = (0 until 2).map { fakeJpeg(dir, "f$it.jpg", 100, 100) }
        val pdf = PackageBuilder.build(frames, 1.0, "t", File(dir, "out")).single()
        val text = String(pdf.readBytes(), Charsets.ISO_8859_1)
        val xref = text.substringAfter("xref\n")
        val entries = xref.lines().drop(1).filter { it.endsWith(" n ") }
        assertEquals(9, entries.size)
        entries.forEachIndexed { i, line ->
            val offset = line.substring(0, 10).toInt()
            assertTrue("object ${i + 1} at $offset", text.startsWith("${i + 1} 0 obj", offset))
        }
        assertNotNull(text.substringAfter("startxref\n").lines().first().toIntOrNull())
    }

    @Test fun splitsIntoNumberedParts() {
        val dir = tmp()
        val frames = (0 until 5).map { fakeJpeg(dir, "f$it.jpg", 100, 100, padding = 5000) }
        val pdfs = PackageBuilder.build(frames, 1.0, "clip", File(dir, "out"), maxBytes = 12_000, maxPages = 100)
        assertTrue(pdfs.size > 1)
        assertEquals("clip_part1of${pdfs.size}.pdf", pdfs[0].name)
    }

    @Test fun trimRangeClampingAndValidation() {
        val full = TrimRange.full(10_000L)
        assertNull(full.problem(10_000L))
        assertTrue(full.isFullDuration(10_000L))

        // Handles cannot cross
        val movedStart = full.withStart(9_800L, 10_000L)
        assertEquals(9_500L, movedStart.startMs)
        assertEquals(10_000L, movedStart.endMs)

        val movedEnd = TrimRange(4_000L, 8_000L).withEnd(3_000L, 10_000L)
        assertEquals(4_000L, movedEnd.startMs)
        assertEquals(4_500L, movedEnd.endMs)

        assertNotNull(TrimRange(5_000L, 5_000L).problem(10_000L))
        assertNotNull(TrimRange(5_000L, 5_200L).problem(10_000L))
        assertNotNull(TrimRange(0L, 12_000L).problem(10_000L))
        assertFalse(TrimRange(1_000L, 8_000L).isFullDuration(10_000L))
    }

    @Test fun timeFormattingAndParsing() {
        assertEquals("00:00.0", formatTimeMs(0L))
        assertEquals("00:12.5", formatTimeMs(12_500L))
        assertEquals("1:02:03.4", formatTimeMs(3_723_400L))

        assertEquals(12_500L, parseTimeMs("12.5"))
        assertEquals(65_000L, parseTimeMs("01:05"))
        assertEquals(65_500L, parseTimeMs("1:05.5"))
        assertEquals(3_723_400L, parseTimeMs("1:02:03.4"))
        assertNull(parseTimeMs("-1"))
        assertNull(parseTimeMs("01:60"))
        assertNull(parseTimeMs("abc"))
    }

    @Test fun parsesFfmpegProgressAndProbeOutput() {
        assertEquals(FfmpegProgressParser.ProgressUpdate(2433L, false), FfmpegProgressParser.parseProgressLine("out_time_us=2433333"))
        assertEquals(FfmpegProgressParser.ProgressUpdate(null, true), FfmpegProgressParser.parseProgressLine("progress=end"))
        assertEquals(FfmpegProgressParser.ProgressUpdate(5500L, false), FfmpegProgressParser.parseProgressLine("out_time=00:00:05.500000"))

        val stderr = """
            Input #0, mov,mp4,m4a,3gp,3g2,mj2, from 'sample.mp4':
              Duration: 00:00:12.50, start: 0.000000, bitrate: 4380 kb/s
              Stream #0:0[0x1](und): Video: h264 (High) (avc1 / 0x31637661), yuv420p(progressive), 1920x1080 [SAR 1:1 DAR 16:9], 4236 kb/s, 29.97 fps, 29.97 tbr
                Side data:
                  displaymatrix: rotation of -90.00 degrees
              Stream #0:1[0x2](und): Audio: aac (LC), 44100 Hz, stereo
        """.trimIndent()
        val info = FfmpegProgressParser.parseProbeOutput(stderr)
        assertNotNull(info)
        assertEquals(1920, info!!.width)
        assertEquals(1080, info.height)
        assertEquals(1080, info.displayWidth)
        assertEquals(1920, info.displayHeight)
        assertEquals(90, info.rotationDegrees)
        assertEquals(29.97, info.fps, 0.01)
        assertEquals(12.5, info.durationSec, 0.01)
        assertTrue(info.hasAudio)
    }

    @Test fun sanitizesSensitiveQueryParamsInLogs() {
        val raw = "Downloading https://example.com/video?id=123&token=secretXYZ&sig=abc999 done"
        val clean = sanitizeLogText(raw)
        assertTrue(clean.contains("id=123"))
        assertTrue(clean.contains("token=[REDACTED]"))
        assertTrue(clean.contains("sig=[REDACTED]"))
        assertFalse(clean.contains("secretXYZ"))
    }
}
