package com.nuvio.app.features.livetv.data

import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File
import java.util.zip.GZIPOutputStream
import kotlin.test.*

class DecodedContentStampTest {
    @get:Rule val folder = TemporaryFolder()
    private val stamps = DecodedContentStamp()
    private fun zipped(name: String, text: String): File = folder.newFile(name).also { file ->
        GZIPOutputStream(file.outputStream()).use { it.write(text.toByteArray()) }
    }

    @Test fun timestampAndGzipHeaderChangesKeepDecodedIdentity() {
        val plain = folder.newFile("plain.xml").apply { writeText("<tv>same</tv>") }
        val a = zipped("one.gz", "<tv>same</tv>")
        val b = zipped("two.gz", "<tv>same</tv>")
        val bytes = b.readBytes(); bytes[4] = 1; b.writeBytes(bytes) // gzip mtime, not XML
        val stamp = stamps.stamp(a)
        assertEquals(stamp, stamps.stamp(plain))
        assertEquals(stamp, stamps.stamp(b))
        a.setLastModified(a.lastModified() + 10_000)
        assertEquals(stamp, stamps.stamp(a))
        assertEquals(stamp, DecodedContentStamp().stamp(a)) // survives process restart
    }

    @Test fun changedContentsSameSizeAndTimestampAreDetectedAfterWriterInvalidation() {
        val file = folder.newFile("guide").apply { writeText("old") }
        val modified = file.lastModified(); val old = stamps.stamp(file)
        stamps.forget(file); file.writeText("new"); file.setLastModified(modified)
        assertNotEquals(old, stamps.stamp(file))
    }

    @Test fun missingDeletedAndCorruptFilesDoNotReuseOldIdentity() {
        val file = zipped("guide", "data"); val old = stamps.stamp(file)
        file.delete(); assertEquals("missing", stamps.stamp(file))
        stamps.forget(file); file.writeBytes(byteArrayOf(0x1f, 0x8b.toByte(), 0))
        assertFails { stamps.stamp(file) }
        stamps.forget(file); file.writeText("other")
        assertNotEquals(old, stamps.stamp(file))
    }

    @Test fun rememberedPublishedContentAndBoundedEvictionRemainCorrect() {
        val staged = zipped("stage", "content"); val hash = stamps.stamp(staged)
        val committed = folder.newFile("committed"); staged.copyTo(committed, overwrite = true)
        stamps.remember(committed, hash)
        repeat(40) { stamps.stamp(folder.newFile("extra-$it").apply { writeText("$it") }) }
        assertEquals(hash, stamps.stamp(committed))
    }
    @Test fun corruptMetadataFallsBackToHashAndFailedMetadataWritesDoNotFailContentReads() {
        val file = zipped("cache", "content")
        val expected = stamps.stamp(file)
        val metadata = File(file.parentFile, file.name + ".sha256")
        metadata.writeText("damaged")
        assertEquals(expected, DecodedContentStamp().stamp(file))
        metadata.delete(); metadata.mkdir() // unwritable metadata destination
        assertEquals(expected, DecodedContentStamp().stamp(file))
        stamps.forget(file)
        assertFalse(metadata.exists())
    }

    @Test fun unrelatedDirectoriesAndTemporaryDownloadsDoNotGetMetadataFiles() {
        val cache = DecodedContentStamp { it.parentFile?.name == "epg" }
        val other = folder.newFile("playlist").apply { writeText("data") }
        val temp = File(folder.newFolder("epg"), "guide.tmp").apply { writeText("data") }
        cache.stamp(other); cache.stamp(temp)
        assertFalse(File(other.parentFile, other.name + ".sha256").exists())
        assertFalse(File(temp.parentFile, temp.name + ".sha256").exists())
    }

}
