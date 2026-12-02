package io.github.jefdiesel.logosnode

import java.math.BigInteger
import java.nio.charset.StandardCharsets
import java.security.MessageDigest
import javax.crypto.Cipher
import javax.crypto.spec.GCMParameterSpec
import javax.crypto.spec.SecretKeySpec

/**
 * Pure-Kotlin RFC 7693 BLAKE2b and RFC 9106 Argon2id, plus Logos Names v5 derivation,
 * LEZ PDA addressing, and AES-256-GCM record/page sealing helpers.
 *
 * Kept dependency-free so the Android app ships no extra libraries and JVM unit tests run
 * directly against the same implementation.
 */
object Argon2id {
    const val VERSION_13 = 0x13
    const val TYPE_ARGON2ID = 2
    private const val SYNC_POINTS = 4
    private const val BLOCK_LONGS = 128
    private const val BLOCK_BYTES = 1024

    private val BLAKE2B_IV = longArrayOf(
        0x6a09e667f3bcc908UL.toLong(),
        0xbb67ae8584caa73bUL.toLong(),
        0x3c6ef372fe94f82bUL.toLong(),
        0xa54ff53a5f1d36f1UL.toLong(),
        0x510e527fade682d1UL.toLong(),
        0x9b05688c2b3e6c1fUL.toLong(),
        0x1f83d9abfb41bd6bUL.toLong(),
        0x5be0cd19137e2179UL.toLong(),
    )

    private val BLAKE2B_SIGMA = arrayOf(
        intArrayOf(0, 1, 2, 3, 4, 5, 6, 7, 8, 9, 10, 11, 12, 13, 14, 15),
        intArrayOf(14, 10, 4, 8, 9, 15, 13, 6, 1, 12, 0, 2, 11, 7, 5, 3),
        intArrayOf(11, 8, 12, 0, 5, 2, 15, 13, 10, 14, 3, 6, 7, 1, 9, 4),
        intArrayOf(7, 9, 3, 1, 13, 12, 11, 14, 2, 6, 5, 10, 4, 0, 15, 8),
        intArrayOf(9, 0, 5, 7, 2, 4, 10, 15, 14, 1, 11, 12, 6, 8, 3, 13),
        intArrayOf(2, 12, 6, 10, 0, 11, 8, 3, 4, 13, 7, 5, 15, 14, 1, 9),
        intArrayOf(12, 5, 1, 15, 14, 13, 4, 10, 0, 7, 6, 3, 9, 2, 8, 11),
        intArrayOf(13, 11, 7, 14, 12, 1, 3, 9, 5, 0, 15, 4, 8, 6, 2, 10),
        intArrayOf(6, 15, 14, 9, 11, 3, 0, 8, 12, 2, 13, 7, 1, 4, 10, 5),
        intArrayOf(10, 2, 8, 4, 7, 6, 1, 5, 15, 11, 9, 14, 3, 12, 13, 0),
    )

    /** Unkeyed BLAKE2b (RFC 7693) producing [outLen] bytes (1..64). */
    fun blake2b(input: ByteArray, outLen: Int = 64): ByteArray {
        require(outLen in 1..64) { "BLAKE2b outLen must be 1..64" }
        val h = BLAKE2B_IV.copyOf()
        h[0] = h[0] xor (0x01010000L or outLen.toLong())

        val block = ByteArray(128)
        val m = LongArray(16)
        val v = LongArray(16)
        var offset = 0
        var t = 0L

        if (input.isEmpty()) {
            blake2bCompress(h, m, v, 0L, true)
        } else {
            while (input.size - offset > 128) {
                readLongsLE(input, offset, m, 16)
                t += 128L
                blake2bCompress(h, m, v, t, false)
                offset += 128
            }
            val rem = input.size - offset
            block.fill(0)
            System.arraycopy(input, offset, block, 0, rem)
            readLongsLE(block, 0, m, 16)
            t += rem.toLong()
            blake2bCompress(h, m, v, t, true)
        }

        val out = ByteArray(outLen)
        for (i in 0 until outLen) {
            out[i] = (h[i ushr 3] ushr ((i and 7) * 8)).toByte()
        }
        return out
    }

    private fun blake2bCompress(h: LongArray, m: LongArray, v: LongArray, t: Long, last: Boolean) {
        for (i in 0..7) {
            v[i] = h[i]
            v[i + 8] = BLAKE2B_IV[i]
        }
        v[12] = v[12] xor t
        if (last) v[14] = v[14] xor -1L

        for (round in 0 until 12) {
            val s = BLAKE2B_SIGMA[round % 10]
            blakeG(v, 0, 4, 8, 12, m[s[0]], m[s[1]])
            blakeG(v, 1, 5, 9, 13, m[s[2]], m[s[3]])
            blakeG(v, 2, 6, 10, 14, m[s[4]], m[s[5]])
            blakeG(v, 3, 7, 11, 15, m[s[6]], m[s[7]])
            blakeG(v, 0, 5, 10, 15, m[s[8]], m[s[9]])
            blakeG(v, 1, 6, 11, 12, m[s[10]], m[s[11]])
            blakeG(v, 2, 7, 8, 13, m[s[12]], m[s[13]])
            blakeG(v, 3, 4, 9, 14, m[s[14]], m[s[15]])
        }

        for (i in 0..7) {
            h[i] = h[i] xor v[i] xor v[i + 8]
        }
    }

    private fun blakeG(v: LongArray, a: Int, b: Int, c: Int, d: Int, x: Long, y: Long) {
        var va = v[a]
        var vb = v[b]
        var vc = v[c]
        var vd = v[d]
        va = va + vb + x
        vd = (vd xor va).rotateRight(32)
        vc = vc + vd
        vb = (vb xor vc).rotateRight(24)
        va = va + vb + y
        vd = (vd xor va).rotateRight(16)
        vc = vc + vd
        vb = (vb xor vc).rotateRight(63)
        v[a] = va
        v[b] = vb
        v[c] = vc
        v[d] = vd
    }

    /**
     * Derives [dkLen] bytes using Argon2id (RFC 9106, version 0x13).
     *
     * @param memoryKiB Memory size `m` in KiB (must be >= 8 * parallelism).
     * @param iterations Number of passes `t` (>= 1).
     * @param parallelism Number of lanes `p` (>= 1).
     */
    fun derive(
        password: ByteArray,
        salt: ByteArray,
        memoryKiB: Int,
        iterations: Int,
        parallelism: Int = 1,
        dkLen: Int = 32,
        secret: ByteArray = ByteArray(0),
        associatedData: ByteArray = ByteArray(0),
    ): ByteArray {
        require(parallelism >= 1) { "parallelism must be >= 1" }
        require(iterations >= 1) { "iterations must be >= 1" }
        require(memoryKiB >= 8 * parallelism) { "memoryKiB must be >= 8 * parallelism" }
        require(dkLen >= 4) { "dkLen must be >= 4" }

        // H0 = BLAKE2b-64(LE32(p) || LE32(T) || LE32(m) || LE32(t) || LE32(v) || LE32(y) ||
        //                 LE32(|P|) || P || LE32(|S|) || S || LE32(|K|) || K || LE32(|X|) || X)
        val h0Input = ByteArray(
            6 * 4 + 4 + password.size + 4 + salt.size + 4 + secret.size + 4 + associatedData.size
        )
        var pos = 0
        pos = putIntLE(h0Input, pos, parallelism)
        pos = putIntLE(h0Input, pos, dkLen)
        pos = putIntLE(h0Input, pos, memoryKiB)
        pos = putIntLE(h0Input, pos, iterations)
        pos = putIntLE(h0Input, pos, VERSION_13)
        pos = putIntLE(h0Input, pos, TYPE_ARGON2ID)
        pos = putBytesWithLenLE(h0Input, pos, password)
        pos = putBytesWithLenLE(h0Input, pos, salt)
        pos = putBytesWithLenLE(h0Input, pos, secret)
        putBytesWithLenLE(h0Input, pos, associatedData)

        val h0 = blake2b(h0Input, 64)
        h0Input.fill(0)

        val mPrime = SYNC_POINTS * parallelism * (memoryKiB / (SYNC_POINTS * parallelism))
        val laneLen = mPrime / parallelism
        val segmentLen = laneLen / SYNC_POINTS

        val mem = LongArray(mPrime * BLOCK_LONGS)
        val seedBuf = ByteArray(72)
        System.arraycopy(h0, 0, seedBuf, 0, 64)
        h0.fill(0)

        for (lane in 0 until parallelism) {
            val base = lane * laneLen * BLOCK_LONGS
            putIntLE(seedBuf, 64, 0)
            putIntLE(seedBuf, 68, lane)
            readLongsLE(hPrime(seedBuf, BLOCK_BYTES), 0, mem, BLOCK_LONGS, base)

            putIntLE(seedBuf, 64, 1)
            readLongsLE(hPrime(seedBuf, BLOCK_BYTES), 0, mem, BLOCK_LONGS, base + BLOCK_LONGS)
        }
        seedBuf.fill(0)

        val tmp = LongArray(BLOCK_LONGS)
        // [addrBlock (0..127), inputBlock (128..255), zeroBlock (256..383)]
        val addrMem = LongArray(3 * BLOCK_LONGS)
        val inputOff = BLOCK_LONGS
        val zeroOff = 2 * BLOCK_LONGS
        addrMem[inputOff + 3] = mPrime.toLong()
        addrMem[inputOff + 4] = iterations.toLong()
        addrMem[inputOff + 5] = TYPE_ARGON2ID.toLong()

        try {
            for (pass in 0 until iterations) {
                val needXor = pass != 0
                addrMem[inputOff + 0] = pass.toLong()
                for (slice in 0 until SYNC_POINTS) {
                    addrMem[inputOff + 2] = slice.toLong()
                    val dataIndependent = pass == 0 && slice < 2
                    for (lane in 0 until parallelism) {
                        addrMem[inputOff + 1] = lane.toLong()
                        addrMem[inputOff + 6] = 0L
                        var startPos = 0
                        if (pass == 0 && slice == 0) {
                            startPos = 2
                            if (dataIndependent) {
                                nextAddressBlock(addrMem, inputOff, zeroOff, tmp)
                            }
                        }
                        var curBlock = lane * laneLen + slice * segmentLen + startPos
                        for (index in startPos until segmentLen) {
                            val prevBlock = if (curBlock % laneLen == 0) {
                                curBlock + laneLen - 1
                            } else {
                                curBlock - 1
                            }
                            val rand64: Long
                            if (dataIndependent) {
                                val i128 = index % 128
                                if (i128 == 0) {
                                    nextAddressBlock(addrMem, inputOff, zeroOff, tmp)
                                }
                                rand64 = addrMem[i128]
                            } else {
                                rand64 = mem[prevBlock * BLOCK_LONGS]
                            }
                            val j1 = rand64 and 0xFFFFFFFFL
                            val j2 = rand64 ushr 32
                            val refLane = if (pass == 0 && slice == 0) lane else (j2 % parallelism.toLong()).toInt()
                            val refPos = indexAlpha(pass, slice, laneLen, segmentLen, index, j1, refLane == lane)
                            val refBlock = refLane * laneLen + refPos
                            compressBlock(
                                mem,
                                prevBlock * BLOCK_LONGS,
                                refBlock * BLOCK_LONGS,
                                curBlock * BLOCK_LONGS,
                                needXor,
                                tmp,
                            )
                            curBlock++
                        }
                    }
                }
            }

            val finalBlock = LongArray(BLOCK_LONGS)
            for (lane in 0 until parallelism) {
                val lastOff = (lane * laneLen + laneLen - 1) * BLOCK_LONGS
                for (j in 0 until BLOCK_LONGS) {
                    finalBlock[j] = finalBlock[j] xor mem[lastOff + j]
                }
            }
            val finalBytes = ByteArray(BLOCK_BYTES)
            writeLongsLE(finalBlock, finalBytes)
            val result = hPrime(finalBytes, dkLen)
            finalBlock.fill(0)
            finalBytes.fill(0)
            return result
        } finally {
            mem.fill(0)
            tmp.fill(0)
            addrMem.fill(0)
        }
    }

    private fun nextAddressBlock(addrMem: LongArray, inputOff: Int, zeroOff: Int, tmp: LongArray) {
        addrMem[inputOff + 6] = addrMem[inputOff + 6] + 1L
        compressBlock(addrMem, inputOff, zeroOff, 0, false, tmp)
        compressBlock(addrMem, 0, zeroOff, 0, false, tmp)
    }

    private fun hPrime(input: ByteArray, outLen: Int): ByteArray {
        val prefixed = ByteArray(4 + input.size)
        putIntLE(prefixed, 0, outLen)
        System.arraycopy(input, 0, prefixed, 4, input.size)
        if (outLen <= 64) {
            return blake2b(prefixed, outLen)
        }
        val out = ByteArray(outLen)
        var v = blake2b(prefixed, 64)
        System.arraycopy(v, 0, out, 0, 32)
        var pos = 32
        while (outLen - pos > 64) {
            v = blake2b(v, 64)
            System.arraycopy(v, 0, out, pos, 32)
            pos += 32
        }
        val last = blake2b(v, outLen - pos)
        System.arraycopy(last, 0, out, pos, last.size)
        return out
    }

    private fun indexAlpha(
        pass: Int,
        slice: Int,
        laneLen: Int,
        segmentLen: Int,
        index: Int,
        j1Unsigned: Long,
        sameLane: Boolean,
    ): Int {
        val area = if (pass == 0) {
            when {
                slice == 0 -> index - 1
                sameLane -> slice * segmentLen + index - 1
                else -> slice * segmentLen + if (index == 0) -1 else 0
            }
        } else if (sameLane) {
            laneLen - segmentLen + index - 1
        } else {
            laneLen - segmentLen + if (index == 0) -1 else 0
        }
        val startPos = if (pass != 0 && slice != SYNC_POINTS - 1) (slice + 1) * segmentLen else 0
        val x = (j1Unsigned * j1Unsigned) ushr 32
        val y = (area.toLong() * x) ushr 32
        val rel = (area.toLong() - 1L - y).toInt()
        return (startPos + rel) % laneLen
    }

    private fun compressBlock(
        mem: LongArray,
        xOff: Int,
        yOff: Int,
        outOff: Int,
        needXor: Boolean,
        tmp: LongArray,
    ) {
        if (needXor) {
            for (i in 0 until BLOCK_LONGS) {
                val r = mem[xOff + i] xor mem[yOff + i]
                tmp[i] = r
                mem[outOff + i] = mem[outOff + i] xor r
            }
        } else {
            for (i in 0 until BLOCK_LONGS) {
                val r = mem[xOff + i] xor mem[yOff + i]
                tmp[i] = r
                mem[outOff + i] = r
            }
        }
        // Rows: 8 consecutive 16-word groups
        var i = 0
        while (i < BLOCK_LONGS) {
            permP(
                tmp,
                i, i + 1, i + 2, i + 3, i + 4, i + 5, i + 6, i + 7,
                i + 8, i + 9, i + 10, i + 11, i + 12, i + 13, i + 14, i + 15,
            )
            i += 16
        }
        // Columns: 8 strided 16-word groups
        i = 0
        while (i < 16) {
            permP(
                tmp,
                i, i + 1, i + 16, i + 17, i + 32, i + 33, i + 48, i + 49,
                i + 64, i + 65, i + 80, i + 81, i + 96, i + 97, i + 112, i + 113,
            )
            i += 2
        }
        for (j in 0 until BLOCK_LONGS) {
            mem[outOff + j] = mem[outOff + j] xor tmp[j]
        }
    }

    private fun permP(
        b: LongArray,
        v00: Int, v01: Int, v02: Int, v03: Int,
        v04: Int, v05: Int, v06: Int, v07: Int,
        v08: Int, v09: Int, v10: Int, v11: Int,
        v12: Int, v13: Int, v14: Int, v15: Int,
    ) {
        gb(b, v00, v04, v08, v12)
        gb(b, v01, v05, v09, v13)
        gb(b, v02, v06, v10, v14)
        gb(b, v03, v07, v11, v15)
        gb(b, v00, v05, v10, v15)
        gb(b, v01, v06, v11, v12)
        gb(b, v02, v07, v08, v13)
        gb(b, v03, v04, v09, v14)
    }

    private fun gb(buf: LongArray, a: Int, b: Int, c: Int, d: Int) {
        var va = buf[a]
        var vb = buf[b]
        var vc = buf[c]
        var vd = buf[d]

        va = va + vb + 2L * (va and 0xFFFFFFFFL) * (vb and 0xFFFFFFFFL)
        vd = (vd xor va).rotateRight(32)
        vc = vc + vd + 2L * (vc and 0xFFFFFFFFL) * (vd and 0xFFFFFFFFL)
        vb = (vb xor vc).rotateRight(24)
        va = va + vb + 2L * (va and 0xFFFFFFFFL) * (vb and 0xFFFFFFFFL)
        vd = (vd xor va).rotateRight(16)
        vc = vc + vd + 2L * (vc and 0xFFFFFFFFL) * (vd and 0xFFFFFFFFL)
        vb = (vb xor vc).rotateRight(63)

        buf[a] = va
        buf[b] = vb
        buf[c] = vc
        buf[d] = vd
    }

    private fun putIntLE(buf: ByteArray, offset: Int, value: Int): Int {
        buf[offset] = value.toByte()
        buf[offset + 1] = (value ushr 8).toByte()
        buf[offset + 2] = (value ushr 16).toByte()
        buf[offset + 3] = (value ushr 24).toByte()
        return offset + 4
    }

    private fun putBytesWithLenLE(buf: ByteArray, offset: Int, data: ByteArray): Int {
        val next = putIntLE(buf, offset, data.size)
        System.arraycopy(data, 0, buf, next, data.size)
        return next + data.size
    }

    private fun readLongsLE(src: ByteArray, srcOff: Int, dst: LongArray, count: Int, dstOff: Int = 0) {
        var s = srcOff
        for (i in 0 until count) {
            dst[dstOff + i] =
                (src[s].toLong() and 0xFFL) or
                    ((src[s + 1].toLong() and 0xFFL) shl 8) or
                    ((src[s + 2].toLong() and 0xFFL) shl 16) or
                    ((src[s + 3].toLong() and 0xFFL) shl 24) or
                    ((src[s + 4].toLong() and 0xFFL) shl 32) or
                    ((src[s + 5].toLong() and 0xFFL) shl 40) or
                    ((src[s + 6].toLong() and 0xFFL) shl 48) or
                    ((src[s + 7].toLong() and 0xFFL) shl 56)
            s += 8
        }
    }

    private fun writeLongsLE(src: LongArray, dst: ByteArray) {
        var d = 0
        for (v in src) {
            dst[d] = v.toByte()
            dst[d + 1] = (v ushr 8).toByte()
            dst[d + 2] = (v ushr 16).toByte()
            dst[d + 3] = (v ushr 24).toByte()
            dst[d + 4] = (v ushr 32).toByte()
            dst[d + 5] = (v ushr 40).toByte()
            dst[d + 6] = (v ushr 48).toByte()
            dst[d + 7] = (v ushr 56).toByte()
            d += 8
        }
    }
}

/**
 * Logos Names v5 cryptographic helpers matching app/names/names.js and app/lez04.py:
 * Argon2id name derivation, SHA-256, Base58, LEZ PDA addressing, and AES-256-GCM sealing.
 */
object LnsCrypto {
    private const val B58_ALPHABET = "123456789ABCDEFGHJKLMNPQRSTUVWXYZabcdefghijkmnopqrstuvwxyz"
    private val PDA_PREFIX = ByteArray(32).apply {
        val raw = "/LEE/v0.2/AccountId/PDA/".toByteArray(StandardCharsets.UTF_8)
        System.arraycopy(raw, 0, this, 0, raw.size)
    }
    private val DERIVE_SALT = "logos-names/v5".toByteArray(StandardCharsets.UTF_8)
    private val ID_DOMAIN = "logos-names/v5/id".toByteArray(StandardCharsets.UTF_8)
    private val KEY_DOMAIN = "logos-names/v5/key".toByteArray(StandardCharsets.UTF_8)
    private val NAME_SEED_DOMAIN = "logos-names/v5/name/".toByteArray(StandardCharsets.UTF_8)
    private val PAGE_SEED_DOMAIN = "logos-names/v5/page/".toByteArray(StandardCharsets.UTF_8)
    private val AAD_RECORD = "logos-names/v5/record".toByteArray(StandardCharsets.UTF_8)
    private val AAD_PAGE = "logos-names/v5/page".toByteArray(StandardCharsets.UTF_8)

    private const val NONCE_LEN = 12
    private const val TAG_LEN = 16
    private val HEX_CHARS = "0123456789abcdef".toCharArray()

    data class DerivedName(val id: ByteArray, val key: ByteArray) {
        val idHex: String get() = toHex(id)
    }

    fun deriveName(name: String): DerivedName {
        require(LnsUrl.isValidName(name)) { "Invalid LNS name: $name" }
        val master = Argon2id.derive(
            password = name.toByteArray(StandardCharsets.UTF_8),
            salt = DERIVE_SALT,
            memoryKiB = 65_536,
            iterations = 3,
            parallelism = 1,
            dkLen = 32,
        )
        return try {
            DerivedName(
                id = sha256(ID_DOMAIN, master),
                key = sha256(KEY_DOMAIN, master),
            )
        } finally {
            master.fill(0)
        }
    }

    fun sha256(vararg parts: ByteArray): ByteArray {
        val md = MessageDigest.getInstance("SHA-256")
        for (p in parts) md.update(p)
        return md.digest()
    }

    fun sha256Hex(bytes: ByteArray): String = toHex(sha256(bytes))

    fun toHex(bytes: ByteArray): String {
        val out = CharArray(bytes.size * 2)
        for (i in bytes.indices) {
            val v = bytes[i].toInt() and 0xFF
            out[i * 2] = HEX_CHARS[v ushr 4]
            out[i * 2 + 1] = HEX_CHARS[v and 0x0F]
        }
        return String(out)
    }

    fun fromHex(hex: String): ByteArray {
        require(hex.length % 2 == 0) { "Odd hex length" }
        val out = ByteArray(hex.length / 2)
        for (i in out.indices) {
            val hi = Character.digit(hex[i * 2], 16)
            val lo = Character.digit(hex[i * 2 + 1], 16)
            require(hi >= 0 && lo >= 0) { "Invalid hex character" }
            out[i] = ((hi shl 4) or lo).toByte()
        }
        return out
    }

    fun base58Encode(bytes: ByteArray): String {
        if (bytes.isEmpty()) return ""
        var zeros = 0
        while (zeros < bytes.size && bytes[zeros].toInt() == 0) zeros++
        var value = BigInteger(1, bytes)
        val fiftyEight = BigInteger.valueOf(58)
        val sb = StringBuilder()
        while (value > BigInteger.ZERO) {
            val qr = value.divideAndRemainder(fiftyEight)
            sb.append(B58_ALPHABET[qr[1].toInt()])
            value = qr[0]
        }
        repeat(zeros) { sb.append('1') }
        return sb.reverse().toString()
    }

    fun base58Decode(text: String): ByteArray {
        require(text.length <= 64) { "Base58 string too long" }
        var zeros = 0
        while (zeros < text.length && text[zeros] == '1') zeros++
        var value = BigInteger.ZERO
        val fiftyEight = BigInteger.valueOf(58)
        for (ch in text) {
            val idx = B58_ALPHABET.indexOf(ch)
            require(idx >= 0) { "Invalid base58 character: $ch" }
            value = value.multiply(fiftyEight).add(BigInteger.valueOf(idx.toLong()))
        }
        val raw = if (value == BigInteger.ZERO) {
            ByteArray(0)
        } else {
            val mag = value.toByteArray()
            if (mag.isNotEmpty() && mag[0].toInt() == 0) mag.copyOfRange(1, mag.size) else mag
        }
        val out = ByteArray(zeros + raw.size)
        System.arraycopy(raw, 0, out, zeros, raw.size)
        return out
    }

    fun pda(program: String, seed: ByteArray): String {
        val programBytes = base58Decode(program)
        require(programBytes.size == 32 && seed.size == 32) { "PDA inputs must be 32 bytes" }
        return base58Encode(sha256(PDA_PREFIX, programBytes, seed))
    }

    /** LNS v7/v8: a top-level name's slot id, bound to its price tier (names.js tieredId). */
    fun tieredId(baseId: ByteArray, priceTier: Int): ByteArray {
        require(baseId.size == 32) { "Name ID must be 32 bytes" }
        return sha256("logos-names/v7/tier/".toByteArray(StandardCharsets.UTF_8), byteArrayOf((priceTier and 0xff).toByte()), baseId)
    }

    /** Length-based price tier of a top-level name: 0 (up to 5), 1 (6-7), 2 (8 and more), as names.js priceTierForLen. */
    fun priceTierForLen(len: Int): Int = if (len <= 5) 0 else if (len <= 7) 1 else 2

    fun recordAddress(registry: String, nameId: ByteArray): String {
        require(nameId.size == 32) { "Name ID must be 32 bytes" }
        return pda(registry, sha256(NAME_SEED_DOMAIN, nameId))
    }

    fun pageAddress(registry: String, nameId: ByteArray): String {
        require(nameId.size == 32) { "Name ID must be 32 bytes" }
        return pda(registry, sha256(PAGE_SEED_DOMAIN, nameId))
    }

    /** Opens a sealed record or page (12-byte nonce + AES-256-GCM ciphertext/tag). Null if it fails to open. */
    fun openSealed(key: ByteArray, sealed: ByteArray, kind: String): ByteArray? {
        if (key.size != 32 || sealed.size < NONCE_LEN + TAG_LEN) return null
        val aad = when (kind) {
            "record" -> AAD_RECORD
            "page" -> AAD_PAGE
            else -> return null
        }
        return try {
            val nonce = sealed.copyOfRange(0, NONCE_LEN)
            val cipher = Cipher.getInstance("AES/GCM/NoPadding")
            cipher.init(Cipher.DECRYPT_MODE, SecretKeySpec(key, "AES"), GCMParameterSpec(128, nonce))
            cipher.updateAAD(aad)
            cipher.doFinal(sealed, NONCE_LEN, sealed.size - NONCE_LEN)
        } catch (_: Exception) {
            null
        }
    }

    /** Seals plaintext with a caller-supplied 12-byte nonce (used by unit tests). */
    fun seal(key: ByteArray, plaintext: ByteArray, kind: String, nonce: ByteArray): ByteArray {
        require(key.size == 32 && nonce.size == NONCE_LEN) { "Invalid key or nonce length" }
        val aad = when (kind) {
            "record" -> AAD_RECORD
            "page" -> AAD_PAGE
            else -> throw IllegalArgumentException("Unknown sealed kind: $kind")
        }
        val cipher = Cipher.getInstance("AES/GCM/NoPadding")
        cipher.init(Cipher.ENCRYPT_MODE, SecretKeySpec(key, "AES"), GCMParameterSpec(128, nonce))
        cipher.updateAAD(aad)
        val ct = cipher.doFinal(plaintext)
        val out = ByteArray(NONCE_LEN + ct.size)
        System.arraycopy(nonce, 0, out, 0, NONCE_LEN)
        System.arraycopy(ct, 0, out, NONCE_LEN, ct.size)
        return out
    }
}
