package com.juraijlabs.opencadviewer

import kotlinx.cinterop.ExperimentalForeignApi
import kotlinx.cinterop.addressOf
import kotlinx.cinterop.usePinned
import platform.posix.SEEK_END
import platform.posix.SEEK_SET
import platform.posix.fclose
import platform.posix.fopen
import platform.posix.fread
import platform.posix.fseek
import platform.posix.ftell

/** iPhone only: reads drawing files straight into the engine (no copy through Swift). */
@OptIn(ExperimentalForeignApi::class)
object IosFiles {
    fun readBytes(path: String): ByteArray? {
        val f = fopen(path, "rb") ?: return null
        try {
            fseek(f, 0, SEEK_END)
            val n = ftell(f)
            fseek(f, 0, SEEK_SET)
            if (n <= 0L) return ByteArray(0)
            val b = ByteArray(n.toInt())
            val got = b.usePinned { p -> fread(p.addressOf(0), 1.toULong(), n.toULong(), f) }
            return if (got.toLong() == n) b else b.copyOf(got.toInt())
        } finally {
            fclose(f)
        }
    }

    /** A DXF (text or binary) file as a drawing. */
    @Throws(DxfException::class)
    fun readDrawing(path: String): CadDocument {
        val b = readBytes(path) ?: throw DxfException("This file can't be read.")
        try {
            return DxfReader.read(b)
        } catch (e: DxfException) {
            throw e
        } catch (e: Throwable) {
            throw DxfException("This drawing could not be read (${e.message ?: "error"}).")
        }
    }
}
