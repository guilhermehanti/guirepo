package com.plutotv

import java.util.concurrent.ConcurrentHashMap
import javax.crypto.Cipher
import javax.crypto.spec.IvParameterSpec
import javax.crypto.spec.SecretKeySpec
import kotlin.math.abs
import kotlin.math.roundToLong

/**
 * MPEG-TS timestamp rebaser & AES-128-CBC segment decryptor for Pluto TV VOD ranges.
 *
 * Some Pluto TV titles encode each ad-break-separated range as an independent file whose
 * MPEG-TS clock restarts near 1 second, causing seeks to freeze on players that expect a
 * single continuous timeline. This probes the first 64 KiB of each range and, only when
 * clocks restart (>30s drift), builds a RebasePlan that decrypts segments and shifts every
 * PTS, DTS, and PCR in 188-byte TS packets onto one continuous 90 kHz timeline.
 */
internal object PlutoTsRebaser {
    private const val TS_PACKET = 188
    private const val TS_SYNC: Byte = 0x47
    private const val PTS_MASK = (1L shl 33) - 1L
    private const val REBASE_THRESHOLD_TICKS = 30L * 90_000L
    const val PROBE_BYTES = 64 * 1024
    const val MAX_SEGMENT_BYTES = 64 * 1024 * 1024

    private val KEY_URI_RE = Regex("""URI="([^"]+)"""")
    private val KEY_IV_RE = Regex("""IV=0[xX]([0-9A-Fa-f]{1,32})""")

    data class SegmentRef(
        val url: String,
        val keyUrl: String,
        val iv: ByteArray,
        var shiftTicks: Long,
        val extinf: String,
        val group: Int
    )

    class KeyCache {
        private val cache = ConcurrentHashMap<String, ByteArray>()

        fun get(keyUrl: String, fetch: (String, Int, Boolean) -> ByteArray): ByteArray {
            cache[keyUrl]?.let { return it }
            val key = fetch(keyUrl, 64, false)
            require(key.size == 16) { "AES-128 key is not 16 bytes (${key.size})" }
            cache[keyUrl] = key
            return key
        }
    }

    class RebasePlan(
        val header: String,
        val segs: List<SegmentRef>,
        val fetch: (url: String, limit: Int, prefix: Boolean) -> ByteArray
    ) {
        fun render(id: String): String = buildString {
            append(header)
            for (i in segs.indices) {
                val s = segs[i]
                if (i > 0 && s.group != segs[i - 1].group) {
                    append("#EXT-X-DISCONTINUITY\n")
                }
                append(s.extinf).append('\n')
                append(id).append('/').append(i).append(".ts\n")
            }
            append("#EXT-X-ENDLIST\n")
        }

        fun fetchAndRebaseSegment(index: Int, keys: KeyCache): ByteArray {
            require(index in segs.indices) { "Segment index out of range: $index" }
            val s = segs[index]
            var data = fetch(s.url, MAX_SEGMENT_BYTES, false)
            if (s.keyUrl.isNotEmpty()) {
                val key = keys.get(s.keyUrl, fetch)
                data = decryptAes128(data, key, s.iv)
            }
            if (s.shiftTicks != 0L) {
                shiftTimestampsInPlace(data, s.shiftTicks)
            }
            return data
        }
    }

    fun parseTitlePlaylist(playlist: String): Pair<String, List<SegmentRef>> {
        val head = StringBuilder()
        val segs = mutableListOf<SegmentRef>()
        var key = ""
        var extinf = ""
        var group = 0

        for (rawLine in playlist.replace("\r\n", "\n").lineSequence()) {
            val line = rawLine.trim()
            when {
                line.isEmpty() || line == "#EXT-X-ENDLIST" -> Unit
                line.startsWith("#EXT-X-KEY:") -> key = line
                line == "#EXT-X-DISCONTINUITY" -> group++
                line.startsWith("#EXTINF:") -> extinf = line
                line.startsWith("#") -> {
                    if (segs.isEmpty()) head.append(line).append('\n')
                }
                else -> {
                    require(extinf.isNotEmpty()) { "Segment without #EXTINF duration" }
                    val curExtinf = extinf
                    extinf = ""
                    var keyUrl = ""
                    var iv = ByteArray(16)
                    if (key.isNotEmpty() && !key.contains("METHOD=NONE", ignoreCase = true)) {
                        val mUri = KEY_URI_RE.find(key) ?: error("AES key missing URI")
                        val mIv = KEY_IV_RE.find(key) ?: error("AES key missing IV")
                        keyUrl = mUri.groupValues[1]
                        iv = hexTo16Bytes(mIv.groupValues[1])
                    }
                    segs.add(SegmentRef(line, keyUrl, iv, 0L, curExtinf, group))
                }
            }
        }
        require(segs.isNotEmpty()) { "Title playlist has no segments" }
        return head.toString() to segs
    }

    fun planRebase(
        playlist: String,
        isTrusted: (String) -> Boolean,
        fetch: (url: String, limit: Int, prefix: Boolean) -> ByteArray
    ): RebasePlan? {
        val (header, segs) = parseTitlePlaylist(playlist)
        for (s in segs) {
            if (!isTrusted(s.url) || (s.keyUrl.isNotEmpty() && !isTrusted(s.keyUrl))) {
                error("Segment or key on untrusted host")
            }
        }

        data class RangeStart(val firstIdx: Int, val atSeconds: Double)
        val starts = mutableListOf<RangeStart>()
        var elapsed = 0.0
        for (i in segs.indices) {
            if (i == 0 || segs[i].group != segs[i - 1].group) {
                starts.add(RangeStart(i, elapsed))
            }
            elapsed += extinfSeconds(segs[i].extinf)
        }
        if (starts.size < 2) return null

        val clocks = LongArray(starts.size)
        val keys = KeyCache()
        for (i in starts.indices) {
            clocks[i] = probeFirstTimestamp(segs[starts[i].firstIdx], keys, fetch)
        }

        val shifts = LongArray(starts.size)
        var needed = false
        for (i in starts.indices) {
            val expected = (starts[i].atSeconds * 90_000.0).roundToLong() + clocks[0]
            val delta = expected - clocks[i]
            shifts[i] = delta
            if (abs(delta) > REBASE_THRESHOLD_TICKS) {
                needed = true
            }
        }
        if (!needed) return null

        for (i in starts.indices) {
            val end = if (i + 1 < starts.size) starts[i + 1].firstIdx else segs.size
            for (k in starts[i].firstIdx until end) {
                segs[k].shiftTicks = shifts[i]
            }
        }
        return RebasePlan(header, segs, fetch)
    }

    private fun probeFirstTimestamp(
        seg: SegmentRef,
        keys: KeyCache,
        fetch: (String, Int, Boolean) -> ByteArray
    ): Long {
        var head = fetch(seg.url, PROBE_BYTES, true)
        if (seg.keyUrl.isNotEmpty()) {
            val key = keys.get(seg.keyUrl, fetch)
            head = decryptPrefix(head, key, seg.iv)
        }
        return firstTimestamp(head) ?: error("Not a valid MPEG-TS prefix")
    }

    private fun extinfSeconds(line: String): Double {
        val raw = line.removePrefix("#EXTINF:").substringBefore(',').trim()
        return raw.toDoubleOrNull() ?: 0.0
    }

    private fun hexTo16Bytes(hex: String): ByteArray {
        val padded = hex.padStart(32, '0')
        val out = ByteArray(16)
        for (i in 0 until 16) {
            out[i] = padded.substring(i * 2, i * 2 + 2).toInt(16).toByte()
        }
        return out
    }

    fun decryptAes128(data: ByteArray, key: ByteArray, iv: ByteArray): ByteArray {
        require(data.isNotEmpty() && data.size % 16 == 0) { "Ciphertext not 16-byte aligned" }
        val cipher = Cipher.getInstance("AES/CBC/PKCS5Padding")
        cipher.init(Cipher.DECRYPT_MODE, SecretKeySpec(key, "AES"), IvParameterSpec(iv))
        return cipher.doFinal(data)
    }

    fun decryptPrefix(data: ByteArray, key: ByteArray, iv: ByteArray): ByteArray {
        val aligned = (data.size / 16) * 16
        require(aligned > 0) { "Empty prefix" }
        val cipher = Cipher.getInstance("AES/CBC/NoPadding")
        cipher.init(Cipher.DECRYPT_MODE, SecretKeySpec(key, "AES"), IvParameterSpec(iv))
        return cipher.doFinal(data, 0, aligned)
    }

    private fun tsLayout(b: ByteArray, off: Int): Pair<Int, Int> {
        val afc = (b[off + 3].toInt() ushr 4) and 3
        var payload = 4
        var pcr = -1
        if ((afc and 2) != 0) {
            val n = b[off + 4].toInt() and 0xFF
            if (n > 0 && 5 + n <= TS_PACKET && (b[off + 5].toInt() and 0x10) != 0 && n >= 7) {
                pcr = 6
            }
            payload = 5 + n
        }
        if ((afc and 1) == 0 || payload >= TS_PACKET) {
            return -1 to pcr
        }
        return payload to pcr
    }

    private fun pesTimes(b: ByteArray, off: Int, payload: Int): Pair<Int, Int> {
        if ((b[off + 1].toInt() and 0x40) == 0) return -1 to -1
        val pOff = off + payload
        val rem = TS_PACKET - payload
        if (rem < 14 || b[pOff] != 0.toByte() || b[pOff + 1] != 0.toByte() || b[pOff + 2] != 1.toByte()) {
            return -1 to -1
        }
        val streamId = b[pOff + 3].toInt() and 0xFF
        if (streamId == 0xBC || streamId == 0xBE || streamId == 0xBF ||
            streamId == 0xF0 || streamId == 0xF1 || streamId == 0xF2 ||
            streamId == 0xF8 || streamId == 0xFF
        ) {
            return -1 to -1
        }
        val flags = (b[pOff + 7].toInt() ushr 6) and 3
        return when (flags) {
            2 -> (payload + 9) to -1
            3 -> if (rem >= 19) (payload + 9) to (payload + 14) else -1 to -1
            else -> -1 to -1
        }
    }

    private fun readPts(b: ByteArray, off: Int): Long {
        return (((b[off].toLong() ushr 1) and 7L) shl 30) or
            ((b[off + 1].toLong() and 0xFFL) shl 22) or
            (((b[off + 2].toLong() ushr 1) and 0x7FL) shl 15) or
            ((b[off + 3].toLong() and 0xFFL) shl 7) or
            ((b[off + 4].toLong() ushr 1) and 0x7FL)
    }

    private fun writePts(b: ByteArray, off: Int, value: Long) {
        val v = value and PTS_MASK
        b[off] = ((b[off].toInt() and 0xF0) or (((v ushr 30).toInt() and 7) shl 1) or 1).toByte()
        b[off + 1] = ((v ushr 22) and 0xFFL).toByte()
        b[off + 2] = ((((v ushr 15).toInt() and 0x7F) shl 1) or 1).toByte()
        b[off + 3] = ((v ushr 7) and 0xFFL).toByte()
        b[off + 4] = (((v.toInt() and 0x7F) shl 1) or 1).toByte()
    }

    fun firstTimestamp(b: ByteArray): Long? {
        var best = 0L
        var found = false
        var off = 0
        while (off + TS_PACKET <= b.size) {
            if (b[off] != TS_SYNC) return null
            val (payload, _) = tsLayout(b, off)
            if (payload >= 0) {
                val (pts, dts) = pesTimes(b, off, payload)
                val at = if (dts >= 0) dts else pts
                if (at >= 0) {
                    val v = readPts(b, off + at)
                    if (!found || v < best) {
                        best = v
                        found = true
                    }
                }
            }
            off += TS_PACKET
        }
        return if (found) best else null
    }

    fun shiftTimestampsInPlace(b: ByteArray, delta: Long) {
        require(b.isNotEmpty() && b.size % TS_PACKET == 0) { "Not whole MPEG-TS packets" }
        var off = 0
        while (off < b.size) {
            require(b[off] == TS_SYNC) { "Missing MPEG-TS sync byte at $off" }
            val (payload, pcr) = tsLayout(b, off)
            if (pcr >= 0) {
                val p = off + pcr
                val base = ((b[p].toLong() and 0xFFL) shl 25) or
                    ((b[p + 1].toLong() and 0xFFL) shl 17) or
                    ((b[p + 2].toLong() and 0xFFL) shl 9) or
                    ((b[p + 3].toLong() and 0xFFL) shl 1) or
                    ((b[p + 4].toLong() and 0x80L) ushr 7)
                val shifted = (base + delta) and PTS_MASK
                b[p] = ((shifted ushr 25) and 0xFFL).toByte()
                b[p + 1] = ((shifted ushr 17) and 0xFFL).toByte()
                b[p + 2] = ((shifted ushr 9) and 0xFFL).toByte()
                b[p + 3] = ((shifted ushr 1) and 0xFFL).toByte()
                b[p + 4] = ((((shifted and 1L).toInt()) shl 7) or (b[p + 4].toInt() and 0x7F)).toByte()
            }
            if (payload >= 0) {
                val (pts, dts) = pesTimes(b, off, payload)
                if (pts >= 0) writePts(b, off + pts, readPts(b, off + pts) + delta)
                if (dts >= 0) writePts(b, off + dts, readPts(b, off + dts) + delta)
            }
            off += TS_PACKET
        }
    }
}
