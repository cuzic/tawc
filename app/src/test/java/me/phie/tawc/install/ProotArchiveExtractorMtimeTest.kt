package me.phie.tawc.install

import org.apache.commons.compress.archivers.tar.TarArchiveEntry
import org.apache.commons.compress.archivers.tar.TarArchiveInputStream
import org.apache.commons.compress.archivers.tar.TarArchiveOutputStream
import org.junit.Assert.assertEquals
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.File
import java.util.Date

/**
 * A bootstrap extract keeps the archived mtimes, as `tar` does: apt's
 * shipped indexes must not look fetched today. notes/installation.md
 * "Extracted mtimes".
 */
class ProotArchiveExtractorMtimeTest {

    @get:Rule
    val tmp = TemporaryFolder()

    @Test
    fun keepsFileAndDirMtimes() {
        val old = 1_700_000_000_000L
        val bytes = ByteArrayOutputStream().also { out ->
            TarArchiveOutputStream(out).use { t ->
                t.putArchiveEntry(TarArchiveEntry("var/lib/apt/lists/").apply { modTime = Date(old) })
                t.closeArchiveEntry()
                val body = "Valid-Until: Thu, 24 Dec 2026 20:14:57 UTC\n".toByteArray()
                t.putArchiveEntry(TarArchiveEntry("var/lib/apt/lists/x_InRelease").apply {
                    size = body.size.toLong()
                    modTime = Date(old + 1000)
                })
                t.write(body)
                t.closeArchiveEntry()
            }
        }.toByteArray()
        val dest = tmp.newFolder("rootfs")
        val tin = TarArchiveInputStream(ByteArrayInputStream(bytes))
        ProotArchiveExtractor.extractEntries({ tin.nextEntry }, tin, dest.absolutePath, null, {}, NioFsOps)

        assertEquals(old, File(dest, "var/lib/apt/lists").lastModified())
        assertEquals(old + 1000, File(dest, "var/lib/apt/lists/x_InRelease").lastModified())
    }
}
