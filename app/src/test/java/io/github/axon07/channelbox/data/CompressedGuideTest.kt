package io.github.axon07.channelbox.data

import org.junit.Assert.assertEquals
import org.junit.Test
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.util.zip.GZIPOutputStream

/** Guide files are unpacked by their first bytes: plain, gzip and xz. */
class CompressedGuideTest {
    private val xml = "<?xml version=\"1.0\"?><tv><channel id=\"a\"/></tv>"

    private fun read(bytes: ByteArray) = maybeGunzip(ByteArrayInputStream(bytes)).readBytes().toString(Charsets.UTF_8)

    @Test
    fun plain() = assertEquals(xml, read(xml.toByteArray()))

    @Test
    fun gzip() {
        val out = ByteArrayOutputStream()
        GZIPOutputStream(out).use { it.write(xml.toByteArray()) }
        assertEquals(xml, read(out.toByteArray()))
    }

    @Test
    fun xz() {
        val out = ByteArrayOutputStream()
        org.tukaani.xz.XZOutputStream(out, org.tukaani.xz.LZMA2Options()).use { it.write(xml.toByteArray()) }
        assertEquals(xml, read(out.toByteArray()))
    }

    @Test
    fun tinyFile() = assertEquals("<", read("<".toByteArray()))
}
