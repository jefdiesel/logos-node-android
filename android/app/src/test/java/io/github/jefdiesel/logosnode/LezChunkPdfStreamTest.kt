package io.github.jefdiesel.logosnode

import com.github.luben.zstd.Zstd
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File
import java.nio.charset.StandardCharsets
import java.nio.file.Files
import java.util.Random

/**
 * JVM unit tests for streamed-to-file verified ChunkTech fetching (LezChunk.fetchAndVerifyToFile)
 * and the higher PDF document cap vs the 8 MiB / 128-piece in-page cap.
 */
class LezChunkPdfStreamTest {

    private val account = ByteArray(32) { 0x11 }
    private val program = ByteArray(32) { 0x42 }
    private val programId = LezChunk.base58Encode(program)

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

    private fun fakePdfBytes(size: Int, seed: Long = 17L): ByteArray {
        val header = "%PDF-1.6\n".toByteArray(StandardCharsets.US_ASCII)
        val out = ByteArray(maxOf(size, header.size))
        Random(seed).nextBytes(out)
        System.arraycopy(header, 0, out, 0, header.size)
        return out
    }

    private fun putV1File(
        rpc: FakeRpc,
        data: ByteArray,
        pieceSize: Int,
        filename: String = "lan-issue-03.pdf",
        mime: String = "application/pdf",
        fileShaOverride: ByteArray? = null,
    ): String {
        val bundle = LezChunk.buildBundle(data, pieceSize)
        val pieceHashes = bundle.pieces.mapIndexed { idx, bytes ->
            rpc.put(
                account,
                program,
                LezChunk.Instruction.Piece(LezChunk.PieceData(bundle.root, idx, bundle.total, bytes)),
            )
        }
        val manifest = LezChunk.Manifest(
            version = LezChunk.VERSION_1,
            root = bundle.root,
            totalSize = bundle.totalSize,
            pieceSize = bundle.pieceSize,
            total = bundle.total,
            fileSha256 = fileShaOverride ?: bundle.fileSha256,
            filename = filename,
            mime = mime,
            pieceTxs = pieceHashes,
        )
        return LezChunk.hexEncode(rpc.put(account, program, LezChunk.Instruction.ManifestIx(manifest)))
    }

    private fun putV2File(
        rpc: FakeRpc,
        original: ByteArray,
        pieceSize: Int,
        zstd: Boolean,
        storedOverride: ByteArray? = null,
        originalSizeOverride: Long = original.size.toLong(),
    ): String {
        val stored = storedOverride ?: if (zstd) Zstd.compress(original, 9) else original
        val bundle = LezChunk.buildBundle(stored, pieceSize)
        val pieceHashes = bundle.pieces.mapIndexed { idx, bytes ->
            rpc.put(
                account,
                program,
                LezChunk.Instruction.Piece(LezChunk.PieceData(bundle.root, idx, bundle.total, bytes)),
            )
        }
        val manifest = LezChunk.Manifest(
            version = LezChunk.VERSION_2,
            root = bundle.root,
            totalSize = bundle.totalSize,
            pieceSize = bundle.pieceSize,
            total = bundle.total,
            fileSha256 = LezChunk.sha256(original),
            filename = "issue.pdf",
            mime = "application/pdf",
            pieceTxs = pieceHashes,
            encoding = if (zstd) LezChunk.ENCODING_ZSTD else LezChunk.ENCODING_NONE,
            originalSize = originalSizeOverride,
        )
        return LezChunk.hexEncode(rpc.put(account, program, LezChunk.Instruction.ManifestIx(manifest)))
    }

    private fun withDir(block: (File) -> Unit) {
        val dir = Files.createTempDirectory("lez-pdf-stream").toFile()
        try {
            block(dir)
        } finally {
            dir.deleteRecursively()
        }
    }

    @Test fun streamsV1MultiPiecePdfOver128PiecesToFileWithProgress() = withDir { dir ->
        // 140 pieces: exceeds in-page BROWSER_MAX_PIECES (128), allowed by PDF_MAX_PIECES (4096).
        val pdf = fakePdfBytes(140 * 256 - 17)
        val rpc = FakeRpc()
        val manifestHex = putV1File(rpc, pdf, pieceSize = 256)

        // In-page fetchAndVerify STILL refuses > 128 pieces without fetching pieces.
        val inPage = LezChunk.fetchAndVerify(manifestHex, rpc, listOf(programId))
        assertTrue("in-page must still refuse > 128 pieces", inPage is LezChunk.FetchResult.Unverified)
        assertEquals(1, rpc.calls)

        // Streamed PDF fetch allows up to MAX_PIECES and writes directly to destFile.
        val dest = File(dir, "verified.pdf")
        var maxSeen = 0L
        var lastTotal = 0L
        val res = LezChunk.fetchAndVerifyToFile(
            manifestHashHex = manifestHex,
            fetcher = rpc,
            destFile = dest,
            allowedProgramIds = listOf(programId),
            onProgress = { done, total ->
                synchronized(this) {
                    if (done > maxSeen) maxSeen = done
                    lastTotal = total
                }
            },
        )
        assertTrue("Expected Ok, got $res", res is LezChunk.FileFetchResult.Ok)
        val ok = res as LezChunk.FileFetchResult.Ok
        assertEquals(dest, ok.result.file)
        assertTrue(dest.isFile)
        assertArrayEquals(pdf, dest.readBytes())
        assertEquals(pdf.size.toLong(), maxSeen)
        assertEquals(pdf.size.toLong(), lastTotal)
        assertEquals(listOf("verified.pdf"), dir.listFiles()!!.map { it.name })
    }

    @Test fun streamsV2ZstdPdfToFileAndRefusesZipBomb() = withDir { dir ->
        val pdf = ("%PDF-1.6\n" + "1 0 obj << /Type /Page >> endobj\n".repeat(400)).toByteArray(StandardCharsets.UTF_8)
        val rpc = FakeRpc()
        val manifestHex = putV2File(rpc, pdf, pieceSize = 512, zstd = true)

        val dest = File(dir, "v2.pdf")
        val res = LezChunk.fetchAndVerifyToFile(manifestHex, rpc, dest, listOf(programId))
        assertTrue("Expected Ok, got $res", res is LezChunk.FileFetchResult.Ok)
        assertArrayEquals(pdf, dest.readBytes())
        assertEquals(listOf("v2.pdf"), dir.listFiles()!!.map { it.name })

        // Zip bomb: compressed stream expands past original_size -> refused and leaves no file.
        val bomb = Zstd.compress(ByteArray(4 * 1024 * 1024), 9)
        val bombHex = putV2File(rpc, fakePdfBytes(1000), pieceSize = 512, zstd = true, storedOverride = bomb)
        val bombDest = File(dir, "bomb.pdf")
        val bombRes = LezChunk.fetchAndVerifyToFile(bombHex, rpc, bombDest, listOf(programId))
        assertTrue("Expected Unverified on zip bomb, got $bombRes", bombRes is LezChunk.FileFetchResult.Unverified)
        assertFalse(bombDest.exists())
        assertEquals(listOf("v2.pdf"), dir.listFiles()!!.map { it.name })
    }

    @Test fun refusesWrongHashAndTamperedPieceLeavingNoFileBehind() = withDir { dir ->
        val pdf = fakePdfBytes(2048)
        val rpc = FakeRpc()
        val badShaHex = putV1File(rpc, pdf, pieceSize = 512, fileShaOverride = ByteArray(32) { 0x55 })

        // 1. Wrong file_sha256 in manifest
        val dest1 = File(dir, "badsha.pdf")
        val res1 = LezChunk.fetchAndVerifyToFile(badShaHex, rpc, dest1, listOf(programId))
        assertTrue("Expected Unverified on wrong file_sha256, got $res1", res1 is LezChunk.FileFetchResult.Unverified)
        assertFalse(dest1.exists())
        assertEquals(0, dir.listFiles()!!.size)

        // 2. Tampered piece bytes returned for piece 1
        val okHex = putV1File(rpc, pdf, pieceSize = 512)
        val manifestInfo = (LezChunk.fetchManifest(okHex, rpc, listOf(programId)) as LezChunk.ManifestResult.Ok).info
        val piece1Key = LezChunk.hexEncode(manifestInfo.manifest.pieceTxs[1])
        val corrupted = rpc.txs.getValue(piece1Key).copyOf()
        corrupted[corrupted.size - 1] = (corrupted[corrupted.size - 1].toInt() xor 0xFF).toByte()
        rpc.txs[piece1Key] = corrupted

        val dest2 = File(dir, "tampered.pdf")
        val res2 = LezChunk.fetchAndVerifyToFile(okHex, rpc, dest2, listOf(programId))
        assertTrue("Expected Unverified on tampered piece, got $res2", res2 is LezChunk.FileFetchResult.Unverified)
        assertFalse(dest2.exists())
        assertEquals(0, dir.listFiles()!!.size)

        // 3. Wrong manifest hash (RPC returns valid manifest under a different key)
        val wrongKey = "cd".repeat(32)
        rpc.txs[wrongKey] = rpc.txs.getValue(okHex)
        val dest3 = File(dir, "wrongmanifest.pdf")
        val res3 = LezChunk.fetchAndVerifyToFile(wrongKey, rpc, dest3, listOf(programId))
        assertTrue("Expected Unverified on wrong manifest hash, got $res3", res3 is LezChunk.FileFetchResult.Unverified)
        assertFalse(dest3.exists())
        assertEquals(0, dir.listFiles()!!.size)
    }

    @Test fun refusesOver64MiBCapWithoutFetchingPieces() = withDir { dir ->
        val rpc = FakeRpc()
        val pieceSize = LezChunk.MAX_PIECE // 448 KiB
        val totalSize = 65L * 1024L * 1024L // 65 MiB > 64 MiB PDF cap
        val totalPieces = (((totalSize - 1L) / pieceSize.toLong()) + 1L).toInt()
        val fakePieceTxs = (0 until totalPieces).map { i -> LezChunk.sha256("p-$i".toByteArray()) }
        val manifest = LezChunk.Manifest(
            version = LezChunk.VERSION_2,
            root = ByteArray(32) { 1 },
            totalSize = totalSize,
            pieceSize = pieceSize,
            total = totalPieces,
            fileSha256 = ByteArray(32) { 2 },
            filename = "huge.pdf",
            mime = "application/pdf",
            pieceTxs = fakePieceTxs,
            encoding = LezChunk.ENCODING_NONE,
            originalSize = totalSize,
        )
        val hash = LezChunk.hexEncode(rpc.put(account, program, LezChunk.Instruction.ManifestIx(manifest)))
        val dest = File(dir, "huge.pdf")
        val res = LezChunk.fetchAndVerifyToFile(hash, rpc, dest, listOf(programId))
        assertTrue("Expected Unverified over 64 MiB, got $res", res is LezChunk.FileFetchResult.Unverified)
        assertEquals(1, rpc.calls) // manifest only; zero pieces fetched
        assertFalse(dest.exists())
    }

    @Test fun cancellationStopsFetchAndCleansUpTempFiles() = withDir { dir ->
        val pdf = fakePdfBytes(16 * 256)
        val rpc = FakeRpc()
        val manifestHex = putV1File(rpc, pdf, pieceSize = 256)
        val dest = File(dir, "cancelled.pdf")
        var checks = 0
        val res = LezChunk.fetchAndVerifyToFile(
            manifestHashHex = manifestHex,
            fetcher = rpc,
            destFile = dest,
            allowedProgramIds = listOf(programId),
            parallelism = 1,
            cancelled = { ++checks > 4 },
        )
        assertTrue("Expected Cancelled, got $res", res is LezChunk.FileFetchResult.Cancelled)
        assertFalse(dest.exists())
        assertEquals(0, dir.listFiles()!!.size)
    }

    @Test fun resolveSafeMimeAllowsPdfAndStillBlocksScripts() {
        assertEquals(
            "application/pdf",
            LezChunk.resolveSafeMime("application/pdf", "lan-issue-03.pdf", fakePdfBytes(32)),
        )
        assertEquals(
            "application/octet-stream",
            LezChunk.resolveSafeMime("application/javascript", "evil.js", "alert(1)".toByteArray()),
        )
    }
}
