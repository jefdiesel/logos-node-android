package io.github.jefdiesel.logosnode

import org.json.JSONObject
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File
import java.nio.charset.StandardCharsets
import java.util.Arrays
import java.util.Locale
import java.util.TimeZone
import javax.crypto.Cipher
import javax.crypto.spec.GCMParameterSpec
import javax.crypto.spec.SecretKeySpec

/**
 * Unit tests for LNS Gate v1 browser unlock ([LnsGate] + [LnsVerifier] + [LnsLinks]):
 * - Gate profile config parsing and path matching (including malformed config & dotfile refusal)
 * - Cryptographic vectors (backward epoch chain, head_commit, LNSR1 binary & sharded rings,
 *   LNSG1 map & file decryption, wrong-key refusal, wrong-path AAD refusal, tampered ciphertext refusal)
 * - End-to-end [LnsVerifier.SiteLoader] & [LnsVerifier.VerifiedSiteSession] with a fixture gated site
 *   (Storage node & gateway raw route, ciphertext-only disk cache, gated subresources, tampered blobs)
 * - Browser gate states (wallet locked, members only + listing link, expired + formatted date,
 *   unlocking callback, head_commit mismatch, RAM cache zeroization)
 */
class LnsGateTest {

    @get:Rule
    val tmp = TemporaryFolder()

    private val collectionHex = "11".repeat(32)
    private val tokenIdHex = "22".repeat(32)
    private val tokenIdBytes = LnsGate.hexToBytes(tokenIdHex)
    private val epoch3Key = LnsGate.sha256("fixture-k3".toByteArray(StandardCharsets.UTF_8))
    private val epoch2Key = LnsGate.prevEpochKey(epoch3Key)
    private val epoch1Key = LnsGate.prevEpochKey(epoch2Key)
    private val headCommit3 = LnsGate.computeHeadCommit(epoch3Key)
    private val fixedNonce = ByteArray(12) { (it + 1).toByte() }

    // ---- 1. Config parsing & path matching ----

    @Test
    fun parseGateConfigHandlesValidAndInvalidConfigs() {
        assertNull(LnsGate.parseGateConfig(emptyMap()))
        assertNull(LnsGate.parseGateConfig(mapOf("gate" to "other")))

        val ok = LnsGate.parseGateConfig(
            mapOf(
                "gate" to " NFT ",
                "gate.collection" to collectionHex.uppercase(),
                "gate.paths" to "members/, /vip/lounge",
                "gate.listing" to "lns://alice/tickets",
            )
        )
        assertTrue(ok is LnsGate.GateConfigResult.Configured)
        val cfg = (ok as LnsGate.GateConfigResult.Configured).config
        assertEquals(collectionHex, cfg.collectionId)
        assertEquals(listOf("/members/", "/vip/lounge/"), cfg.paths)
        assertEquals("lns://alice/tickets", cfg.listingUrl)

        assertEquals("/members/", LnsGate.matchGatedPath("/members", cfg))
        assertEquals("/members/", LnsGate.matchGatedPath("/members/", cfg))
        assertEquals("/members/", LnsGate.matchGatedPath("/members/2026/issue-1.html", cfg))
        assertEquals("/vip/lounge/", LnsGate.matchGatedPath("/vip/lounge/index.html", cfg))
        assertNull(LnsGate.matchGatedPath("/", cfg))
        assertNull(LnsGate.matchGatedPath("/membership", cfg))
        assertNull(LnsGate.matchGatedPath("/assets/site.css", cfg))

        // Internal gate metadata files are never rendered directly
        assertTrue(LnsGate.isInternalGatePath("/lns-gate.ring"))
        assertTrue(LnsGate.isInternalGatePath("/lns-gate.ring.0"))
        assertTrue(LnsGate.isInternalGatePath("/members/lns-gate.map"))
        assertFalse(LnsGate.isInternalGatePath("/members/index.html"))

        // Misconfigured gate configs are flagged so raw ciphertext is never displayed
        assertTrue(LnsGate.parseGateConfig(mapOf("gate" to "nft")) is LnsGate.GateConfigResult.Misconfigured)
        assertTrue(
            LnsGate.parseGateConfig(mapOf("gate" to "nft", "gate.collection" to "not-hex", "gate.paths" to "members/"))
                is LnsGate.GateConfigResult.Misconfigured
        )
        assertTrue(
            LnsGate.parseGateConfig(mapOf("gate" to "nft", "gate.collection" to collectionHex, "gate.paths" to ".hidden/"))
                is LnsGate.GateConfigResult.Misconfigured
        )
        assertTrue(
            LnsGate.parseGateConfig(mapOf("gate" to "nft", "gate.collection" to collectionHex, "gate.paths" to "../etc/"))
                is LnsGate.GateConfigResult.Misconfigured
        )

        // Unsafe listing links are rejected cleanly
        assertNull(LnsGate.validateListingUrl("javascript:alert(1)"))
        assertNull(LnsGate.validateListingUrl("http://127.0.0.1:18190/api/wallet"))
        assertNull(LnsGate.validateListingUrl("cid://zDvZRwzm12345678"))
        assertEquals("https://tickets.example.org/alice", LnsGate.validateListingUrl("https://tickets.example.org/alice"))
    }

    // ---- 2. Crypto vectors, wrong key refusal, tampered ciphertext refusal ----

    @Test
    fun backwardEpochChainAndLnsg1CryptoVectors() {
        assertArrayEquals(epoch2Key, LnsGate.deriveOlderEpochKey(epoch3Key, 3L, 2L))
        assertArrayEquals(epoch1Key, LnsGate.deriveOlderEpochKey(epoch3Key, 3L, 1L))
        assertNull("must never derive a newer epoch", LnsGate.deriveOlderEpochKey(epoch2Key, 2L, 3L))

        val path = "/members/post.html"
        val plain = "<h1>Members only post</h1>".toByteArray(StandardCharsets.UTF_8)
        val plainSha = LnsGate.bytesToHex(LnsGate.sha256(plain))
        val fk = LnsGate.deriveFileKey(epoch2Key, path)
        val aad = LnsGate.buildFileAad(path, 2L)
        val cipher = LnsGate.encryptLnsg1(2L, fk, aad, plain, fixedNonce)

        // Epoch 3 key opens epoch 2 file via backward hash chain
        val dec = LnsGate.decryptFile(cipher, 3L, epoch3Key, path, plainSha)
        assertTrue(dec is LnsGate.FileDecryptResult.Ok)
        assertArrayEquals(plain, (dec as LnsGate.FileDecryptResult.Ok).plaintext)

        // Older epoch 1 key cannot open epoch 2 file
        assertTrue(LnsGate.decryptFile(cipher, 1L, epoch1Key, path, plainSha) is LnsGate.FileDecryptResult.EpochTooNew)

        // Wrong key refused
        val wrongKey = epoch3Key.copyOf().also { it[0] = (it[0].toInt() xor 1).toByte() }
        assertTrue(LnsGate.decryptFile(cipher, 3L, wrongKey, path, plainSha) is LnsGate.FileDecryptResult.Corrupt)

        // Wrong path AAD refused (prevents cross-path ciphertext transplant)
        assertTrue(LnsGate.decryptFile(cipher, 3L, epoch3Key, "/members/other.html", plainSha) is LnsGate.FileDecryptResult.Corrupt)

        // Tampered ciphertext refused
        val tampered = cipher.copyOf().also { it[LnsGate.LNSG1_HEADER_LEN] = (it[LnsGate.LNSG1_HEADER_LEN].toInt() xor 1).toByte() }
        assertTrue(LnsGate.decryptFile(tampered, 3L, epoch3Key, path, plainSha) is LnsGate.FileDecryptResult.Corrupt)

        // Tampered auth tag refused
        val badTag = cipher.copyOf().also { it[it.lastIndex] = (it[it.lastIndex].toInt() xor 1).toByte() }
        assertTrue(LnsGate.decryptFile(badTag, 3L, epoch3Key, path, plainSha) is LnsGate.FileDecryptResult.Corrupt)

        // Plaintext SHA-256 mismatch refused
        assertTrue(LnsGate.decryptFile(cipher, 3L, epoch3Key, path, "ff".repeat(32)) is LnsGate.FileDecryptResult.Corrupt)
    }

    @Test
    fun aes256GcmMatchesNistTestCase13And14() {
        val c13 = Cipher.getInstance("AES/GCM/NoPadding")
        c13.init(Cipher.ENCRYPT_MODE, SecretKeySpec(ByteArray(32), "AES"), GCMParameterSpec(128, ByteArray(12)))
        assertEquals("530f8afbc74536b9a963b4f1c4cb738b", LnsGate.bytesToHex(c13.doFinal(ByteArray(0))))

        val c14 = Cipher.getInstance("AES/GCM/NoPadding")
        c14.init(Cipher.ENCRYPT_MODE, SecretKeySpec(ByteArray(32), "AES"), GCMParameterSpec(128, ByteArray(12)))
        assertEquals(
            "cea7403d4d606b6e074ec5d3baf39d18d0d1c8a799996bf0265b98b5d48ab919",
            LnsGate.bytesToHex(c14.doFinal(ByteArray(16))),
        )
    }

    @Test
    fun ringParsingBinarySearchAndShardedIndex() {
        val otherToken = LnsGate.hexToBytes("44".repeat(32))
        val ringBytes = buildBinaryRing(collectionHex, 3L, headCommit3, listOf(tokenIdBytes, otherToken))
        val parsed = LnsGate.parseRing(ringBytes, collectionHex)
        assertTrue(parsed is LnsGate.ParsedRing.Binary)
        val bin = parsed as LnsGate.ParsedRing.Binary
        assertEquals(3L, bin.epoch)
        assertEquals(2, bin.entries.size)
        val hit = bin.findEntry(tokenIdBytes)
        assertNotNull(hit)
        val wrap = bin.buildWrap(hit!!)
        assertEquals(LnsGate.SEALED_WRAP_LEN, wrap.size)
        assertEquals(LnsGate.WRAP_VERSION, wrap[0])
        assertEquals(3L, LnsGate.readU32LE(wrap, 1))
        assertNull(bin.findEntry(LnsGate.hexToBytes("99".repeat(32))))

        // Sharded JSON index selects the right shard by serial
        val shardSha = "ab".repeat(32)
        val indexJson = JSONObject()
            .put("version", 1)
            .put("sharded", true)
            .put("shardSize", 3500)
            .put("collection", collectionHex)
            .put("epoch", 3)
            .put("headCommit", LnsGate.bytesToHex(headCommit3))
            .put(
                "shards",
                org.json.JSONArray()
                    .put(
                        JSONObject()
                            .put("shard", 0).put("file", "lns-gate.ring.0")
                            .put("minSerial", 0).put("maxSerial", 3500).put("count", 10).put("sha256", shardSha)
                    )
                    .put(
                        JSONObject()
                            .put("shard", 1).put("file", "lns-gate.ring.1")
                            .put("minSerial", 3501).put("maxSerial", 7000).put("count", 5).put("sha256", shardSha)
                    )
            )
            .toString()
            .toByteArray(StandardCharsets.UTF_8)
        val sharded = LnsGate.parseRing(indexJson, collectionHex) as LnsGate.ParsedRing.Sharded
        assertEquals("lns-gate.ring.0", sharded.shardForSerial(1L)?.file)
        assertEquals("lns-gate.ring.1", sharded.shardForSerial(3501L)?.file)
    }

    @Test
    fun gateSessionCacheZeroizesKeyOnClear() {
        val cache = LnsGate.GateSessionCache()
        val key = epoch3Key.copyOf()
        val item = cache.put("alice", "aa".repeat(32), collectionHex, 3L, key, tokenIdHex, null)
        assertArrayEquals(epoch3Key, item.copyKey())
        assertEquals(1, cache.size())
        cache.clear()
        assertEquals(0, cache.size())
        assertTrue("cached key bytes must be zeroized on clear", item.copyKey().all { it == 0.toByte() })
    }

    // ---- 3. End-to-end fixture gated site: unlock, subresources, disk isolation, tamper refusal ----

    @Test
    fun endToEndGatedSiteUnlockAndSubresourcesAndDiskIsolation() {
        val fixture = buildGatedSiteFixture()
        val cacheDir = File(tmp.newFolder(), "verified-cache")
        val diskCache = LnsVerifier.VerifiedCache(cacheDir)
        val gateCache = LnsGate.GateSessionCache()
        var unlockingCount = 0
        var unwrapCalls = 0

        val wallet = object : LnsGate.GateWalletClient {
            override fun listTickets(collectionIdHex: String): LnsGate.TicketsResponse =
                LnsGate.TicketsResponse.Ok(
                    tickets = listOf(LnsGate.TicketSummary(tokenIdHex, 1L, 2_000_000_000_000L, true)),
                    listingUrl = "lns://alice/tickets",
                )

            override fun unwrapKey(request: LnsGate.UnwrapRequest): LnsGate.UnwrapResponse {
                unwrapCalls++
                assertEquals("alice", request.siteName)
                assertEquals(collectionHex, request.collectionId)
                assertEquals(1, request.ringWraps.size)
                return LnsGate.UnwrapResponse.Ok(3L, epoch3Key.copyOf(), tokenIdHex, 2_000_000_000_000L, false)
            }
        }

        val loader = LnsVerifier.SiteLoader(
            resolver = fixture.resolver,
            storageSourceProvider = { fixture.storage },
            gatewaySourceProvider = { null },
            cache = diskCache,
            gateWallet = wallet,
            gateCache = gateCache,
            clockMs = { 1_800_000_000_000L },
            onGateUnlocking = { unlockingCount++ },
        )

        // Public page loads normally without touching gate wallet or triggering unlocking
        val pub = loader.open("lns://alice/")
        assertTrue(pub is LnsVerifier.SiteLoadOutcome.Loaded)
        assertTrue(String((pub as LnsVerifier.SiteLoadOutcome.Loaded).file.bytes, StandardCharsets.UTF_8).contains("Public Home"))
        assertEquals(0, unlockingCount)
        assertEquals(0, unwrapCalls)

        // Gated page unlocks and decrypts HTML
        val mem = loader.open("lns://alice/members/")
        assertTrue("expected Loaded, got $mem", mem is LnsVerifier.SiteLoadOutcome.Loaded)
        val loaded = mem as LnsVerifier.SiteLoadOutcome.Loaded
        val html = String(loaded.file.bytes, StandardCharsets.UTF_8)
        assertTrue(html.contains("SECRET-MEMBERS-BODY-99"))
        assertEquals("/members/index.html", loaded.file.canonicalPath)
        assertEquals("text/html", loaded.file.mime)
        assertEquals(LnsVerifier.VerificationStatus.VERIFIED, loaded.file.status)
        assertEquals(1, unlockingCount)
        assertEquals(1, unwrapCalls)

        // Gated subresource (CSS) uses RAM cache (no second unwrap, no unlocking callback)
        val css = loaded.session.loadSubresource("/members/members.css")
        assertTrue(css is LnsVerifier.FileOutcome.Ready)
        assertEquals("text/css", (css as LnsVerifier.FileOutcome.Ready).file.mime)
        assertTrue(String(css.file.bytes, StandardCharsets.UTF_8).contains("color: #E8662F"))
        assertEquals(1, unlockingCount)
        assertEquals(1, unwrapCalls)

        // Disk cache MUST contain ciphertext only — NEVER plaintext or decrypted filenames
        val allDiskBytes = cacheDir.listFiles().orEmpty().fold(ByteArray(0)) { acc, f -> acc + f.readBytes() }
        val diskStr = String(allDiskBytes, StandardCharsets.ISO_8859_1)
        assertFalse("plaintext HTML leaked to disk cache", diskStr.contains("SECRET-MEMBERS-BODY-99"))
        assertFalse("plaintext CSS leaked to disk cache", diskStr.contains("#E8662F"))
        assertFalse("decrypted filename leaked to disk cache", diskStr.contains("members.css"))

        // Direct navigation to lns-gate.ring or lns-gate.map is refused as NotFound
        assertTrue(loader.open("lns://alice/lns-gate.ring") is LnsVerifier.SiteLoadOutcome.NotFound)
        assertTrue(loader.open("lns://alice/members/lns-gate.map") is LnsVerifier.SiteLoadOutcome.NotFound)
    }

    @Test
    fun tamperedCiphertextBlobIsRefusedBeforeDecryption() {
        val fixture = buildGatedSiteFixture(tamperMemberBlob = true)
        val wallet = object : LnsGate.GateWalletClient {
            override fun listTickets(collectionIdHex: String) =
                LnsGate.TicketsResponse.Ok(listOf(LnsGate.TicketSummary(tokenIdHex, 1L, 2_000_000_000_000L, true)))

            override fun unwrapKey(request: LnsGate.UnwrapRequest) =
                LnsGate.UnwrapResponse.Ok(3L, epoch3Key.copyOf(), tokenIdHex, 2_000_000_000_000L)
        }
        val loader = LnsVerifier.SiteLoader(
            resolver = fixture.resolver,
            storageSourceProvider = { fixture.storage },
            gatewaySourceProvider = { null },
            gateWallet = wallet,
            clockMs = { 1_800_000_000_000L },
        )
        val res = loader.open("lns://alice/members/")
        assertTrue("tampered ciphertext must be refused as Unverified, got $res", res is LnsVerifier.SiteLoadOutcome.Unverified)
    }

    // ---- 4. Browser gate states & exact UI copy ----

    @Test
    fun browserStatesWalletLockedMembersOnlyExpiredAndCheatingSeller() {
        val fixture = buildGatedSiteFixture()

        // State 1: Wallet locked
        val lockedWallet = object : LnsGate.GateWalletClient {
            override fun listTickets(collectionIdHex: String) = LnsGate.TicketsResponse.Locked
            override fun unwrapKey(request: LnsGate.UnwrapRequest) = LnsGate.UnwrapResponse.Locked
        }
        val lockedOutcome = LnsVerifier.SiteLoader(
            resolver = fixture.resolver,
            storageSourceProvider = { fixture.storage },
            gatewaySourceProvider = { null },
            gateWallet = lockedWallet,
        ).open("lns://alice/members/")
        assertTrue(lockedOutcome is LnsVerifier.SiteLoadOutcome.GateBlocked)
        val lockedState = (lockedOutcome as LnsVerifier.SiteLoadOutcome.GateBlocked).state
        assertTrue(lockedState is LnsGate.GateBlockState.WalletLocked)
        val lockedUi = LnsGate.formatGatePanel(lockedState, Locale.US, TimeZone.getTimeZone("UTC"))
        assertEquals("Unlock your wallet to open members-only pages on lns://alice.", lockedUi.title)
        assertEquals(LnsGate.GateActionKind.OPEN_WALLET, lockedUi.primaryAction?.kind)

        // State 2: No ticket ("Members only" linking to site's ticket listing)
        val emptyWallet = object : LnsGate.GateWalletClient {
            override fun listTickets(collectionIdHex: String) =
                LnsGate.TicketsResponse.Ok(emptyList(), listingUrl = null, collectionTitle = "Alice Club")
            override fun unwrapKey(request: LnsGate.UnwrapRequest) = LnsGate.UnwrapResponse.NoTicket()
        }
        val noTicketOutcome = LnsVerifier.SiteLoader(
            resolver = fixture.resolver,
            storageSourceProvider = { fixture.storage },
            gatewaySourceProvider = { null },
            gateWallet = emptyWallet,
        ).open("lns://alice/members/")
        assertTrue(noTicketOutcome is LnsVerifier.SiteLoadOutcome.GateBlocked)
        val noTicketState = (noTicketOutcome as LnsVerifier.SiteLoadOutcome.GateBlocked).state
        assertTrue(noTicketState is LnsGate.GateBlockState.MembersOnly)
        val noTicketUi = LnsGate.formatGatePanel(noTicketState, Locale.US, TimeZone.getTimeZone("UTC"))
        assertEquals("Members only", noTicketUi.title)
        assertEquals("Get a ticket", noTicketUi.primaryAction?.label)
        assertEquals("lns://alice/tickets", noTicketUi.primaryAction?.targetUrl)
        assertEquals("Back to lns://alice", noTicketUi.secondaryAction?.label)

        // State 3: Expired ticket ("Your ticket ended on <date>. Renew to read new pages.")
        val expiredAt = 1_764_288_000_000L // Nov 28, 2025 UTC
        val expiredWallet = object : LnsGate.GateWalletClient {
            override fun listTickets(collectionIdHex: String) =
                LnsGate.TicketsResponse.Ok(listOf(LnsGate.TicketSummary(tokenIdHex, 1L, expiredAt, true)))
            override fun unwrapKey(request: LnsGate.UnwrapRequest) = LnsGate.UnwrapResponse.Expired(expiredAt)
        }
        val expiredOutcome = LnsVerifier.SiteLoader(
            resolver = fixture.resolver,
            storageSourceProvider = { fixture.storage },
            gatewaySourceProvider = { null },
            gateWallet = expiredWallet,
            clockMs = { expiredAt + 10_000L },
        ).open("lns://alice/members/")
        assertTrue(expiredOutcome is LnsVerifier.SiteLoadOutcome.GateBlocked)
        val expiredState = (expiredOutcome as LnsVerifier.SiteLoadOutcome.GateBlocked).state
        assertTrue(expiredState is LnsGate.GateBlockState.Expired)
        val expiredUi = LnsGate.formatGatePanel(expiredState, Locale.US, TimeZone.getTimeZone("UTC"))
        assertEquals("Your ticket ended on Nov 28, 2025. Renew to read new pages.", expiredUi.title)
        assertEquals("Renew ticket", expiredUi.primaryAction?.label)
        assertEquals("lns://alice/tickets", expiredUi.primaryAction?.targetUrl)

        // State 4: Cheating seller head_commit mismatch refused by browser defense-in-depth
        val badKeyWallet = object : LnsGate.GateWalletClient {
            override fun listTickets(collectionIdHex: String) =
                LnsGate.TicketsResponse.Ok(listOf(LnsGate.TicketSummary(tokenIdHex, 1L, 2_000_000_000_000L, true)))
            override fun unwrapKey(request: LnsGate.UnwrapRequest) =
                LnsGate.UnwrapResponse.Ok(3L, ByteArray(32) { 7 }, tokenIdHex, 2_000_000_000_000L)
        }
        val cheatOutcome = LnsVerifier.SiteLoader(
            resolver = fixture.resolver,
            storageSourceProvider = { fixture.storage },
            gatewaySourceProvider = { null },
            gateWallet = badKeyWallet,
            clockMs = { 1_800_000_000_000L },
        ).open("lns://alice/members/")
        assertTrue(cheatOutcome is LnsVerifier.SiteLoadOutcome.GateBlocked)
        assertTrue((cheatOutcome as LnsVerifier.SiteLoadOutcome.GateBlocked).state is LnsGate.GateBlockState.HeadCommitMismatch)
    }

    // ---- Publisher fixture: bytes made by the real `lns publish` (lns-gateway gate-v1), not by this client ----
    // tests/fixtures/gate-fixture-v1.json (make-gate-fixture.mjs). The wallet is a stub that returns what the real
    // wallet opens for each ticket (app/gate04.py opens the same wraps in tests/gate04_test.py, ML-KEM included).

    private class PublisherFixture(val json: JSONObject) {
        val texts: Map<String, String> = json.getJSONObject("profileTexts").let { o -> o.keys().asSequence().associateWith { o.getString(it) } }
        val blobs: Map<String, ByteArray> = json.getJSONObject("blobs").let { o ->
            o.keys().asSequence().associateWith { java.util.Base64.getDecoder().decode(o.getJSONObject(it).getString("b64")) }
        }
        val collection: String = json.getString("collection")
        fun ticket(which: String) = json.getJSONObject("wallet").getJSONObject("tickets").getJSONObject(which)
        fun openKey(which: String, from: String): Pair<Long, ByteArray>? =
            json.getJSONObject("expectedOpen").getJSONObject(which).optJSONObject(from)?.let { it.getLong("epoch") to LnsGate.hexToBytes(it.getString("keyHex")) }
        fun marker(k: String): String = json.getJSONObject("markers").getString(k)
    }

    private fun loadPublisherFixture(): PublisherFixture {
        var dir: File? = File(System.getProperty("user.dir")).absoluteFile
        while (dir != null && !File(dir, "tests/fixtures/gate-fixture-v1.json").isFile) dir = dir.parentFile
        assertNotNull("tests/fixtures/gate-fixture-v1.json not found above ${System.getProperty("user.dir")}", dir)
        return PublisherFixture(JSONObject(File(dir, "tests/fixtures/gate-fixture-v1.json").readText()))
    }

    /** A stub wallet holding the fixture's ticket [which] ("alive" or "ended"); opens what the real wallet would. */
    private fun fixtureWallet(fx: PublisherFixture, which: String?): LnsGate.GateWalletClient = object : LnsGate.GateWalletClient {
        override fun listTickets(collectionIdHex: String): LnsGate.TicketsResponse {
            if (which == null || collectionIdHex != fx.collection) return LnsGate.TicketsResponse.Ok(emptyList())
            val t = fx.ticket(which)
            return LnsGate.TicketsResponse.Ok(listOf(LnsGate.TicketSummary(t.getString("tokenId"), t.getLong("serial"), t.getLong("expiresMs"), true)))
        }
        override fun unwrapKey(request: LnsGate.UnwrapRequest): LnsGate.UnwrapResponse {
            val t = fx.ticket(which ?: return LnsGate.UnwrapResponse.NoTicket())
            val inRing = request.ringWraps.any { it.tokenIdHex == t.getString("tokenId") }
            val opened = (if (inRing) fx.openKey(which, "ring") else null) ?: fx.openKey(which, "sealed")
                ?: return LnsGate.UnwrapResponse.Expired(t.getLong("expiresMs"))
            return LnsGate.UnwrapResponse.Ok(opened.first, opened.second.copyOf(), t.getString("tokenId"), t.getLong("expiresMs"))
        }
    }

    private fun publisherSiteLoader(fx: PublisherFixture, wallet: LnsGate.GateWalletClient?, nowMs: Long, cache: LnsVerifier.VerifiedCache): LnsVerifier.SiteLoader {
        val fakeId = LnsGate.sha256("name-id/fixgate".toByteArray(StandardCharsets.UTF_8))
        val fakeKey = LnsGate.sha256("name-key/fixgate".toByteArray(StandardCharsets.UTF_8))
        val recordBytes = encodeFixtureNameRecord("fixgate", fakeKey, fx.texts)
        val registry = LnsNameResolver.DEFAULT_LNS_REGISTRY
        val recordAddr = LnsCrypto.recordAddress(registry, fakeId)
        val resolver = LnsNameResolver(
            registry = registry,
            rpcHost = "fixture.local",
            fetcher = object : LnsNameResolver.AccountStateFetcher {
                override fun fetchAccountState(accountId: String, programId: String): ByteArray? =
                    if (accountId == recordAddr && programId == registry) recordBytes else null
            },
            deriveFn = { LnsCrypto.DerivedName(fakeId, fakeKey) },
        )
        val storage = object : LnsVerifier.ByteSource {
            override val label = "Fixture Storage"
            override fun fetch(name: String, cid: String, maxBytes: Int): ByteArray? = fx.blobs[cid]
        }
        return LnsVerifier.SiteLoader(
            resolver = resolver,
            storageSourceProvider = { storage },
            gatewaySourceProvider = { null },
            cache = cache,
            gateWallet = wallet,
            gateCache = LnsGate.GateSessionCache(),
            clockMs = { nowMs },
        )
    }

    @Test
    fun publisherFixtureFourStatesAndPlaintextNeverOnDisk() {
        val fx = loadPublisherFixture()
        val now = fx.json.getLong("publishNowMs")
        val diskDir = tmp.newFolder("lns-verified")
        val cache = LnsVerifier.VerifiedCache(diskDir)

        // public page of a gated site: untouched by the gate
        val pub = publisherSiteLoader(fx, null, now, cache).open("lns://fixgate/")
        assertTrue("public page: $pub", pub is LnsVerifier.SiteLoadOutcome.Loaded)
        assertTrue(String((pub as LnsVerifier.SiteLoadOutcome.Loaded).file.bytes, StandardCharsets.UTF_8).contains(fx.marker("public")))

        // 1. wallet locked
        val lockedWallet = object : LnsGate.GateWalletClient {
            override fun listTickets(collectionIdHex: String) = LnsGate.TicketsResponse.Locked
            override fun unwrapKey(request: LnsGate.UnwrapRequest) = LnsGate.UnwrapResponse.Locked
        }
        val locked = publisherSiteLoader(fx, lockedWallet, now, cache).open("lns://fixgate/members/")
        val lockedState = (locked as LnsVerifier.SiteLoadOutcome.GateBlocked).state
        assertTrue(lockedState is LnsGate.GateBlockState.WalletLocked)
        assertEquals("Unlock your wallet to open members-only pages on lns://fixgate.", LnsGate.formatGatePanel(lockedState).title)

        // 2. no ticket
        val none = publisherSiteLoader(fx, fixtureWallet(fx, null), now, cache).open("lns://fixgate/members/")
        val noneState = (none as LnsVerifier.SiteLoadOutcome.GateBlocked).state
        assertTrue(noneState is LnsGate.GateBlockState.MembersOnly)
        val noneUi = LnsGate.formatGatePanel(noneState)
        assertEquals("Members only", noneUi.title)
        assertEquals("Back to lns://fixgate", noneUi.secondaryAction?.label)

        // 3. ended ticket: its sealed key is K(1), the members map is epoch 2 -> "Your ticket ended on <date>"
        val ended = publisherSiteLoader(fx, fixtureWallet(fx, "ended"), now, cache).open("lns://fixgate/members/")
        val endedState = (ended as LnsVerifier.SiteLoadOutcome.GateBlocked).state
        assertTrue("ended: $endedState", endedState is LnsGate.GateBlockState.Expired)
        assertEquals(fx.ticket("ended").getLong("expiresMs"), (endedState as LnsGate.GateBlockState.Expired).expiresMs)
        assertEquals("Your ticket ended on Nov 28, 2025. Renew to read new pages.",
            LnsGate.formatGatePanel(endedState, Locale.US, TimeZone.getTimeZone("UTC")).title)

        // 4. live ticket: the page shows, its gated stylesheet decrypts through the same map, no prompt anywhere
        val loader = publisherSiteLoader(fx, fixtureWallet(fx, "alive"), now, cache)
        val open = loader.open("lns://fixgate/members/")
        assertTrue("alive: $open", open is LnsVerifier.SiteLoadOutcome.Loaded)
        val page = (open as LnsVerifier.SiteLoadOutcome.Loaded)
        assertEquals("/members/index.html", page.file.canonicalPath)
        assertEquals(LnsVerifier.VerificationStatus.VERIFIED, page.file.status)
        assertTrue(String(page.file.bytes, StandardCharsets.UTF_8).contains(fx.marker("member")))
        val css = page.session.loadSubresource("/members/style.css")
        assertTrue("css: $css", css is LnsVerifier.FileOutcome.Ready)
        assertTrue(String((css as LnsVerifier.FileOutcome.Ready).file.bytes, StandardCharsets.UTF_8).contains(fx.marker("memberCss")))
        val issue = page.session.loadPath("/members/2026/issue-1.html", false)
        assertTrue(String((issue as LnsVerifier.FileOutcome.Ready).file.bytes, StandardCharsets.UTF_8).contains(fx.marker("issue")))
        // the gate's own files are never pages
        assertTrue(page.session.loadPath("/lns-gate.ring", false) is LnsVerifier.FileOutcome.NotFound)
        assertTrue(page.session.loadPath("/members/lns-gate.map", false) is LnsVerifier.FileOutcome.NotFound)

        // ciphertext only on disk: no members' plain text in the verified-file cache
        val onDisk = diskDir.walkTopDown().filter { it.isFile }.toList()
        assertTrue("the ciphertext was cached", onDisk.isNotEmpty())
        for (f in onDisk) {
            val text = String(f.readBytes(), StandardCharsets.ISO_8859_1)
            for (m in listOf("member", "memberCss", "issue")) assertFalse("${f.name} holds ${fx.marker(m)}", text.contains(fx.marker(m)))
        }

        // one byte changed in a members' ciphertext blob: refused before any decryption
        val tamperedBlobs = fx.blobs.mapValues { (_, b) ->
            if (b.size > 21 && String(b, 0, 5, StandardCharsets.US_ASCII) == "LNSG1") b.copyOf().also { it[it.lastIndex] = (it[it.lastIndex].toInt() xor 1).toByte() } else b
        }
        // (the same record and pins, the tampered blobs from Storage)
        val fakeId = LnsGate.sha256("name-id/fixgate".toByteArray(StandardCharsets.UTF_8))
        val fakeKey = LnsGate.sha256("name-key/fixgate".toByteArray(StandardCharsets.UTF_8))
        val recordBytes = encodeFixtureNameRecord("fixgate", fakeKey, fx.texts)
        val registry = LnsNameResolver.DEFAULT_LNS_REGISTRY
        val recordAddr = LnsCrypto.recordAddress(registry, fakeId)
        val tampered = LnsVerifier.SiteLoader(
            resolver = LnsNameResolver(registry = registry, rpcHost = "fixture.local",
                fetcher = object : LnsNameResolver.AccountStateFetcher {
                    override fun fetchAccountState(accountId: String, programId: String): ByteArray? =
                        if (accountId == recordAddr && programId == registry) recordBytes else null
                },
                deriveFn = { LnsCrypto.DerivedName(fakeId, fakeKey) }),
            storageSourceProvider = { object : LnsVerifier.ByteSource {
                override val label = "Fixture Storage"
                override fun fetch(name: String, cid: String, maxBytes: Int): ByteArray? = tamperedBlobs[cid]
            } },
            gatewaySourceProvider = { null },
            gateWallet = fixtureWallet(fx, "alive"),
            gateCache = LnsGate.GateSessionCache(),
            clockMs = { now },
        ).open("lns://fixgate/members/")
        assertTrue("tampered: $tampered", tampered is LnsVerifier.SiteLoadOutcome.Unverified)
    }

    // ---- Fixture builder helpers ----

    private data class SiteFixture(
        val resolver: LnsNameResolver,
        val storage: LnsVerifier.ByteSource,
    )

    private fun buildBinaryRing(
        colHex: String,
        epoch: Long,
        headCommit: ByteArray,
        tokenIds: List<ByteArray>,
    ): ByteArray {
        val sorted = tokenIds.sortedWith { a, b ->
            for (i in a.indices) {
                val d = (a[i].toInt() and 0xFF) - (b[i].toInt() and 0xFF)
                if (d != 0) return@sortedWith d
            }
            0
        }
        val out = ByteArray(LnsGate.RING_HEADER_LEN + sorted.size * LnsGate.RING_ENTRY_LEN)
        System.arraycopy("LNSR1".toByteArray(StandardCharsets.US_ASCII), 0, out, 0, 5)
        out[5] = LnsGate.RING_VERSION
        System.arraycopy(LnsGate.hexToBytes(colHex), 0, out, 6, 32)
        LnsGate.writeU32LE(out, 38, epoch)
        System.arraycopy(headCommit, 0, out, 42, 32)
        LnsGate.writeU32LE(out, 74, sorted.size.toLong())
        var off = LnsGate.RING_HEADER_LEN
        for (tid in sorted) {
            System.arraycopy(tid, 0, out, off, 32)
            // deterministic dummy kem + wrapped_key bytes (wallet client is mocked in JVM browser tests)
            Arrays.fill(out, off + 32, off + LnsGate.RING_ENTRY_LEN, 0x5A.toByte())
            off += LnsGate.RING_ENTRY_LEN
        }
        return out
    }

    private fun buildGatedSiteFixture(tamperMemberBlob: Boolean = false): SiteFixture {
        val publicHtml = "<!doctype html><html><body><h1>Public Home</h1></body></html>".toByteArray(StandardCharsets.UTF_8)
        val memberHtml = "<!doctype html><html><head><link rel=\"stylesheet\" href=\"members.css\"></head><body><h1>SECRET-MEMBERS-BODY-99</h1></body></html>"
            .toByteArray(StandardCharsets.UTF_8)
        val memberCss = "body { color: #E8662F; }".toByteArray(StandardCharsets.UTF_8)

        val memberHtmlCipher = LnsGate.encryptLnsg1(
            3L,
            LnsGate.deriveFileKey(epoch3Key, "/members/index.html"),
            LnsGate.buildFileAad("/members/index.html", 3L),
            memberHtml,
            fixedNonce,
        )
        val memberCssCipher = LnsGate.encryptLnsg1(
            3L,
            LnsGate.deriveFileKey(epoch3Key, "/members/members.css"),
            LnsGate.buildFileAad("/members/members.css", 3L),
            memberCss,
            fixedNonce,
        )
        val mapJson = JSONObject()
            .put("version", 1)
            .put("collection", collectionHex)
            .put("epoch", 3)
            .put("folder", "/members/")
            .put("index", "index.html")
            .put(
                "files",
                JSONObject()
                    .put(
                        "index.html",
                        JSONObject()
                            .put("opaque", "g-0000000000000001.bin")
                            .put("epoch", 3)
                            .put("contentType", "text/html")
                            .put("size", memberHtml.size)
                            .put("plaintextSha256", LnsGate.bytesToHex(LnsGate.sha256(memberHtml)))
                            .put("ciphertextSha256", LnsGate.bytesToHex(LnsGate.sha256(memberHtmlCipher)))
                    )
                    .put(
                        "members.css",
                        JSONObject()
                            .put("opaque", "g-0000000000000002.bin")
                            .put("epoch", 3)
                            .put("contentType", "text/css")
                            .put("size", memberCss.size)
                            .put("plaintextSha256", LnsGate.bytesToHex(LnsGate.sha256(memberCss)))
                            .put("ciphertextSha256", LnsGate.bytesToHex(LnsGate.sha256(memberCssCipher)))
                    )
            )
            .toString()
            .toByteArray(StandardCharsets.UTF_8)
        val mapCipher = LnsGate.encryptLnsg1(
            3L,
            LnsGate.deriveMapKey(epoch3Key, "/members/"),
            LnsGate.buildMapAad("/members/", 3L),
            mapJson,
            fixedNonce,
        )
        val ringBytes = buildBinaryRing(collectionHex, 3L, headCommit3, listOf(tokenIdBytes))

        val cidHtml = "zDvZGateFixHtml0001"
        val cidCss = "zDvZGateFixCss00002"
        val cidMap = "zDvZGateFixMap00003"
        val cidMembersDir = "zDvZGateFixDir00004"
        val cidPublic = "zDvZGateFixPub00005"
        val cidRing = "zDvZGateFixRing0006"
        val cidRoot = "zDvZGateFixRoot0007"

        val membersList = (
            "# lns-links/1\n" +
                "lns-gate.map $cidMap ${LnsGate.bytesToHex(LnsGate.sha256(mapCipher))}\n" +
                "g-0000000000000001.bin $cidHtml ${LnsGate.bytesToHex(LnsGate.sha256(memberHtmlCipher))}\n" +
                "g-0000000000000002.bin $cidCss ${LnsGate.bytesToHex(LnsGate.sha256(memberCssCipher))}\n"
            ).toByteArray(StandardCharsets.UTF_8)

        val rootList = (
            "# lns-links/1\n" +
                "index.html $cidPublic ${LnsGate.bytesToHex(LnsGate.sha256(publicHtml))}\n" +
                "lns-gate.ring $cidRing ${LnsGate.bytesToHex(LnsGate.sha256(ringBytes))}\n" +
                "members/ $cidMembersDir ${LnsGate.bytesToHex(LnsGate.sha256(membersList))}\n"
            ).toByteArray(StandardCharsets.UTF_8)

        val blobs = HashMap<String, ByteArray>()
        blobs[cidRoot] = rootList
        blobs[cidPublic] = publicHtml
        blobs[cidRing] = ringBytes
        blobs[cidMembersDir] = membersList
        blobs[cidMap] = mapCipher
        blobs[cidHtml] = if (tamperMemberBlob) {
            memberHtmlCipher.copyOf().also { it[it.lastIndex] = (it[it.lastIndex].toInt() xor 1).toByte() }
        } else {
            memberHtmlCipher
        }
        blobs[cidCss] = memberCssCipher

        val storage = object : LnsVerifier.ByteSource {
            override val label = "Fixture Storage"
            override fun fetch(name: String, cid: String, maxBytes: Int): ByteArray? = blobs[cid]
        }

        // Build sealed LNS NameRecord for "alice" using fast deterministic deriveFn
        val fakeId = LnsGate.sha256("name-id/alice".toByteArray(StandardCharsets.UTF_8))
        val fakeKey = LnsGate.sha256("name-key/alice".toByteArray(StandardCharsets.UTF_8))
        val texts = mapOf(
            "cid" to cidRoot,
            "cid.sha256" to LnsGate.bytesToHex(LnsGate.sha256(rootList)),
            "cid.type" to "links",
            "gate" to "nft",
            "gate.collection" to collectionHex,
            "gate.paths" to "members/",
            "gate.listing" to "lns://alice/tickets",
        )
        val recordBytes = encodeFixtureNameRecord("alice", fakeKey, texts)
        val registry = LnsNameResolver.DEFAULT_LNS_REGISTRY
        val recordAddr = LnsCrypto.recordAddress(registry, fakeId)
        val fetcher = object : LnsNameResolver.AccountStateFetcher {
            override fun fetchAccountState(accountId: String, programId: String): ByteArray? =
                if (accountId == recordAddr && programId == registry) recordBytes else null
        }
        val resolver = LnsNameResolver(
            registry = registry,
            rpcHost = "fixture.local",
            fetcher = fetcher,
            deriveFn = { LnsCrypto.DerivedName(fakeId, fakeKey) },
        )
        return SiteFixture(resolver, storage)
    }

    private fun encodeFixtureNameRecord(name: String, key: ByteArray, texts: Map<String, String>): ByteArray {
        val profile = java.io.ByteArrayOutputStream()
        fun writeU32(out: java.io.ByteArrayOutputStream, v: Int) {
            out.write(v and 0xFF)
            out.write((v ushr 8) and 0xFF)
            out.write((v ushr 16) and 0xFF)
            out.write((v ushr 24) and 0xFF)
        }
        fun writeBytes(out: java.io.ByteArrayOutputStream, b: ByteArray) {
            writeU32(out, b.size)
            out.write(b)
        }
        writeBytes(profile, name.toByteArray(StandardCharsets.UTF_8))
        profile.write(0) // account: None
        profile.write(0) // npk: None
        writeBytes(profile, ByteArray(0)) // vpk: empty
        writeU32(profile, texts.size)
        for ((k, v) in texts) {
            writeBytes(profile, k.toByteArray(StandardCharsets.UTF_8))
            writeBytes(profile, v.toByteArray(StandardCharsets.UTF_8))
        }
        val nonce = fixedNonce
        val cipher = Cipher.getInstance("AES/GCM/NoPadding")
        cipher.init(Cipher.ENCRYPT_MODE, SecretKeySpec(key, "AES"), GCMParameterSpec(128, nonce))
        cipher.updateAAD("logos-names/v5/record".toByteArray(StandardCharsets.US_ASCII))
        val sealed = nonce + cipher.doFinal(profile.toByteArray())

        val rec = java.io.ByteArrayOutputStream()
        rec.write(6) // version 6
        rec.write(ByteArray(32)) // ownerTag
        repeat(8) { rec.write(0xFF) } // expires = u64::MAX
        writeBytes(rec, sealed)
        rec.write(0) // claimed = false
        return rec.toByteArray()
    }
}
