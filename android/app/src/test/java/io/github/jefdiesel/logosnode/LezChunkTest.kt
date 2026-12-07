package io.github.jefdiesel.logosnode

import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.ByteArrayOutputStream
import java.nio.charset.StandardCharsets
import java.nio.file.Files

/**
 * Unit tests for ChunkTech (`lez-chunk` v1) CID detection, vectors.json compliance,
 * site-info rules, and end-to-end verified fetching via a fake LEZ RPC (no network).
 */
class LezChunkTest {

    private val roykeaneCid = "zz3MgqSM4zcwmcCFLDHN9wwn7eaEB1in92mAp7cbr3c73yr3ispNb"
    private val roykeaneHash = "4d0e28ecd389c49387b5fc26d745719552a1d98fbefd7c54407bdbe6f47df560"
    private val basecampCid = "zz3MgqSM51NLftJAXR78DJxXHjVKvugoDyb1fcqPqWemgNZVEAxNp"
    private val basecampHash = "582c077edf5fa6cef0ae8fcb53d6784d45f26560fff9a1d2003dfb6b802509e5"
    private val registry = "6Yxj5k8AiuBSuMAYVQFGrYKjJGUSSaWWgoB9D9XXN3gA"
    private val nowMs = 1_800_000_000_000L

    private class FakeRpc : LezChunk.TransactionFetcher {
        val txs = HashMap<String, ByteArray>()
        var calls = 0

        fun putPublicTx(account: ByteArray, program: ByteArray, ix: LezChunk.Instruction): ByteArray {
            val raw = LezChunk.encodePublicTransaction(account, program, LezChunk.encodeInstruction(ix))
            val hash = LezChunk.publicTxHash(raw)
            txs[LezChunk.hexEncode(hash)] = raw
            return hash
        }

        override fun fetchTransaction(txHashHex: String): ByteArray? {
            calls++
            return txs[txHashHex.lowercase()]
        }
    }

    private class FakeChain : LnsNameResolver.AccountStateFetcher {
        val states = HashMap<Pair<String, String>, ByteArray>()
        var calls = 0

        fun put(account: String, program: String, bytes: ByteArray) {
            states[account to program] = bytes
        }

        override fun fetchAccountState(accountId: String, programId: String): ByteArray? {
            calls++
            return states[accountId to programId]
        }
    }

    private class CountingByteSource(override val label: String) : LnsVerifier.ByteSource {
        var fetchCalls = 0
        override fun fetch(name: String, cid: String, maxBytes: Int): ByteArray? {
            fetchCalls++
            return null
        }
    }

    /** Fails the test immediately if ever asked to fetch, stream, or probe any CID. */
    private class FailingByteSource(override val label: String) : LnsVerifier.ByteSource {
        override fun fetch(name: String, cid: String, maxBytes: Int): ByteArray? =
            throw AssertionError("$label must never be asked for CID $cid")

        override fun fetchBlob(name: String, cid: String, maxBytes: Int): LnsVerifier.FetchedBlob? =
            throw AssertionError("$label must never be asked for CID $cid")

        override fun openStream(name: String, cid: String): LnsVerifier.BlobStream? =
            throw AssertionError("$label must never be asked to stream CID $cid")

        override fun probeSize(name: String, cid: String): Long? =
            throw AssertionError("$label must never be asked to probe CID $cid")
    }

    /** Fake Storage/gateway source that serves known non-lez-chunk CIDs and fails if asked for a lez-chunk CID. */
    private class StrictStorageByteSource(
        override val label: String,
        val byCid: MutableMap<String, ByteArray> = HashMap(),
    ) : LnsVerifier.ByteSource {
        var fetchCalls = 0
        override fun fetch(name: String, cid: String, maxBytes: Int): ByteArray? {
            if (LezChunk.hashFromCid(cid) != null) {
                throw AssertionError("$label must never be asked for lez-chunk CID $cid")
            }
            fetchCalls++
            return byCid[cid]
        }

        override fun openStream(name: String, cid: String): LnsVerifier.BlobStream? {
            if (LezChunk.hashFromCid(cid) != null) {
                throw AssertionError("$label must never be asked to stream lez-chunk CID $cid")
            }
            return super.openStream(name, cid)
        }

        override fun probeSize(name: String, cid: String): Long? {
            if (LezChunk.hashFromCid(cid) != null) {
                throw AssertionError("$label must never be asked to probe lez-chunk CID $cid")
            }
            return byCid[cid]?.size?.toLong()
        }
    }

    private fun putChunkFile(
        rpc: FakeRpc,
        account: ByteArray,
        program: ByteArray,
        data: ByteArray,
        pieceSize: Int = 1024,
        filename: String = "file.bin",
        mime: String = "application/octet-stream",
    ): Pair<String, String> {
        val bundle = LezChunk.buildBundle(data, pieceSize)
        val pieceHashes = bundle.pieces.mapIndexed { idx, bytes ->
            rpc.putPublicTx(
                account,
                program,
                LezChunk.Instruction.Piece(LezChunk.PieceData(bundle.root, idx, bundle.total, bytes)),
            )
        }
        val manifest = LezChunk.Manifest(
            version = LezChunk.FORMAT_VERSION,
            root = bundle.root,
            totalSize = bundle.totalSize,
            pieceSize = bundle.pieceSize,
            total = bundle.total,
            fileSha256 = bundle.fileSha256,
            filename = filename,
            mime = mime,
            pieceTxs = pieceHashes,
        )
        val manifestHash = rpc.putPublicTx(account, program, LezChunk.Instruction.ManifestIx(manifest))
        return LezChunk.cidFromHash(manifestHash) to LezChunk.hexEncode(bundle.fileSha256)
    }

    // ---- 1. CID detection & URL parsing --------------------------------------------------------

    @Test fun detectsLezChunkCidsAndRejectsStorageAndGarbage() {
        assertEquals(roykeaneHash, LezChunk.hashFromCid(roykeaneCid))
        assertEquals(roykeaneCid, LezChunk.cidFromHashHex(roykeaneHash))

        assertEquals(basecampHash, LezChunk.hashFromCid(basecampCid))
        assertEquals(basecampCid, LezChunk.cidFromHashHex(basecampHash))

        // Base58 leading-zero round-trip
        assertArrayEquals(byteArrayOf(0, 0, 1), LezChunk.base58Decode("112"))
        assertEquals("112", LezChunk.base58Encode(byteArrayOf(0, 0, 1)))
        assertNull(LezChunk.base58Decode("0OIl"))

        // Non-lez-chunk CIDs and garbage MUST return null
        for (other in listOf(
            "zDvZRwzkwy8U9G8BuXwVDnG1vaJ364vacKKWR1BScb6EYBs1gc3K",
            "zDvZRwzm4VddExampleNotLezChunkAAAAAAAAAAAAAAAAAAAAAAAAAA",
            "bafybeigdyrzt5sfp7udm7hu76uh7y26nf3efuylqabf3oclgtqy55fbzdi",
            "z111",
            "z",
            "",
            "not-a-cid",
            "zz3MgqSM4zcwmcCFLDHN9wwn7eaEB1in92mAp7cbr3c73yr3ispN0", // '0' not base58
            "a".repeat(81),
        )) {
            assertNull("Expected non-lez-chunk: $other", LezChunk.hashFromCid(other))
        }
    }

    @Test fun parseUrlAcceptsBareAndCidSchemeLezChunkAndKeepsOtherRules() {
        val bare = LnsUrl.parseUrl(roykeaneCid) as LnsUrl.ParsedUrl.Cid
        assertEquals(roykeaneCid, bare.cid)
        assertEquals("/", bare.path)
        assertEquals("cid://$roykeaneCid", bare.canonical)

        val padded = LnsUrl.parseUrl("  $roykeaneCid  ") as LnsUrl.ParsedUrl.Cid
        assertEquals(roykeaneCid, padded.cid)

        val prefixed = LnsUrl.parseUrl("cid://$roykeaneCid") as LnsUrl.ParsedUrl.Cid
        assertEquals(roykeaneCid, prefixed.cid)
        assertEquals("cid://$roykeaneCid", prefixed.canonical)

        // Normal LNS names and bare Storage CIDs keep their old behavior
        val name = LnsUrl.parseUrl("zebra") as LnsUrl.ParsedUrl.Lns
        assertEquals("zebra", name.name)
        assertTrue(LnsUrl.parseUrl("zDvZRwzm4VddExampleNotLezChunkAAAAAAAAAAAAAAAAAAAAAAAAAA") is LnsUrl.ParsedUrl.Invalid)
    }

    // ---- 2. vectors.json: chunking, leaves, Merkle root, Borsh round-trip, tamper refusal ------

    private fun patternMod251(size: Int): ByteArray = ByteArray(size) { (it % 251).toByte() }

    private fun makeManifestAndPieces(data: ByteArray, pieceSize: Int): Pair<LezChunk.Manifest, List<LezChunk.PieceData>> {
        val bundle = LezChunk.buildBundle(data, pieceSize)
        val pieceTxs = (0 until bundle.total).map { i ->
            LezChunk.sha256("mock-tx-$i".toByteArray(StandardCharsets.UTF_8))
        }
        val manifest = LezChunk.Manifest(
            version = LezChunk.FORMAT_VERSION,
            root = bundle.root,
            totalSize = bundle.totalSize,
            pieceSize = bundle.pieceSize,
            total = bundle.total,
            fileSha256 = bundle.fileSha256,
            filename = "sample.bin",
            mime = "application/octet-stream",
            pieceTxs = pieceTxs,
        )
        val pieces = bundle.pieces.mapIndexed { i, bytes ->
            LezChunk.PieceData(root = bundle.root, index = i, total = bundle.total, data = bytes)
        }
        return manifest to pieces
    }

    private fun assertThrowsIllegalArgument(label: String, block: () -> Unit) {
        var threw = false
        try {
            block()
        } catch (_: IllegalArgumentException) {
            threw = true
        }
        assertTrue("Expected IllegalArgumentException for $label", threw)
    }

    @Test fun vectorsJsonAllPassBorshRoundTripAndTamperCasesFail() {
        // Vector 0: empty-refused
        assertThrowsIllegalArgument("empty-refused") {
            LezChunk.buildBundle(ByteArray(0), 4)
        }

        data class Vector(
            val name: String,
            val pieceSize: Int,
            val data: ByteArray,
            val expectedTotal: Int,
            val expectedFileSha: String,
            val expectedLeaves: List<String>,
            val expectedRoot: String,
            val expectedPiecesHex: List<String>? = null,
        )

        val vectors = listOf(
            Vector(
                name = "one-byte",
                pieceSize = 4,
                data = LezChunk.hexDecode("2a")!!,
                expectedTotal = 1,
                expectedFileSha = "684888c0ebb17f374298b65ee2807526c066094c701bcc7ebbe1c1095f494fc1",
                expectedLeaves = listOf("1e8cd1e696689edc551fc0019891e9cc99439efd2bb51bf6cfe26665cb5ccec8"),
                expectedRoot = "1e8cd1e696689edc551fc0019891e9cc99439efd2bb51bf6cfe26665cb5ccec8",
                expectedPiecesHex = listOf("2a"),
            ),
            Vector(
                name = "exactly-P",
                pieceSize = 4,
                data = LezChunk.hexDecode("00010203")!!,
                expectedTotal = 1,
                expectedFileSha = "054edec1d0211f624fed0cbca9d4f9400b0e491c43742af2c5b0abebf0c990d8",
                expectedLeaves = listOf("02b193adee20d666a1b143ed3409c8ed8fcfc5a59728770cad346b78fe1545bc"),
                expectedRoot = "02b193adee20d666a1b143ed3409c8ed8fcfc5a59728770cad346b78fe1545bc",
                expectedPiecesHex = listOf("00010203"),
            ),
            Vector(
                name = "P-plus-1",
                pieceSize = 4,
                data = LezChunk.hexDecode("0001020304")!!,
                expectedTotal = 2,
                expectedFileSha = "08bb5e5d6eaac1049ede0893d30ed022b1a4d9b5b48db414871f51c9cb35283d",
                expectedLeaves = listOf(
                    "02b193adee20d666a1b143ed3409c8ed8fcfc5a59728770cad346b78fe1545bc",
                    "8c883de961c35aa5a93655eae33ca1d97e6e5df1fc9f4c1872fca7fc1ca621c4",
                ),
                expectedRoot = "1c892b6331c3be8816edd7c84ec21286b3fadaed7516dd04d9b8be0e719da1ec",
                expectedPiecesHex = listOf("00010203", "04"),
            ),
            Vector(
                name = "3P-minus-1",
                pieceSize = 4,
                data = LezChunk.hexDecode("000102030405060708090a")!!,
                expectedTotal = 3,
                expectedFileSha = "78a6273103d17c39a0b6126e226cec70e33337f4bc6a38067401b54a33e78ead",
                expectedLeaves = listOf(
                    "02b193adee20d666a1b143ed3409c8ed8fcfc5a59728770cad346b78fe1545bc",
                    "d2f3a4d8d034e9e9765012e08bbac309f55f867a46c6f6d7c53c66b956abff47",
                    "01aa07c55c6dba03281f4e3ef250979d7e4ad3a6a0818e9e6c6139d9c9c86562",
                ),
                expectedRoot = "38017f8e6c68c9aaca52b6687cac48bce43b9ce946112d87da785bc190fa4e09",
                expectedPiecesHex = listOf("00010203", "04050607", "08090a"),
            ),
            Vector(
                name = "five-pieces-odd-tree",
                pieceSize = 4,
                data = LezChunk.hexDecode("000102030405060708090a0b0c0d0e0f10111213")!!,
                expectedTotal = 5,
                expectedFileSha = "e7aebf577f60412f0312d442c70a1fa6148c090bf5bab404caec29482ae779e8",
                expectedLeaves = listOf(
                    "02b193adee20d666a1b143ed3409c8ed8fcfc5a59728770cad346b78fe1545bc",
                    "d2f3a4d8d034e9e9765012e08bbac309f55f867a46c6f6d7c53c66b956abff47",
                    "61fd691805c1bff9897396a0ba814aa8990c89b1f9eb4fe3d9f93800efde0f65",
                    "ebd714ac0be7b8b0f124f063cf5069698cbe9dc70732db156178d2c3db557bb5",
                    "d3bd7e7ee9318301b2b5618ead11f6faced9ab461659b35f33f92a68d6e4c759",
                ),
                expectedRoot = "9cc8c78262bb8c8128dabb14d96ce5c17444da1957937591599cd3eaceccf8e0",
                expectedPiecesHex = listOf("00010203", "04050607", "08090a0b", "0c0d0e0f", "10111213"),
            ),
            Vector(
                name = "64KiB-pieces-3P-minus-1",
                pieceSize = 65_536,
                data = patternMod251(196_607),
                expectedTotal = 3,
                expectedFileSha = "e6ecc89865627edcddbce5c2baf878a532b462c53d72616f3ba24e542d491e14",
                expectedLeaves = listOf(
                    "fd46bfcb5bb3bf508f4cb27c4d57f1d53b6cb39963e9c0b06824c0b63f07ccd7",
                    "9f5facb1da6c7bbec55a121af0d4aa3823c975f317787006d2a03b441dc587d7",
                    "1e09d8ec3081165bcc0c2fe005a6de5eab136df0930dc75c03bf704b08bda3bf",
                ),
                expectedRoot = "68e69524787d355c355c8c24b7711964d93fa6fcc3007f5ec93374a76f4cde43",
            ),
        )

        val built = HashMap<String, Pair<LezChunk.Manifest, List<LezChunk.PieceData>>>()
        for (v in vectors) {
            val bundle = LezChunk.buildBundle(v.data, v.pieceSize)
            assertEquals("${v.name} total", v.expectedTotal, bundle.total)
            assertEquals("${v.name} file_sha256", v.expectedFileSha, LezChunk.hexEncode(bundle.fileSha256))
            assertEquals("${v.name} leaves", v.expectedLeaves, bundle.leaves.map { LezChunk.hexEncode(it) })
            assertEquals("${v.name} root", v.expectedRoot, LezChunk.hexEncode(bundle.root))
            v.expectedPiecesHex?.let { exp ->
                assertEquals("${v.name} pieces", exp, bundle.pieces.map { LezChunk.hexEncode(it) })
            }

            // Borsh encode/decode round-trip of manifest and pieces, then full verification
            val (manifest, pieces) = makeManifestAndPieces(v.data, v.pieceSize)
            val mEncoded = LezChunk.encodeInstruction(LezChunk.Instruction.ManifestIx(manifest))
            val mDecoded = (LezChunk.decodeInstruction(mEncoded) as LezChunk.Instruction.ManifestIx).manifest
            assertEquals("${v.name} manifest borsh round-trip", manifest, mDecoded)

            val decodedPieces = pieces.map { p ->
                val pEncoded = LezChunk.encodeInstruction(LezChunk.Instruction.Piece(p))
                (LezChunk.decodeInstruction(pEncoded) as LezChunk.Instruction.Piece).piece
            }
            assertEquals("${v.name} pieces borsh round-trip", pieces, decodedPieces)

            val recovered = LezChunk.verifyAndReassemble(mDecoded, decodedPieces)
            assertArrayEquals("${v.name} reassembled", v.data, recovered)

            // Trailing bytes on Borsh wire format MUST be refused
            assertThrowsIllegalArgument("${v.name} manifest trailing byte") {
                LezChunk.decodeInstruction(mEncoded + byteArrayOf(0))
            }
            built[v.name] = manifest to pieces
        }

        // Tamper case 1: reorder-fails on 3P-minus-1
        val (m3, p3) = built.getValue("3P-minus-1")
        val reordered = listOf(p3[1], p3[0], p3[2])
        assertThrowsIllegalArgument("reorder-fails verifyAndReassemble") {
            LezChunk.verifyAndReassemble(m3, reordered)
        }
        assertThrowsIllegalArgument("reorder-fails verifyRawPieces") {
            LezChunk.verifyRawPieces(m3, reordered.map { it.data })
        }

        // Tamper case 2: missing-fails on 3P-minus-1
        val dropped = listOf(p3[0], p3[2])
        assertThrowsIllegalArgument("missing-fails verifyAndReassemble") {
            LezChunk.verifyAndReassemble(m3, dropped)
        }
        assertThrowsIllegalArgument("missing-fails verifyRawPieces") {
            LezChunk.verifyRawPieces(m3, dropped.map { it.data })
        }

        // Tamper case 3: flipped-byte-fails on five-pieces-odd-tree
        val (m5, p5) = built.getValue("five-pieces-odd-tree")
        val flipped = p5.mapIndexed { idx, piece ->
            if (idx == 2) {
                val bad = piece.data.copyOf()
                bad[0] = (bad[0].toInt() xor 0x01).toByte()
                piece.copy(data = bad)
            } else {
                piece
            }
        }
        assertThrowsIllegalArgument("flipped-byte-fails verifyAndReassemble") {
            LezChunk.verifyAndReassemble(m5, flipped)
        }
        assertThrowsIllegalArgument("flipped-byte-fails verifyRawPieces") {
            LezChunk.verifyRawPieces(m5, flipped.map { it.data })
        }
    }

    // ---- 3. Site-info rule: lez-chunk CID needs no cid.sha256; Storage CID still requires it ---

    @Test fun siteInfoAcceptsLezChunkCidWithoutSha256AndKeepsStorageCidRule() {
        val roy = LnsLinks.extractSiteInfo("roykeane", mapOf("cid" to roykeaneCid))
        assertEquals(roykeaneCid, roy.cid)
        assertEquals(roykeaneHash, LezChunk.hashFromCid(roy.cid!!))
        assertNull(roy.cidSha256)
        assertNull(roy.chunkError)

        // Prefixed `cid://` in the record also keeps the CID in `site.cid`
        val royPrefixed = LnsLinks.extractSiteInfo("roykeane", mapOf("cid" to "cid://$roykeaneCid"))
        assertEquals(roykeaneCid, royPrefixed.cid)
        assertNull(royPrefixed.cidSha256)

        // Legacy `chunk` record (raw 64-hex or `lezchunk:<hex>`) maps to the lez-chunk CID
        val legacyHex = LnsLinks.extractSiteInfo("roykeane", mapOf("chunk" to roykeaneHash))
        assertEquals(roykeaneCid, legacyHex.cid)
        assertNull(legacyHex.chunkError)

        val legacyPrefixed = LnsLinks.extractSiteInfo("roykeane", mapOf("chunk" to "lezchunk:$roykeaneHash"))
        assertEquals(roykeaneCid, legacyPrefixed.cid)
        assertNull(legacyPrefixed.chunkError)

        val legacyInCid = LnsLinks.extractSiteInfo("roykeane", mapOf("cid" to "lezchunk:$roykeaneHash"))
        assertEquals(roykeaneCid, legacyInCid.cid)
        assertNull(legacyInCid.chunkError)

        val badLegacy = LnsLinks.extractSiteInfo("roykeane", mapOf("chunk" to "not-a-hex-hash"))
        assertNull(badLegacy.cid)
        assertNotNull(badLegacy.chunkError)

        // Storage CID without cid.sha256 is NOT lez-chunk and is still refused by SiteLoader without fetching
        val storageOnly = LnsLinks.extractSiteInfo(
            "site",
            mapOf("cid" to "zDvZRwzkwy8U9G8BuXwVDnG1vaJ364vacKKWR1BScb6EYBs1gc3K"),
        )
        assertEquals("zDvZRwzkwy8U9G8BuXwVDnG1vaJ364vacKKWR1BScb6EYBs1gc3K", storageOnly.cid)
        assertNull(LezChunk.hashFromCid(storageOnly.cid!!))
        assertNull(storageOnly.cidSha256)

        val chain = FakeChain()
        val storage = CountingByteSource("Logos Storage")
        val gateway = CountingByteSource("Public gateway (byte source)")
        val rpc = FakeRpc()
        putRecord(chain, "site", mapOf("cid" to "zDvZRwzkwy8U9G8BuXwVDnG1vaJ364vacKKWR1BScb6EYBs1gc3K"))
        val loader = makeLoader(chain, storage = storage, gateway = gateway, lezRpc = rpc)
        val outcome = loader.open("lns://site")
        assertTrue(outcome is LnsVerifier.SiteLoadOutcome.Unverified)
        assertEquals(0, storage.fetchCalls)
        assertEquals(0, gateway.fetchCalls)
        assertEquals(0, rpc.calls)
    }

    // ---- 4. End-to-end fake RPC fetch, verification, badge/path, and refusals ------------------

    @Test fun fakeRpcFetchesVerifiesAndLoadsViaNameAndDirectCid() {
        val account = ByteArray(32) { 0x11 }
        val program = ByteArray(32) { 0x42 }
        val data = LezChunk.hexDecode("000102030405060708090a")!! // 3P-minus-1 vector (3 pieces of 4 bytes)
        val bundle = LezChunk.buildBundle(data, 4)

        val rpc = FakeRpc()
        val pieceHashes = bundle.pieces.mapIndexed { idx, bytes ->
            rpc.putPublicTx(
                account,
                program,
                LezChunk.Instruction.Piece(
                    LezChunk.PieceData(bundle.root, idx, bundle.total, bytes)
                ),
            )
        }
        val manifest = LezChunk.Manifest(
            version = LezChunk.FORMAT_VERSION,
            root = bundle.root,
            totalSize = bundle.totalSize,
            pieceSize = bundle.pieceSize,
            total = bundle.total,
            fileSha256 = bundle.fileSha256,
            filename = "hello.txt",
            mime = "text/plain",
            pieceTxs = pieceHashes,
        )
        val manifestHash = rpc.putPublicTx(account, program, LezChunk.Instruction.ManifestIx(manifest))
        val manifestHex = LezChunk.hexEncode(manifestHash)
        val chunkCid = LezChunk.cidFromHash(manifestHash)
        assertEquals(manifestHex, LezChunk.hashFromCid(chunkCid))

        // Direct LezChunk.fetchAndVerify
        val fetched = LezChunk.fetchAndVerify(manifestHex, rpc) as LezChunk.FetchResult.Ok
        assertArrayEquals(data, fetched.file.bytes)
        assertEquals("hello.txt", fetched.file.manifest.filename)
        assertEquals("text/plain", fetched.file.manifest.mime)

        // End-to-end via SiteLoader + LNS name (with no cid.sha256) and LnsFetchPath tracking.
        // Storage and gateway are FailingByteSources: they fail the test if ever asked for a lez-chunk CID.
        val chain = FakeChain()
        putRecord(chain, "roykeane", mapOf("cid" to chunkCid))
        putRecord(chain, "legacy", mapOf("chunk" to "lezchunk:$manifestHex"))
        val fetchLoad = LnsFetchPath.Load()
        val loader = makeLoader(
            chain = chain,
            storage = LnsFetchPath.wrap(FailingByteSource("Logos Storage"), LnsFetchPath.Path.OWN_NODE, fetchLoad),
            gateway = LnsFetchPath.wrap(FailingByteSource("Public gateway (byte source)"), LnsFetchPath.Path.GATEWAY, fetchLoad),
            lezSource = LnsFetchPath.wrap(LnsVerifier.LezChunkByteSource(rpc), LnsFetchPath.Path.LEZ, fetchLoad),
        )

        val loaded = loader.open("lns://roykeane") as LnsVerifier.SiteLoadOutcome.Loaded
        assertEquals(LnsVerifier.RootKind.SINGLE, loaded.session.rootKind)
        assertEquals(LnsVerifier.VerificationStatus.VERIFIED, loaded.file.status)
        assertEquals("LEZ", loaded.file.sourceLabel)
        assertEquals("text/plain", loaded.file.mime)
        assertEquals(chunkCid, loaded.file.cid)
        assertEquals(LezChunk.hexEncode(bundle.fileSha256), loaded.file.sha256)
        assertArrayEquals(data, loaded.file.bytes)
        assertEquals(listOf(LnsFetchPath.Path.LEZ.line), fetchLoad.lines())
        assertEquals("Verified", LnsLinkPolicy.badgeFor(loaded.file.status).label)

        // Legacy `chunk = lezchunk:<hex>` record opens through the exact same generic path
        val legacyLoaded = loader.open("lns://legacy") as LnsVerifier.SiteLoadOutcome.Loaded
        assertEquals(LnsVerifier.RootKind.SINGLE, legacyLoaded.session.rootKind)
        assertEquals(chunkCid, legacyLoaded.file.cid)
        assertArrayEquals(data, legacyLoaded.file.bytes)

        // End-to-end via bare `z…` CID and `cid://z…` in the address bar (no LNS name lookup!)
        val chainCallsBefore = chain.calls
        val bareLoaded = loader.open(chunkCid) as LnsVerifier.SiteLoadOutcome.Loaded
        assertEquals(LnsVerifier.RootKind.SINGLE, bareLoaded.session.rootKind)
        assertArrayEquals(data, bareLoaded.file.bytes)
        assertEquals("cid://$chunkCid", bareLoaded.url.canonical)
        assertEquals(chainCallsBefore, chain.calls)

        val cidSchemeLoaded = loader.open("cid://$chunkCid") as LnsVerifier.SiteLoadOutcome.Loaded
        assertArrayEquals(data, cidSchemeLoaded.file.bytes)
    }

    @Test fun fakeRpcRefusesWrongHashManifestMissingFileAndTamperedPiece() {
        val account = ByteArray(32) { 0x11 }
        val program = ByteArray(32) { 0x42 }
        val otherProgram = ByteArray(32) { 0x99.toByte() }
        val data = "Hello ChunkTech!".toByteArray(StandardCharsets.UTF_8)
        val bundle = LezChunk.buildBundle(data, 6)

        // 1. Missing manifest -> plain "This file isn't on LEZ."
        val emptyRpc = FakeRpc()
        val missing = LezChunk.fetchAndVerify(roykeaneHash, emptyRpc)
        assertTrue(missing is LezChunk.FetchResult.NotFound)
        assertTrue((missing as LezChunk.FetchResult.NotFound).message.contains("This file isn't on LEZ"))

        // 2. Wrong-hash manifest (RPC returns a valid manifest stored under the WRONG tx hash) -> refused
        val rpcWrongManifest = FakeRpc()
        val pieceHashes = bundle.pieces.mapIndexed { idx, bytes ->
            rpcWrongManifest.putPublicTx(
                account,
                program,
                LezChunk.Instruction.Piece(LezChunk.PieceData(bundle.root, idx, bundle.total, bytes)),
            )
        }
        val manifest = LezChunk.Manifest(
            version = LezChunk.FORMAT_VERSION,
            root = bundle.root,
            totalSize = bundle.totalSize,
            pieceSize = bundle.pieceSize,
            total = bundle.total,
            fileSha256 = bundle.fileSha256,
            filename = "hello.txt",
            mime = "text/plain",
            pieceTxs = pieceHashes,
        )
        val realManifestTx = LezChunk.encodePublicTransaction(
            account,
            program,
            LezChunk.encodeInstruction(LezChunk.Instruction.ManifestIx(manifest)),
        )
        val wrongKeyHex = "ab".repeat(32)
        rpcWrongManifest.txs[wrongKeyHex] = realManifestTx
        val wrongHashRes = LezChunk.fetchAndVerify(wrongKeyHex, rpcWrongManifest)
        assertTrue("Wrong-hash manifest must be refused", wrongHashRes is LezChunk.FetchResult.Unverified)

        // 3. Piece sent to a different program -> refused with plain message
        val rpcWrongProg = FakeRpc()
        val badProgPieceHashes = bundle.pieces.mapIndexed { idx, bytes ->
            val targetProg = if (idx == 1) otherProgram else program
            rpcWrongProg.putPublicTx(
                account,
                targetProg,
                LezChunk.Instruction.Piece(LezChunk.PieceData(bundle.root, idx, bundle.total, bytes)),
            )
        }
        val badProgManifest = manifest.copy(pieceTxs = badProgPieceHashes)
        val badProgManifestHash = rpcWrongProg.putPublicTx(account, program, LezChunk.Instruction.ManifestIx(badProgManifest))
        val badProgRes = LezChunk.fetchAndVerify(LezChunk.hexEncode(badProgManifestHash), rpcWrongProg)
        assertTrue(badProgRes is LezChunk.FetchResult.Unverified)
        assertTrue((badProgRes as LezChunk.FetchResult.Unverified).message.contains("A piece of this file doesn't match its manifest"))

        // 4. Tampered piece bytes returned under the expected piece tx hash -> refused
        val rpcTamperedPiece = FakeRpc()
        val okPieceHashes = bundle.pieces.mapIndexed { idx, bytes ->
            rpcTamperedPiece.putPublicTx(
                account,
                program,
                LezChunk.Instruction.Piece(LezChunk.PieceData(bundle.root, idx, bundle.total, bytes)),
            )
        }
        val okManifest = manifest.copy(pieceTxs = okPieceHashes)
        val okManifestHash = rpcTamperedPiece.putPublicTx(account, program, LezChunk.Instruction.ManifestIx(okManifest))
        // Corrupt 1 byte of piece 0 in the RPC store
        val p0Key = LezChunk.hexEncode(okPieceHashes[0])
        val p0Bytes = rpcTamperedPiece.txs.getValue(p0Key).copyOf()
        p0Bytes[p0Bytes.size - 1] = (p0Bytes[p0Bytes.size - 1].toInt() xor 0xFF).toByte()
        rpcTamperedPiece.txs[p0Key] = p0Bytes
        val tamperedRes = LezChunk.fetchAndVerify(LezChunk.hexEncode(okManifestHash), rpcTamperedPiece)
        assertTrue(tamperedRes is LezChunk.FetchResult.Unverified)
        assertTrue((tamperedRes as LezChunk.FetchResult.Unverified).message.contains("A piece of this file doesn't match its manifest"))

        // 5. Browser cap (> 128 pieces or > 8 MiB) refused without fetching pieces
        val rpcOverCap = FakeRpc()
        val fakePieceHashes = (0 until 129).map { i -> LezChunk.sha256("p-$i".toByteArray()) }
        val overCapManifest = LezChunk.Manifest(
            version = LezChunk.FORMAT_VERSION,
            root = ByteArray(32) { 1 },
            totalSize = 129L * 65_536L,
            pieceSize = 65_536,
            total = 129,
            fileSha256 = ByteArray(32) { 2 },
            filename = "huge.bin",
            mime = "application/octet-stream",
            pieceTxs = fakePieceHashes,
        )
        val overCapHash = rpcOverCap.putPublicTx(account, program, LezChunk.Instruction.ManifestIx(overCapManifest))
        val overCapRes = LezChunk.fetchAndVerify(LezChunk.hexEncode(overCapHash), rpcOverCap)
        assertTrue(overCapRes is LezChunk.FetchResult.Unverified)
        assertEquals(1, rpcOverCap.calls) // manifest only; pieces were never fetched
    }

    @Test fun pngLezChunkRendersAsImageAndScriptsAreDowngraded() {
        // Minimal 16x16 PNG header (valid for LnsLinks.parseImageDimensions & sniffRasterImageMime)
        val png = byteArrayOf(
            0x89.toByte(), 0x50, 0x4E, 0x47, 0x0D, 0x0A, 0x1A, 0x0A,
            0x00, 0x00, 0x00, 0x0D,
            'I'.code.toByte(), 'H'.code.toByte(), 'D'.code.toByte(), 'R'.code.toByte(),
            0x00, 0x00, 0x00, 0x10, // width 16
            0x00, 0x00, 0x00, 0x10, // height 16
            0x08, 0x06, 0x00, 0x00, 0x00,
            0x00, 0x00, 0x00, 0x00,
        )
        val account = ByteArray(32) { 0x22 }
        val program = ByteArray(32) { 0x33 }
        val rpc = FakeRpc()
        val (cid, pngSha) = putChunkFile(rpc, account, program, png, pieceSize = 16, filename = "roykeane.png", mime = "image/png")
        val (jsCid, _) = putChunkFile(
            rpc,
            account,
            program,
            "alert(1)".toByteArray(StandardCharsets.UTF_8),
            pieceSize = 16,
            filename = "evil.js",
            mime = "application/javascript",
        )

        val chain = FakeChain()
        putRecord(chain, "roykeane", mapOf("cid" to cid))
        putRecord(chain, "eviljs", mapOf("cid" to jsCid))
        val loader = makeLoader(
            chain = chain,
            storage = FailingByteSource("Logos Storage"),
            gateway = FailingByteSource("Public gateway (byte source)"),
            lezRpc = rpc,
        )
        val loaded = loader.open("lns://roykeane") as LnsVerifier.SiteLoadOutcome.Loaded
        assertEquals(LnsVerifier.RootKind.SINGLE, loaded.session.rootKind)
        assertEquals(LnsVerifier.VerificationStatus.VERIFIED, loaded.file.status)
        assertEquals("LEZ", loaded.file.sourceLabel)
        assertEquals("image/png", loaded.file.mime)
        assertEquals(pngSha, loaded.file.sha256)
        val prepared = LnsHtmlSanitizer.prepareForWebView(loaded.file, darkTheme = true)
        assertTrue(prepared.html.contains("""<img src="${LnsHtmlSanitizer.SINGLE_ASSET_PATH}""""))
        assertTrue(prepared.html.contains(LnsHtmlSanitizer.STRICT_CSP))

        // Disallowed script declared MIME is downgraded through the generic SINGLE path too
        val jsLoaded = loader.open("lns://eviljs") as LnsVerifier.SiteLoadOutcome.Loaded
        assertEquals(LnsVerifier.RootKind.SINGLE, jsLoaded.session.rootKind)
        assertEquals("application/octet-stream", jsLoaded.file.mime)

        // Direct LezChunk.resolveSafeMime checks
        assertEquals(
            "application/octet-stream",
            LezChunk.resolveSafeMime("application/javascript", "evil.js", "alert(1)".toByteArray()),
        )
        assertEquals(
            "application/octet-stream",
            LezChunk.resolveSafeMime("application/octet-stream", "evil.js", "alert(1)".toByteArray()),
        )
        assertNotNull(LnsMedia.syntheticPathForMime("video/mp4", "clip.mp4"))
    }

    // ---- 5. Unified CID routing: lez-chunk folder-list root, mixed entries, pin mismatch, media ----

    @Test fun lezChunkFolderListRootLoadsLezAndStorageEntriesByKindAndReportsMixedFetchPaths() {
        val account = ByteArray(32) { 0x51 }
        val program = ByteArray(32) { 0x52 }
        val rpc = FakeRpc()

        val indexHtml = "<!doctype html><html><head><link rel=\"stylesheet\" href=\"style.css\"></head><body><h1>Mixed</h1></body></html>"
            .toByteArray(StandardCharsets.UTF_8)
        val notesTxt = "Self-verifying note on LEZ".toByteArray(StandardCharsets.UTF_8)
        val cssBytes = "body { color: #1B1A17; }".toByteArray(StandardCharsets.UTF_8)

        val (indexCid, indexSha) = putChunkFile(rpc, account, program, indexHtml, pieceSize = 32, filename = "index.html", mime = "text/html")
        val (notesCid, notesSha) = putChunkFile(rpc, account, program, notesTxt, pieceSize = 16, filename = "notes.txt", mime = "text/plain")
        val storageCssCid = "zDvZRwzmMixedCss00001"
        val cssSha = LnsCrypto.sha256Hex(cssBytes)

        val rootLinks = (
            "# lns-links/1\n" +
                "# title Mixed Site\n" +
                "index.html $indexCid $indexSha\n" +
                "notes.txt $notesCid\n" +
                "style.css $storageCssCid $cssSha\n"
            ).toByteArray(StandardCharsets.UTF_8)
        val (rootCid, rootSha) = putChunkFile(rpc, account, program, rootLinks, pieceSize = 64, filename = "links.txt", mime = "text/plain")

        val chain = FakeChain()
        putRecord(chain, "mixed", mapOf("cid" to rootCid)) // no cid.sha256 required for lez-chunk root

        val storage = StrictStorageByteSource("Logos Storage", hashMapOf(storageCssCid to cssBytes))
        val gateway = FailingByteSource("Public gateway (byte source)")
        val fetchLoad = LnsFetchPath.Load()
        val loader = makeLoader(
            chain = chain,
            storage = LnsFetchPath.wrap(storage, LnsFetchPath.Path.OWN_NODE, fetchLoad),
            gateway = LnsFetchPath.wrap(gateway, LnsFetchPath.Path.GATEWAY, fetchLoad),
            lezSource = LnsFetchPath.wrap(LnsVerifier.LezChunkByteSource(rpc), LnsFetchPath.Path.LEZ, fetchLoad),
        )

        // Root (lez-chunk folder list) + index.html (lez-chunk entry with pinned SHA-256) come ONLY from LEZ
        val loaded = loader.open("lns://mixed") as LnsVerifier.SiteLoadOutcome.Loaded
        assertEquals(LnsVerifier.RootKind.LINKS, loaded.session.rootKind)
        assertEquals(rootCid, loaded.session.rootCid)
        assertEquals(rootSha, loaded.session.rootSha256)
        assertEquals(LnsVerifier.VerificationStatus.VERIFIED, loaded.file.status)
        assertEquals("/index.html", loaded.file.canonicalPath)
        assertEquals("text/html", loaded.file.mime)
        assertEquals("LEZ", loaded.file.sourceLabel)
        assertEquals(indexSha, loaded.file.sha256)
        assertArrayEquals(indexHtml, loaded.file.bytes)
        assertEquals(0, storage.fetchCalls)
        assertEquals(listOf(LnsFetchPath.Path.LEZ.line), fetchLoad.lines())

        // Subresource style.css (Storage CID) comes from Storage; mixed fetch paths now show both OWN_NODE and LEZ
        val cssOutcome = loaded.session.loadSubresource("/style.css") as LnsVerifier.FileOutcome.Ready
        assertEquals("text/css", cssOutcome.file.mime)
        assertEquals("Logos Storage", cssOutcome.file.sourceLabel)
        assertEquals(cssSha, cssOutcome.file.sha256)
        assertArrayEquals(cssBytes, cssOutcome.file.bytes)
        assertEquals(1, storage.fetchCalls)
        assertEquals(listOf(LnsFetchPath.Path.OWN_NODE.line, LnsFetchPath.Path.LEZ.line), fetchLoad.lines())

        // Entry notes.txt (lez-chunk CID without pinned SHA-256) self-verifies from LEZ
        val notesOutcome = loaded.session.loadPath("/notes.txt", trailingSlash = false) as LnsVerifier.FileOutcome.Ready
        assertEquals("text/plain", notesOutcome.file.mime)
        assertEquals("LEZ", notesOutcome.file.sourceLabel)
        assertEquals(notesSha, notesOutcome.file.sha256)
        assertArrayEquals(notesTxt, notesOutcome.file.bytes)
        assertEquals(1, storage.fetchCalls)

        // Bare `z…` and `cid://z…/notes.txt` open the same folder-list site through the generic path
        val bareRoot = loader.open(rootCid) as LnsVerifier.SiteLoadOutcome.Loaded
        assertEquals(LnsVerifier.RootKind.LINKS, bareRoot.session.rootKind)
        assertEquals("/index.html", bareRoot.file.canonicalPath)
        assertArrayEquals(indexHtml, bareRoot.file.bytes)

        val bareSub = loader.open("cid://$rootCid/notes.txt") as LnsVerifier.SiteLoadOutcome.Loaded
        assertEquals("/notes.txt", bareSub.file.canonicalPath)
        assertArrayEquals(notesTxt, bareSub.file.bytes)
    }

    @Test fun folderEntryOrRootWithDisagreeingPinnedSha256ForLezChunkIsRefused() {
        val account = ByteArray(32) { 0x61 }
        val program = ByteArray(32) { 0x62 }
        val rpc = FakeRpc()

        val pageBytes = "<h1>Real content</h1>".toByteArray(StandardCharsets.UTF_8)
        val (pageCid, realPageSha) = putChunkFile(rpc, account, program, pageBytes, pieceSize = 16, filename = "index.html", mime = "text/html")
        val wrongSha = "0".repeat(64)
        assertFalse(realPageSha == wrongSha)

        // Folder list pins a SHA-256 that disagrees with the lez-chunk file's actual SHA-256
        val badFolderList = "# lns-links/1\nindex.html $pageCid $wrongSha\n".toByteArray(StandardCharsets.UTF_8)
        val (rootCid, _) = putChunkFile(rpc, account, program, badFolderList, pieceSize = 64, filename = "links.txt", mime = "text/plain")

        val chain = FakeChain()
        putRecord(chain, "badentry", mapOf("cid" to rootCid))
        putRecord(chain, "badroot", mapOf("cid" to pageCid, "cid.sha256" to wrongSha))

        val loader = makeLoader(
            chain = chain,
            storage = FailingByteSource("Logos Storage"),
            gateway = FailingByteSource("Public gateway (byte source)"),
            lezRpc = rpc,
        )

        val entryOutcome = loader.open("lns://badentry")
        assertTrue("Expected Unverified on folder entry SHA-256 mismatch, got $entryOutcome", entryOutcome is LnsVerifier.SiteLoadOutcome.Unverified)
        assertTrue((entryOutcome as LnsVerifier.SiteLoadOutcome.Unverified).message.contains("SHA-256"))

        val rootOutcome = loader.open("lns://badroot")
        assertTrue("Expected Unverified on root cid.sha256 mismatch, got $rootOutcome", rootOutcome is LnsVerifier.SiteLoadOutcome.Unverified)
        assertTrue((rootOutcome as LnsVerifier.SiteLoadOutcome.Unverified).message.contains("SHA-256"))
    }

    @Test fun lezChunkCidNeverAsksStorageOrGatewayAcrossFetchProbeAndMediaStream() {
        val account = ByteArray(32) { 0x71 }
        val program = ByteArray(32) { 0x72 }
        val rpc = FakeRpc()

        val clipBytes = ByteArray(4096) { (it * 13 + 3).toByte() }
        val (clipCid, clipSha) = putChunkFile(rpc, account, program, clipBytes, pieceSize = 1024, filename = "clip.mp4", mime = "video/mp4")
        val indexBytes = "<!doctype html><video src=\"clip.mp4\"></video>".toByteArray(StandardCharsets.UTF_8)
        val (indexCid, indexSha) = putChunkFile(rpc, account, program, indexBytes, pieceSize = 64, filename = "index.html", mime = "text/html")

        val rootLinks = (
            "# lns-links/1\n" +
                "index.html $indexCid $indexSha\n" +
                "clip.mp4 $clipCid $clipSha\n"
            ).toByteArray(StandardCharsets.UTF_8)
        val (rootCid, _) = putChunkFile(rpc, account, program, rootLinks, pieceSize = 64, filename = "links.txt", mime = "text/plain")

        val chain = FakeChain()
        putRecord(chain, "media", mapOf("cid" to rootCid))

        val failingStorage = FailingByteSource("Logos Storage")
        val failingGateway = FailingByteSource("Public gateway (byte source)")
        val probeLoad = LnsFetchPath.Load()
        val wrappedLez = LnsFetchPath.wrap(LnsVerifier.LezChunkByteSource(rpc), LnsFetchPath.Path.LEZ, probeLoad)!!

        val loader = makeLoader(
            chain = chain,
            storage = failingStorage,
            gateway = failingGateway,
            lezSource = wrappedLez,
        )

        val loaded = loader.open("lns://media") as LnsVerifier.SiteLoadOutcome.Loaded
        assertEquals(LnsVerifier.RootKind.LINKS, loaded.session.rootKind)

        val lookup = loaded.session.lookupFile("/clip.mp4") as LnsVerifier.FileLookup.Found
        assertEquals(clipCid, lookup.ref.cid)
        assertEquals(clipSha, lookup.ref.sha256)

        // Size probe routes ONLY to LEZ (failingStorage / failingGateway are never called) and does not mark a separate load
        val probeOnlyLoad = LnsFetchPath.Load()
        val probeOnlyLez = LnsFetchPath.wrap(LnsVerifier.LezChunkByteSource(rpc), LnsFetchPath.Path.LEZ, probeOnlyLoad)!!
        val probeSession = LnsVerifier.VerifiedSiteSession(
            name = "media",
            rootKind = LnsVerifier.RootKind.LINKS,
            rootCid = rootCid,
            rootSha256 = null,
            rpcHost = "lez.example",
            sourceLabel = "LEZ",
            primarySource = failingStorage,
            fallbackSource = failingGateway,
            lezSource = probeOnlyLez,
        )
        val probed = probeSession.probeSize(clipCid, System.currentTimeMillis() + 5_000)
        assertEquals(clipBytes.size.toLong(), probed.size)
        assertFalse(probed.sourceTooBig)
        assertEquals(emptyList<String>(), probeOnlyLoad.lines())

        // Media download routes ONLY to LEZ even when Storage/Gateway are in the source list, and verifies pinned SHA-256
        val dir = Files.createTempDirectory("lns-lez-media").toFile()
        try {
            val dlLoad = LnsFetchPath.Load()
            val dlLez = LnsFetchPath.wrap(LnsVerifier.LezChunkByteSource(rpc), LnsFetchPath.Path.LEZ, dlLoad)!!
            val ok = LnsMedia.downloadVerified(
                name = "media",
                cid = clipCid,
                sha256 = clipSha,
                pinnedSize = null,
                capBytes = 10 * LnsMedia.MB,
                sources = listOf(failingStorage, failingGateway, dlLez),
                dir = dir,
                stem = "tok1",
            )
            assertTrue(ok.toString(), ok is LnsMedia.Download.Ok)
            assertEquals("LEZ", (ok as LnsMedia.Download.Ok).sourceLabel)
            assertArrayEquals(clipBytes, ok.file.readBytes())
            assertEquals(listOf(LnsFetchPath.Path.LEZ.line), dlLoad.lines())

            // Wrong pinned SHA-256 on lez-chunk media is refused
            val badPin = LnsMedia.downloadVerified(
                name = "media",
                cid = clipCid,
                sha256 = "f".repeat(64),
                pinnedSize = null,
                capBytes = 10 * LnsMedia.MB,
                sources = listOf(failingStorage, failingGateway, dlLez),
                dir = dir,
                stem = "tok2",
            )
            assertTrue(badPin.toString(), badPin is LnsMedia.Download.Unverified)
        } finally {
            dir.deleteRecursively()
        }
    }

    // ---- Test fixture helpers (matching LnsVerificationTest) -----------------------------------

    private fun fastDerive(name: String): LnsCrypto.DerivedName = LnsCrypto.DerivedName(
        id = LnsCrypto.sha256("test-id:$name".toByteArray(StandardCharsets.UTF_8)),
        key = LnsCrypto.sha256("test-key:$name".toByteArray(StandardCharsets.UTF_8)),
    )

    private fun makeLoader(
        chain: FakeChain,
        storage: LnsVerifier.ByteSource? = null,
        gateway: LnsVerifier.ByteSource? = null,
        lezRpc: LezChunk.TransactionFetcher? = null,
        lezSource: LnsVerifier.ByteSource? = null,
        cache: LnsVerifier.VerifiedCache = LnsVerifier.VerifiedCache(),
    ): LnsVerifier.SiteLoader {
        val resolver = LnsNameResolver(
            registry = registry,
            rpcHost = "lez.example",
            fetcher = chain,
            deriveFn = ::fastDerive,
            clockMs = { nowMs },
        )
        val lezProvider: ((List<String>) -> LnsVerifier.ByteSource?)? = lezSource?.let { src -> { _ -> src } }
        return LnsVerifier.SiteLoader(
            resolver = resolver,
            storageSourceProvider = { storage },
            gatewaySourceProvider = { gateway },
            cache = cache,
            lezChunkFetcherProvider = { lezRpc },
            lezSourceProvider = lezProvider,
        )
    }

    private fun putRecord(chain: FakeChain, name: String, texts: Map<String, String>) {
        val d = fastDerive(name)
        val profile = encodeProfile(name, texts)
        val nonce = ByteArray(12) { (it + 1).toByte() }
        val sealed = LnsCrypto.seal(d.key, profile, "record", nonce)
        val rec = encodeRecordV7(ByteArray(32) { 7 }, -1L, sealed)
        chain.put(LnsCrypto.recordAddress(registry, d.id), registry, rec)
    }

    private fun encodeProfile(name: String, texts: Map<String, String>): ByteArray {
        val out = ByteArrayOutputStream()
        writeStr(out, name)
        out.write(0) // account = None
        out.write(0) // npk = None
        writeU32(out, 0) // vpk = empty
        writeU32(out, texts.size)
        for ((k, v) in texts) {
            writeStr(out, k)
            writeStr(out, v)
        }
        val raw = out.toByteArray()
        val paddedLen = ((raw.size + 255) / 256) * 256
        return raw.copyOf(paddedLen)
    }

    private fun encodeRecordV7(owner: ByteArray, expiresMs: Long, sealed: ByteArray): ByteArray {
        val out = ByteArrayOutputStream()
        out.write(7)
        out.write(owner)
        writeU64(out, expiresMs)
        writeVec(out, sealed)
        out.write(0) // claimed = false
        out.write(0) // deed = None
        return out.toByteArray()
    }

    private fun writeU32(out: ByteArrayOutputStream, v: Int) {
        out.write(v and 0xFF)
        out.write((v ushr 8) and 0xFF)
        out.write((v ushr 16) and 0xFF)
        out.write((v ushr 24) and 0xFF)
    }

    private fun writeU64(out: ByteArrayOutputStream, v: Long) {
        for (i in 0 until 8) out.write(((v ushr (i * 8)) and 0xFFL).toInt())
    }

    private fun writeVec(out: ByteArrayOutputStream, bytes: ByteArray) {
        writeU32(out, bytes.size)
        out.write(bytes)
    }

    private fun writeStr(out: ByteArrayOutputStream, s: String) =
        writeVec(out, s.toByteArray(StandardCharsets.UTF_8))

    /**
     * The real manifest of lns://roykeane, from getTransaction on the official LEZ v0.4.1 testnet (2026-12-05):
     * its hash is the one in the name's CID, and the root call, with the real public context in front, decodes
     * to the lez-chunk program and the manifest the gateway and Basecamp read.
     */
    @Test
    fun realLez041ManifestOfRoykeaneDecodes() {
        val b64 = javaClass.classLoader!!.getResource("lezchunk/roykeane-manifest.b64")!!.readText().trim()
        val raw = java.util.Base64.getDecoder().decode(b64)
        val hash = LezChunk.hexDecode32("4d0e28ecd389c49387b5fc26d745719552a1d98fbefd7c54407bdbe6f47df560")!!
        assertTrue(LezChunk.txHashMatches(raw, hash))
        assertFalse(LezChunk.txHashMatches(raw, LezChunk.sha256(raw)))
        val call = LezChunk.decodePublicTransaction(raw)
        assertEquals("G6P3usoP91WiTi8ZnvtMLfPgayK5z8wCtoXqC4uJmCHE", LezChunk.base58Encode(call.programAccountId))
        val ix = LezChunk.decodeInstruction(call.rootMessage) as LezChunk.Instruction.ManifestIx
        val m = ix.manifest
        assertEquals(1, m.version)
        assertEquals(4_558_074L, m.totalSize)
        assertEquals(65_536, m.pieceSize)
        assertEquals(70, m.total)
        assertEquals(70, m.pieceTxs.size)
        assertEquals("image/png", m.mime)
        assertEquals("e588fbdd3b6b4d4699c39c85a64f3617906eef7dc407d81ccb920c6a8591717c", LezChunk.hexEncode(m.fileSha256))
        assertEquals("fb16404f4b700aad661b39d804114500b56ae9fb726bc076903f771e4e7eff8c", LezChunk.hexEncode(m.root))
        assertEquals("8ba5d82bb754b9a752dcaeba195d19a317d6c2ed4c315fdc13f9c50e98403f2a", LezChunk.hexEncode(m.pieceTxs[0]))
    }
}
