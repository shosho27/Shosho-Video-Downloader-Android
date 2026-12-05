package com.shosho.videodownloader.core

import java.io.File
import java.io.RandomAccessFile

data class JpegSize(val width: Int, val height: Int)

/** Reads width/height from the first start-of-frame marker without decoding the image. */
fun readJpegSize(file: File): JpegSize? = RandomAccessFile(file, "r").use { scanForFrameHeader(it) }

private fun scanForFrameHeader(f: RandomAccessFile): JpegSize? {
    if (f.length() < 4 || f.read() != 0xFF || f.read() != 0xD8) return null
    while (true) {
        var b = f.read()
        if (b < 0) return null
        if (b != 0xFF) continue
        while (b == 0xFF) b = f.read()
        if (b < 0) return null
        // Standalone markers carry no length.
        if (b == 0x01 || b in 0xD0..0xD9) continue
        val len = (f.read() shl 8) or f.read()
        if (len < 2) return null
        val isSof = b in 0xC0..0xCF && b != 0xC4 && b != 0xC8 && b != 0xCC
        if (isSof) {
            f.read() // sample precision
            val height = (f.read() shl 8) or f.read()
            val width = (f.read() shl 8) or f.read()
            return if (width > 0 && height > 0) JpegSize(width, height) else null
        }
        f.seek(f.filePointer + len - 2)
    }
}
