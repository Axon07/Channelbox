package io.github.axon07.channelbox.data

import java.io.BufferedInputStream
import java.io.BufferedOutputStream
import java.io.ByteArrayOutputStream
import java.io.DataOutputStream
import java.io.File
import java.io.FileInputStream
import java.io.FileOutputStream
import java.io.IOException
import java.io.InterruptedIOException
import java.io.RandomAccessFile

/**
 * Turns a recorded MPEG-TS file into an MP4 by moving the audio and video into the new container
 * exactly as they are: nothing is re-encoded, and nothing is added (no DRM, no watermark).
 *
 * - Video: H.264 or H.265. Other video (MPEG-2…) can't be converted without re-encoding, so
 *   [Unsupported] is thrown and the recording stays a .ts.
 * - Audio: AAC, AC-3 (Dolby Digital) and E-AC-3 (Dolby Digital Plus); every language track is kept,
 *   with its language. Other audio (MP2, LATM) tracks are left out; if none is left, [Unsupported].
 * - Closed captions (CEA-608 carried in the video) are moved into an MP4 caption track, because
 *   players don't look for them inside MP4 video.
 *
 * The MP4 has an index (moov) with sync points, so it has the right length and seeks instantly.
 */
object TsToMp4 {

    class Unsupported(message: String) : IOException(message)

    /** Converts [input] to [output]. [cancelled] is checked as it goes. */
    fun convert(input: File, output: File, cancelled: () -> Boolean = { false }) {
        Converter(output).use { c ->
            BufferedInputStream(FileInputStream(input), 1 shl 20).use { c.run(it, cancelled) }
            c.finish()
        }
    }

    // ---- Codecs ---------------------------------------------------------------------------------

    internal enum class Codec { H264, H265, AAC, AC3, EAC3, CEA608 }

    private const val VIDEO = 1
    private const val AUDIO = 2
    private const val TEXT = 3
    private const val HZ = 90_000L
    private const val WRAP = 1L shl 33

    private fun diff33(a: Long, b: Long): Long {
        val x = (a - b) and (WRAP - 1)
        return if (x >= WRAP / 2) x - WRAP else x
    }

    // ---- Growable primitive lists (sample tables for hours of video) ------------------------------

    private class LongList {
        var data = LongArray(1024); var size = 0
        fun add(v: Long) { if (size == data.size) data = data.copyOf(size * 2); data[size++] = v }
        operator fun get(i: Int) = data[i]
        operator fun set(i: Int, v: Long) { data[i] = v }
        fun last() = data[size - 1]
    }

    private class IntList {
        var data = IntArray(1024); var size = 0
        fun add(v: Int) { if (size == data.size) data = data.copyOf(size * 2); data[size++] = v }
        operator fun get(i: Int) = data[i]
        operator fun set(i: Int, v: Int) { data[i] = v }
    }

    private class Bytes(initial: Int = 4096) {
        var data = ByteArray(initial); var size = 0
        fun ensure(extra: Int) {
            if (size + extra > data.size) data = data.copyOf(maxOf(data.size * 2, size + extra))
        }
        fun add(b: ByteArray, off: Int, len: Int) { ensure(len); System.arraycopy(b, off, data, size, len); size += len }
        fun addInt(v: Int) { ensure(4); data[size++] = (v ushr 24).toByte(); data[size++] = (v ushr 16).toByte(); data[size++] = (v ushr 8).toByte(); data[size++] = v.toByte() }
        fun dropFront(n: Int) { System.arraycopy(data, n, data, 0, size - n); size -= n }
        fun clear() { size = 0 }
    }

    // ---- A track of the MP4 ---------------------------------------------------------------------

    private class Track(val id: Int, val kind: Int, val codec: Codec, val language: String?) {
        val offsets = LongList()
        val sizes = IntList()
        val dts = LongList()
        val ctsOffset = IntList()
        val syncs = IntList() // 1-based sample numbers
        val chunkOffsets = LongList()
        val chunkCounts = IntList()
        var lastEnd = -1L

        // Codec setup
        var width = 0
        var height = 0
        var sampleRate = 48_000
        var channels = 2
        var config: ByteArray? = null // avcC / hvcC / esds DecoderSpecificInfo / dac3 / dec3 payload
        var sps: ByteArray? = null
        var pps: ByteArray? = null
        var vps: ByteArray? = null

        // Timeline
        var minPts = Long.MAX_VALUE
        var endPts = Long.MIN_VALUE

        val count get() = sizes.size

        fun add(offset: Long, size: Int, decode: Long, present: Long, sync: Boolean) {
            var d = decode
            if (count > 0 && d <= dts.last()) d = dts.last() + 1
            val p = maxOf(present, d)
            offsets.add(offset); sizes.add(size); dts.add(d)
            ctsOffset.add((p - d).coerceAtMost(Int.MAX_VALUE.toLong()).toInt())
            if (sync) syncs.add(count)
            if (offset == lastEnd && chunkCounts.size > 0) chunkCounts[chunkCounts.size - 1] = chunkCounts[chunkCounts.size - 1] + 1
            else { chunkOffsets.add(offset); chunkCounts.add(1) }
            lastEnd = offset + size
            if (p < minPts) minPts = p
        }

        fun duration(i: Int): Long = when {
            i + 1 < count -> dts[i + 1] - dts[i]
            count >= 2 -> dts[i] - dts[i - 1]
            kind == AUDIO -> HZ * 1024 / sampleRate
            else -> 3003
        }
    }

    /** Turns a 33-bit timestamp into one that keeps counting past the wrap (every 26.5 hours). */
    private class Unwrapper {
        private var lastRaw = -1L
        private var last = 0L
        fun unwrap(raw: Long): Long {
            last = if (lastRaw < 0) raw else last + diff33(raw, lastRaw)
            lastRaw = raw
            return last
        }
    }

    // ---- The converter ------------------------------------------------------------------------

    private class Elementary(val pid: Int, val streamType: Int, val codec: Codec?, val kind: Int, val language: String?)

    private class Converter(output: File) : AutoCloseable {
        private val file = output
        private val out = BufferedOutputStream(FileOutputStream(output), 1 shl 20)
        private var pos = 0L
        private val mdatStart: Long
        private val tracks = ArrayList<Track>()
        private var video: Track? = null
        private var captions: Track? = null
        private val captionData = ArrayList<Pair<Long, ByteArray>>()
        private var videoStart = Long.MIN_VALUE // PTS of the first sync sample
        private var pmtPid = -1
        private var lastPmt: ByteArray? = null
        private var programChecked = false
        private val pidTrack = HashMap<Int, Track>()
        private val pidHandler = HashMap<Int, Handler>()
        private val sections = HashMap<Int, Bytes>()
        private val pes = HashMap<Int, Bytes>()

        init {
            write(ftyp())
            mdatStart = pos
            write(byteArrayOf(0, 0, 0, 1, 'm'.code.toByte(), 'd'.code.toByte(), 'a'.code.toByte(), 't'.code.toByte(), 0, 0, 0, 0, 0, 0, 0, 0))
        }

        private fun write(b: ByteArray, off: Int = 0, len: Int = b.size) { out.write(b, off, len); pos += len }

        fun writeSample(track: Track, data: ByteArray, len: Int, dts: Long, pts: Long, sync: Boolean) {
            val offset = pos
            write(data, 0, len)
            track.add(offset, len, dts, pts, sync)
            val end = pts + track.duration(track.count - 1).coerceAtLeast(0)
            if (end > track.endPts) track.endPts = end
        }

        // ---- TS packets -> PSI / PES

        fun run(input: BufferedInputStream, cancelled: () -> Boolean) {
            // Whole packets only, on one continuous clock (also for files recorded before that fix).
            val timeline = TsTimeline()
            val chunk = ByteArray(188 * 1024)
            while (true) {
                val read = input.read(chunk)
                if (read < 0) break
                val packets = timeline.process(chunk, read)
                var at = 0
                while (at + 188 <= packets.size) {
                    packet(packets, at)
                    at += 188
                }
                if (cancelled()) throw InterruptedIOException("Cancelled")
            }
            for ((pid, buf) in pes) if (buf.size > 0) pesDone(pid, buf)
            pidHandler.values.forEach { it.end() }
        }

        private fun packet(p: ByteArray, base: Int) {
            val pid = ((p[base + 1].toInt() and 0x1F) shl 8) or (p[base + 2].toInt() and 0xFF)
            val start = (p[base + 1].toInt() and 0x40) != 0
            val control = (p[base + 3].toInt() shr 4) and 3
            if (control and 1 == 0) return
            var off = 4
            if (control and 2 != 0) off += 1 + (p[base + 4].toInt() and 0xFF)
            if (off >= 188) return
            when {
                pid == 0 || pid == pmtPid -> psi(pid, p, base, off, start)
                pidHandler.containsKey(pid) -> {
                    val buf = pes.getOrPut(pid) { Bytes(64 * 1024) }
                    if (start) {
                        if (buf.size > 0) pesDone(pid, buf)
                        buf.clear()
                    } else if (buf.size == 0) {
                        return // joined mid-PES
                    }
                    buf.add(p, base + off, 188 - off)
                }
            }
        }

        private fun psi(pid: Int, p: ByteArray, base: Int, off: Int, start: Boolean) {
            val buf = sections.getOrPut(pid) { Bytes(1024) }
            if (start) {
                buf.clear()
                val pointer = p[base + off].toInt() and 0xFF
                if (off + 1 + pointer >= 188) return
                buf.add(p, base + off + 1 + pointer, 188 - off - 1 - pointer)
            } else if (buf.size > 0) {
                buf.add(p, base + off, 188 - off)
            } else return
            if (buf.size < 3) return
            val length = ((buf.data[1].toInt() and 0x0F) shl 8) or (buf.data[2].toInt() and 0xFF)
            if (buf.size < 3 + length) return
            val section = buf.data.copyOf(3 + length)
            buf.clear()
            if (pid == 0) pat(section) else pmt(section)
        }

        private fun pat(s: ByteArray) {
            if (s[0].toInt() != 0) return
            val end = s.size - 4
            var i = 8
            while (i + 4 <= end) {
                val program = ((s[i].toInt() and 0xFF) shl 8) or (s[i + 1].toInt() and 0xFF)
                val pid = ((s[i + 2].toInt() and 0x1F) shl 8) or (s[i + 3].toInt() and 0xFF)
                if (program != 0) { pmtPid = pid; return }
                i += 4
            }
        }

        private fun pmt(s: ByteArray) {
            if (s[0].toInt() != 2) return
            if (lastPmt?.contentEquals(s) == true) return // sent again and again: nothing changed
            lastPmt = s
            val end = s.size - 4
            val infoLength = ((s[10].toInt() and 0x0F) shl 8) or (s[11].toInt() and 0xFF)
            var i = 12 + infoLength
            val list = ArrayList<Elementary>()
            while (i + 5 <= end) {
                val type = s[i].toInt() and 0xFF
                val pid = ((s[i + 1].toInt() and 0x1F) shl 8) or (s[i + 2].toInt() and 0xFF)
                val esLength = ((s[i + 3].toInt() and 0x0F) shl 8) or (s[i + 4].toInt() and 0xFF)
                var language: String? = null
                var descriptorCodec: Codec? = null
                var d = i + 5
                val dEnd = minOf(d + esLength, end)
                while (d + 2 <= dEnd) {
                    val tag = s[d].toInt() and 0xFF
                    val len = s[d + 1].toInt() and 0xFF
                    if (d + 2 + len > dEnd) break
                    when (tag) {
                        0x0A -> if (len >= 3) language = String(s, d + 2, 3, Charsets.ISO_8859_1).lowercase().takeIf { l -> l.all { it in 'a'..'z' } }
                        0x6A -> descriptorCodec = Codec.AC3
                        0x7A -> descriptorCodec = Codec.EAC3
                        0x05 -> if (len >= 4) when (String(s, d + 2, 4, Charsets.ISO_8859_1)) {
                            "AC-3" -> descriptorCodec = Codec.AC3
                            "EAC3" -> descriptorCodec = Codec.EAC3
                        }
                    }
                    d += 2 + len
                }
                val (codec, kind) = when (type) {
                    0x1B -> Codec.H264 to VIDEO
                    0x24 -> Codec.H265 to VIDEO
                    0x01, 0x02, 0x10, 0x42, 0xEA -> null to VIDEO // MPEG-1/2, MPEG-4 part 2, AVS, VC-1
                    0x0F -> Codec.AAC to AUDIO
                    0x81 -> Codec.AC3 to AUDIO
                    0x87 -> Codec.EAC3 to AUDIO
                    0x03, 0x04, 0x11 -> null to AUDIO // MPEG audio (MP2/MP3), AAC LATM
                    0x06 -> if (descriptorCodec != null) descriptorCodec to AUDIO else null to 0
                    else -> null to 0
                }
                if (kind != 0) list += Elementary(pid, type, codec, kind, language)
                i += 5 + esLength
            }
            assign(list)
        }

        /** Maps the program's streams onto MP4 tracks (again if the program changes mid-recording). */
        private fun assign(list: List<Elementary>) {
            val videos = list.filter { it.kind == VIDEO }
            val audios = list.filter { it.kind == AUDIO }
            if (!programChecked) {
                programChecked = true
                if (videos.isNotEmpty() && videos.none { it.codec != null }) {
                    throw Unsupported("This channel's video format can't go into MP4 without re-encoding")
                }
                if (audios.isNotEmpty() && audios.none { it.codec != null }) {
                    throw Unsupported("This channel's audio format can't go into MP4 without re-encoding")
                }
                if (videos.none { it.codec != null } && audios.none { it.codec != null }) {
                    throw Unsupported("Nothing in this recording can go into MP4")
                }
            }
            val seen = HashSet<Int>()
            val used = HashSet<Track>()
            videos.firstOrNull { it.codec != null }?.let { e ->
                val v = video ?: newTrack(VIDEO, e.codec!!, null).also { video = it }
                if (v.codec == e.codec) map(e.pid, v, e)
                seen += e.pid
                used += v
            }
            for (e in audios) {
                val codec = e.codec ?: continue
                val t = tracks.firstOrNull { it.kind == AUDIO && it.codec == codec && it.language == e.language && it !in used }
                    ?: newTrack(AUDIO, codec, e.language)
                used += t
                map(e.pid, t, e)
                seen += e.pid
            }
            (pidTrack.keys - seen).toList().forEach { pid ->
                pidTrack.remove(pid)
                pidHandler.remove(pid)?.end()
                pes.remove(pid)
            }
        }

        private fun map(pid: Int, track: Track, e: Elementary) {
            if (pidTrack[pid] === track) return
            pidHandler.remove(pid)?.end()
            pidTrack[pid] = track
            pidHandler[pid] = if (track.kind == VIDEO) VideoHandler(track) else AudioHandler(track)
            pes.remove(pid)
        }

        private fun newTrack(kind: Int, codec: Codec, language: String?) =
            Track(tracks.size + 1, kind, codec, language).also { tracks += it }

        // ---- PES

        private fun pesDone(pid: Int, buf: Bytes) {
            val h = pidHandler[pid] ?: return
            val b = buf.data
            if (buf.size < 9 || b[0].toInt() != 0 || b[1].toInt() != 0 || b[2].toInt() != 1) return
            val flags = (b[7].toInt() and 0xFF) shr 6
            val headerEnd = 9 + (b[8].toInt() and 0xFF)
            if (headerEnd > buf.size) return
            var pts = -1L
            var dts = -1L
            if (flags >= 2 && buf.size >= 14) pts = readTs(b, 9)
            if (flags == 3 && buf.size >= 19) dts = readTs(b, 14)
            h.pes(b, headerEnd, buf.size - headerEnd, pts, if (dts >= 0) dts else pts)
        }

        private fun readTs(b: ByteArray, at: Int): Long =
            (((b[at].toInt() shr 1) and 7).toLong() shl 30) or ((b[at + 1].toLong() and 0xFF) shl 22) or
                (((b[at + 2].toInt() and 0xFF) shr 1).toLong() shl 15) or ((b[at + 3].toLong() and 0xFF) shl 7) or
                ((b[at + 4].toInt() and 0xFF) shr 1).toLong()

        private abstract inner class Handler {
            abstract fun pes(b: ByteArray, off: Int, len: Int, pts: Long, dts: Long)
            open fun end() {}
        }

        // ---- Video: one access unit per PES with a timestamp

        private inner class VideoHandler(val track: Track) : Handler() {
            private val au = Bytes(256 * 1024)
            private var auPts = -1L
            private var auDts = -1L
            private val sample = Bytes(256 * 1024)
            private val dtsClock = Unwrapper()
            private val hevc = track.codec == Codec.H265

            override fun pes(b: ByteArray, off: Int, len: Int, pts: Long, dts: Long) {
                if (pts >= 0) {
                    flush()
                    auPts = pts
                    auDts = dts
                }
                if (auPts >= 0) au.add(b, off, len)
            }

            override fun end() = flush()

            private fun flush() {
                if (au.size == 0 || auPts < 0) { au.clear(); return }
                sample.clear()
                var sync = false
                var slice = false
                val captions = ArrayList<Byte>(0)
                forEachNal(au.data, au.size) { s, e ->
                    if (e <= s) return@forEachNal
                    val type = if (hevc) (au.data[s].toInt() shr 1) and 0x3F else au.data[s].toInt() and 0x1F
                    val keep: Boolean
                    if (hevc) {
                        keep = type != 35 && type != 38
                        when (type) {
                            32 -> if (track.vps == null) track.vps = au.data.copyOfRange(s, e)
                            33 -> if (track.sps == null) track.sps = au.data.copyOfRange(s, e)
                            34 -> if (track.pps == null) track.pps = au.data.copyOfRange(s, e)
                            39 -> seiCaptions(au.data, s + 2, e, captions)
                        }
                        if (type in 16..23) sync = true
                        if (type < 32) slice = true
                    } else {
                        keep = type != 9 && type != 12
                        when (type) {
                            7 -> if (track.sps == null) track.sps = au.data.copyOfRange(s, e)
                            8 -> if (track.pps == null) track.pps = au.data.copyOfRange(s, e)
                            6 -> seiCaptions(au.data, s + 1, e, captions)
                            5 -> sync = true
                            1 -> if (!slice && isIntraSlice(au.data, s + 1, e)) sync = true
                        }
                        if (type == 1 || type == 5) slice = true
                    }
                    if (keep) {
                        sample.addInt(e - s)
                        sample.add(au.data, s, e - s)
                    }
                }
                val rawPts = auPts
                val rawDts = auDts
                au.clear()
                auPts = -1
                if (!slice || sample.size == 0) return
                val dts = dtsClock.unwrap(rawDts)
                val pts = dts + diff33(rawPts, rawDts)
                if (videoStart == Long.MIN_VALUE) {
                    val ready = track.sps != null && track.pps != null && (!hevc || track.vps != null)
                    if (!sync || !ready) return // wait for a picture that can be decoded
                    videoStart = pts
                }
                if (pts < videoStart && track.count < 8) return // leading pictures from before the start
                if (track.config == null) track.config = if (hevc) hvcC(track) else avcC(track)
                writeSample(track, sample.data, sample.size, dts, pts, sync)
                if (captions.isNotEmpty()) captionData += pts to captions.toByteArray()
            }
        }

        // ---- Audio: frames split out of the PES data

        private inner class AudioHandler(val track: Track) : Handler() {
            private val buf = Bytes(64 * 1024)
            private var markOffset = -1
            private var markPts = -1L
            private var time = Double.NaN
            private val clock = Unwrapper()
            private val pending = Bytes(16 * 1024) // E-AC-3: an independent frame plus its dependent ones
            private var pendingTime = 0L

            override fun pes(b: ByteArray, off: Int, len: Int, pts: Long, dts: Long) {
                if (pts >= 0) {
                    markOffset = buf.size
                    markPts = clock.unwrap(pts)
                }
                buf.add(b, off, len)
                frames()
            }

            override fun end() {
                if (pending.size > 0) emit(pending, pendingTime)
                pending.clear()
            }

            private fun frames() {
                var i = 0
                while (true) {
                    if (i >= buf.size) break
                    val info = frameAt(buf.data, i, buf.size - i)
                    if (info === NEED_MORE) break
                    if (info === NOT_A_FRAME) { i++; continue }
                    val length = info.length
                    if (markOffset in 0..i) {
                        time = markPts.toDouble()
                        markOffset = -1
                    }
                    if (!time.isNaN()) frame(buf.data, i, length, info, time.toLong())
                    if (!time.isNaN()) time += info.samples * HZ.toDouble() / info.rate
                    i += length
                }
                if (i > 0) {
                    buf.dropFront(i)
                    if (markOffset >= 0) markOffset = (markOffset - i).coerceAtLeast(0)
                }
                if (buf.size > 1 shl 20) buf.clear() // not audio we understand: don't grow forever
            }

            private fun frameAt(b: ByteArray, at: Int, available: Int): Frame = when (track.codec) {
                Codec.AAC -> adts(b, at, available)
                Codec.AC3, Codec.EAC3 -> dolby(b, at, available)
                else -> NOT_A_FRAME
            }

            private fun frame(b: ByteArray, at: Int, length: Int, info: Frame, t: Long) {
                if (track.config == null) {
                    track.sampleRate = info.rate
                    track.channels = info.channels
                    track.config = info.config(b, at)
                }
                when (track.codec) {
                    Codec.AAC -> {
                        val header = info.header
                        pending.clear(); pending.add(b, at + header, length - header)
                        emit(pending, t); pending.clear()
                    }
                    Codec.EAC3 -> {
                        if (info.dependent && pending.size > 0) {
                            pending.add(b, at, length)
                        } else {
                            if (pending.size > 0) emit(pending, pendingTime)
                            pending.clear(); pending.add(b, at, length); pendingTime = t
                        }
                    }
                    else -> { pending.clear(); pending.add(b, at, length); emit(pending, t); pending.clear() }
                }
            }

            private fun emit(data: Bytes, t: Long) {
                if (videoStart == Long.MIN_VALUE && video != null) return // the picture hasn't started yet
                if (video != null && t < videoStart - HZ) return
                writeSample(track, data.data, data.size, t, t, true)
            }
        }

        // ---- Finishing: captions, then the index

        fun finish() {
            if (captionData.isNotEmpty() && videoStart != Long.MIN_VALUE) {
                val cc = newTrack(TEXT, Codec.CEA608, null)
                captions = cc
                captionData.sortBy { it.first }
                var last = Long.MIN_VALUE
                val box = Bytes(256)
                for ((t, pairs) in captionData) {
                    if (t < videoStart || t == last) continue
                    last = t
                    box.clear(); box.addInt(8 + pairs.size); box.add("cdat".toByteArray(), 0, 4); box.add(pairs, 0, pairs.size)
                    writeSample(cc, box.data, box.size, t, t, true)
                }
            }
            out.flush()
            val written = tracks.filter { it.count > 0 && it.config != null || it.kind == TEXT && it.count > 0 }
            if (written.none { it.kind != TEXT }) throw Unsupported("Nothing in this recording could be converted")
            val mdatSize = pos - mdatStart
            write(moov(written))
            out.flush()
            out.close()
            RandomAccessFile(file, "rw").use { raf ->
                raf.seek(mdatStart + 8)
                raf.writeLong(mdatSize)
            }
        }

        override fun close() {
            runCatching { out.close() }
        }

        private fun moov(list: List<Track>): ByteArray {
            val start = if (videoStart != Long.MIN_VALUE) videoStart else list.minOf { it.minPts }
            var movieDuration = 0L
            val traks = list.map { t ->
                val first = maxOf(t.minPts, start)
                val empty = (t.minPts - start).coerceAtLeast(0)
                val mediaTime = first - t.dts[0]
                val span = (t.endPts - first).coerceAtLeast(1)
                movieDuration = maxOf(movieDuration, empty + span)
                trak(t, empty, mediaTime, span)
            }
            return box("moov") {
                full("mvhd", 1, 0) {
                    long(0); long(0); int(HZ.toInt()); long(movieDuration)
                    int(0x00010000); short(0x0100); zeros(10); matrix(); zeros(24); int(list.maxOf { it.id } + 1)
                }
                traks.forEach { raw(it) }
            }
        }

        private fun trak(t: Track, empty: Long, mediaTime: Long, span: Long): ByteArray {
            val mediaDuration = t.dts[t.count - 1] + t.duration(t.count - 1) - t.dts[0]
            return box("trak") {
                full("tkhd", 1, 3) {
                    long(0); long(0); int(t.id); int(0); long(empty + span); zeros(8)
                    short(0); short(if (t.kind == AUDIO) 1 else 0); short(if (t.kind == AUDIO) 0x0100 else 0); short(0)
                    matrix(); int(t.width shl 16); int(t.height shl 16)
                }
                box("edts") {
                    full("elst", 1, 0) {
                        int(if (empty > 0) 2 else 1)
                        if (empty > 0) { long(empty); long(-1); int(0x00010000) }
                        long(span); long(mediaTime); int(0x00010000)
                    }
                }
                box("mdia") {
                    full("mdhd", 1, 0) {
                        long(0); long(0); int(HZ.toInt()); long(mediaDuration)
                        short(packLanguage(t.language)); short(0)
                    }
                    full("hdlr", 0, 0) {
                        int(0)
                        str(when (t.kind) { VIDEO -> "vide"; AUDIO -> "soun"; else -> "clcp" })
                        zeros(12)
                        raw((when (t.kind) { VIDEO -> "Video"; AUDIO -> "Sound"; else -> "Closed captions" } + "\u0000").toByteArray())
                    }
                    box("minf") {
                        when (t.kind) {
                            VIDEO -> full("vmhd", 0, 1) { zeros(8) }
                            AUDIO -> full("smhd", 0, 0) { zeros(4) }
                            else -> full("nmhd", 0, 0) {}
                        }
                        box("dinf") { full("dref", 0, 0) { int(1); full("url ", 0, 1) {} } }
                        box("stbl") { stbl(t) }
                    }
                }
            }
        }

        private fun BoxWriter.stbl(t: Track) {
            full("stsd", 0, 0) {
                int(1)
                when (t.codec) {
                    Codec.H264, Codec.H265 -> box(if (t.codec == Codec.H264) "avc1" else "hev1") {
                        zeros(6); short(1); zeros(16); short(t.width); short(t.height)
                        int(0x00480000); int(0x00480000); int(0); short(1); zeros(32); short(0x18); short(-1)
                        box(if (t.codec == Codec.H264) "avcC" else "hvcC") { raw(t.config!!) }
                    }
                    Codec.AAC -> audioEntry("mp4a", t) {
                        full("esds", 0, 0) { raw(esds(t.config!!)) }
                    }
                    Codec.AC3 -> audioEntry("ac-3", t) { box("dac3") { raw(t.config!!) } }
                    Codec.EAC3 -> audioEntry("ec-3", t) { box("dec3") { raw(t.config!!) } }
                    Codec.CEA608 -> box("c608") { zeros(6); short(1) }
                }
            }
            // Decoding times: durations, run-length coded
            full("stts", 0, 0) {
                val runs = ArrayList<Long>()
                var i = 0
                while (i < t.count) {
                    val d = t.duration(i).coerceIn(1, Int.MAX_VALUE.toLong())
                    var n = 1
                    while (i + n < t.count && t.duration(i + n).coerceIn(1, Int.MAX_VALUE.toLong()) == d) n++
                    runs += (n.toLong() shl 32) or d
                    i += n
                }
                int(runs.size); runs.forEach { int((it ushr 32).toInt()); int(it.toInt()) }
            }
            if ((0 until t.count).any { t.ctsOffset[it] != 0 }) full("ctts", 0, 0) {
                val runs = ArrayList<Long>()
                var i = 0
                while (i < t.count) {
                    val o = t.ctsOffset[i]
                    var n = 1
                    while (i + n < t.count && t.ctsOffset[i + n] == o) n++
                    runs += (n.toLong() shl 32) or (o.toLong() and 0xFFFFFFFFL)
                    i += n
                }
                int(runs.size); runs.forEach { int((it ushr 32).toInt()); int(it.toInt()) }
            }
            if (t.kind == VIDEO) full("stss", 0, 0) {
                int(t.syncs.size); for (i in 0 until t.syncs.size) int(t.syncs[i])
            }
            full("stsc", 0, 0) {
                val entries = ArrayList<IntArray>()
                for (c in 0 until t.chunkCounts.size) {
                    if (entries.isEmpty() || entries.last()[1] != t.chunkCounts[c]) entries += intArrayOf(c + 1, t.chunkCounts[c])
                }
                int(entries.size); entries.forEach { int(it[0]); int(it[1]); int(1) }
            }
            full("stsz", 0, 0) { int(0); int(t.count); for (i in 0 until t.count) int(t.sizes[i]) }
            full("co64", 0, 0) { int(t.chunkOffsets.size); for (i in 0 until t.chunkOffsets.size) long(t.chunkOffsets[i]) }
        }

        private fun BoxWriter.audioEntry(type: String, t: Track, extra: BoxWriter.() -> Unit) = box(type) {
            zeros(6); short(1); zeros(8)
            short(if (t.codec == Codec.AAC) t.channels.coerceIn(1, 8) else 2); short(16); short(0); short(0)
            int(if (t.sampleRate < 65536) t.sampleRate shl 16 else 0)
            extra()
        }

        private fun ftyp(): ByteArray = box("ftyp") { str("isom"); int(0x200); str("isom"); str("iso2"); str("avc1"); str("mp41") }
    }

    // ---- NAL units ------------------------------------------------------------------------------

    /** Calls [block] with the start and end of each NAL unit in Annex-B data. */
    internal inline fun forEachNal(b: ByteArray, size: Int, block: (start: Int, end: Int) -> Unit) {
        var i = 0
        var start = -1
        while (i + 2 < size) {
            if (b[i + 2].toInt() and 0xFF > 1) { i += 3; continue }
            if (b[i].toInt() == 0 && b[i + 1].toInt() == 0 && b[i + 2].toInt() == 1) {
                if (start >= 0) {
                    var end = i
                    while (end > start && b[end - 1].toInt() == 0) end--
                    block(start, end)
                }
                start = i + 3
                i += 3
            } else {
                i++
            }
        }
        if (start in 0 until size) block(start, size)
    }

    /** NAL payload with the emulation-prevention bytes (00 00 03) taken out. */
    internal fun unescape(b: ByteArray, from: Int, to: Int): ByteArray {
        val out = ByteArray(to - from)
        var n = 0
        var zeros = 0
        for (i in from until to) {
            val v = b[i].toInt() and 0xFF
            if (zeros >= 2 && v == 3) { zeros = 0; continue }
            out[n++] = v.toByte()
            zeros = if (v == 0) zeros + 1 else 0
        }
        return out.copyOf(n)
    }

    internal class Bits(private val b: ByteArray, private var pos: Int = 0) {
        fun bit(): Int {
            val byte = pos shr 3
            if (byte >= b.size) throw IOException("Truncated header")
            val v = (b[byte].toInt() shr (7 - (pos and 7))) and 1
            pos++
            return v
        }
        fun bits(n: Int): Int { var v = 0; repeat(n) { v = (v shl 1) or bit() }; return v }
        fun skip(n: Int) { pos += n }
        fun ue(): Int {
            var zeros = 0
            while (bit() == 0) { zeros++; if (zeros > 31) throw IOException("Bad header") }
            return ((1L shl zeros) - 1 + bits(zeros).toLong()).toInt()
        }
        fun se(): Int { val v = ue(); return if (v and 1 == 1) (v + 1) / 2 else -(v / 2) }
    }

    /** True if an H.264 slice (non-IDR) is an I slice. */
    private fun isIntraSlice(b: ByteArray, from: Int, to: Int): Boolean = runCatching {
        val r = Bits(unescape(b, from, minOf(to, from + 16)))
        r.ue() // first_mb_in_slice
        val type = r.ue() % 5
        type == 2 || type == 4
    }.getOrDefault(false)

    /** CEA-608 field-1 byte pairs from an SEI NAL (ATSC A/53 "GA94" user data). */
    internal fun seiCaptions(b: ByteArray, from: Int, to: Int, out: MutableList<Byte>) {
        val s = unescape(b, from, to)
        var i = 0
        while (i + 2 <= s.size) {
            if (s[i].toInt() and 0xFF == 0x80 && i + 1 == s.size) break // rbsp trailing bits
            var type = 0
            while (i < s.size && s[i].toInt() and 0xFF == 0xFF) { type += 255; i++ }
            if (i >= s.size) return
            type += s[i++].toInt() and 0xFF
            var size = 0
            while (i < s.size && s[i].toInt() and 0xFF == 0xFF) { size += 255; i++ }
            if (i >= s.size) return
            size += s[i++].toInt() and 0xFF
            if (i + size > s.size) return
            if (type == 4 && size >= 10) {
                var p = i
                val country = s[p++].toInt() and 0xFF
                if (country == 0xB5) {
                    val provider = ((s[p].toInt() and 0xFF) shl 8) or (s[p + 1].toInt() and 0xFF); p += 2
                    if (provider == 0x31 && p + 6 <= i + size &&
                        s[p].toInt() == 'G'.code && s[p + 1].toInt() == 'A'.code && s[p + 2].toInt() == '9'.code && s[p + 3].toInt() == '4'.code &&
                        s[p + 4].toInt() == 3
                    ) {
                        p += 5
                        val count = s[p].toInt() and 0x1F
                        p += 2 // flags/cc_count, em_data
                        repeat(count) {
                            if (p + 3 > i + size) return@repeat
                            val head = s[p].toInt() and 0xFF
                            val valid = head and 0x04 != 0
                            val field1 = head and 0x03 == 0
                            val b1 = s[p + 1]
                            val b2 = s[p + 2]
                            if (valid && field1 && ((b1.toInt() and 0x7F) != 0 || (b2.toInt() and 0x7F) != 0)) { out += b1; out += b2 }
                            p += 3
                        }
                    }
                }
            }
            i += size
        }
    }

    private fun avcC(t: Track): ByteArray {
        val sps = t.sps ?: throw Unsupported("No SPS")
        val pps = t.pps ?: throw Unsupported("No PPS")
        val size = avcSize(unescape(sps, 1, sps.size))
        t.width = size[0]
        t.height = size[1]
        val o = ByteArrayOutputStream()
        o.write(1); o.write(sps[1].toInt()); o.write(sps[2].toInt()); o.write(sps[3].toInt())
        o.write(0xFF); o.write(0xE1)
        o.write(sps.size shr 8); o.write(sps.size); o.write(sps)
        o.write(1); o.write(pps.size shr 8); o.write(pps.size); o.write(pps)
        return o.toByteArray()
    }

    /** Picture width and height from an H.264 SPS (after the NAL header, emulation bytes removed). */
    internal fun avcSize(s: ByteArray): IntArray {
        val r = Bits(s)
        val profile = r.bits(8)
        r.skip(16) // constraints, level
        r.ue()
        var chroma = 1
        if (profile in setOf(100, 110, 122, 244, 44, 83, 86, 118, 128, 138, 139, 134, 135)) {
            chroma = r.ue()
            if (chroma == 3) r.skip(1)
            r.ue(); r.ue(); r.skip(1)
            if (r.bit() == 1) {
                for (i in 0 until if (chroma != 3) 8 else 12) {
                    if (r.bit() == 1) {
                        var last = 8; var next = 8
                        for (j in 0 until if (i < 6) 16 else 64) {
                            if (next != 0) next = (last + r.se() + 256) % 256
                            last = if (next == 0) last else next
                        }
                    }
                }
            }
        }
        r.ue() // log2_max_frame_num
        when (r.ue()) {
            0 -> r.ue()
            1 -> { r.skip(1); r.se(); r.se(); repeat(r.ue()) { r.se() } }
        }
        r.ue(); r.skip(1)
        val w = r.ue() + 1
        val h = r.ue() + 1
        val frameMbsOnly = r.bit()
        if (frameMbsOnly == 0) r.skip(1)
        r.skip(1)
        var width = w * 16
        var height = (2 - frameMbsOnly) * h * 16
        if (r.bit() == 1) {
            val l = r.ue(); val rr = r.ue(); val tp = r.ue(); val bt = r.ue()
            val cropX = if (chroma == 1 || chroma == 2) 2 else 1
            val cropY = (if (chroma == 1) 2 else 1) * (2 - frameMbsOnly)
            width -= cropX * (l + rr)
            height -= cropY * (tp + bt)
        }
        return intArrayOf(width, height)
    }

    private fun hvcC(t: Track): ByteArray {
        val vps = t.vps ?: throw Unsupported("No VPS")
        val sps = t.sps ?: throw Unsupported("No SPS")
        val pps = t.pps ?: throw Unsupported("No PPS")
        val rbsp = unescape(sps, 2, sps.size)
        val r = Bits(rbsp)
        r.skip(4)
        val maxSub = r.bits(3)
        r.skip(1)
        val ptl = rbsp.copyOfRange(1, 13)
        r.skip(96)
        val subProfile = IntArray(maxSub); val subLevel = IntArray(maxSub)
        for (i in 0 until maxSub) { subProfile[i] = r.bit(); subLevel[i] = r.bit() }
        if (maxSub > 0) r.skip(2 * (8 - maxSub))
        for (i in 0 until maxSub) { if (subProfile[i] == 1) r.skip(88); if (subLevel[i] == 1) r.skip(8) }
        r.ue()
        val chroma = r.ue()
        if (chroma == 3) r.skip(1)
        var width = r.ue()
        var height = r.ue()
        if (r.bit() == 1) {
            val l = r.ue(); val rr = r.ue(); val tp = r.ue(); val bt = r.ue()
            val subW = if (chroma == 1 || chroma == 2) 2 else 1
            val subH = if (chroma == 1) 2 else 1
            width -= subW * (l + rr)
            height -= subH * (tp + bt)
        }
        val depthLuma = r.ue()
        val depthChroma = r.ue()
        t.width = width
        t.height = height
        val o = ByteArrayOutputStream()
        o.write(1)
        o.write(ptl, 0, 12)
        o.write(0xF0); o.write(0x00); o.write(0xFC)
        o.write(0xFC or (chroma and 3)); o.write(0xF8 or (depthLuma and 7)); o.write(0xF8 or (depthChroma and 7))
        o.write(0); o.write(0)
        o.write(((maxSub + 1) shl 3) or 0x03)
        o.write(3)
        for ((type, nal) in listOf(32 to vps, 33 to sps, 34 to pps)) {
            o.write(0x80 or type); o.write(0); o.write(1)
            o.write(nal.size shr 8); o.write(nal.size); o.write(nal)
        }
        return o.toByteArray()
    }

    // ---- Audio frames ---------------------------------------------------------------------------

    private open class Frame(
        val length: Int,
        val samples: Int,
        val rate: Int,
        val channels: Int,
        val header: Int = 0,
        val dependent: Boolean = false,
        val config: (ByteArray, Int) -> ByteArray = { _, _ -> ByteArray(0) },
    ) {
    }

    private val NEED_MORE = Frame(0, 0, 1, 0)
    private val NOT_A_FRAME = Frame(0, 0, 1, 0)

    private val AAC_RATES = intArrayOf(96000, 88200, 64000, 48000, 44100, 32000, 24000, 22050, 16000, 12000, 11025, 8000, 7350)

    private fun adts(b: ByteArray, at: Int, available: Int): Frame {
        if (available < 7) return NEED_MORE
        if (b[at].toInt() and 0xFF != 0xFF || b[at + 1].toInt() and 0xF6 != 0xF0) return NOT_A_FRAME
        val protectionAbsent = b[at + 1].toInt() and 1
        val profile = (b[at + 2].toInt() shr 6) and 3
        val rateIndex = (b[at + 2].toInt() shr 2) and 0xF
        val channels = ((b[at + 2].toInt() and 1) shl 2) or ((b[at + 3].toInt() shr 6) and 3)
        val length = ((b[at + 3].toInt() and 3) shl 11) or ((b[at + 4].toInt() and 0xFF) shl 3) or ((b[at + 5].toInt() and 0xFF) shr 5)
        val header = if (protectionAbsent == 1) 7 else 9
        if (rateIndex >= AAC_RATES.size || length <= header) return NOT_A_FRAME
        if (available < length) return NEED_MORE
        // The next frame should start right after; if it's there and isn't a sync word, this wasn't a frame.
        if (available >= length + 2 && (b[at + length].toInt() and 0xFF != 0xFF || b[at + length + 1].toInt() and 0xF6 != 0xF0)) return NOT_A_FRAME
        val rate = AAC_RATES[rateIndex]
        return Frame(length, 1024, rate, if (channels == 0) 2 else if (channels == 7) 8 else channels, header, config = { _, _ ->
            val asc = ((profile + 1) shl 11) or (rateIndex shl 7) or (channels shl 3)
            byteArrayOf((asc shr 8).toByte(), asc.toByte())
        })
    }

    private val AC3_SIZES = arrayOf(
        intArrayOf(64, 64, 80, 80, 96, 96, 112, 112, 128, 128, 160, 160, 192, 192, 224, 224, 256, 256, 320, 320, 384, 384, 448, 448, 512, 512, 640, 640, 768, 768, 896, 896, 1024, 1024, 1152, 1152, 1280, 1280),
        intArrayOf(69, 70, 87, 88, 104, 105, 121, 122, 139, 140, 174, 175, 208, 209, 243, 244, 278, 279, 348, 349, 417, 418, 487, 488, 557, 558, 696, 697, 835, 836, 975, 976, 1114, 1115, 1253, 1254, 1393, 1394),
        intArrayOf(96, 96, 120, 120, 144, 144, 168, 168, 192, 192, 240, 240, 288, 288, 336, 336, 384, 384, 480, 480, 576, 576, 672, 672, 768, 768, 960, 960, 1152, 1152, 1344, 1344, 1536, 1536, 1728, 1728, 1920, 1920),
    )
    private val AC3_RATES = intArrayOf(48000, 44100, 32000)
    private val AC3_CHANNELS = intArrayOf(2, 1, 2, 3, 3, 4, 4, 5)

    private fun dolby(b: ByteArray, at: Int, available: Int): Frame {
        if (available < 8) return NEED_MORE
        if (b[at].toInt() and 0xFF != 0x0B || b[at + 1].toInt() and 0xFF != 0x77) return NOT_A_FRAME
        val bsid = (b[at + 5].toInt() and 0xFF) shr 3
        val frame: Frame = if (bsid <= 10) {
            val fscod = (b[at + 4].toInt() and 0xFF) shr 6
            val frmsizecod = b[at + 4].toInt() and 0x3F
            if (fscod == 3 || frmsizecod >= 38) return NOT_A_FRAME
            val length = AC3_SIZES[fscod][frmsizecod] * 2
            val r = Bits(b.copyOfRange(at + 5, at + 8))
            r.skip(5)
            val bsmod = r.bits(3)
            val acmod = r.bits(3)
            if (acmod and 1 != 0 && acmod != 1) r.skip(2)
            if (acmod and 4 != 0) r.skip(2)
            if (acmod == 2) r.skip(2)
            val lfe = r.bit()
            Frame(length, 1536, AC3_RATES[fscod], AC3_CHANNELS[acmod] + lfe, config = { _, _ ->
                val v = (fscod shl 22) or (bsid shl 17) or (bsmod shl 14) or (acmod shl 11) or (lfe shl 10) or ((frmsizecod shr 1) shl 5)
                byteArrayOf((v shr 16).toByte(), (v shr 8).toByte(), v.toByte())
            })
        } else if (bsid in 11..16) {
            val strmtyp = (b[at + 2].toInt() and 0xFF) shr 6
            val frmsiz = ((b[at + 2].toInt() and 0x07) shl 8) or (b[at + 3].toInt() and 0xFF)
            val length = (frmsiz + 1) * 2
            val fscod = (b[at + 4].toInt() and 0xFF) shr 6
            val code2 = (b[at + 4].toInt() shr 4) and 3
            val rate = if (fscod == 3) intArrayOf(24000, 22050, 16000, 0)[code2] else AC3_RATES[fscod]
            if (rate == 0) return NOT_A_FRAME
            val blocks = if (fscod == 3) 6 else intArrayOf(1, 2, 3, 6)[code2]
            val acmod = (b[at + 4].toInt() shr 1) and 7
            val lfe = b[at + 4].toInt() and 1
            Frame(length, 256 * blocks, rate, AC3_CHANNELS[acmod] + lfe, dependent = strmtyp == 1, config = { _, _ ->
                val kbps = (length.toLong() * 8 * rate / (256 * blocks) / 1000).toInt().coerceIn(0, 8191)
                val f = if (fscod == 3) 3 else fscod
                byteArrayOf(
                    (kbps shr 5).toByte(), ((kbps and 0x1F) shl 3).toByte(), // data_rate, num_ind_sub = 0
                    ((f shl 6) or (bsid shl 1)).toByte(),
                    ((acmod shl 1) or lfe).toByte(), // asvc 0, bsmod 0
                    0, // num_dep_sub 0
                )
            })
        } else return NOT_A_FRAME
        if (frame.length < 8) return NOT_A_FRAME
        if (available < frame.length) return NEED_MORE
        if (available >= frame.length + 2 && (b[at + frame.length].toInt() and 0xFF != 0x0B || b[at + frame.length + 1].toInt() and 0xFF != 0x77)) return NOT_A_FRAME
        return frame
    }

    /** The esds payload (ES descriptor) for AAC with its AudioSpecificConfig. */
    private fun esds(asc: ByteArray): ByteArray {
        val dsi = byteArrayOf(0x05, asc.size.toByte()) + asc
        val dcd = byteArrayOf(0x04, (13 + dsi.size).toByte(), 0x40, 0x15, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0) + dsi
        val sl = byteArrayOf(0x06, 1, 2)
        return byteArrayOf(0x03, (3 + dcd.size + sl.size).toByte(), 0, 1, 0) + dcd + sl
    }

    private fun packLanguage(code: String?): Int {
        val l = code?.takeIf { it.length == 3 && it.all { c -> c in 'a'..'z' } } ?: "und"
        return ((l[0] - 0x60).code shl 10) or ((l[1] - 0x60).code shl 5) or (l[2] - 0x60).code
    }

    // ---- Box writing ----------------------------------------------------------------------------

    private class BoxWriter {
        val buf = ByteArrayOutputStream()
        private val d = DataOutputStream(buf)
        fun int(v: Int) = d.writeInt(v)
        fun long(v: Long) = d.writeLong(v)
        fun short(v: Int) = d.writeShort(v)
        fun str(s: String) = d.writeBytes(s)
        fun zeros(n: Int) = repeat(n) { d.write(0) }
        fun raw(b: ByteArray) = d.write(b)
        fun matrix() { int(0x00010000); int(0); int(0); int(0); int(0x00010000); int(0); int(0); int(0); int(0x40000000) }
        fun box(type: String, block: BoxWriter.() -> Unit) {
            val inner = BoxWriter().apply(block).buf.toByteArray()
            int(inner.size + 8); str(type); raw(inner)
        }
        fun full(type: String, version: Int, flags: Int, block: BoxWriter.() -> Unit) = box(type) {
            int((version shl 24) or flags); block()
        }
    }

    private fun box(type: String, block: BoxWriter.() -> Unit): ByteArray =
        BoxWriter().apply { box(type, block) }.buf.toByteArray()
}
