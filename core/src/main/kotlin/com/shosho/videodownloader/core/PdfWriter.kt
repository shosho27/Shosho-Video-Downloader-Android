package com.shosho.videodownloader.core

import java.io.BufferedOutputStream
import java.io.File
import java.io.OutputStream
import java.util.Locale

class PdfFrame(val file: File, val width: Int, val height: Int, val caption: String)

/**
 * Writes one frame per page, embedding each JPEG byte-for-byte (DCTDecode) so the PDF is only slightly
 * larger than the images themselves. Captions use the built-in Helvetica font, so no fonts are embedded.
 */
object PdfWriter {
    private const val PAGE_WIDTH = 612
    private const val CAPTION_HEIGHT = 28

    /** Rough bytes added per page beyond the JPEG, used when planning how to split into files. */
    const val PAGE_OVERHEAD_BYTES = 700L
    const val DOCUMENT_OVERHEAD_BYTES = 1500L

    fun write(frames: List<PdfFrame>, out: File, checkCancelled: () -> Unit = {}) {
        require(frames.isNotEmpty()) { "No frames to write" }
        checkCancelled()
        CountingStream(BufferedOutputStream(out.outputStream(), 1 shl 16), checkCancelled).use { w ->
            val offsets = LongArray(3 + frames.size * 3 + 1)
            w.text("%PDF-1.4\n%\u00e2\u00e3\u00cf\u00d3\n")

            fun obj(id: Int, body: () -> Unit) {
                offsets[id] = w.count
                w.text("$id 0 obj\n")
                body()
                w.text("endobj\n")
            }

            obj(1) { w.text("<< /Type /Catalog /Pages 2 0 R >>\n") }
            obj(2) {
                val kids = frames.indices.joinToString(" ") { "${pageId(it)} 0 R" }
                w.text("<< /Type /Pages /Kids [$kids] /Count ${frames.size} >>\n")
            }
            obj(3) { w.text("<< /Type /Font /Subtype /Type1 /BaseFont /Helvetica >>\n") }

            frames.forEachIndexed { i, frame ->
                val imageHeight = PAGE_WIDTH.toDouble() * frame.height / frame.width
                val pageHeight = imageHeight + CAPTION_HEIGHT
                val content = "q $PAGE_WIDTH 0 0 ${fmt(imageHeight)} 0 $CAPTION_HEIGHT cm /Im0 Do Q\n" +
                    "BT /F1 12 Tf 10 10 Td (${escape(frame.caption)}) Tj ET\n"
                val contentBytes = content.toByteArray(Charsets.ISO_8859_1)

                obj(pageId(i)) {
                    w.text(
                        "<< /Type /Page /Parent 2 0 R /MediaBox [0 0 $PAGE_WIDTH ${fmt(pageHeight)}] " +
                            "/Resources << /Font << /F1 3 0 R >> /XObject << /Im0 ${imageId(i)} 0 R >> >> " +
                            "/Contents ${contentId(i)} 0 R >>\n",
                    )
                }
                obj(contentId(i)) {
                    w.text("<< /Length ${contentBytes.size} >>\nstream\n")
                    w.write(contentBytes)
                    w.text("endstream\n")
                }
                obj(imageId(i)) {
                    w.text(
                        "<< /Type /XObject /Subtype /Image /Width ${frame.width} /Height ${frame.height} " +
                            "/ColorSpace /DeviceRGB /BitsPerComponent 8 /Filter /DCTDecode " +
                            "/Length ${frame.file.length()} >>\nstream\n",
                    )
                    frame.file.inputStream().use { it.copyTo(w) }
                    w.text("\nendstream\n")
                }
            }

            val xrefStart = w.count
            val total = offsets.size
            w.text("xref\n0 $total\n0000000000 65535 f \n")
            for (id in 1 until total) w.text(String.format(Locale.ROOT, "%010d 00000 n \n", offsets[id]))
            w.text("trailer\n<< /Size $total /Root 1 0 R >>\nstartxref\n$xrefStart\n%%EOF\n")
        }
    }

    private fun pageId(i: Int) = 4 + i * 3
    private fun contentId(i: Int) = 5 + i * 3
    private fun imageId(i: Int) = 6 + i * 3
    private fun fmt(v: Double) = String.format(Locale.ROOT, "%.2f", v)

    private fun escape(s: String): String = buildString {
        for (c in s) when {
            c == '(' || c == ')' || c == '\\' -> append('\\').append(c)
            c.code in 32..126 -> append(c)
            else -> append('?')
        }
    }

    private class CountingStream(
        private val inner: OutputStream,
        private val checkCancelled: () -> Unit,
    ) : OutputStream() {
        var count = 0L
            private set

        override fun write(b: Int) { checkCancelled(); inner.write(b); count++ }
        override fun write(b: ByteArray, off: Int, len: Int) {
            checkCancelled()
            inner.write(b, off, len)
            count += len
        }
        override fun flush() = inner.flush()
        override fun close() = inner.close()

        fun text(s: String) = write(s.toByteArray(Charsets.ISO_8859_1))
    }
}
