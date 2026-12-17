package com.vplyr.download.dash

import java.io.ByteArrayOutputStream
import javax.crypto.Cipher
import javax.crypto.spec.IvParameterSpec
import javax.crypto.spec.SecretKeySpec

/**
 * CENC decryption for ClearKey DASH segments (cenc AES-CTR and cbcs
 * AES-CBC pattern), pure Kotlin/JCE, no native libraries.
 * Decrypts in place on a copy, strips senc/saiz/saio from segments and
 * sinf/pssh from init segments, restoring encv/enca to the original format.
 */
object CencDecryptor {

    data class InitInfo(val kidHex: String?, val scheme: String, val ivSize: Int,
                        val cryptBlocks: Int, val skipBlocks: Int, val constantIv: ByteArray?)

    private class Box(val start: Int, val size: Int, val type: String, val header: Int) {
        val content get() = start + header
        val end get() = start + size
    }

    private fun u32(b: ByteArray, o: Int): Long =
        ((b[o].toLong() and 0xff) shl 24) or ((b[o + 1].toLong() and 0xff) shl 16) or
            ((b[o + 2].toLong() and 0xff) shl 8) or (b[o + 3].toLong() and 0xff)

    private fun u16(b: ByteArray, o: Int): Int =
        ((b[o].toInt() and 0xff) shl 8) or (b[o + 1].toInt() and 0xff)

    private fun boxes(b: ByteArray, from: Int, to: Int): List<Box> {
        val out = mutableListOf<Box>()
        var o = from
        while (o + 8 <= to) {
            var size = u32(b, o)
            val type = String(b, o + 4, 4, Charsets.US_ASCII)
            var header = 8
            if (size == 1L) { // largesize
                size = (u32(b, o + 8) shl 32) or u32(b, o + 12); header = 16
            } else if (size == 0L) size = (to - o).toLong()
            if (size < header || o + size > to) break
            out.add(Box(o, size.toInt(), type, header))
            o += size.toInt()
        }
        return out
    }

    private fun find(b: ByteArray, from: Int, to: Int, vararg path: String): Box? {
        var cur = boxes(b, from, to)
        var found: Box? = null
        for (p in path) {
            found = cur.firstOrNull { it.type == p } ?: return null
            cur = boxes(b, found.content, found.end)
        }
        return found
    }

    private fun findAll(b: ByteArray, from: Int, to: Int, type: String): List<Box> {
        val out = mutableListOf<Box>()
        for (box in boxes(b, from, to)) {
            if (box.type == type) out.add(box)
            if (box.type in CONTAINERS) out.addAll(findAll(b, box.content, box.end, type))
        }
        return out
    }

    private val CONTAINERS = setOf("moov", "trak", "mdia", "minf", "stbl", "stsd", "encv", "enca",
        "sinf", "moof", "traf", "mvex", "edts", "dinf")

    fun inspectInit(init: ByteArray): InitInfo {
        val tenc = findAll(init, 0, init.size, "tenc").firstOrNull()
        val schm = findAll(init, 0, init.size, "schm").firstOrNull()
        val scheme = if (schm != null && schm.content + 8 <= schm.end)
            String(init, schm.content + 4, 4, Charsets.US_ASCII) else "cenc"
        if (tenc == null) return InitInfo(null, scheme, 8, 1, 9, null)
        var o = tenc.content + 4 // version/flags
        o += 1 // reserved
        val pattern = init[o].toInt() and 0xff; o += 1
        o += 1 // isProtected
        val ivSize = init[o].toInt() and 0xff; o += 1
        val kid = init.copyOfRange(o, o + 16); o += 16
        var constIv: ByteArray? = null
        if (ivSize == 0 && o < tenc.end) {
            val n = init[o].toInt() and 0xff; o += 1
            if (o + n <= tenc.end) constIv = init.copyOfRange(o, o + n)
        }
        return InitInfo(kid.joinToString("") { "%02x".format(it) }, scheme, ivSize,
            (pattern shr 4) and 0xf, pattern and 0xf, constIv)
    }

    /** Strip protection boxes from an init segment. */
    fun cleanInit(init: ByteArray): ByteArray {
        fun rebuild(from: Int, to: Int): ByteArray {
            val out = ByteArrayOutputStream()
            for (box in boxes(init, from, to)) {
                when {
                    box.type == "pssh" || box.type == "sinf" -> Unit // drop
                    box.type == "encv" || box.type == "enca" -> {
                        val frma = find(init, box.content, box.end, "sinf", "frma")
                        val orig = if (frma != null) String(init, frma.content, 4, Charsets.US_ASCII)
                            else if (box.type == "encv") "avc1" else "mp4a"
                        // sample entry: 8 byte header + 78 bytes (video) / 28 (audio) fixed fields,
                        // children follow. Rebuild children without sinf.
                        val fixed = if (box.type == "encv") 78 else 28
                        val childFrom = minOf(box.content + fixed, box.end)
                        val children = rebuild(childFrom, box.end)
                        val size = 8 + fixed + children.size
                        out.write(byteArrayOf((size shr 24).toByte(), (size shr 16).toByte(),
                            (size shr 8).toByte(), size.toByte()))
                        out.write(orig.toByteArray(Charsets.US_ASCII))
                        out.write(init, box.content, fixed)
                        out.write(children)
                    }
                    box.type in CONTAINERS -> {
                        // stsd has 8 bytes version/flags+entry_count before entries
                        val skip = if (box.type == "stsd") 8 else 0
                        val children = rebuild(box.content + skip, box.end)
                        val size = box.header + skip + children.size
                        out.write(byteArrayOf((size shr 24).toByte(), (size shr 16).toByte(),
                            (size shr 8).toByte(), size.toByte()))
                        out.write(box.type.toByteArray(Charsets.US_ASCII))
                        if (skip > 0) out.write(init, box.content, skip)
                        out.write(children)
                    }
                    else -> out.write(init, box.start, box.size)
                }
            }
            return out.toByteArray()
        }
        return rebuild(0, init.size)
    }

    private data class SampleEnc(val iv: ByteArray, val subs: List<Pair<Int, Int>>)

    /**
     * Decrypt one media segment. Returns decrypted bytes with senc/saiz/saio
     * removed, or the input unchanged when the segment is not encrypted.
     * Throws on malformed input.
     */
    fun decryptSegment(segIn: ByteArray, key: ByteArray, info: InitInfo): ByteArray {
        val seg = segIn.copyOf()
        val moof = boxes(seg, 0, seg.size).firstOrNull { it.type == "moof" } ?: return seg
        val traf = find(seg, moof.content, moof.end, "traf") ?: return seg
        val senc = find(seg, traf.content, traf.end, "senc") ?: return seg

        // Parse senc
        var o = senc.content
        val version = seg[o].toInt() and 0xff
        val flags = (u32(seg, o) and 0xffffff).toInt(); o += 4
        val sampleCount = u32(seg, o).toInt(); o += 4
        val hasSubs = flags and 0x2 != 0
        val samples = ArrayList<SampleEnc>(sampleCount)
        repeat(sampleCount) {
            val iv = when {
                info.ivSize > 0 -> { val v = seg.copyOfRange(o, o + info.ivSize); o += info.ivSize; v }
                info.constantIv != null -> info.constantIv
                else -> ByteArray(8)
            }
            val subs = mutableListOf<Pair<Int, Int>>()
            if (hasSubs) {
                val n = u16(seg, o); o += 2
                repeat(n) {
                    val clear = u16(seg, o); val prot = u32(seg, o + 2).toInt(); o += 6
                    subs.add(clear to prot)
                }
            }
            samples.add(SampleEnc(iv, subs))
        }

        // Sample sizes + data offset from trun(s)
        val truns = boxes(seg, traf.content, traf.end).filter { it.type == "trun" }
        val sampleSizes = mutableListOf<Int>()
        var dataOffset: Int? = null
        for (trun in truns) {
            var p = trun.content
            val tflags = (u32(seg, p) and 0xffffff).toInt(); p += 4
            val count = u32(seg, p).toInt(); p += 4
            if (tflags and 0x1 != 0) { if (dataOffset == null) dataOffset = u32(seg, p).toInt(); p += 4 }
            if (tflags and 0x4 != 0) p += 4
            repeat(count) {
                if (tflags and 0x100 != 0) p += 4
                val size = if (tflags and 0x200 != 0) u32(seg, p).also { p += 4 }.toInt() else -1
                if (tflags and 0x400 != 0) p += 4
                if (tflags and 0x800 != 0) p += 4
                sampleSizes.add(size)
            }
        }
        require(sampleSizes.isNotEmpty() && sampleSizes.all { it >= 0 }) { "trun sample sizes missing" }
        // tfhd default sample size fallback not needed when trun carries sizes.
        var pos = moof.start + (dataOffset ?: (moof.end + 8))
        // mdat header if dataOffset pointed at mdat box start
        if (pos + 8 <= seg.size && String(seg, pos + 4, 4, Charsets.US_ASCII) == "mdat" &&
            dataOffset != null && pos < moof.end + 8) pos += 8

        val n = minOf(samples.size, sampleSizes.size)
        for (i in 0 until n) {
            val size = sampleSizes[i]
            require(pos + size <= seg.size) { "sample out of bounds" }
            decryptSample(seg, pos, size, key, info, samples[i])
            pos += size
        }

        // Remove senc/saiz/saio from traf, fix trun data-offset.
        val drop = boxes(seg, traf.content, traf.end)
            .filter { it.type in setOf("senc", "saiz", "saio") }
        if (drop.isEmpty()) return seg
        val removed = drop.sumOf { it.size }
        val out = ByteArrayOutputStream(seg.size - removed)
        var cursor = 0
        for (box in drop.sortedBy { it.start }) {
            out.write(seg, cursor, box.start - cursor); cursor = box.end
        }
        out.write(seg, cursor, seg.size - cursor)
        val result = out.toByteArray()
        // Patch box sizes (moof, traf) and trun data-offset in the result.
        val rMoof = boxes(result, 0, result.size).first { it.type == "moof" }
        writeU32(result, rMoof.start, (rMoof.size - removed).toLong())
        val rTraf = find(result, rMoof.content, rMoof.end - removed, "traf")
        if (rTraf != null) writeU32(result, rTraf.start, (rTraf.size - removed).toLong())
        if (dataOffset != null) {
            val rTrun = boxes(result, rTraf!!.content, rTraf.end - removed)
                .firstOrNull { it.type == "trun" }
            if (rTrun != null) {
                val tflags = (u32(result, rTrun.content) and 0xffffff).toInt()
                if (tflags and 0x1 != 0) writeU32(result, rTrun.content + 8,
                    (dataOffset - removed).toLong())
            }
        }
        return result
    }

    private fun writeU32(b: ByteArray, o: Int, v: Long) {
        b[o] = (v shr 24).toByte(); b[o + 1] = (v shr 16).toByte()
        b[o + 2] = (v shr 8).toByte(); b[o + 3] = v.toByte()
    }

    private fun decryptSample(seg: ByteArray, start: Int, size: Int, key: ByteArray,
                              info: InitInfo, enc: SampleEnc) {
        val ranges: List<Pair<Int, Int>> = if (enc.subs.isEmpty()) {
            listOf(0 to size)
        } else {
            val r = mutableListOf<Pair<Int, Int>>(); var p = 0
            for ((clear, prot) in enc.subs) { p += clear; r.add(p to prot); p += prot }
            r
        }
        when (info.scheme) {
            "cbcs", "cbc1" -> decryptCbcs(seg, start, ranges, key, info, enc.iv)
            else -> { // cenc / cens CTR
                val iv16 = ByteArray(16); enc.iv.copyInto(iv16, 0, 0, minOf(16, enc.iv.size))
                val cipher = Cipher.getInstance("AES/CTR/NoPadding")
                cipher.init(Cipher.DECRYPT_MODE, SecretKeySpec(key, "AES"), IvParameterSpec(iv16))
                for ((off, len) in ranges) {
                    if (len <= 0) continue
                    val plain = cipher.update(seg, start + off, len)
                    plain.copyInto(seg, start + off)
                }
            }
        }
    }

    private fun decryptCbcs(seg: ByteArray, start: Int, ranges: List<Pair<Int, Int>>,
                            key: ByteArray, info: InitInfo, iv: ByteArray) {
        val crypt = if (info.cryptBlocks > 0) info.cryptBlocks else 1
        val skip = info.skipBlocks
        var chain = ByteArray(16); iv.copyInto(chain, 0, 0, minOf(16, iv.size))
        val cipher = Cipher.getInstance("AES/CBC/NoPadding")
        for ((off, len) in ranges) {
            var p = start + off
            var remaining = len
            while (remaining >= 16) {
                val cryptBytes = minOf(crypt * 16, remaining - remaining % 16)
                if (cryptBytes > 0) {
                    cipher.init(Cipher.DECRYPT_MODE, SecretKeySpec(key, "AES"), IvParameterSpec(chain))
                    val cipherText = seg.copyOfRange(p, p + cryptBytes)
                    val plain = cipher.doFinal(cipherText)
                    plain.copyInto(seg, p)
                    chain = cipherText.copyOfRange(cryptBytes - 16, cryptBytes)
                    p += cryptBytes; remaining -= cryptBytes
                }
                val skipBytes = minOf(skip * 16, remaining - remaining % 16)
                p += skipBytes; remaining -= skipBytes
                if (cryptBytes == 0 && skipBytes == 0) break
            }
        }
    }

    /** Heuristic: decrypted video sample starts with a plausible NAL length. */
    fun looksLikeVideoSample(seg: ByteArray): Boolean {
        val moof = boxes(seg, 0, seg.size).firstOrNull { it.type == "moof" } ?: return false
        val mdat = boxes(seg, 0, seg.size).firstOrNull { it.type == "mdat" } ?: return false
        val p = mdat.content
        if (p + 5 > seg.size) return false
        val nalLen = u32(seg, p)
        if (nalLen <= 0 || nalLen > mdat.size) return false
        val nalType = seg[p + 4].toInt() and 0x1f
        val hevcType = (seg[p + 4].toInt() shr 1) and 0x3f
        return nalType in 1..12 || hevcType in 0..40
    }
}
