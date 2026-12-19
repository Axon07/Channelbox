package io.github.axon07.channelbox.data

import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test
import java.io.File
import java.nio.ByteBuffer

/** Recordings are turned into MP4 without re-encoding, keeping every audio language. */
class TsToMp4Test {

    private val outDir = File("build/remux-out").apply { mkdirs() }

    private fun fixture(name: String): File = File(javaClass.getResource("/ts/$name")!!.toURI())

    private fun convert(input: File, name: String): Mp4 {
        val out = File(outDir, name)
        TsToMp4.convert(input, out)
        return Mp4.read(out.readBytes())
    }

    // ---- A tiny MP4 reader for checking the result

    class TrackInfo(
        val handler: String,
        val entry: String,
        val language: String,
        val samples: Int,
        val width: Int,
        val height: Int,
        val syncs: Int,
    )

    class Mp4(val durationSeconds: Double, val tracks: List<TrackInfo>, val mdatLargeSize: Long, val fileSize: Long) {
        fun track(entry: String) = tracks.single { it.entry == entry }

        companion object {
            private val containers = setOf("moov", "trak", "mdia", "minf", "stbl", "edts", "dinf")

            fun read(bytes: ByteArray): Mp4 {
                val buf = ByteBuffer.wrap(bytes)
                var duration = 0.0
                var mdat = -1L
                val tracks = ArrayList<TrackInfo>()
                var pos = 0
                while (pos + 8 <= bytes.size) {
                    var size = buf.getInt(pos).toLong() and 0xFFFFFFFFL
                    val type = String(bytes, pos + 4, 4)
                    if (size == 1L) { size = buf.getLong(pos + 8); if (type == "mdat") mdat = size }
                    if (type == "moov") {
                        children(bytes, pos + 8, (pos + size).toInt()) { t, at ->
                            when (t) {
                                "mvhd" -> duration = buf.getLong(at + 8 + 4 + 16 + 4).toDouble() / buf.getInt(at + 8 + 4 + 16)
                                "trak" -> tracks += trak(bytes, at)
                            }
                        }
                    }
                    if (size <= 0) break
                    pos += size.toInt()
                }
                return Mp4(duration, tracks, mdat, bytes.size.toLong())
            }

            private fun children(b: ByteArray, from: Int, to: Int, visit: (String, Int) -> Unit) {
                var p = from
                while (p + 8 <= to) {
                    val size = ByteBuffer.wrap(b).getInt(p)
                    val type = String(b, p + 4, 4)
                    visit(type, p)
                    if (size < 8) return
                    p += size
                }
            }

            private fun trak(b: ByteArray, at: Int): TrackInfo {
                val buf = ByteBuffer.wrap(b)
                var handler = ""; var entry = ""; var lang = ""; var samples = 0; var w = 0; var h = 0; var syncs = -1
                fun walk(from: Int, to: Int) {
                    var p = from
                    while (p + 8 <= to) {
                        val size = buf.getInt(p)
                        val type = String(b, p + 4, 4)
                        when {
                            type in containers -> walk(p + 8, p + size)
                            type == "hdlr" -> handler = String(b, p + 16, 4)
                            type == "stsd" -> entry = String(b, p + 20, 4)
                            type == "stsz" -> samples = buf.getInt(p + 16)
                            type == "stss" -> syncs = buf.getInt(p + 12)
                            type == "tkhd" -> { w = buf.getInt(p + size - 8) ushr 16; h = buf.getInt(p + size - 4) ushr 16 }
                            type == "mdhd" -> {
                                val packed = buf.getShort(p + 8 + 4 + 28).toInt()
                                lang = String(charArrayOf('`' + ((packed shr 10) and 31), '`' + ((packed shr 5) and 31), '`' + (packed and 31)))
                            }
                        }
                        if (size < 8) return
                        p += size
                    }
                }
                walk(at + 8, at + buf.getInt(at))
                return TrackInfo(handler, entry, lang, samples, w, h, syncs)
            }
        }
    }

    // ---- Conversions

    @Test
    fun h264WithAac() {
        val mp4 = convert(fixture("h264_aac.ts"), "h264_aac.mp4")
        assertEquals(2, mp4.tracks.size)
        val v = mp4.track("avc1")
        assertEquals("vide", v.handler)
        assertEquals(320, v.width); assertEquals(180, v.height)
        assertTrue("video frames: ${v.samples}", v.samples in 105..121)
        assertTrue("sync samples: ${v.syncs}", v.syncs in 3..6)
        val a = mp4.track("mp4a")
        assertEquals("soun", a.handler)
        assertEquals("eng", a.language)
        assertTrue("audio frames: ${a.samples}", a.samples in 160..190)
        assertTrue("duration ${mp4.durationSeconds}", mp4.durationSeconds in 3.6..4.4)
        assertTrue(mp4.mdatLargeSize in 16 until mp4.fileSize) // 64-bit mdat size patched in
    }

    @Test
    fun dolbyAndASecondLanguageAreKept() {
        val mp4 = convert(fixture("h264_ac3_aac.ts"), "h264_ac3_aac.mp4")
        assertEquals(3, mp4.tracks.size)
        assertEquals(352, mp4.track("avc1").width)
        assertEquals("eng", mp4.track("ac-3").language)
        assertEquals("fra", mp4.track("mp4a").language)
        assertTrue(mp4.track("ac-3").samples in 110..126) // 1536 samples a frame at 48 kHz
        assertTrue("duration ${mp4.durationSeconds}", mp4.durationSeconds in 3.6..4.4)
    }

    @Test
    fun hevcWithDolbyDigitalPlus() {
        val mp4 = convert(fixture("hevc_eac3.ts"), "hevc_eac3.mp4")
        val v = mp4.track("hev1")
        assertEquals(320, v.width); assertEquals(180, v.height)
        assertTrue("video frames: ${v.samples}", v.samples in 90..101)
        assertTrue(mp4.track("ec-3").samples in 110..126)
        assertTrue("duration ${mp4.durationSeconds}", mp4.durationSeconds in 3.6..4.4)
    }

    @Test
    fun mpeg2StaysTs() {
        val out = File(outDir, "mpeg2.mp4")
        try {
            TsToMp4.convert(fixture("mpeg2_mp2.ts"), out)
            fail("MPEG-2 video can't go into MP4 without re-encoding")
        } catch (e: TsToMp4.Unsupported) {
            // expected (the app deletes the unfinished file and keeps the .ts)
        } finally {
            out.delete()
        }
    }

    @Test
    fun aRestartedClockAndACutStartStillConvert() {
        val bytes = fixture("h264_aac.ts").readBytes()
        // Starts mid-packet (as a dropped connection would), then the stream restarts from scratch.
        val joined = File(outDir, "joined.ts").apply { writeBytes(bytes.copyOfRange(5000, bytes.size) + bytes) }
        val mp4 = convert(joined, "joined.mp4")
        assertTrue("duration ${mp4.durationSeconds}", mp4.durationSeconds in 6.8..8.5)
        assertTrue(mp4.track("avc1").samples in 200..245)
    }

    // ---- Captions

    @Test
    fun captionsComeOutOfTheSei() {
        // SEI: payload type 4 (T.35), GA94 cc_data with one field-1 pair, one field-2 pair and padding.
        val payload = byteArrayOf(
            0xB5.toByte(), 0x00, 0x31, 'G'.code.toByte(), 'A'.code.toByte(), '9'.code.toByte(), '4'.code.toByte(), 0x03,
            (0x40 or 3).toByte(), 0xFF.toByte(),
            0xFC.toByte(), 0x94.toByte(), 0x2C, // field 1, valid
            0xFD.toByte(), 0x15, 0x2C, // field 2
            0xFC.toByte(), 0x80.toByte(), 0x80.toByte(), // padding
            0xFF.toByte(),
        )
        val sei = byteArrayOf(4, payload.size.toByte()) + payload + byteArrayOf(0x80.toByte())
        val out = ArrayList<Byte>()
        TsToMp4.seiCaptions(sei, 0, sei.size, out)
        assertArrayEquals(byteArrayOf(0x94.toByte(), 0x2C), out.toByteArray())
    }

    @Test
    fun emulationPreventionBytesAreRemoved() {
        val escaped = byteArrayOf(1, 0, 0, 3, 1, 0, 0, 3, 0, 2)
        assertArrayEquals(byteArrayOf(1, 0, 0, 1, 0, 0, 0, 2), TsToMp4.unescape(escaped, 0, escaped.size))
    }
}
