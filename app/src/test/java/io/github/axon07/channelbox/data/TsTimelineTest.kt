package io.github.axon07.channelbox.data

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/** Recordings stay on one clock when the stream restarts its timestamps. */
class TsTimelineTest {
    private val hz = 90_000L
    private val wrap = 1L shl 33

    /** A video packet with a PCR and the start of a PES with PTS (and DTS). */
    private fun packet(pcr: Long, pts: Long, dts: Long = pts): ByteArray {
        val b = ByteArray(188) { 0xFF.toByte() }
        b[0] = 0x47
        b[1] = 0x41 // payload unit start, PID 0x100
        b[2] = 0x00
        b[3] = 0x30 // adaptation field + payload
        b[4] = 7 // adaptation field length
        b[5] = 0x10 // PCR flag
        TsTimeline.writePcr(b, 6, pcr)
        b[10] = (b[10].toInt() or 0x7E).toByte() // reserved bits
        b[11] = 0
        val p = 12
        b[p] = 0; b[p + 1] = 0; b[p + 2] = 1; b[p + 3] = 0xE0.toByte()
        b[p + 4] = 0; b[p + 5] = 0
        b[p + 6] = 0x80.toByte()
        b[p + 7] = 0xC0.toByte() // PTS + DTS
        b[p + 8] = 10
        b[p + 9] = 0x31; b[p + 11] = 1; b[p + 13] = 1
        TsTimeline.writePts(b, p + 9, pts)
        b[p + 14] = 0x11; b[p + 16] = 1; b[p + 18] = 1
        TsTimeline.writePts(b, p + 14, dts)
        return b
    }

    private data class Times(val pcr: Long, val pts: Long, val dts: Long)

    private fun times(out: ByteArray): List<Times> = (0 until out.size / 188).map {
        val o = it * 188
        assertEquals(0x47.toByte(), out[o])
        Times(TsTimeline.readPcr(out, o + 6), TsTimeline.readPts(out, o + 21), TsTimeline.readPts(out, o + 26))
    }

    /** One part of a stream: [count] frames 40 ms apart starting at [start], PTS ahead of PCR. */
    private fun part(start: Long, count: Int): ByteArray =
        (0 until count).map { packet((start + it * 3600L) % wrap, (start + 63000 + it * 3600L) % wrap, (start + 60000 + it * 3600L) % wrap) }
            .reduce { a, b -> a + b }

    private fun assertSmooth(list: List<Times>) {
        list.zipWithNext().forEach { (a, b) ->
            val d = TsTimeline.diff(b.pcr, a.pcr)
            assertTrue("PCR jumped by $d", d in 0..hz)
        }
    }

    @Test
    fun valuesRoundTrip() {
        val b = packet(1234567890L, 8000000000L, 7999990000L)
        assertEquals(1234567890L, TsTimeline.readPcr(b, 6))
        assertEquals(8000000000L, TsTimeline.readPts(b, 21))
        assertEquals(7999990000L, TsTimeline.readPts(b, 26))
    }

    @Test
    fun steadyStreamIsUntouched() {
        val input = part(5_000_000L, 50)
        val t = TsTimeline()
        assertTrue(input.contentEquals(t.process(input)))
        assertEquals(0, t.joins)
    }

    @Test
    fun clockRestartIsJoinedUp() {
        val t = TsTimeline()
        val out = t.process(part(500_000_000L, 30)) + t.process(part(1_000L, 30)) // reconnect: clock back to 0
        val list = times(out)
        assertEquals(60, list.size)
        assertEquals(1, t.joins)
        assertSmooth(list)
        list.forEach { assertEquals(3000L, TsTimeline.diff(it.pts, it.dts)) } // PTS/DTS stay together
    }

    @Test
    fun jumpAheadIsJoinedUp() {
        val t = TsTimeline()
        val out = t.process(part(1_000_000L, 20)) + t.process(part(1_000_000L + 30 * 60 * hz, 20)) // 30 min ahead
        assertEquals(1, t.joins)
        assertSmooth(times(out))
    }

    @Test
    fun naturalWrapAroundIsNotAJump() {
        val t = TsTimeline()
        val out = t.process(part(wrap - 20 * 3600L, 40))
        assertEquals(0, t.joins)
        assertSmooth(times(out))
    }

    /** An audio packet (PID 0x101, no PCR) starting a PES with a PTS. */
    private fun audio(pts: Long): ByteArray {
        val b = ByteArray(188) { 0xFF.toByte() }
        b[0] = 0x47; b[1] = 0x41; b[2] = 0x01; b[3] = 0x10
        val p = 4
        b[p] = 0; b[p + 1] = 0; b[p + 2] = 1; b[p + 3] = 0xC0.toByte()
        b[p + 4] = 0; b[p + 5] = 0; b[p + 6] = 0x80.toByte(); b[p + 7] = 0x80.toByte(); b[p + 8] = 5
        b[p + 9] = 0x21; b[p + 11] = 1; b[p + 13] = 1
        TsTimeline.writePts(b, p + 9, pts)
        return b
    }

    @Test
    fun soundRunningWellBehindThePictureIsLeftAlone() {
        // Video PTS 10 s ahead of the PCR, audio 1 s ahead: an odd stream, but not a restart.
        val t = TsTimeline()
        val input = (0 until 50).map { i ->
            val pcr = 7_000_000L + i * 3600L
            packet(pcr, pcr + 10 * hz) + audio(pcr + hz)
        }.reduce { a, b -> a + b }
        assertTrue(input.contentEquals(t.process(input)))
        assertEquals(0, t.joins)
    }

    @Test
    fun brokenPacketsAndSplitWritesAreHandled() {
        val t = TsTimeline()
        val first = part(10_000_000L, 10)
        val cut = first.copyOf(first.size - 100) // connection dropped mid-packet
        var out = t.process(cut, cut.size)
        t.breakStream()
        val second = part(20L, 10)
        // Arrives in odd-sized pieces, with junk in front.
        val junk = byteArrayOf(1, 2, 3, 0x47, 9) + second
        var i = 0
        while (i < junk.size) {
            val n = minOf(1000, junk.size - i)
            out += t.process(junk.copyOfRange(i, i + n), n)
            i += n
        }
        val list = times(out)
        assertEquals(19, list.size)
        assertSmooth(list)
    }
}
