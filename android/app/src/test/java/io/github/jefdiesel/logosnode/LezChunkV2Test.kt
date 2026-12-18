package io.github.jefdiesel.logosnode

import com.github.luben.zstd.Zstd
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test
import java.nio.charset.StandardCharsets
import java.util.Base64
import java.util.Random

/**
 * ChunkTech format version 2 (zstd + pieces up to 448 KiB) next to version 1: the shared vectors
 * (zone-study/chunk-v2/vectors.json at 318708d, copied to resources/lezchunk/vectors-v2.json), the verify order
 * (stored bytes first, then the capped zstd decode, then original_size and file_sha256), the refusals, the browser
 * caps on original_size, the cache, the size probe, and the accepted program-id list from lez04.json.
 */
class LezChunkV2Test {

    private val account = ByteArray(32) { 0x11 }
    private val program = ByteArray(32) { 0x42 }
    private val programId = LezChunk.base58Encode(program)
    private val otherProgram = ByteArray(32) { 0x77 }
    private val otherProgramId = LezChunk.base58Encode(otherProgram)

    private class FakeRpc : LezChunk.TransactionFetcher {
        val txs = HashMap<String, ByteArray>()
        var calls = 0

        fun put(account: ByteArray, program: ByteArray, ix: LezChunk.Instruction): ByteArray {
            val raw = LezChunk.encodePublicTransaction(account, program, LezChunk.encodeInstruction(ix))
            val hash = LezChunk.publicTxHash(raw)
            txs[LezChunk.hexEncode(hash)] = raw
            return hash
        }

        override fun fetchTransaction(txHashHex: String): ByteArray? {
            synchronized(this) { calls++ }
            return txs[txHashHex.lowercase()]
        }
    }

    private fun hex(s: String): ByteArray = LezChunk.hexDecode(s)!!

    private fun loadVectors(): JSONObject {
        val text = javaClass.classLoader!!.getResource("lezchunk/vectors-v2.json")!!.readText()
        return JSONObject(text)
    }

    private fun strings(a: JSONArray): List<String> = (0 until a.length()).map { a.getString(it) }

    private fun mod251(n: Int) = ByteArray(n) { (it % 251).toByte() }

    private fun manifestOf(
        stored: ByteArray,
        pieceSize: Int,
        original: ByteArray,
        version: Int,
        encoding: Int,
        pieceTxs: List<ByteArray>? = null,
        originalSize: Long = original.size.toLong(),
        mime: String = "text/html",
    ): Pair<LezChunk.Manifest, LezChunk.ChunkBundle> {
        val bundle = LezChunk.buildBundle(stored, pieceSize)
        val txs = pieceTxs ?: (0 until bundle.total).map { LezChunk.sha256("mock-tx-$it".toByteArray()) }
        val m = LezChunk.Manifest(
            version = version,
            root = bundle.root,
            totalSize = bundle.totalSize,
            pieceSize = pieceSize,
            total = bundle.total,
            fileSha256 = LezChunk.sha256(original),
            filename = "index.html",
            mime = mime,
            pieceTxs = txs,
            encoding = encoding,
            originalSize = originalSize,
        )
        return m to bundle
    }

    /** Puts a file on the fake chain (pieces then manifest) and returns the manifest hash hex. */
    private fun putFile(
        rpc: FakeRpc,
        original: ByteArray,
        pieceSize: Int,
        zstd: Boolean,
        prog: ByteArray = program,
        originalSize: Long = original.size.toLong(),
        storedOverride: ByteArray? = null,
    ): String {
        val stored = storedOverride ?: if (zstd) Zstd.compress(original, 19) else original
        val bundle = LezChunk.buildBundle(stored, pieceSize)
        val pieceHashes = bundle.pieces.mapIndexed { i, bytes ->
            rpc.put(account, prog, LezChunk.Instruction.Piece(LezChunk.PieceData(bundle.root, i, bundle.total, bytes)))
        }
        val (m, _) = manifestOf(
            stored, pieceSize, original, LezChunk.VERSION_2,
            if (zstd) LezChunk.ENCODING_ZSTD else LezChunk.ENCODING_NONE, pieceHashes, originalSize,
        )
        return LezChunk.hexEncode(rpc.put(account, prog, LezChunk.Instruction.ManifestIx(m)))
    }

    private fun refused(label: String, block: () -> Unit) {
        try {
            block()
        } catch (_: IllegalArgumentException) {
            return
        }
        fail("expected a refusal: $label")
    }

    // ---- vectors.json (v1 and v2) ----------------------------------------------------------------

    @Test fun vectorsJsonV1VectorsAndTamperCases() {
        val v = loadVectors()
        val byName = HashMap<String, Pair<ByteArray, Int>>()
        val vectors = v.getJSONArray("vectors")
        var checked = 0
        for (i in 0 until vectors.length()) {
            val e = vectors.getJSONObject(i)
            val p = e.getInt("piece_size")
            val data = if (e.has("pattern")) mod251(e.getInt("size")) else hex(e.getString("data_hex"))
            if (e.has("expect_error")) {
                refused(e.getString("name")) { LezChunk.buildBundle(data, p) }
                continue
            }
            val b = LezChunk.buildBundle(data, p)
            assertEquals(e.getString("name"), e.getInt("expected_total"), b.total)
            assertEquals(e.getString("file_sha256"), LezChunk.hexEncode(b.fileSha256))
            assertEquals(strings(e.getJSONArray("leaves")), b.leaves.map(LezChunk::hexEncode))
            assertEquals(e.getString("root"), LezChunk.hexEncode(b.root))
            if (e.has("expected_pieces_hex")) {
                assertEquals(strings(e.getJSONArray("expected_pieces_hex")), b.pieces.map(LezChunk::hexEncode))
            }
            val (m, _) = manifestOf(data, p, data, LezChunk.VERSION_1, LezChunk.ENCODING_NONE)
            assertArrayEquals(data, LezChunk.verifyRawPieces(m, b.pieces))
            byName[e.getString("name")] = data to p
            checked++
        }
        assertEquals(6, checked)

        val tampers = v.getJSONArray("tamper_cases")
        for (i in 0 until tampers.length()) {
            val t = tampers.getJSONObject(i)
            val (data, p) = byName.getValue(t.getString("vector"))
            val b = LezChunk.buildBundle(data, p)
            val (m, _) = manifestOf(data, p, data, LezChunk.VERSION_1, LezChunk.ENCODING_NONE)
            val pieces = b.pieces.map { it.copyOf() }.toMutableList()
            val bad: List<ByteArray> = when (t.getString("kind")) {
                "reorder" -> { val o = t.getJSONArray("order"); (0 until o.length()).map { pieces[o.getInt(it)] } }
                "drop" -> pieces.filterIndexed { idx, _ -> idx != t.getInt("drop_index") }
                "flip_byte" -> {
                    val pc = pieces[t.getInt("piece")]
                    val off = t.getInt("offset")
                    pc[off] = (pc[off].toInt() xor 0xFF).toByte()
                    pieces
                }
                else -> throw AssertionError("unknown tamper kind")
            }
            refused(t.getString("name")) { LezChunk.verifyRawPieces(m, bad) }
        }
    }

    @Test fun vectorsJsonV1ManifestsDecodeAndReencodeByteForByte() {
        val list = loadVectors().getJSONArray("v1_manifests")
        assertEquals(2, list.length())
        for (i in 0 until list.length()) {
            val bytes = hex(list.getJSONObject(i).getString("manifest_hex"))
            val m = (LezChunk.decodeInstruction(bytes) as LezChunk.Instruction.ManifestIx).manifest
            assertEquals(1, m.version)
            assertEquals(LezChunk.ENCODING_NONE, m.encoding)
            assertEquals(m.totalSize, m.originalSize)
            assertArrayEquals(bytes, LezChunk.encodeInstruction(LezChunk.Instruction.ManifestIx(m)))
        }
    }

    @Test fun vectorsJsonV2DecodeVerifyAndDecompress() {
        val list = loadVectors().getJSONArray("v2_vectors")
        val encodings = HashSet<Int>()
        for (i in 0 until list.length()) {
            val e = list.getJSONObject(i)
            val name = e.getString("name")
            val bytes = hex(e.getString("manifest_hex"))
            val m = (LezChunk.decodeInstruction(bytes) as LezChunk.Instruction.ManifestIx).manifest
            assertEquals(name, 2, m.version)
            assertEquals(name, e.getInt("encoding"), m.encoding)
            assertEquals(name, e.getLong("original_size"), m.originalSize)
            assertEquals(name, e.getLong("total_size"), m.totalSize)
            assertEquals(name, e.getInt("piece_size"), m.pieceSize)
            assertEquals(name, e.getInt("expected_total"), m.total)
            assertEquals(name, e.getString("root"), LezChunk.hexEncode(m.root))
            assertEquals(name, e.getString("file_sha256"), LezChunk.hexEncode(m.fileSha256))
            assertEquals(name, e.getString("filename"), m.filename)
            assertEquals(name, e.getString("mime"), m.mime)
            assertArrayEquals(name, bytes, LezChunk.encodeInstruction(LezChunk.Instruction.ManifestIx(m)))

            val stored = hex(e.getString("stored_hex"))
            val original = hex(e.getString("original_hex"))
            val b = LezChunk.buildBundle(stored, m.pieceSize)
            assertEquals(name, strings(e.getJSONArray("leaves")), b.leaves.map(LezChunk::hexEncode))
            assertArrayEquals(name, original, LezChunk.verifyRawPieces(m, b.pieces))
            val pd = b.pieces.mapIndexed { idx, pc -> LezChunk.PieceData(m.root, idx, m.total, pc) }
            assertArrayEquals(name, original, LezChunk.verifyAndReassemble(m, pd))
            encodings.add(m.encoding)
        }
        assertEquals(setOf(0, 1), encodings)
    }

    // ---- manifest rules ---------------------------------------------------------------------------

    @Test fun manifestVersionEncodingAndPieceSizeRules() {
        val data = mod251(1000)
        // version 1: piece size up to 64 KiB only
        manifestOf(data, 65_536, data, 1, 0).first.let { LezChunk.validateManifest(it) }
        refused("v1 piece_size 65,537") { LezChunk.validateManifest(manifestOf(data, 65_537, data, 1, 0).first) }
        // version 2: up to 448 KiB
        LezChunk.validateManifest(manifestOf(data, 458_752, data, 2, 0).first)
        refused("v2 piece_size 458,753") { LezChunk.validateManifest(manifestOf(data, 458_753, data, 2, 0).first) }
        // unknown version and encoding
        refused("version 3") { LezChunk.validateManifest(manifestOf(data, 64, data, 3, 0).first) }
        refused("version 0") { LezChunk.validateManifest(manifestOf(data, 64, data, 0, 0).first) }
        refused("encoding 2") { LezChunk.validateManifest(manifestOf(data, 64, data, 2, 2).first) }
        // encoding 0 must have original_size == total_size; v1 can't carry an encoding
        refused("enc 0 size mismatch") { LezChunk.validateManifest(manifestOf(data, 64, data, 2, 0, originalSize = 999).first) }
        refused("v1 with zstd") { LezChunk.validateManifest(manifestOf(data, 64, data, 1, 1).first) }
        // original_size bounds
        refused("original_size 0") { LezChunk.validateManifest(manifestOf(data, 64, data, 2, 1, originalSize = 0).first) }
        refused("original_size > 4 GiB") {
            LezChunk.validateManifest(manifestOf(data, 64, data, 2, 1, originalSize = (1L shl 32) + 1).first)
        }
        LezChunk.validateManifest(manifestOf(data, 64, data, 2, 1, originalSize = 1L shl 32).first)
    }

    @Test fun unknownVersionOrEncodingOnTheWireIsRefused() {
        val data = mod251(100)
        val v2 = LezChunk.encodeInstruction(
            LezChunk.Instruction.ManifestIx(manifestOf(Zstd.compress(data, 19), 64, data, 2, 1).first)
        )
        LezChunk.decodeInstruction(v2) // ok
        // encoding byte sits 9 bytes from the end
        val enc2 = v2.copyOf().also { it[it.size - 9] = 2 }
        refused("encoding 2 on the wire") { LezChunk.decodeInstruction(enc2) }
        // version byte (after the instruction tag) set to 3: decodes as v1 layout, then refused
        val ver3 = v2.copyOf().also { it[1] = 3 }
        refused("version 3 on the wire") { LezChunk.decodeInstruction(ver3) }
        // a version 1 manifest followed by a v2 tail: trailing bytes refused
        val v1 = LezChunk.encodeInstruction(LezChunk.Instruction.ManifestIx(manifestOf(data, 64, data, 1, 0).first))
        refused("v1 with trailing tail") { LezChunk.decodeInstruction(v1 + ByteArray(9)) }
        // a v2 manifest cut short
        refused("v2 without its tail") { LezChunk.decodeInstruction(v2.copyOf(v2.size - 9)) }
        // a piece of 458,752 bytes decodes; one byte more is refused
        val root = ByteArray(32) { 1 }
        val big = LezChunk.encodeInstruction(LezChunk.Instruction.Piece(LezChunk.PieceData(root, 0, 1, ByteArray(458_752))))
        assertEquals(458_752, (LezChunk.decodeInstruction(big) as LezChunk.Instruction.Piece).piece.data.size)
        val tooBig = big.copyOf(big.size + 1).also {
            val n = 458_753
            // tag(1) root(32) index(4) total(4) then the data length (u32) at offset 41
            it[41] = (n and 0xFF).toByte(); it[42] = ((n ushr 8) and 0xFF).toByte(); it[43] = ((n ushr 16) and 0xFF).toByte()
        }
        refused("piece of 458,753 bytes") { LezChunk.decodeInstruction(tooBig) }
    }

    // ---- zstd: the capped decode -------------------------------------------------------------------

    @Test fun zipBombIsRefusedAndTheCapIsExact() {
        val zeros = ByteArray(8 shl 20)
        val bomb = Zstd.compress(zeros, 19)
        assertTrue("8 MiB of zeros compresses to ${bomb.size} bytes", bomb.size < 4096)
        try {
            LezChunk.zstdDecompressCapped(bomb, 1000)
            fail("bomb must be refused")
        } catch (e: LezChunk.ZstdRefusedException) {
            assertTrue(e.message!!, e.message!!.contains("more than original_size"))
        }
        assertEquals(8 shl 20, LezChunk.zstdDecompressCapped(bomb, (8 shl 20).toLong()).size)
        refused("one byte under") { LezChunk.zstdDecompressCapped(bomb, (8 shl 20) - 1L) }
        refused("not zstd") { LezChunk.zstdDecompressCapped("not zstd".toByteArray(), 100) }
        refused("truncated") { LezChunk.zstdDecompressCapped(Zstd.compress(mod251(5000), 19).let { it.copyOf(it.size - 3) }, 5000) }
        refused("trailing garbage") { LezChunk.zstdDecompressCapped(Zstd.compress(mod251(5000), 19) + byteArrayOf(1, 2, 3, 4, 5), 5000) }
    }

    @Test fun aStreamWithABigWindowAndNoContentSizeIsAccepted() {
        // What `zstd --ultra -22 --long=27` from a pipe writes: a streamed frame (no content size) declaring a
        // 128 MiB window. The Rust reference opens it, so this reader must too.
        val original = (0 until 20_000).joinToString("") { "row ${it * 31 % 977};" }.toByteArray()
        val bos = java.io.ByteArrayOutputStream()
        com.github.luben.zstd.ZstdOutputStream(bos).use { z ->
            z.setLevel(19)
            z.setLong(27)
            z.write(original)
        }
        val stream = bos.toByteArray()
        assertArrayEquals(original, LezChunk.zstdDecompressCapped(stream, original.size.toLong()))
        refused("same stream, cap one byte short") { LezChunk.zstdDecompressCapped(stream, original.size - 1L) }
    }

    @Test fun zipBombManifestThroughTheRpcIsRefusedAfterThePiecesCheck() {
        val rpc = FakeRpc()
        // The stored bytes really are a zstd stream of 8 MiB of zeros; the manifest claims a 1,000-byte original.
        val bomb = Zstd.compress(ByteArray(8 shl 20), 19)
        val small = ByteArray(1000)
        val hash = putFile(rpc, small, 1024, zstd = true, storedOverride = bomb)
        val res = LezChunk.fetchAndVerify(hash, rpc, listOf(programId))
        assertTrue("$res", res is LezChunk.FetchResult.Unverified)
        assertEquals("This file's compressed data doesn't match its manifest.", (res as LezChunk.FetchResult.Unverified).message)
    }

    @Test fun wrongOriginalSizeIsRefused() {
        val original = ("<p>hello zstd</p>\n".repeat(400)).toByteArray(StandardCharsets.UTF_8)
        val rpc = FakeRpc()
        val ok = putFile(rpc, original, 512, zstd = true)
        assertArrayEquals(original, (LezChunk.fetchAndVerify(ok, rpc, listOf(programId)) as LezChunk.FetchResult.Ok).file.bytes)
        val under = putFile(rpc, original, 512, zstd = true, originalSize = original.size - 1L)
        assertTrue(LezChunk.fetchAndVerify(under, rpc, listOf(programId)) is LezChunk.FetchResult.Unverified)
        val over = putFile(rpc, original, 512, zstd = true, originalSize = original.size + 1L)
        assertTrue(LezChunk.fetchAndVerify(over, rpc, listOf(programId)) is LezChunk.FetchResult.Unverified)
    }

    @Test fun corruptedPieceIsRefusedBeforeDecompressing() {
        // numbered lines: compresses, but not to a single 64-byte piece
        val original = (0 until 2000).joinToString("") { "<li>item ${it * 7919 % 10007}</li>\n" }.toByteArray(StandardCharsets.UTF_8)
        val stored = Zstd.compress(original, 19)
        val (m, b) = manifestOf(stored, 64, original, 2, 1)
        assertTrue("several pieces (${b.total})", b.total > 2)
        assertArrayEquals(original, LezChunk.verifyRawPieces(m, b.pieces))
        val bad = b.pieces.map { it.copyOf() }.also { it[1][0] = (it[1][0].toInt() xor 1).toByte() }
        try {
            LezChunk.verifyRawPieces(m, bad)
            fail("corrupted piece must be refused")
        } catch (e: IllegalArgumentException) {
            assertFalse("refused by the Merkle root, not the decoder: ${e.message}", e is LezChunk.ZstdRefusedException)
            assertTrue(e.message!!, e.message!!.contains("Merkle root"))
        }
        // A manifest honestly built over corrupted stored bytes passes the root but not the decode / SHA-256.
        val corruptStored = stored.copyOf().also { it[it.size / 2] = (it[it.size / 2].toInt() xor 0x55).toByte() }
        val (m2, b2) = manifestOf(corruptStored, 64, original, 2, 1)
        refused("corrupt zstd stream under a matching root") { LezChunk.verifyRawPieces(m2, b2.pieces) }
        // Same bytes, wrong file_sha256.
        refused("wrong file_sha256") { LezChunk.verifyRawPieces(m.copy(fileSha256 = ByteArray(32)), b.pieces) }
    }

    // ---- end to end: a v2 zstd file with full 448 KiB pieces ------------------------------------------

    private fun randomBytes(n: Int, seed: Long) = ByteArray(n).also { Random(seed).nextBytes(it) }

    @Test fun v2ZstdFileWithFullSizePiecesLoadsThroughFetchAndVerifyCacheAndProbe() {
        // Random data doesn't compress, so the stored stream is just over 600,000 bytes: one full 458,752-byte piece.
        val original = randomBytes(600_000, 7)
        val rpc = FakeRpc()
        val hash = putFile(rpc, original, LezChunk.MAX_PIECE, zstd = true)
        val manifestTx = rpc.txs.getValue(hash)
        val m = ((LezChunk.decodeInstruction(LezChunk.decodePublicTransaction(manifestTx).rootMessage)) as LezChunk.Instruction.ManifestIx).manifest
        assertEquals(2, m.total)
        assertEquals(LezChunk.MAX_PIECE, m.pieceSize)
        assertEquals(600_000L, m.originalSize)

        val cache = LnsVerifier.VerifiedCache()
        val res = LezChunk.fetchAndVerify(hash, rpc, listOf(otherProgramId, programId), cache = cache)
        assertTrue("$res", res is LezChunk.FetchResult.Ok)
        assertArrayEquals(original, (res as LezChunk.FetchResult.Ok).file.bytes)
        assertFalse(res.file.fromCache)
        assertEquals(3, rpc.calls)

        // Second read: the manifest only, then the cache (compared with original_size, not the stored size).
        val again = LezChunk.fetchAndVerify(hash, rpc, listOf(programId), cache = cache) as LezChunk.FetchResult.Ok
        assertTrue(again.file.fromCache)
        assertArrayEquals(original, again.file.bytes)
        assertEquals(4, rpc.calls)

        // The size probe says the ORIGINAL size (media plans use it).
        assertEquals(600_000L, LezChunk.probeManifestSize(hash, rpc, listOf(programId)))

        // Through the browser's byte source.
        val src = LnsVerifier.LezChunkByteSource(rpc, listOf(programId))
        val cid = LezChunk.cidFromHashHex(hash)
        assertEquals(600_000L, src.probeSize("", cid))
        val blob = src.fetchBlob("", cid, 8 * 1024 * 1024)
        assertNotNull(blob)
        assertArrayEquals(original, blob!!.bytes)
        assertEquals("text/html", blob.declaredMime)
    }

    @Test fun v2CompressedHtmlLoadsThroughTheSiteLoaderByCid() {
        val html = ("<!doctype html><title>v2</title>" + "<p>compressed paragraph</p>\n".repeat(3000)).toByteArray()
        val rpc = FakeRpc()
        val hash = putFile(rpc, html, 4096, zstd = true)
        val resolver = LnsNameResolver(
            registry = LezChunk.base58Encode(ByteArray(32) { 9 }),
            rpcHost = "lez.example",
            fetcher = object : LnsNameResolver.AccountStateFetcher {
                override fun fetchAccountState(accountId: String, programId: String): ByteArray? = null
            },
        )
        val loader = LnsVerifier.SiteLoader(
            resolver = resolver,
            storageSourceProvider = { null },
            gatewaySourceProvider = { null },
            lezChunkFetcherProvider = { rpc },
            defaultChunkPrograms = listOf(otherProgramId, programId),
        )
        val out = loader.open("cid://" + LezChunk.cidFromHashHex(hash))
        assertTrue("$out", out is LnsVerifier.SiteLoadOutcome.Loaded)
        assertArrayEquals(html, (out as LnsVerifier.SiteLoadOutcome.Loaded).file.bytes)
        assertEquals("text/html", out.file.mime)

        // Not in the profile's list: refused.
        val strict = LnsVerifier.SiteLoader(
            resolver = resolver,
            storageSourceProvider = { null },
            gatewaySourceProvider = { null },
            lezChunkFetcherProvider = { rpc },
            defaultChunkPrograms = listOf(otherProgramId),
        )
        assertFalse(strict.open("cid://" + LezChunk.cidFromHashHex(hash)) is LnsVerifier.SiteLoadOutcome.Loaded)
    }

    @Test fun oversizedOriginalSizeIsRefusedWithoutFetchingPieces() {
        val rpc = FakeRpc()
        val tiny = Zstd.compress(ByteArray(100), 19)
        val bundle = LezChunk.buildBundle(tiny, 64)
        val fakeTxs = (0 until bundle.total).map { LezChunk.sha256("p-$it".toByteArray()) }
        val m = LezChunk.Manifest(
            version = 2, root = bundle.root, totalSize = bundle.totalSize, pieceSize = 64, total = bundle.total,
            fileSha256 = ByteArray(32) { 3 }, filename = "big.bin", mime = "application/octet-stream",
            pieceTxs = fakeTxs, encoding = 1, originalSize = 9L * 1024 * 1024,
        )
        val hash = LezChunk.hexEncode(rpc.put(account, program, LezChunk.Instruction.ManifestIx(m)))
        val res = LezChunk.fetchAndVerify(hash, rpc, listOf(programId))
        assertTrue("$res", res is LezChunk.FetchResult.Unverified)
        assertTrue((res as LezChunk.FetchResult.Unverified).message.contains("too large"))
        assertEquals(1, rpc.calls)
        // A byte source asked for at most 50 bytes refuses a file whose original is 100 bytes, before any piece.
        val rpc2 = FakeRpc()
        val h2 = putFile(rpc2, ByteArray(100), 64, zstd = true)
        try {
            LnsVerifier.LezChunkByteSource(rpc2, listOf(programId)).fetchBlob("", LezChunk.cidFromHashHex(h2), 50)
            fail("over the caller's cap")
        } catch (_: LnsVerifier.BlobUnverifiedException) {
        }
        assertEquals(1, rpc2.calls)
    }

    // ---- accepted program ids ----------------------------------------------------------------------

    @Test fun programIdListAcceptsAnyListedIdAndRefusesOthers() {
        val rpc = FakeRpc()
        val data = mod251(3000)
        val onOther = putFile(rpc, data, 1024, zstd = false, prog = otherProgram)
        assertTrue(LezChunk.fetchAndVerify(onOther, rpc, listOf(programId, otherProgramId)) is LezChunk.FetchResult.Ok)
        assertTrue(LezChunk.fetchAndVerify(onOther, rpc, listOf(programId)) is LezChunk.FetchResult.Unverified)
        assertNull(LezChunk.probeManifestSize(onOther, rpc, listOf(programId)))
        assertEquals(3000L, LezChunk.probeManifestSize(onOther, rpc, listOf(otherProgramId)))
        // empty = not pinned (no profile), as before
        assertTrue(LezChunk.fetchAndVerify(onOther, rpc, emptyList()) is LezChunk.FetchResult.Ok)
        // a malformed id refuses instead of turning the check off
        val bad = LezChunk.fetchAndVerify(onOther, rpc, listOf(otherProgramId, "not-a-program-id"))
        assertEquals("Invalid ChunkTech program ID.", (bad as LezChunk.FetchResult.Unverified).message)
        // pieces must still go to the manifest's own program, even if both programs are listed
        val rpc2 = FakeRpc()
        val b = LezChunk.buildBundle(data, 1024)
        val mixed = b.pieces.mapIndexed { i, pc ->
            rpc2.put(account, if (i == 1) otherProgram else program, LezChunk.Instruction.Piece(LezChunk.PieceData(b.root, i, b.total, pc)))
        }
        val (m, _) = manifestOf(data, 1024, data, 1, 0, mixed)
        val mh = LezChunk.hexEncode(rpc2.put(account, program, LezChunk.Instruction.ManifestIx(m)))
        assertTrue(LezChunk.fetchAndVerify(mh, rpc2, listOf(programId, otherProgramId)) is LezChunk.FetchResult.Unverified)
    }

    @Test fun shippedProfileListsTheProgramIdsAndOldStringFormStillPins() {
        val shipped = listOf("../../app/lez04.json", "../app/lez04.json", "app/lez04.json").map { java.io.File(it) }.first { it.isFile }
        val cfg = LnsNameResolver.loadConfig(null, null, shipped.readText())
        assertTrue("shipped lez_chunk list: ${cfg.lezChunkPrograms}", cfg.lezChunkPrograms.isNotEmpty())
        // version 1 program and the version 2 (lean) program, both accepted
        assertEquals(
            listOf("G6P3usoP91WiTi8ZnvtMLfPgayK5z8wCtoXqC4uJmCHE", "Gh1qTEPBjXcSTrWFuyG5vH3WqtKYesMCHoALGCjKCRVb"),
            cfg.lezChunkPrograms,
        )
        val shippedJson = JSONObject(shipped.readText())
        assertTrue("lez_chunk is a list", shippedJson.get("lez_chunk") is JSONArray)
        val preset = shippedJson.getJSONArray("presets").getJSONObject(0)
        assertEquals(strings(shippedJson.getJSONArray("lez_chunk")), strings(preset.getJSONArray("lez_chunk")))

        // one id as text (profiles from before the list)
        val old = """{"rpc_url":"https://lez.example/","lns_registry":"$programId","lez_chunk":"$otherProgramId"}"""
        assertEquals(listOf(otherProgramId), LnsNameResolver.loadConfig(null, null, old).lezChunkPrograms)
        // invalid entries are dropped, valid ones kept
        val mixed = """{"rpc_url":"https://lez.example/","lez_chunk":["nope", "$programId", null, 5, "$otherProgramId"]}"""
        assertEquals(listOf(programId, otherProgramId), LnsNameResolver.loadConfig(null, null, mixed).lezChunkPrograms)
        // an override on another RPC drops the shipped pins
        val dir = java.nio.file.Files.createTempDirectory("lez04").toFile()
        try {
            java.io.File(dir, "wallet-net04-config.json").writeText("""{"rpc_url":"https://other.example/"}""")
            assertEquals(emptyList<String>(), LnsNameResolver.loadConfig(null, dir, shipped.readText()).lezChunkPrograms)
            java.io.File(dir, "wallet-net04-config.json").writeText("""{"rpc_url":"https://other.example/","lez_chunk":["$programId"]}""")
            assertEquals(listOf(programId), LnsNameResolver.loadConfig(null, dir, shipped.readText()).lezChunkPrograms)
        } finally {
            dir.deleteRecursively()
        }
    }

    // ---- the real HTTP reader with a full-size piece -------------------------------------------------

    @Test fun httpTransactionFetcherCarriesAFull448KiBPieceTransaction() {
        val original = randomBytes(470_000, 11)
        val rpc = FakeRpc()
        val hash = putFile(rpc, original, LezChunk.MAX_PIECE, zstd = true)
        // A tiny JSON-RPC server on loopback (plain sockets, like NodeApiTest): answers getTransaction from the fake chain.
        val server = java.net.ServerSocket(0, 50, java.net.InetAddress.getByName("127.0.0.1"))
        Thread {
            while (!server.isClosed) {
                val c = try { server.accept() } catch (_: Exception) { break }
                try {
                    c.soTimeout = 10_000
                    val input = java.io.BufferedInputStream(c.getInputStream())
                    val head = StringBuilder()
                    while (!head.endsWith("\r\n\r\n")) {
                        val ch = input.read()
                        if (ch < 0) break
                        head.append(ch.toChar())
                    }
                    val len = Regex("(?i)content-length: *(\\d+)").find(head)!!.groupValues[1].toInt()
                    val body = ByteArray(len)
                    var off = 0
                    while (off < len) { val n = input.read(body, off, len - off); if (n < 0) break; off += n }
                    val txHex = JSONObject(String(body, StandardCharsets.UTF_8)).getJSONArray("params").getString(0)
                    val raw = rpc.txs[txHex]
                    val reply = JSONObject().put("jsonrpc", "2.0").put("id", 1)
                        .put("result", if (raw == null) JSONObject.NULL else Base64.getEncoder().encodeToString(raw))
                        .toString().toByteArray(StandardCharsets.UTF_8)
                    val out = c.getOutputStream()
                    out.write(("HTTP/1.1 200 OK\r\nContent-Type: application/json\r\nContent-Length: ${reply.size}\r\n" +
                        "Connection: close\r\n\r\n").toByteArray(StandardCharsets.US_ASCII))
                    out.write(reply)
                    out.flush()
                } catch (_: Exception) {
                } finally {
                    try { c.close() } catch (_: Exception) {}
                }
            }
        }.apply { isDaemon = true; start() }
        try {
            val http = LezChunk.HttpTransactionFetcher("http://127.0.0.1:${server.localPort}/")
            val biggest = rpc.txs.values.maxOf { it.size }
            assertTrue("a full piece transaction ($biggest bytes)", biggest > LezChunk.MAX_PIECE)
            val res = LezChunk.fetchAndVerify(hash, http, listOf(programId), parallelism = 1)
            assertTrue("$res", res is LezChunk.FetchResult.Ok)
            assertArrayEquals(original, (res as LezChunk.FetchResult.Ok).file.bytes)
        } finally {
            server.close()
        }
    }

    // ---- a real version 2 file from the official testnet, offline -------------------------------------

    /**
     * The three transactions of CID zz3MgqSM5AzPQMtbnmETiw71PuVnGmx9U83j8AyonzxCZD1dAipc7 as getTransaction returned
     * them on 2026-12-07 (resources/lezchunk/v2-testnet/<tx hash>.b64): a zstd file of 748,544 bytes in 2 pieces,
     * sent to the v2 lean program Gh1qTE…. Read through the real verify path with the shipped program list.
     */
    @Test fun realTestnetV2FileVerifiesOffline() {
        val manifestHash = "e72135d061802710cd21ab384a8d075f39a687460249edb9af91137fbcc7b208"
        val hashes = listOf(
            manifestHash,
            "a2a9475e872c9dafdd476d32ca149004bb519465b6c074c65680444b951bc0a4",
            "369a4f9c498fb6a2204206691c6cf11a4303a6c9fe73ab47ac52496a2be4d1bb",
        )
        val rpc = FakeRpc()
        for (h in hashes) {
            val b64 = javaClass.classLoader!!.getResource("lezchunk/v2-testnet/$h.b64")!!.readText().trim()
            rpc.txs[h] = Base64.getMimeDecoder().decode(b64)
        }
        val cid = "zz3MgqSM5AzPQMtbnmETiw71PuVnGmx9U83j8AyonzxCZD1dAipc7"
        assertEquals(manifestHash, LezChunk.hashFromCid(cid))
        val raw = rpc.txs.getValue(manifestHash)
        val call = LezChunk.decodePublicTransaction(raw)
        assertEquals("Gh1qTEPBjXcSTrWFuyG5vH3WqtKYesMCHoALGCjKCRVb", LezChunk.base58Encode(call.programAccountId))
        val m = (LezChunk.decodeInstruction(call.rootMessage) as LezChunk.Instruction.ManifestIx).manifest
        assertEquals(2, m.version)
        assertEquals(LezChunk.ENCODING_ZSTD, m.encoding)
        assertEquals(748_544L, m.originalSize)
        assertEquals(2, m.total)

        val shipped = listOf("../../app/lez04.json", "../app/lez04.json", "app/lez04.json").map { java.io.File(it) }.first { it.isFile }
        val programs = LnsNameResolver.loadConfig(null, null, shipped.readText()).lezChunkPrograms
        val res = LezChunk.fetchAndVerify(manifestHash, rpc, programs)
        assertTrue("$res", res is LezChunk.FetchResult.Ok)
        val bytes = (res as LezChunk.FetchResult.Ok).file.bytes
        assertEquals(748_544, bytes.size)
        assertEquals("6ef034f7a7ac2823cae7dcd51521237508048df3a7ecee44d720d5e18307d9da", LezChunk.hexEncode(LezChunk.sha256(bytes)))
        // the size probe gives the original size; only the v1 program listed: refused
        assertEquals(748_544L, LezChunk.probeManifestSize(manifestHash, rpc, programs))
        assertTrue(LezChunk.fetchAndVerify(manifestHash, rpc, listOf("G6P3usoP91WiTi8ZnvtMLfPgayK5z8wCtoXqC4uJmCHE")) is LezChunk.FetchResult.Unverified)
    }
}
