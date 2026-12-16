package io.github.jefdiesel.logosnode

import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.ByteArrayOutputStream
import java.io.File
import java.math.BigInteger
import java.net.InetAddress
import java.net.ServerSocket
import java.nio.charset.StandardCharsets
import java.util.Base64
import kotlin.concurrent.thread

class WatchReaderTest {

    private val registryId = "7UDc3BkLYFtZnzrztiui4zZidXAcGYg1LVGbk3xqTB3U"
    private val deedNftId = "7vU4ESwYdZC7TjBV6gmyP9TfLZHYm9qRLce5JcfRx3po"
    private val chunkV1Id = "G6P3usoP91WiTi8ZnvtMLfPgayK5z8wCtoXqC4uJmCHE"
    private val chunkV2Id = "Gh1qTEPBjXcSTrWFuyG5vH3WqtKYesMCHoALGCjKCRVb"
    private val nativeId = "11111111111111111111111111111111"
    private val tokenProgramId = LnsCrypto.base58Encode(ByteArray(32) { (0x40 + it).toByte() })
    private val bridgeProgramId = LnsCrypto.base58Encode(ByteArray(32) { (0x60 + it).toByte() })
    private val aliceAddr = LnsCrypto.base58Encode(ByteArray(32) { (0x11 + it).toByte() })
    private val otherAddr = LnsCrypto.base58Encode(ByteArray(32) { (0x22 + it).toByte() })

    private fun testProfile(
        tokenProgram: String? = null,
        bridgeProgram: String? = null,
        symbols: Map<String, String> = emptyMap(),
    ) = LnsNameResolver.Lez04Config(
        rpcUrl = "",
        lnsRegistry = registryId,
        lezChunkPrograms = listOf(chunkV1Id, chunkV2Id),
        nativeProgram = nativeId,
        deedNftProgram = deedNftId,
        bridgeProgram = bridgeProgram,
        tokenProgram = tokenProgram,
        symbols = symbols,
    )

    private fun fakeDerive(name: String): LnsCrypto.DerivedName {
        val id = LnsCrypto.sha256("test-id:".toByteArray(), name.toByteArray())
        val key = LnsCrypto.sha256("test-key:".toByteArray(), name.toByteArray())
        return LnsCrypto.DerivedName(id, key)
    }

    // ---- 1. Input rules ----

    @Test
    fun inputRulesClassifyValidAddressesBadAddressesNamesAndJunk() {
        // Valid 32-byte base58 addresses (32 chars and 44 chars, trimmed, optional Public/)
        assertEquals(WatchReader.WatchInput.Address(nativeId), WatchReader.parseInput(nativeId))
        assertEquals(WatchReader.WatchInput.Address(registryId), WatchReader.parseInput("  $registryId  "))
        assertEquals(WatchReader.WatchInput.Address(registryId), WatchReader.parseInput("Public/$registryId"))

        // 31 chars -> not an address
        assertNull(WatchReader.parseAccountAddress("1".repeat(31)))
        assertNull(WatchReader.parseAccountAddress(registryId.take(31)))

        // 45 chars -> not an address and not a name
        val len45 = "1".repeat(45)
        assertNull(WatchReader.parseAccountAddress(len45))
        assertEquals(WatchReader.WatchInput.Invalid(WatchReader.ERR_BAD_INPUT), WatchReader.parseInput(len45))

        // Bad base58 characters ('0', 'O', 'I', 'l')
        for (badChar in listOf('0', 'O', 'I', 'l')) {
            val bad = badChar + "2".repeat(39) // 40 chars (> 32, so also not a name)
            assertNull("bad base58 '$badChar' must fail", WatchReader.parseAccountAddress(bad))
            assertEquals(WatchReader.WatchInput.Invalid(WatchReader.ERR_BAD_INPUT), WatchReader.parseInput(bad))
        }

        // Valid base58 in 32..44 chars, but decodes to 31 bytes (43 chars) or 33 bytes (33 and 44 chars)
        val decoded31 = LnsCrypto.base58Encode(ByteArray(31) { 0xFF.toByte() })
        assertTrue("31-byte vector length ${decoded31.length} should be in 32..44", decoded31.length in 32..44)
        assertNull(WatchReader.parseAccountAddress(decoded31))
        assertEquals(WatchReader.WatchInput.Invalid(WatchReader.ERR_BAD_INPUT), WatchReader.parseInput(decoded31))

        val decoded33Zeros = "1".repeat(33)
        assertNull(WatchReader.parseAccountAddress(decoded33Zeros))
        assertEquals(WatchReader.WatchInput.Invalid(WatchReader.ERR_BAD_INPUT), WatchReader.parseInput(decoded33Zeros))

        val bytes33 = ByteArray(33).apply { this[0] = 1 }
        val decoded33High = LnsCrypto.base58Encode(bytes33)
        assertTrue("33-byte vector length ${decoded33High.length} should be in 32..44", decoded33High.length in 32..44)
        assertNull(WatchReader.parseAccountAddress(decoded33High))
        assertEquals(WatchReader.WatchInput.Invalid(WatchReader.ERR_BAD_INPUT), WatchReader.parseInput(decoded33High))

        // Valid LNS names
        assertEquals(WatchReader.WatchInput.Name("alice"), WatchReader.parseInput("alice"))
        assertEquals(WatchReader.WatchInput.Name("alice"), WatchReader.parseInput("  Alice  "))
        assertEquals(WatchReader.WatchInput.Name("bob-1"), WatchReader.parseInput("@bob-1"))
        assertEquals(WatchReader.WatchInput.Name("carol"), WatchReader.parseInput("lns://carol"))
        assertEquals(WatchReader.WatchInput.Name("dave"), WatchReader.parseInput("dave.lez"))
        assertEquals(WatchReader.WatchInput.Name("a".repeat(32)), WatchReader.parseInput("a".repeat(32)))

        // Junk
        for (junk in listOf("", "   ", "-alice", "alice-", "alice.bob", "a".repeat(33), "hello world", "https://example.com", "alice\u202ebob", "!!!")) {
            val res = WatchReader.parseInput(junk)
            assertEquals("expected Invalid for '$junk'", WatchReader.WatchInput.Invalid(WatchReader.ERR_BAD_INPUT), res)
        }
    }

    // ---- 2. getAccount: null, registry vector, >16 bytes, holdings, wrong shape ----

    @Test
    fun getAccountHandlesNullRegistryVectorAndRejectsOversizeNativeAndWrongShapes() {
        // null -> NeverUsed
        assertEquals(WatchReader.ParsedAccount.NeverUsed, WatchReader.parseAccount(null, nativeId))

        // Real desktop run vector: LNS registry 7UDc3BkLYFtZnzrztiui4zZidXAcGYg1LVGbk3xqTB3U,
        // nonce 5, native state "OAGTAAAAAAAAAAAAAAAAAA==" -> 9,634,104
        val registryReply = JSONObject()
            .put("nonce", 5)
            .put(
                "data",
                JSONObject().put(
                    "actor_states",
                    JSONObject().put(nativeId, "OAGTAAAAAAAAAAAAAAAAAA=="),
                ),
            )
        val parsed = WatchReader.parseAccount(registryReply, nativeId) as WatchReader.ParsedAccount.Active
        assertEquals(5L, parsed.nonce)
        assertEquals(BigInteger.valueOf(9_634_104L), parsed.nativeBalance)
        assertEquals("9,634,104", WatchReader.formatAmount(parsed.nativeBalance, 0))

        // Same vector encoded as a byte-number JSONArray (sequencer format)
        val vecBytes = Base64.getDecoder().decode("OAGTAAAAAAAAAAAAAAAAAA==")
        val byteArr = JSONArray().apply { vecBytes.forEach { put(it.toInt() and 0xFF) } }
        val seqReply = JSONObject()
            .put("nonce", 5)
            .put("data", JSONObject().put("actor_states", JSONObject().put(nativeId, byteArr)))
        val parsedSeq = WatchReader.parseAccount(seqReply, nativeId) as WatchReader.ParsedAccount.Active
        assertEquals(BigInteger.valueOf(9_634_104L), parsedSeq.nativeBalance)

        // Native state of 17 bytes -> fail-closed (never a guess, never 0)
        val bytes17B64 = Base64.getEncoder().encodeToString(ByteArray(17) { 1 })
        val overNative = JSONObject()
            .put("nonce", 1)
            .put("data", JSONObject().put("actor_states", JSONObject().put(nativeId, bytes17B64)))
        assertFailsParse("17-byte native state must fail") { WatchReader.parseAccount(overNative, nativeId) }

        // Wrong shapes -> fail-closed
        val badShapes = listOf<Any>(
            "not-an-object",
            JSONArray(),
            JSONObject(), // missing nonce & data
            JSONObject().put("nonce", -1).put("data", JSONObject().put("actor_states", JSONObject())),
            JSONObject().put("nonce", "5").put("data", JSONObject().put("actor_states", JSONObject())),
            JSONObject().put("nonce", 1).put("data", "bad"),
            JSONObject().put("nonce", 1).put("data", JSONObject().put("actor_states", "bad")),
            JSONObject().put("nonce", 1).put("data", JSONObject().put("actor_states", JSONObject().put(nativeId, "!!!not-base64!!!"))),
            JSONObject().put("nonce", 1).put("data", JSONObject().put("actor_states", JSONObject().put(nativeId, JSONArray().put(256)))),
            JSONObject().put("nonce", 1).put("data", JSONObject().put("actor_states", JSONObject().put(nativeId, JSONArray().put(-1)))),
            JSONObject().put("nonce", 1).put("data", JSONObject().put("actor_states", JSONObject().put(nativeId, JSONArray().put("5")))),
        )
        for (bad in badShapes) {
            assertFailsParse("shape should fail: $bad") { WatchReader.parseAccount(bad, nativeId) }
        }
    }

    @Test
    fun holdingsDecodeAndDefinitionLookupPortMatchesLez04FailClosed() {
        val def1 = ByteArray(32) { 0x31 }
        val def2 = ByteArray(32) { 0x32 }
        val def1Id = LnsCrypto.base58Encode(def1)
        val def2Id = LnsCrypto.base58Encode(def2)

        // Valid holder state: tag 0, count 3 (def1 appears twice -> summed; def2 has u128 amount)
        val holderBytes = borsh {
            u8(0)
            u32(3)
            raw(def1); u128(BigInteger.valueOf(1_500_000L))
            raw(def2); u128(BigInteger("100000000000000000000")) // > u64
            raw(def1); u128(BigInteger.valueOf(250_000L))
        }
        val holdings = WatchReader.decodeHoldings(holderBytes)
        assertEquals(2, holdings.size)
        assertEquals(BigInteger.valueOf(1_750_000L), holdings[def1Id])
        assertEquals(BigInteger("100000000000000000000"), holdings[def2Id])

        // Definition state (tag 1) -> empty holdings
        assertTrue(WatchReader.decodeHoldings(byteArrayOf(1, 0, 3, 0, 0, 0, 65, 66, 67)).isEmpty())
        // Empty bytes -> empty holdings
        assertTrue(WatchReader.decodeHoldings(ByteArray(0)).isEmpty())

        // Invalid tag, trailing bytes, or count > MAX_HOLDINGS (64) -> fail-closed
        assertFailsParse("bad tag") { WatchReader.decodeHoldings(byteArrayOf(2, 0, 0, 0, 0)) }
        assertFailsParse("trailing byte") { WatchReader.decodeHoldings(holderBytes + byteArrayOf(0)) }
        val tooMany = borsh {
            u8(0)
            u32(WatchReader.MAX_HOLDINGS + 1)
            repeat(WatchReader.MAX_HOLDINGS + 1) { raw(def1); u128(BigInteger.ONE) }
        }
        assertFailsParse("over MAX_HOLDINGS") { WatchReader.decodeHoldings(tooMany) }

        // Definition name decoding (cleans control chars, caps at 48)
        val defNameBytes = borsh {
            u8(1); u8(0)
            val s = "  Demo\u0007 USD\u202e Coin  ".toByteArray(StandardCharsets.UTF_8)
            u32(s.size); raw(s)
        }
        assertEquals("Demo USD Coin", WatchReader.decodeDefinitionName(defNameBytes))
        assertNull(WatchReader.decodeDefinitionName(byteArrayOf(0, 0)))

        // End-to-end lookup with bridge config + definition names read through the indexer
        val ethAddr = ByteArray(20) { 0xAB.toByte() }
        val ethHex = "0x" + LnsCrypto.toHex(ethAddr)
        val bridgeCfgBytes = borsh {
            raw(ByteArray(32)); raw(ByteArray(20)); u64(1L); raw(ByteArray(32)); raw(ByteArray(32))
            raw(LnsCrypto.base58Decode(tokenProgramId))
            raw(ByteArray(32)) // admin
            u8(0) // no pending admin
            raw(ByteArray(32)); raw(ByteArray(32)) // freezer, attestor
            u8(0); u8(0) // 2 flags
            u32(1) // 1 bridged token
            raw(ethAddr)
            raw(def1)
            u8(6) // decimals
            u32(0); u32(0); u32(0) // 3 empty vecs
            u128(BigInteger.ZERO); u128(BigInteger.ZERO)
            u8(0); u8(0); u8(0) // 3 flags
            u8(0) // no root source
            u128(BigInteger.ZERO)
        }
        val bridgeCfgAddr = WatchReader.bridgeConfigAddress(bridgeProgramId)

        val fakeRpc = object : WatchRpcCaller {
            override fun call(method: String, params: JSONArray, maxReplyBytes: Int): Any? = when (method) {
                "getStatus" -> JSONObject().put("state", "CaughtUp").put("indexed_block_id", 100)
                "getAccount" -> when (params.getString(0)) {
                    bridgeCfgAddr -> JSONObject().put("nonce", 1).put(
                        "data",
                        JSONObject().put("actor_states", JSONObject().put(bridgeProgramId, b64(bridgeCfgBytes))),
                    )
                    aliceAddr -> JSONObject().put("nonce", 3).put(
                        "data",
                        JSONObject().put(
                            "actor_states",
                            JSONObject()
                                .put(nativeId, "OAGTAAAAAAAAAAAAAAAAAA==")
                                .put(tokenProgramId, b64(holderBytes)),
                        ),
                    )
                    def1Id -> JSONObject().put("nonce", 1).put(
                        "data",
                        JSONObject().put("actor_states", JSONObject().put(tokenProgramId, b64(defNameBytes))),
                    )
                    else -> null
                }
                "getTransactionsByAccount" -> JSONArray()
                else -> null
            }
        }
        val profile = testProfile(bridgeProgram = bridgeProgramId, symbols = mapOf(ethHex to "dUSDC"))
        val reader = WatchReader(fakeRpc, profile, logosHeightProvider = { 99_000L })
        val ok = reader.lookup(aliceAddr) as WatchReader.LookupResult.Ok
        val acct = ok.data.account as WatchReader.AccountState.Active
        assertEquals("9,634,104", acct.nativeFormatted)
        assertEquals(3L, acct.nonce)
        assertEquals(2, acct.tokens.size)
        val t1 = acct.tokens.first { it.definition == def1Id }
        assertEquals("dUSDC", t1.label)
        assertEquals("Demo USD Coin", t1.name)
        assertEquals("1.75", t1.formattedAmount)
        val t2 = acct.tokens.first { it.definition == def2Id }
        assertEquals("Token ${WatchText.shortId(def2Id)}", t2.label)
        assertEquals("100,000,000,000,000,000,000", t2.formattedAmount)
        assertEquals(100L, ok.data.lezBlock)
        assertEquals(99_000L, ok.data.logosHeight)
    }

    // ---- 3. Name resolution via base64 AND byte lists ----

    @Test
    fun nameResolutionWorksWithBothBase64IndexerStatesAndSequencerByteLists() {
        val name = "alice"
        val derived = fakeDerive(name)
        val slotId = LnsCrypto.tieredId(derived.id, LnsCrypto.priceTierForLen(name.length))
        val recAddr = LnsCrypto.recordAddress(registryId, slotId)

        val profilePlain = buildSealedProfileBytes(name = name, account = aliceAddr)
        val sealed = LnsCrypto.seal(derived.key, profilePlain, "record", ByteArray(12) { 7 })
        val recordBytes = buildV8RecordBytes(sealed = sealed, expiresMs = -1L)

        fun runWithEncoding(asBase64: Boolean): WatchReader.LookupResult {
            val encodedState: Any = if (asBase64) b64(recordBytes)
            else JSONArray().apply { recordBytes.forEach { put(it.toInt() and 0xFF) } }

            val rpc = object : WatchRpcCaller {
                override fun call(method: String, params: JSONArray, maxReplyBytes: Int): Any? = when (method) {
                    "getStatus" -> JSONObject().put("state", "Syncing").put("indexed_block_id", 42_000)
                    "getAccountView" -> {
                        val req = params.getJSONObject(0)
                        if (req.getString("account_id") == recAddr && req.getString("program_account_id") == registryId) {
                            JSONObject().put(
                                "data",
                                JSONObject().put("actor_states", JSONObject().put(registryId, encodedState)),
                            )
                        } else null
                    }
                    "getAccount" -> JSONObject().put("nonce", 5).put(
                        "data",
                        JSONObject().put("actor_states", JSONObject().put(nativeId, "OAGTAAAAAAAAAAAAAAAAAA==")),
                    )
                    "getTransactionsByAccount" -> JSONArray()
                    else -> null
                }
            }
            return WatchReader(rpc, testProfile(), deriveFn = ::fakeDerive).lookup(name)
        }

        val fromBase64 = runWithEncoding(asBase64 = true) as WatchReader.LookupResult.Ok
        val fromList = runWithEncoding(asBase64 = false) as WatchReader.LookupResult.Ok
        assertEquals(aliceAddr, fromBase64.data.address)
        assertEquals(aliceAddr, fromList.data.address)
        assertEquals("alice", fromBase64.data.name)
        assertEquals(fromBase64.data.address, fromList.data.address)
        assertEquals(
            "The reader is still catching up (LEZ block 42,000), so this may be behind.",
            WatchText.catchingUpLine(fromBase64.data.indexerState, fromBase64.data.lezBlock),
        )
    }

    @Test
    fun nameResolutionReportsUnregisteredAndNoAddressSetPlainly() {
        val name = "alice"
        val derived = fakeDerive(name)
        val slotId = LnsCrypto.tieredId(derived.id, LnsCrypto.priceTierForLen(name.length))
        val recAddr = LnsCrypto.recordAddress(registryId, slotId)

        // Unregistered
        val emptyRpc = object : WatchRpcCaller {
            override fun call(method: String, params: JSONArray, maxReplyBytes: Int): Any? = when (method) {
                "getStatus" -> JSONObject().put("state", "CaughtUp").put("indexed_block_id", 10)
                "getAccountView" -> null
                else -> null
            }
        }
        val notFound = WatchReader(emptyRpc, testProfile(), deriveFn = ::fakeDerive).lookup("alice") as WatchReader.LookupResult.Error
        assertEquals("No LNS name alice.", notFound.message)

        // Registered, but no LEZ account set in sealed profile
        val noAcctPlain = buildSealedProfileBytes(name = name, account = null)
        val sealed = LnsCrypto.seal(derived.key, noAcctPlain, "record", ByteArray(12) { 9 })
        val recordBytes = buildV8RecordBytes(sealed = sealed, expiresMs = -1L)
        val noAcctRpc = object : WatchRpcCaller {
            override fun call(method: String, params: JSONArray, maxReplyBytes: Int): Any? = when (method) {
                "getStatus" -> JSONObject().put("state", "CaughtUp").put("indexed_block_id", 10)
                "getAccountView" -> {
                    val req = params.getJSONObject(0)
                    if (req.getString("account_id") == recAddr) {
                        JSONObject().put("data", JSONObject().put("actor_states", JSONObject().put(registryId, b64(recordBytes))))
                    } else null
                }
                else -> null
            }
        }
        val noAcct = WatchReader(noAcctRpc, testProfile(), deriveFn = ::fakeDerive).lookup("alice") as WatchReader.LookupResult.Error
        assertEquals("alice has no LEZ address set.", noAcct.message)
    }

    // ---- 4. Activity parsing, labels, signer flag, paging, oversize cap ----

    @Test
    fun activityParsingLabelsAllProfileProgramsUnknownsPrivateAndSignerFlag() {
        val unknownProg = "72ctABCDEFGHIJKLMNOPQRSTUVWXYZ12345678901gp3"
        val pageJson = JSONArray()
            .put(publicTx("hash_native", nativeId, feePayer = aliceAddr, authorized = listOf(aliceAddr)))
            .put(publicTx("hash_lns", registryId, feePayer = otherAddr, authorized = listOf(otherAddr)))
            .put(publicTx("hash_nft", deedNftId, feePayer = aliceAddr, authorized = listOf(otherAddr, aliceAddr)))
            .put(publicTx("hash_tok", tokenProgramId, feePayer = otherAddr, authorized = emptyList()))
            .put(publicTx("hash_chunk1", chunkV1Id, feePayer = aliceAddr, authorized = listOf(aliceAddr)))
            .put(publicTx("hash_chunk2", chunkV2Id, feePayer = otherAddr, authorized = emptyList()))
            .put(publicTx("hash_unknown", unknownProg, feePayer = otherAddr, authorized = emptyList()))
            .put(JSONObject().put("Private", JSONObject().put("hash", "hash_priv_001")))

        val items = WatchReader.parseActivityPage(
            result = pageJson,
            watchedAddress = aliceAddr,
            profile = testProfile(tokenProgram = tokenProgramId),
            tokenProgram = tokenProgramId,
        )
        assertEquals(8, items.size)

        assertEquals("Transfer", items[0].label)
        assertEquals("hash_native", items[0].hash)
        assertEquals(aliceAddr, items[0].feePayer)
        assertTrue(items[0].signedByWatched)
        assertFalse(items[0].isPrivate)

        assertEquals("LNS names", items[1].label)
        assertFalse(items[1].signedByWatched)

        assertEquals("Name NFT", items[2].label)
        assertTrue(items[2].signedByWatched)

        assertEquals("Tokens", items[3].label)
        assertFalse(items[3].signedByWatched)

        assertEquals("File storage", items[4].label)
        assertEquals("File storage", items[5].label)

        assertEquals("72ct…1gp3", items[6].label)
        assertEquals(unknownProg, items[6].programId)

        assertEquals("Private transaction", items[7].label)
        assertEquals("hash_priv_001", items[7].hash)
        assertNull(items[7].programId)
        assertNull(items[7].feePayer)
        assertFalse(items[7].signedByWatched)
        assertTrue(items[7].isPrivate)

        // Bad shapes -> fail-closed
        assertFailsParse("non-array") { WatchReader.parseActivityPage(JSONObject(), aliceAddr, testProfile()) }
        assertFailsParse("empty item") { WatchReader.parseActivityPage(JSONArray().put(JSONObject()), aliceAddr, testProfile()) }
        assertFailsParse("both Public and Private") {
            val both = JSONObject()
                .put("Public", publicTx("h", nativeId, aliceAddr, emptyList()).getJSONObject("Public"))
                .put("Private", JSONObject().put("hash", "h"))
            WatchReader.parseActivityPage(JSONArray().put(both), aliceAddr, testProfile())
        }
        assertFailsParse("missing program_account_id") {
            val badPub = JSONObject().put(
                "Public",
                JSONObject().put("hash", "h").put("message", JSONObject().put("root", JSONObject().put("to", JSONObject()))),
            )
            WatchReader.parseActivityPage(JSONArray().put(badPub), aliceAddr, testProfile())
        }
    }

    /** A fake indexer holding [count] transactions for alice, oldest first (as the real one keeps them). */
    private class FakeTxList(
        val count: Int,
        val aliceAddr: String,
        val tx: (Int) -> JSONObject,
        val tooBig: Set<Int> = emptySet(),
        val failAt: Int? = null,
    ) : WatchRpcCaller {
        val calls = mutableListOf<Pair<Long, Int>>()
        override fun call(method: String, params: JSONArray, maxReplyBytes: Int): Any? {
            if (method != "getTransactionsByAccount") return null
            assertEquals(WatchReader.MAX_ONE_TX_REPLY_BYTES, maxReplyBytes)
            assertEquals(aliceAddr, params.getString(0))
            val off = params.getLong(1)
            val lim = params.getInt(2)
            assertEquals(1, lim)
            calls += off to lim
            if (failAt != null && off == failAt.toLong()) {
                throw WatchRpcException(WatchRpcException.Kind.RPC_ERROR, "boom")
            }
            if (off in 0 until count && off.toInt() in tooBig) {
                throw WatchRpcException(WatchRpcException.Kind.TOO_LARGE, "too large")
            }
            val arr = JSONArray()
            if (off in 0 until count) arr.put(tx(off.toInt()))
            return arr
        }
    }

    @Test
    fun activityIsNewestFirstOneAtATimeAndPagesDownToTheOldest() {
        val rpc = FakeTxList(45, aliceAddr, { publicTx("tx_$it", nativeId, aliceAddr, listOf(aliceAddr)) })
        val reader = WatchReader(rpc, testProfile())

        val p1 = (reader.loadActivityPage(aliceAddr, before = null, nonceHint = 40) as WatchReader.ActivityResult.Ok).page
        assertEquals((44 downTo 25).map { "tx_$it" }, p1.items.map { it.hash })
        assertEquals(25L, p1.nextBefore)
        assertTrue(p1.hasMore)

        val p2 = (reader.loadActivityPage(aliceAddr, before = 25) as WatchReader.ActivityResult.Ok).page
        assertEquals((24 downTo 5).map { "tx_$it" }, p2.items.map { it.hash })
        assertEquals(5L, p2.nextBefore)

        val p3 = (reader.loadActivityPage(aliceAddr, before = 5) as WatchReader.ActivityResult.Ok).page
        assertEquals((4 downTo 0).map { "tx_$it" }, p3.items.map { it.hash })
        assertEquals(0L, p3.nextBefore)
        assertFalse(p3.hasMore)
        assertTrue("every call reads one item", rpc.calls.all { it.second == 1 })
    }

    @Test
    fun activityCountIsRightWhateverTheNonceHint() {
        for (count in listOf(0, 1, 2, 3, 20, 21, 279, 1000)) {
            for (hint in listOf(0L, 1L, count.toLong() / 2, count.toLong(), count.toLong() + 7)) {
                val rpc = FakeTxList(count, aliceAddr, { publicTx("tx_$it", nativeId, aliceAddr, emptyList()) })
                assertEquals("count $count hint $hint", count.toLong(), WatchReader(rpc, testProfile()).countTransactions(aliceAddr, hint))
                assertTrue("count $count hint $hint took ${rpc.calls.size} calls", rpc.calls.size <= 2 * 11 + 2)
            }
        }
    }

    @Test
    fun anItemOverTheCapShowsAsTooBigInsteadOfFailingThePage() {
        val rpc = FakeTxList(4, aliceAddr, { publicTx("tx_$it", nativeId, aliceAddr, emptyList()) }, tooBig = setOf(3, 1))
        val page = (WatchReader(rpc, testProfile()).loadActivityPage(aliceAddr, before = null, nonceHint = 0) as WatchReader.ActivityResult.Ok).page
        assertEquals(listOf("", "tx_2", "", "tx_0"), page.items.map { it.hash })
        assertEquals("Too big to show here", page.items[0].label)
        assertFalse(page.hasMore)
    }

    @Test
    fun theBalanceStillShowsWhenTheActivityCantBeRead() {
        val txs = FakeTxList(3, aliceAddr, { publicTx("tx_$it", nativeId, aliceAddr, emptyList()) }, failAt = 2)
        val rpc = object : WatchRpcCaller {
            override fun call(method: String, params: JSONArray, maxReplyBytes: Int): Any? = when (method) {
                "getStatus" -> JSONObject().put("state", "CaughtUp").put("indexed_block_id", 10).put("last_error", JSONObject.NULL)
                    .put("stall_reason", JSONObject.NULL)
                "getAccount" -> if (params.getString(0) == aliceAddr) JSONObject().put("nonce", 3).put(
                    "data", JSONObject().put("actor_states", JSONObject().put(nativeId, "OAGTAAAAAAAAAAAAAAAAAA==")),
                ) else null
                else -> txs.call(method, params, maxReplyBytes)
            }
        }
        val ok = WatchReader(rpc, testProfile()).lookup(aliceAddr) as WatchReader.LookupResult.Ok
        val acct = ok.data.account as WatchReader.AccountState.Active
        assertEquals("9,634,104", acct.nativeFormatted)
        assertTrue(ok.data.activity.isEmpty())
        assertEquals(WatchReader.ERR_BAD_REPLY, ok.data.activityError)
        assertFalse(ok.data.hasMoreActivity)
    }

    @Test
    fun aReplyOverTheCapIsRefusedOverLoopbackRpc() {
        val srv = ServerSocket(0, 4, InetAddress.getByName("127.0.0.1"))
        val t = thread(name = "test-oversize-rpc", isDaemon = true) {
            try {
                srv.accept().use { sock ->
                    val inp = sock.getInputStream()
                    val headBuf = ByteArrayOutputStream()
                    val delim = byteArrayOf('\r'.code.toByte(), '\n'.code.toByte(), '\r'.code.toByte(), '\n'.code.toByte())
                    var matched = 0
                    while (matched < 4) {
                        val b = inp.read()
                        if (b < 0) break
                        headBuf.write(b)
                        if (b.toByte() == delim[matched]) matched++ else matched = if (b.toByte() == delim[0]) 1 else 0
                    }
                    val headText = String(headBuf.toByteArray(), Charsets.ISO_8859_1)
                    val contentLen = headText.lines()
                        .firstOrNull { it.lowercase().startsWith("content-length:") }
                        ?.substringAfter(':')
                        ?.trim()
                        ?.toIntOrNull() ?: 0
                    val reqBody = ByteArray(contentLen)
                    var got = 0
                    while (got < contentLen) {
                        val n = inp.read(reqBody, got, contentLen - got)
                        if (n < 0) break
                        got += n
                    }
                    // Stream without Content-Length so readCapped itself enforces the cap.
                    val hugeBody = "{\"jsonrpc\":\"2.0\",\"id\":1,\"result\":[\"" + "a".repeat(WatchReader.MAX_ONE_TX_REPLY_BYTES + 1024) + "\"]}"
                    val resp = "HTTP/1.1 200 OK\r\nContent-Type: application/json\r\nConnection: close\r\n\r\n$hugeBody"
                    try {
                        sock.getOutputStream().write(resp.toByteArray(StandardCharsets.UTF_8))
                        sock.getOutputStream().flush()
                    } catch (_: Exception) {
                        // Client closes as soon as readCapped hits the cap.
                    }
                }
            } catch (_: Exception) {
            }
        }
        try {
            val e = try {
                LezReaderRpc.watchCaller(srv.localPort).call(
                    "getTransactionsByAccount", JSONArray().put(aliceAddr).put(0).put(1), WatchReader.MAX_ONE_TX_REPLY_BYTES,
                )
                null
            } catch (x: WatchRpcException) {
                x
            }
            assertEquals(WatchRpcException.Kind.TOO_LARGE, e?.kind)
            t.join(5_000)
        } finally {
            srv.close()
        }
    }

    @Test
    fun savedWalletsToggleKeepOrderAndStayValid() {
        var saved = emptyList<String>()
        saved = WatchBookmarks.toggle(saved, "alice")
        saved = WatchBookmarks.toggle(saved, " $aliceAddr ")
        assertEquals(listOf(aliceAddr, "alice"), saved)
        assertTrue(WatchBookmarks.contains(saved, "alice"))
        assertTrue(WatchBookmarks.contains(saved, "  alice "))
        saved = WatchBookmarks.toggle(saved, "alice")
        assertEquals(listOf(aliceAddr), saved)
        assertFalse(WatchBookmarks.contains(saved, "alice"))
        assertEquals(saved, WatchBookmarks.toggle(saved, "   "))
        assertEquals(saved, WatchBookmarks.toggle(saved, "a".repeat(65)))
        assertEquals(saved, WatchBookmarks.toggle(saved, "bad\u202Ename"))
        assertEquals(emptyList<String>(), WatchBookmarks.remove(saved, aliceAddr))
    }

    @Test
    fun savedWalletsAreCappedAndParsedFailClosed() {
        var saved = emptyList<String>()
        for (i in 0 until WatchBookmarks.MAX_ITEMS) saved = WatchBookmarks.toggle(saved, "name$i")
        assertEquals(WatchBookmarks.MAX_ITEMS, saved.size)
        assertEquals("full list: unchanged", saved, WatchBookmarks.toggle(saved, "onemore"))
        assertEquals("removing still works when full", WatchBookmarks.MAX_ITEMS - 1, WatchBookmarks.toggle(saved, "name3").size)

        assertEquals(saved, WatchBookmarks.parse(WatchBookmarks.serialize(saved)))
        assertEquals(emptyList<String>(), WatchBookmarks.parse(null))
        assertEquals(emptyList<String>(), WatchBookmarks.parse("not json"))
        assertEquals(listOf("alice", "bob"), WatchBookmarks.parse("""["alice", 7, "", "alice", "bob", null, "${"x".repeat(80)}"]"""))
    }

    // ---- 5. Text & History helpers ----

    @Test
    fun watchTextAndHistoryMatchSpec() {
        assertEquals(
            "From this phone's LEZ reader, up to LEZ block 12,345. Nothing was sent anywhere.",
            WatchText.sourceLine(12_345L),
        )
        assertEquals("LEZ block 12,345 on this phone · Logos block 98,765", WatchText.heightsLine(12_345L, 98_765L))
        assertEquals("Used 0 times", WatchText.nonceLine(0L))
        assertEquals("Used 1 time", WatchText.nonceLine(1L))
        assertEquals("Used 5 times", WatchText.nonceLine(5L))
        assertNull(WatchText.catchingUpLine("CaughtUp", 100L))

        var hist = emptyList<String>()
        for (i in 1..12) hist = WatchHistory.add(hist, "name$i")
        assertEquals(10, hist.size)
        assertEquals("name12", hist.first())
        assertEquals("name3", hist.last())

        // Re-adding an existing item moves it to the front without duplicating
        hist = WatchHistory.add(hist, "name5")
        assertEquals(10, hist.size)
        assertEquals("name5", hist.first())
        assertEquals(1, hist.count { it == "name5" })

        // Remove and round-trip JSON
        hist = WatchHistory.remove(hist, "name5")
        assertEquals(9, hist.size)
        assertFalse("name5" in hist)
        assertEquals(hist, WatchHistory.parse(WatchHistory.serialize(hist)))
        assertTrue(WatchHistory.parse("not-json").isEmpty())
    }

    // ---- 6. Guard test: Watch*.kt builds no URL that isn't http://127.0.0.1: ----

    @Test
    fun watchSourcesContainNoOutsideHttpUrlsOrWebView() {
        val srcDir = File("src/main/java/io/github/jefdiesel/logosnode")
        val watchFiles = srcDir.listFiles { f -> f.isFile && f.name.startsWith("Watch") && f.extension == "kt" }
            ?.sortedBy { it.name }
            .orEmpty()
        assertTrue("expected Watch*.kt files under ${srcDir.absolutePath}", watchFiles.size >= 2)

        val httpPattern = Regex("https?://[^\\s\"'<>)]*", RegexOption.IGNORE_CASE)
        val bareHttpPattern = Regex("\\bhttps?\\b", RegexOption.IGNORE_CASE)
        val problems = mutableListOf<String>()

        for (file in watchFiles) {
            val text = file.readText(StandardCharsets.UTF_8)
            for (m in httpPattern.findAll(text)) {
                val url = m.value
                if (!url.startsWith("http://127.0.0.1:")) {
                    problems += "${file.name}: disallowed URL '$url'"
                }
            }
            for (m in bareHttpPattern.findAll(text)) {
                val tail = text.substring(m.range.first, minOf(text.length, m.range.first + 20))
                if (!tail.startsWith("http://127.0.0.1:")) {
                    problems += "${file.name}: unexpected http reference '$tail'"
                }
            }
            if (text.contains("WebView")) {
                problems += "${file.name}: must not reference WebView"
            }
        }
        assertTrue(problems.joinToString("\n"), problems.isEmpty())
    }

    // ---- Helpers ----

    private fun b64(bytes: ByteArray): String = Base64.getEncoder().encodeToString(bytes)

    private fun assertFailsParse(label: String, block: () -> Unit) {
        try {
            block()
            throw AssertionError("Expected WatchParseException ($label)")
        } catch (_: WatchParseException) {
            // expected
        }
    }

    private fun publicTx(hash: String, programId: String, feePayer: String, authorized: List<String>): JSONObject {
        val authArr = JSONArray().apply { authorized.forEach { put(it) } }
        val msg = JSONObject()
            .put("root", JSONObject().put("to", JSONObject().put("program_account_id", programId)))
            .put("fee", JSONObject().put("payer", feePayer))
            .put("public_context", JSONObject().put("authorized_accounts", authArr))
        return JSONObject().put("Public", JSONObject().put("hash", hash).put("message", msg))
    }

    private fun buildSealedProfileBytes(name: String, account: String?): ByteArray = borsh {
        val nb = name.toByteArray(StandardCharsets.UTF_8)
        u32(nb.size); raw(nb)
        if (account == null) {
            u8(0)
        } else {
            u8(1); raw(LnsCrypto.base58Decode(account))
        }
        u8(0) // no npk
        u32(0) // empty vpk
        u32(0) // 0 texts
    }

    private fun buildV8RecordBytes(sealed: ByteArray, expiresMs: Long): ByteArray = borsh {
        u8(8) // version 8
        raw(ByteArray(32)) // ownerTag
        u64(expiresMs)
        u32(sealed.size); raw(sealed)
        u8(0) // claimed
        u8(0) // price tier
        raw(ByteArray(32)) // generation
        u8(0) // subname sale None
        raw(ByteArray(32)) // nft token id
        u8(0) // shielded false
        u8(0) // listing None
        u64(0L) // listing nonce
        u8(0) // site listed None
    }

    private class BorshBuilder {
        private val out = ByteArrayOutputStream()
        fun raw(b: ByteArray) = out.write(b)
        fun u8(v: Int) = out.write(v and 0xFF)
        fun u32(v: Int) {
            for (i in 0 until 4) out.write((v ushr (8 * i)) and 0xFF)
        }
        fun u64(v: Long) {
            for (i in 0 until 8) out.write(((v ushr (8 * i)) and 0xFFL).toInt())
        }
        fun u128(v: BigInteger) {
            val be = v.toByteArray()
            val le = ByteArray(16)
            for (i in 0 until minOf(16, be.size)) {
                le[i] = be[be.size - 1 - i]
            }
            out.write(le)
        }
        fun build(): ByteArray = out.toByteArray()
    }

    private fun borsh(block: BorshBuilder.() -> Unit): ByteArray = BorshBuilder().apply(block).build()
}
