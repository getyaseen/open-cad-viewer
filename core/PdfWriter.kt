package com.juraijlabs.opencadviewer

/**
 * Writes a one-page PDF holding one JPEG picture of the drawing. Much smaller than drawing every line as
 * vectors (large drawings have millions of lines, and every viewport repeats them).
 */
object PdfWriter {
    private class Out {
        var a = ByteArray(1 shl 16)
        var n = 0
        fun add(b: ByteArray) {
            if (n + b.size > a.size) a = a.copyOf(maxOf(a.size * 2, n + b.size))
            b.copyInto(a, n); n += b.size
        }
        fun add(s: String) = add(s.encodeToByteArray())
    }

    private fun num(v: Float): String = trimmed(v.toDouble(), 3)

    /**
     * [jpeg] is a baseline JPEG of [imgW] x [imgH] pixels (3 colour components), placed over the whole page of
     * [pageW] x [pageH] points.
     */
    fun jpegPage(jpeg: ByteArray, imgW: Int, imgH: Int, pageW: Float, pageH: Float): ByteArray =
        imagePage(jpeg, "DCTDecode", imgW, imgH, pageW, pageH)

    /** [zlibRgb]: zlib-compressed 8-bit RGB pixels, row by row (lossless: sharp lines and text). */
    fun flatePage(zlibRgb: ByteArray, imgW: Int, imgH: Int, pageW: Float, pageH: Float): ByteArray =
        imagePage(zlibRgb, "FlateDecode", imgW, imgH, pageW, pageH)

    private fun imagePage(data: ByteArray, filter: String, imgW: Int, imgH: Int, pageW: Float, pageH: Float): ByteArray {
        val jpeg = data
        val o = Out()
        val offsets = IntArray(6)
        o.add("%PDF-1.4\n%\u00E2\u00E3\u00CF\u00D3\n")
        offsets[1] = o.n
        o.add("1 0 obj\n<< /Type /Catalog /Pages 2 0 R >>\nendobj\n")
        offsets[2] = o.n
        o.add("2 0 obj\n<< /Type /Pages /Kids [3 0 R] /Count 1 >>\nendobj\n")
        offsets[3] = o.n
        o.add("3 0 obj\n<< /Type /Page /Parent 2 0 R /MediaBox [0 0 ${num(pageW)} ${num(pageH)}] " +
            "/Resources << /XObject << /Im0 4 0 R >> >> /Contents 5 0 R >>\nendobj\n")
        offsets[4] = o.n
        o.add("4 0 obj\n<< /Type /XObject /Subtype /Image /Width $imgW /Height $imgH /ColorSpace /DeviceRGB " +
            "/BitsPerComponent 8 /Filter /$filter /Length ${jpeg.size} >>\nstream\n")
        o.add(jpeg)
        o.add("\nendstream\nendobj\n")
        val content = "q ${num(pageW)} 0 0 ${num(pageH)} 0 0 cm /Im0 Do Q\n"
        offsets[5] = o.n
        o.add("5 0 obj\n<< /Length ${content.length} >>\nstream\n$content\nendstream\nendobj\n")
        val xref = o.n
        o.add("xref\n0 6\n0000000000 65535 f \n")
        for (i in 1..5) o.add(offsets[i].toString().padStart(10, '0') + " 00000 n \n")
        o.add("trailer\n<< /Size 6 /Root 1 0 R >>\nstartxref\n$xref\n%%EOF\n")
        return o.a.copyOf(o.n)
    }
}
