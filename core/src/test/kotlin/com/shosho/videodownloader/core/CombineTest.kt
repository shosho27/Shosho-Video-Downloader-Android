package com.shosho.videodownloader.core

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class CombineTest {
    private val landscape = VideoInfo(1920, 1080, 29.97, 10.0)
    private val portraitSilent = VideoInfo(1080, 1920, 60.0, 8.0, hasAudio = false)

    @Test fun firstVideoSetsTheFrame() {
        assertEquals(1920 to 1080, Combine.frameSize(landscape))
        assertEquals(1080 to 1920, Combine.frameSize(VideoInfo(1920, 1080, 30.0, 5.0, rotationDegrees = 90)))
    }

    @Test fun buildsOneConcatWithSilenceForMissingAudio() {
        val pieces = listOf(
            CombinePiece("/a.mp4", TrimRange(2_000, 5_000), landscape),
            CombinePiece("/b.mp4", TrimRange(0, 4_000), portraitSilent),
        )
        val args = Combine.arguments("ffmpeg", pieces, "/out.mp4")
        val fc = args[args.indexOf("-filter_complex") + 1]
        assertTrue(fc.contains("[0:v:0]scale=1920:1080"))
        assertTrue(fc.contains("[0:a:0]aresample=48000"))
        assertTrue(fc.contains("anullsrc=r=48000:cl=stereo,atrim=duration=4.000[a1]"))
        assertTrue(fc.endsWith("[v0][a0][v1][a1]concat=n=2:v=1:a=1[v][a]"))
        assertTrue(fc.contains("fps=60"))
        assertEquals(listOf("-ss", "2.000", "-t", "3.000", "-i", "/a.mp4"), args.subList(6, 12))
        assertEquals(listOf("-t", "4.000", "-i", "/b.mp4"), args.subList(12, 16))
        assertEquals(7.0, Combine.totalSeconds(pieces), 1e-9)
    }
}
