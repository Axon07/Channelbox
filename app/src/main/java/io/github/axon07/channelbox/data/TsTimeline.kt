package io.github.axon07.channelbox.data

/**
 * Keeps a recorded MPEG-TS stream on one continuous clock.
 *
 * Live streams restart their clock (PCR / PTS / DTS) whenever the connection drops and comes back,
 * when an HLS stream has a discontinuity (ads, encoder restart) or when the provider's restreamer
 * restarts. Saved as-is, one file then holds several unrelated timelines: players work out a duration
 * of many hours, jump back to earlier parts ("looping") or skip ahead past content.
 *
 * Every timestamp goes through one offset. The stream's master clock (PCR) only ever moves forward in
 * small steps, so when it jumps backwards or far ahead the offset is moved so the new part carries on
 * just after the old one. Audio and video timestamps are checked against the PCR with a wide margin
 * (they normally run a little ahead of it), which catches a restart that shows up in them before
 * the next PCR arrives, without being fooled by streams whose sound and picture are offset. Packets are passed
 * through whole: bytes that aren't part of a 188-byte packet (a packet cut off by a reconnect,
 * junk between connections) are dropped.
 */
class TsTimeline {
    private var pending = ByteArray(0)
    private var offset = 0L
    /** The last PCR written (90 kHz, 33-bit), or -1 before the first one. */
    private var clock = -1L

    /** How many times the clock had to be joined up (for tests and logs). */
    var joins = 0
        private set

    /** The connection was restarted: a packet cut off by the old one can never be completed. */
    fun breakStream() {
        pending = ByteArray(0)
    }

    /** Returns the bytes to write: whole TS packets, with timestamps on the continuous clock. */
    fun process(input: ByteArray, length: Int = input.size): ByteArray {
        val work = if (pending.isEmpty()) input.copyOf(length) else pending + input.copyOf(length)
        val out = ByteArray(work.size)
        var o = 0
        var i = 0
        while (work.size - i >= PACKET) {
            if (work[i] != SYNC || (i + PACKET < work.size && work[i + PACKET] != SYNC)) {
                i++ // out of step: look for the next packet start
                continue
            }
            fix(work, i)
            System.arraycopy(work, i, out, o, PACKET)
            o += PACKET
            i += PACKET
        }
        pending = work.copyOfRange(i, work.size)
        return if (o == out.size) out else out.copyOf(o)
    }

    private fun fix(b: ByteArray, p: Int) {
        val pid = ((b[p + 1].u and 0x1F) shl 8) or b[p + 2].u
        if (pid == 0x1FFF) return
        val control = (b[p + 3].u shr 4) and 3
        var payload = p + 4
        if (control and 2 != 0) {
            val afLength = b[p + 4].u
            if (afLength > 183) return
            if (afLength >= 7 && (b[p + 5].u and 0x10) != 0) {
                writePcr(b, p + 6, adjustPcr(readPcr(b, p + 6)))
            }
            payload = p + 5 + afLength
        }
        val unitStart = (b[p + 1].u and 0x40) != 0
        if (control and 1 == 0 || !unitStart) return
        val end = p + PACKET
        if (payload + 14 > end) return
        if (b[payload] != ZERO || b[payload + 1] != ZERO || b[payload + 2].u != 1) return
        val stream = b[payload + 3].u
        if (stream < 0xBC || stream in NO_PES_HEADER) return
        if (b[payload + 6].u and 0xC0 != 0x80) return
        val flags = b[payload + 7].u shr 6
        // DTS first: it's the earlier of the two, so a jump is caught before PTS is moved.
        if (flags == 3 && payload + 19 <= end) writePts(b, payload + 14, adjustPes(readPts(b, payload + 14)))
        if (flags >= 2) writePts(b, payload + 9, adjustPes(readPts(b, payload + 9)))
    }

    private fun adjustPcr(raw: Long): Long {
        var t = (raw + offset) and MASK
        if (clock >= 0) {
            val d = diff(t, clock)
            if (d < -PCR_BACK || d > PCR_AHEAD) t = join(raw, PCR_GAP)
        }
        clock = t
        return t
    }

    private fun adjustPes(raw: Long): Long {
        var t = (raw + offset) and MASK
        if (clock >= 0) {
            val d = diff(t, clock)
            if (d < -PES_WINDOW || d > PES_WINDOW) t = join(raw, PES_GAP)
        }
        return t
    }

    /** The clock restarted: carry on just after what's already written. */
    private fun join(raw: Long, gap: Long): Long {
        val target = (clock + gap) and MASK
        offset = (target - raw) and MASK
        joins++
        return target
    }

    companion object {
        const val PACKET = 188
        private const val SYNC: Byte = 0x47
        private const val ZERO: Byte = 0
        private const val WRAP = 1L shl 33
        private const val MASK = WRAP - 1
        private const val HZ = 90_000L
        /** The PCR going back further than this means the clock restarted (a little is allowed after a join). */
        private const val PCR_BACK = 3 * HZ
        /** The PCR jumping ahead more than this means the clock jumped (a gap in the stream is joined up). */
        private const val PCR_AHEAD = 5 * HZ
        /** Audio / video timestamps further than this from the PCR belong to a restarted clock. */
        private const val PES_WINDOW = 30 * HZ
        private const val PCR_GAP = HZ / 10
        private const val PES_GAP = HZ
        private val NO_PES_HEADER = setOf(0xBC, 0xBE, 0xBF, 0xF0, 0xF1, 0xF2, 0xF8, 0xFF)

        private val Byte.u get() = toInt() and 0xFF

        /** Signed difference a - b on the 33-bit clock (handles wrap-around). */
        fun diff(a: Long, b: Long): Long {
            val x = (a - b) and MASK
            return if (x >= WRAP / 2) x - WRAP else x
        }

        fun readPcr(b: ByteArray, at: Int): Long =
            (b[at].u.toLong() shl 25) or (b[at + 1].u.toLong() shl 17) or (b[at + 2].u.toLong() shl 9) or
                (b[at + 3].u.toLong() shl 1) or (b[at + 4].u.toLong() shr 7)

        fun writePcr(b: ByteArray, at: Int, v: Long) {
            b[at] = (v shr 25).toByte()
            b[at + 1] = (v shr 17).toByte()
            b[at + 2] = (v shr 9).toByte()
            b[at + 3] = (v shr 1).toByte()
            b[at + 4] = (((v and 1) shl 7) or (b[at + 4].u.toLong() and 0x7F)).toByte()
        }

        fun readPts(b: ByteArray, at: Int): Long =
            (((b[at].u shr 1) and 7).toLong() shl 30) or (b[at + 1].u.toLong() shl 22) or
                ((b[at + 2].u shr 1).toLong() shl 15) or (b[at + 3].u.toLong() shl 7) or (b[at + 4].u shr 1).toLong()

        fun writePts(b: ByteArray, at: Int, v: Long) {
            b[at] = ((b[at].u and 0xF1).toLong() or ((v shr 29) and 0x0E)).toByte()
            b[at + 1] = (v shr 22).toByte()
            b[at + 2] = (((v shr 14) and 0xFE) or (b[at + 2].u.toLong() and 1)).toByte()
            b[at + 3] = (v shr 7).toByte()
            b[at + 4] = (((v shl 1) and 0xFE) or (b[at + 4].u.toLong() and 1)).toByte()
        }
    }
}
