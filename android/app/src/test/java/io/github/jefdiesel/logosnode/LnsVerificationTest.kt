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

class LnsVerificationTest {

    // a registry id for the fake chain below (the app's own comes from the network profile, app/lez04.json)
    private val registry = "6Yxj5k8AiuBSuMAYVQFGrYKjJGUSSaWWgoB9D9XXN3gA"
    private val nowMs = 1_800_000_000_000L

    private fun fastDerive(name: String): LnsCrypto.DerivedName = LnsCrypto.DerivedName(
        id = LnsCrypto.sha256("test-id:$name".toByteArray(StandardCharsets.UTF_8)),
        key = LnsCrypto.sha256("test-key:$name".toByteArray(StandardCharsets.UTF_8)),
    )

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

    /** A Storage node (by CID) or the gateway's raw route (by name and CID, `byName`). */
    private class FakeByteSource(
        override val label: String,
        val byCid: MutableMap<String, ByteArray> = HashMap(),
        val byName: MutableMap<Pair<String, String>, ByteArray> = HashMap(),
    ) : LnsVerifier.ByteSource {
        var fetchCalls = 0
        val asked = ArrayList<Pair<String, String>>()

        override fun fetch(name: String, cid: String, maxBytes: Int): ByteArray? {
            fetchCalls++
            asked.add(name to cid)
            return byName[name to cid] ?: byCid[cid]
        }
    }

    // ---- Real LNS v5 Argon2id test vectors from tests/nft04_test.py (`names address`) ----

    @Test fun lnsV5Argon2idMatchesNamesCliVectors() {
        assertEquals(
            "a90744c8d529e90e4d78b378ad79025e0a607a156148e880b4d93c258074c145",
            LnsCrypto.deriveName("lns-deed-check").idHex,
        )
        assertEquals(
            "a4fd9fc6123be9baa68f75647f940a17aa99f2d68770c0b20350e6fa836a0a5f",
            LnsCrypto.deriveName("lns-smoke-ourzerofour").idHex,
        )
    }

    // ---- Good lns-links/1 multi-folder site & subresource verification ----

    @Test fun verifiesGoodLinksSiteAndSubresources() {
        val chain = FakeChain()
        val storage = FakeByteSource("Logos Storage")
        val indexHtml = "<!doctype html><html><head><title>Alice</title></head><body><h1>Hello</h1></body></html>"
            .toByteArray(StandardCharsets.UTF_8)
        val cssBytes = "body { color: #1B1A17; }".toByteArray(StandardCharsets.UTF_8)
        val guideHtml = "<h1>Guide</h1>".toByteArray(StandardCharsets.UTF_8)

        val cidIndex = "zDvZRwzmIndexHtml00001"
        val cidCss = "zDvZRwzmStyleCss00002"
        val cidGuide = "zDvZRwzmGuideHtml0003"
        val cidDocs = "zDvZRwzmDocsDir000004"
        val cidRoot = "zDvZRwzmRootList00005"

        val docsList = (
            "# lns-links/1\n" +
                "# title Docs\n" +
                "guide.html $cidGuide ${LnsCrypto.sha256Hex(guideHtml)}\n"
            ).toByteArray(StandardCharsets.UTF_8)
        val rootList = (
            "# lns-links/1\n" +
                "# title Alice Site\n" +
                "index.html $cidIndex ${LnsCrypto.sha256Hex(indexHtml)}\n" +
                "style.css $cidCss ${LnsCrypto.sha256Hex(cssBytes)}\n" +
                "docs/ $cidDocs ${LnsCrypto.sha256Hex(docsList)}\n"
            ).toByteArray(StandardCharsets.UTF_8)

        storage.byCid[cidRoot] = rootList
        storage.byCid[cidIndex] = indexHtml
        storage.byCid[cidCss] = cssBytes
        storage.byCid[cidDocs] = docsList
        storage.byCid[cidGuide] = guideHtml

        putRecord(
            chain,
            name = "alice",
            texts = mapOf(
                "cid" to "cid://$cidRoot",
                "cid.sha256" to LnsCrypto.sha256Hex(rootList),
                "cid.type" to "links",
            ),
        )

        val loader = makeLoader(chain, storage = storage)
        val loaded = loader.open("lns://alice") as LnsVerifier.SiteLoadOutcome.Loaded
        assertEquals(LnsVerifier.VerificationStatus.VERIFIED, loaded.file.status)
        assertEquals("/index.html", loaded.file.canonicalPath)
        assertEquals("text/html", loaded.file.mime)
        assertArrayEquals(indexHtml, loaded.file.bytes)

        // Same-site subresource CSS is verified
        val cssRes = loaded.session.loadSubresource("/style.css") as LnsVerifier.FileOutcome.Ready
        assertEquals("text/css", cssRes.file.mime)
        assertArrayEquals(cssBytes, cssRes.file.bytes)

        // Nested folder walk
        val guideLoaded = loader.open("lns://alice/docs/guide.html") as LnsVerifier.SiteLoadOutcome.Loaded
        assertEquals("/docs/guide.html", guideLoaded.file.canonicalPath)
        assertArrayEquals(guideHtml, guideLoaded.file.bytes)

        // Missing file -> NotFound
        val missing = loader.open("lns://alice/nope.html")
        assertTrue(missing is LnsVerifier.SiteLoadOutcome.NotFound)
    }

    // ---- Tampered file / root / gateway rewrite MUST be refused ----

    @Test fun refusesTamperedLeafFile() {
        val chain = FakeChain()
        val storage = FakeByteSource("Logos Storage")
        val realHtml = "<h1>Original</h1>".toByteArray(StandardCharsets.UTF_8)
        val tamperedHtml = "<h1>Tampered!</h1>".toByteArray(StandardCharsets.UTF_8)
        val cidIndex = "zDvZRwzmIndexTamper01"
        val cidRoot = "zDvZRwzmRootTamper002"

        val rootList = (
            "# lns-links/1\n" +
                "index.html $cidIndex ${LnsCrypto.sha256Hex(realHtml)}\n"
            ).toByteArray(StandardCharsets.UTF_8)

        storage.byCid[cidRoot] = rootList
        storage.byCid[cidIndex] = tamperedHtml // tampered!

        putRecord(
            chain,
            name = "alice",
            texts = mapOf("cid" to cidRoot, "cid.sha256" to LnsCrypto.sha256Hex(rootList)),
        )

        val outcome = makeLoader(chain, storage = storage).open("alice")
        assertTrue(outcome is LnsVerifier.SiteLoadOutcome.Unverified)
        assertTrue((outcome as LnsVerifier.SiteLoadOutcome.Unverified).message.contains("SHA-256"))
    }

    @Test fun refusesTamperedRootFromGatewayByteSource() {
        val chain = FakeChain()
        val originalHtml = "<h1>Clean page</h1>".toByteArray(StandardCharsets.UTF_8)
        val gatewayModifiedHtml = "<div>Banner</div><h1>Clean page</h1>".toByteArray(StandardCharsets.UTF_8)
        val gateway = FakeByteSource("Public gateway (byte source)")
        gateway.byName["alice" to "zDvZRwzmSinglePage001"] = gatewayModifiedHtml

        putRecord(
            chain,
            name = "alice",
            texts = mapOf(
                "cid" to "zDvZRwzmSinglePage001",
                "cid.sha256" to LnsCrypto.sha256Hex(originalHtml),
                "cid.type" to "single",
            ),
        )

        val outcome = makeLoader(chain, storage = null, gateway = gateway).open("lns://alice")
        assertTrue(outcome is LnsVerifier.SiteLoadOutcome.Unverified)
    }

    @Test fun acceptsUnmodifiedSingleFileFromGatewayByteSource() {
        val chain = FakeChain()
        val originalHtml = "<!doctype html><h1>Verified via gateway</h1>".toByteArray(StandardCharsets.UTF_8)
        val gateway = FakeByteSource("Public gateway (byte source)")
        gateway.byName["alice" to "zDvZRwzmSinglePage002"] = originalHtml

        putRecord(
            chain,
            name = "alice",
            texts = mapOf(
                "cid" to "zDvZRwzmSinglePage002",
                "cid.sha256" to LnsCrypto.sha256Hex(originalHtml),
                "cid.type" to "single",
            ),
        )

        val outcome = makeLoader(chain, storage = null, gateway = gateway).open("alice")
        assertTrue(outcome is LnsVerifier.SiteLoadOutcome.Loaded)
        assertArrayEquals(originalHtml, (outcome as LnsVerifier.SiteLoadOutcome.Loaded).file.bytes)
    }

    // ---- The gateway's raw route (`https://<name>.lnsweb.online/.lns/raw/<cid>`) as the byte source ----

    @Test fun gatewayRawRouteUrlAndTemplateRules() {
        val gw = LnsVerifier.GatewayByteSource()
        assertEquals(
            "https://web.lnsweb.online/.lns/raw/zDvZRwzkxAgm61SbYoYUPYc2MdbqKWMQVjiyftVC8aCeTVGrN4mr",
            gw.rawUrl("web", "zDvZRwzkxAgm61SbYoYUPYc2MdbqKWMQVjiyftVC8aCeTVGrN4mr"),
        )
        val local = LnsVerifier.GatewayByteSource("http://127.0.0.1:18603/{name}/.lns/raw/{cid}")
        assertEquals("http://127.0.0.1:18603/fixraw/.lns/raw/zDvZFixture0001", local.rawUrl("fixraw", "zDvZFixture0001"))
        for (bad in listOf(
            "http://example.org/{name}/{cid}",          // plain http off the device
            "https://{name}.lnsweb.online/",             // no {cid}
            "https://lnsweb.online/.lns/raw/{cid}",      // no {name}
            "https://{name}.lnsweb.online/.lns/raw/{cid} x",
            "file:///{name}/{cid}",
        )) {
            assertFalse(bad, LnsVerifier.GatewayByteSource.isAllowedRawUrlTemplate(bad))
        }
        // a name or CID that could change the URL is refused before anything is fetched
        for ((n, c) in listOf("we/b" to "zDvZFixture0001", "web" to "zDvZ/../x0001", "web" to "zDvZ?x=1abcd")) {
            try {
                gw.rawUrl(n, c)
                throw AssertionError("accepted $n $c")
            } catch (_: java.io.IOException) {
            }
        }
    }

    /** A links site (root list, folder list, page, CSS, nested page) held only by the gateway's raw route. */
    private fun putRawOnlyLinksSite(chain: FakeChain, gateway: FakeByteSource, name: String): Map<String, ByteArray> {
        val page = "<!doctype html><title>Raw</title><h1>RAW-ONLY</h1>".toByteArray(StandardCharsets.UTF_8)
        val css = "h1 { color: #1B1A17; }".toByteArray(StandardCharsets.UTF_8)
        val guide = "<h1>Guide</h1>".toByteArray(StandardCharsets.UTF_8)
        val docs = "# lns-links/1\nguide.html zDvZRawGuide000003 ${LnsCrypto.sha256Hex(guide)}\n".toByteArray(StandardCharsets.UTF_8)
        val root = (
            "# lns-links/1\n" +
                "index.html zDvZRawIndex000001 ${LnsCrypto.sha256Hex(page)}\n" +
                "site.css zDvZRawStyle000002 ${LnsCrypto.sha256Hex(css)}\n" +
                "docs/ zDvZRawDocs0000004 ${LnsCrypto.sha256Hex(docs)}\n"
            ).toByteArray(StandardCharsets.UTF_8)
        val blobs = mapOf(
            "zDvZRawRoot0000005" to root,
            "zDvZRawIndex000001" to page,
            "zDvZRawStyle000002" to css,
            "zDvZRawGuide000003" to guide,
            "zDvZRawDocs0000004" to docs,
        )
        for ((cid, b) in blobs) gateway.byName[name to cid] = b
        putRecord(
            chain,
            name = name,
            texts = mapOf("cid" to "zDvZRawRoot0000005", "cid.sha256" to LnsCrypto.sha256Hex(root), "cid.type" to "links"),
        )
        return blobs
    }

    @Test fun storageSiteOpensVerifiedFromGatewayRawRouteWithNoStorageNode() {
        val chain = FakeChain()
        val gateway = FakeByteSource("Public gateway (byte source)")
        val blobs = putRawOnlyLinksSite(chain, gateway, "web")
        val loader = makeLoader(chain, storage = null, gateway = gateway)
        val loaded = loader.open("lns://web") as LnsVerifier.SiteLoadOutcome.Loaded
        assertEquals(LnsVerifier.VerificationStatus.VERIFIED, loaded.file.status)
        assertArrayEquals(blobs["zDvZRawIndex000001"], loaded.file.bytes)
        val css = loaded.session.loadSubresource("/site.css") as LnsVerifier.FileOutcome.Ready
        assertArrayEquals(blobs["zDvZRawStyle000002"], css.file.bytes)
        val guide = loader.open("lns://web/docs/guide.html") as LnsVerifier.SiteLoadOutcome.Loaded
        assertArrayEquals(blobs["zDvZRawGuide000003"], guide.file.bytes)
        // every blob was asked for by the site's name and its CID (the raw route), never by a page path
        assertTrue(gateway.asked.all { it.first == "web" && LnsUrl.isValidCid(it.second) })
    }

    @Test fun tamperedRawResponseIsRefused() {
        for (tamperCid in listOf("zDvZRawRoot0000005", "zDvZRawDocs0000004", "zDvZRawIndex000001")) {
            val chain = FakeChain()
            val gateway = FakeByteSource("Public gateway (byte source)")
            val blobs = putRawOnlyLinksSite(chain, gateway, "web")
            val good = blobs.getValue(tamperCid)
            gateway.byName["web" to tamperCid] = good.copyOf().also { it[it.size - 2] = (it[it.size - 2] + 1).toByte() }
            val target = if (tamperCid == "zDvZRawDocs0000004") "lns://web/docs/guide.html" else "lns://web"
            val outcome = makeLoader(chain, storage = null, gateway = gateway).open(target)
            assertTrue("$tamperCid: $outcome", outcome is LnsVerifier.SiteLoadOutcome.Unverified)
            assertTrue((outcome as LnsVerifier.SiteLoadOutcome.Unverified).message.contains("SHA-256"))
        }
    }

    @Test fun storageNodeFirstThenGatewayRawRouteThenRefuse() {
        val chain = FakeChain()
        val gateway = FakeByteSource("Public gateway (byte source)")
        val blobs = putRawOnlyLinksSite(chain, gateway, "web")
        // a Storage node that has only the root: the rest comes from the gateway's raw route
        val storage = FakeByteSource("Logos Storage")
        storage.byCid["zDvZRawRoot0000005"] = blobs.getValue("zDvZRawRoot0000005")
        val loaded = makeLoader(chain, storage = storage, gateway = gateway).open("lns://web") as LnsVerifier.SiteLoadOutcome.Loaded
        assertArrayEquals(blobs["zDvZRawIndex000001"], loaded.file.bytes)
        assertEquals(listOf("web" to "zDvZRawRoot0000005", "web" to "zDvZRawIndex000001"), storage.asked)
        assertEquals(listOf("web" to "zDvZRawIndex000001"), gateway.asked)

        // neither source has it: refused, nothing shown
        val chain2 = FakeChain()
        val empty = FakeByteSource("Public gateway (byte source)")
        putRawOnlyLinksSite(chain2, FakeByteSource("unused"), "web")
        val none = makeLoader(chain2, storage = FakeByteSource("Logos Storage"), gateway = empty).open("lns://web")
        assertFalse(none is LnsVerifier.SiteLoadOutcome.Loaded)
    }

    // ---- Missing cid.sha256, bare cid://, and missing entry SHA-256 MUST refuse without fetching ----

    @Test fun refusesMissingCidSha256WithoutFetching() {
        val chain = FakeChain()
        val storage = FakeByteSource("Logos Storage")
        val gateway = FakeByteSource("Public gateway (byte source)")

        putRecord(chain, name = "alice", texts = mapOf("cid" to "zDvZRwzmNoHashSite001"))

        val outcome = makeLoader(chain, storage = storage, gateway = gateway).open("lns://alice")
        assertTrue(outcome is LnsVerifier.SiteLoadOutcome.Unverified)
        assertEquals(0, storage.fetchCalls)
        assertEquals(0, gateway.fetchCalls)
    }

    @Test fun refusesBareCidWithoutFetching() {
        val chain = FakeChain()
        val storage = FakeByteSource("Logos Storage")
        val gateway = FakeByteSource("Public gateway (byte source)")

        val outcome = makeLoader(chain, storage = storage, gateway = gateway)
            .open("cid://zDvZRwzmBareCid000001")
        assertTrue(outcome is LnsVerifier.SiteLoadOutcome.Unverified)
        assertEquals(0, chain.calls)
        assertEquals(0, storage.fetchCalls)
        assertEquals(0, gateway.fetchCalls)
    }

    @Test fun refusesLinksEntryMissingSha256WithoutFetchingTarget() {
        val chain = FakeChain()
        val storage = FakeByteSource("Logos Storage")
        val cidIndex = "zDvZRwzmUnpinnedIdx01"
        val cidRoot = "zDvZRwzmRootNoEntrySha"
        val rootList = "# lns-links/1\nindex.html $cidIndex\n".toByteArray(StandardCharsets.UTF_8)
        storage.byCid[cidRoot] = rootList
        storage.byCid[cidIndex] = "<h1>Should never be fetched</h1>".toByteArray(StandardCharsets.UTF_8)

        putRecord(
            chain,
            name = "alice",
            texts = mapOf("cid" to cidRoot, "cid.sha256" to LnsCrypto.sha256Hex(rootList)),
        )

        val outcome = makeLoader(chain, storage = storage).open("lns://alice")
        assertTrue(outcome is LnsVerifier.SiteLoadOutcome.Unverified)
        assertEquals(1, storage.fetchCalls) // root only; leaf was NEVER fetched
    }

    // ---- Legacy v1 JSON manifest verification & size enforcement ----

    @Test fun verifiesGoodManifestAndRejectsSizeMismatch() {
        val chain = FakeChain()
        val storage = FakeByteSource("Logos Storage")
        val html = "<h1>Manifest site</h1>".toByteArray(StandardCharsets.UTF_8)
        val cidHtml = "zDvZRwzmManifestFile1"
        val cidRoot = "zDvZRwzmManifestRoot1"

        val goodManifest = """
            {
              "kind": "lns-site-manifest",
              "version": 1,
              "index": "/index.html",
              "files": {
                "/index.html": {
                  "cid": "$cidHtml",
                  "sha256": "${LnsCrypto.sha256Hex(html)}",
                  "mime": "text/html",
                  "size": ${html.size}
                }
              }
            }
        """.trimIndent().toByteArray(StandardCharsets.UTF_8)

        storage.byCid[cidRoot] = goodManifest
        storage.byCid[cidHtml] = html
        putRecord(
            chain,
            name = "bob",
            texts = mapOf(
                "cid" to cidRoot,
                "cid.sha256" to LnsCrypto.sha256Hex(goodManifest),
                "cid.type" to "manifest",
            ),
        )

        val ok = makeLoader(chain, storage = storage).open("bob") as LnsVerifier.SiteLoadOutcome.Loaded
        assertArrayEquals(html, ok.file.bytes)

        // Wrong declared size must be refused
        val badSizeManifest = """
            {
              "kind": "lns-site-manifest",
              "version": 1,
              "files": {
                "/index.html": {
                  "cid": "$cidHtml",
                  "sha256": "${LnsCrypto.sha256Hex(html)}",
                  "size": ${html.size + 1}
                }
              }
            }
        """.trimIndent().toByteArray(StandardCharsets.UTF_8)
        val cidBadRoot = "zDvZRwzmManifestRoot2"
        storage.byCid[cidBadRoot] = badSizeManifest
        putRecord(
            chain,
            name = "carol",
            texts = mapOf("cid" to cidBadRoot, "cid.sha256" to LnsCrypto.sha256Hex(badSizeManifest)),
        )
        assertTrue(makeLoader(chain, storage = storage).open("carol") is LnsVerifier.SiteLoadOutcome.Unverified)
    }

    // ---- Malformed lns-links/1 folder lists ----

    @Test fun rejectsMalformedLinksLists() {
        fun bad(text: String) {
            var threw = false
            try {
                LnsLinks.parseLinksList(text.toByteArray(StandardCharsets.UTF_8))
            } catch (_: IllegalArgumentException) {
                threw = true
            }
            assertTrue("Expected parseLinksList to reject: $text", threw)
        }

        val sha = "a".repeat(64)
        bad("index.html zDvZRwzm12345678 $sha\n") // missing header
        bad("# lns-links/1\nindex.html zDvZRwzm12345678 $sha\nindex.html/ zDvZRwzm87654321 $sha\n") // duplicate file/dir
        bad("# lns-links/1\n../evil.html zDvZRwzm12345678 $sha\n") // traversal
        bad("# lns-links/1\n# index a.html\n# index b.html\n") // two # index directives
        bad("# lns-links/1\nindex.html short $sha\n") // CID too short
        bad("# lns-links/1\nindex.html zDvZRwzm12345678 nothex\n") // bad sha256
        bad("# lns-links/1\nfoo\u202ebar.html zDvZRwzm12345678 $sha\n") // BiDi override
    }

    // ---- On-chain page and on-chain lns-links/1 ----

    @Test fun loadsOnChainHtmlPageWithOnChainStatus() {
        val chain = FakeChain()
        val pageHtml = "<h1>Stored on LEZ</h1>".toByteArray(StandardCharsets.UTF_8)
        putRecord(chain, name = "onchain", texts = emptyMap())
        putPage(chain, name = "onchain", contentType = "text/html; charset=utf-8", body = pageHtml)

        val loaded = makeLoader(chain).open("lns://onchain") as LnsVerifier.SiteLoadOutcome.Loaded
        assertEquals(LnsVerifier.VerificationStatus.ON_CHAIN, loaded.file.status)
        assertArrayEquals(pageHtml, loaded.file.bytes)
        assertTrue(makeLoader(chain).open("lns://onchain/other") is LnsVerifier.SiteLoadOutcome.NotFound)
    }

    // ---- Identical no-site reply for unregistered, no-site, expired, and gateway=off ----

    @Test fun identicalNoSiteMessageForUnregisteredNoSiteExpiredAndGatewayOff() {
        val chain = FakeChain()
        val expected = "There's no site at lns://nobody"

        // 1. Unregistered name
        val rUnreg = makeLoader(chain).open("nobody") as LnsVerifier.SiteLoadOutcome.NoSite
        assertEquals(expected, rUnreg.message)

        // 2. Registered name with no site and no on-chain page
        putRecord(chain, name = "nobody", texts = mapOf("display" to "Nobody"))
        val rNoSite = makeLoader(chain).open("nobody") as LnsVerifier.SiteLoadOutcome.NoSite
        assertEquals(expected, rNoSite.message)

        // 3. Expired past 30-day grace
        putRecord(
            chain,
            name = "nobody",
            texts = mapOf("cid" to "zDvZRwzmExpired00001", "cid.sha256" to "a".repeat(64)),
            expiresMs = nowMs - LnsNameResolver.GRACE_MS - 1_000L,
        )
        val rExpired = makeLoader(chain).open("nobody") as LnsVerifier.SiteLoadOutcome.NoSite
        assertEquals(expected, rExpired.message)

        // 4. gateway=off with no Storage node
        val html = "<h1>Private</h1>".toByteArray(StandardCharsets.UTF_8)
        putRecord(
            chain,
            name = "nobody",
            texts = mapOf(
                "cid" to "zDvZRwzmGwOff0000001",
                "cid.sha256" to LnsCrypto.sha256Hex(html),
                "gateway" to "off",
            ),
            expiresMs = -1L, // u64::MAX deposit mode
        )
        val gateway = FakeByteSource("Public gateway (byte source)")
        gateway.byName["nobody" to "zDvZRwzmGwOff0000001"] = html
        val rGwOff = makeLoader(chain, storage = null, gateway = gateway).open("nobody") as LnsVerifier.SiteLoadOutcome.NoSite
        assertEquals(expected, rGwOff.message)
        assertEquals(0, gateway.fetchCalls)
    }

    // ---- Verified cache detects and deletes disk corruption ----

    @Test fun verifiedCacheDetectsAndDeletesCorruptedDiskEntry() {
        val dir = Files.createTempDirectory("lns-cache-test").toFile()
        try {
            val cache = LnsVerifier.VerifiedCache(dir)
            val data = "verified content".toByteArray(StandardCharsets.UTF_8)
            val sha = LnsCrypto.sha256Hex(data)
            cache.putVerified(sha, data)

            // Fresh cache instance reading from disk succeeds
            val reader1 = LnsVerifier.VerifiedCache(dir)
            assertArrayEquals(data, reader1.getVerified(sha))

            // Corrupt the file on disk
            val diskFile = java.io.File(dir, "$sha.bin")
            assertTrue(diskFile.isFile)
            diskFile.writeBytes("corrupted bytes".toByteArray(StandardCharsets.UTF_8))

            val reader2 = LnsVerifier.VerifiedCache(dir)
            assertNull(reader2.getVerified(sha))
            assertFalse(diskFile.exists())
        } finally {
            dir.deleteRecursively()
        }
    }

    // ---- Where a load's bytes came from (LnsFetchPath): the plain lines in Verification details ----

    private val gatewayLine = "Fetched through the LNS gateway: it can see which site you opened"
    private val ownNodeLine = "Fetched directly: connected peers can see which site you opened"

    /** A loader for one navigation, as BrowserActivity builds it: both sources wrapped to mark [load]. */
    private fun recordingLoader(
        chain: FakeChain,
        load: LnsFetchPath.Load,
        storage: LnsVerifier.ByteSource? = null,
        gateway: LnsVerifier.ByteSource? = null,
        cache: LnsVerifier.VerifiedCache = LnsVerifier.VerifiedCache(),
    ) = makeLoader(
        chain,
        storage = LnsFetchPath.wrap(storage, LnsFetchPath.Path.OWN_NODE, load),
        gateway = LnsFetchPath.wrap(gateway, LnsFetchPath.Path.GATEWAY, load),
        cache = cache,
    )

    @Test fun fetchPathLinesAreTheExactPlainText() {
        assertEquals(gatewayLine, LnsFetchPath.Path.GATEWAY.line)
        assertEquals(ownNodeLine, LnsFetchPath.Path.OWN_NODE.line)
        assertEquals(emptyList<String>(), LnsFetchPath.Load().lines())
        val both = LnsFetchPath.Load().apply { mark(LnsFetchPath.Path.GATEWAY); mark(LnsFetchPath.Path.OWN_NODE) }
        assertEquals(listOf(ownNodeLine, gatewayLine), both.lines())
    }

    @Test fun fetchPathGatewayOnly() {
        val chain = FakeChain()
        val gateway = FakeByteSource("Public gateway (byte source)")
        putRawOnlyLinksSite(chain, gateway, "web")
        val load = LnsFetchPath.Load()
        val loaded = recordingLoader(chain, load, storage = null, gateway = gateway).open("lns://web") as LnsVerifier.SiteLoadOutcome.Loaded
        assertEquals(listOf(gatewayLine), load.lines())
        // the wrapper changes nothing the details already show
        assertEquals("Public gateway (byte source)", loaded.file.sourceLabel)
        assertTrue(loaded.session.loadSubresource("/site.css") is LnsVerifier.FileOutcome.Ready)
        assertEquals(listOf(gatewayLine), load.lines())
    }

    @Test fun fetchPathOwnNodeOnly() {
        val chain = FakeChain()
        val holder = FakeByteSource("unused")
        val blobs = putRawOnlyLinksSite(chain, holder, "web")
        val storage = FakeByteSource("Logos Storage")
        for ((cid, b) in blobs) storage.byCid[cid] = b
        val gateway = FakeByteSource("Public gateway (byte source)")
        val load = LnsFetchPath.Load()
        val loader = recordingLoader(chain, load, storage = storage, gateway = gateway)
        val loaded = loader.open("lns://web") as LnsVerifier.SiteLoadOutcome.Loaded
        assertTrue(loaded.session.loadSubresource("/site.css") is LnsVerifier.FileOutcome.Ready)
        assertEquals(listOf(ownNodeLine), load.lines())
        assertEquals(0, gateway.fetchCalls)
    }

    @Test fun fetchPathBothWhenTheNodeHasOnlyPartOfTheSite() {
        val chain = FakeChain()
        val gateway = FakeByteSource("Public gateway (byte source)")
        val blobs = putRawOnlyLinksSite(chain, gateway, "web")
        val storage = FakeByteSource("Logos Storage")
        storage.byCid["zDvZRawRoot0000005"] = blobs.getValue("zDvZRawRoot0000005")
        val load = LnsFetchPath.Load()
        recordingLoader(chain, load, storage = storage, gateway = gateway).open("lns://web") as LnsVerifier.SiteLoadOutcome.Loaded
        assertEquals(listOf(ownNodeLine, gatewayLine), load.lines())
    }

    @Test fun fetchPathIsStickyWhenOnlyASubresourceCameFromTheGateway() {
        val chain = FakeChain()
        val gateway = FakeByteSource("Public gateway (byte source)")
        val blobs = putRawOnlyLinksSite(chain, gateway, "web")
        val storage = FakeByteSource("Logos Storage")
        for ((cid, b) in blobs) if (cid != "zDvZRawStyle000002") storage.byCid[cid] = b
        val load = LnsFetchPath.Load()
        val loaded = recordingLoader(chain, load, storage = storage, gateway = gateway).open("lns://web") as LnsVerifier.SiteLoadOutcome.Loaded
        assertEquals(listOf(ownNodeLine), load.lines())
        assertTrue(loaded.session.loadSubresource("/site.css") is LnsVerifier.FileOutcome.Ready)
        assertEquals(listOf(ownNodeLine, gatewayLine), load.lines())
        // later files over the node alone take nothing away
        assertTrue(loaded.session.loadSubresource("/docs/guide.html") is LnsVerifier.FileOutcome.Ready)
        assertEquals(listOf(ownNodeLine, gatewayLine), load.lines())
    }

    @Test fun fetchPathResetsOnANewNavigation() {
        val chain = FakeChain()
        val gateway = FakeByteSource("Public gateway (byte source)")
        val blobs = putRawOnlyLinksSite(chain, gateway, "web")
        val first = LnsFetchPath.Load()
        val firstLoaded = recordingLoader(chain, first, storage = null, gateway = gateway).open("lns://web") as LnsVerifier.SiteLoadOutcome.Loaded
        assertEquals(listOf(gatewayLine), first.lines())

        // the next navigation has a node holding the whole site: only its own line
        val storage = FakeByteSource("Logos Storage")
        for ((cid, b) in blobs) storage.byCid[cid] = b
        val second = LnsFetchPath.Load()
        recordingLoader(chain, second, storage = storage, gateway = gateway).open("lns://web/docs/guide.html") as LnsVerifier.SiteLoadOutcome.Loaded
        assertEquals(listOf(ownNodeLine), second.lines())

        // a late request of the last page marks the last page's record, never the new one
        firstLoaded.session.loadSubresource("/site.css")
        assertEquals(listOf(ownNodeLine), second.lines())
    }

    @Test fun fetchPathCacheOnlyLoadFetchedNothingAndHasNoLine() {
        val chain = FakeChain()
        val gateway = FakeByteSource("Public gateway (byte source)")
        putRawOnlyLinksSite(chain, gateway, "web")
        val cache = LnsVerifier.VerifiedCache()
        val first = LnsFetchPath.Load()
        val loaded = recordingLoader(chain, first, gateway = gateway, cache = cache).open("lns://web") as LnsVerifier.SiteLoadOutcome.Loaded
        assertTrue(loaded.session.loadSubresource("/site.css") is LnsVerifier.FileOutcome.Ready)
        assertEquals(listOf(gatewayLine), first.lines())
        val calls = gateway.fetchCalls

        // reload: root, page and CSS all from the verified cache
        val reload = LnsFetchPath.Load()
        val again = recordingLoader(chain, reload, gateway = gateway, cache = cache).open("lns://web") as LnsVerifier.SiteLoadOutcome.Loaded
        assertTrue(again.session.loadSubresource("/site.css") is LnsVerifier.FileOutcome.Ready)
        assertEquals(calls, gateway.fetchCalls)
        assertEquals(emptyList<String>(), reload.lines())
    }

    @Test fun fetchPathOnChainPageFetchedNoBytes() {
        val chain = FakeChain()
        putRecord(chain, name = "hello", texts = mapOf("display" to "Hello"))
        putPage(chain, "hello", "text/html", "<h1>On chain</h1>".toByteArray(StandardCharsets.UTF_8))
        val load = LnsFetchPath.Load()
        val gateway = FakeByteSource("Public gateway (byte source)")
        val loaded = recordingLoader(chain, load, gateway = gateway).open("lns://hello") as LnsVerifier.SiteLoadOutcome.Loaded
        assertEquals(LnsVerifier.VerificationStatus.ON_CHAIN, loaded.file.status)
        assertEquals(emptyList<String>(), load.lines())
    }

    @Test fun fetchPathMediaDownloadMarksTheSourceThatDelivered() {
        val dir = Files.createTempDirectory("lns-fetch-path").toFile()
        try {
            val clip = ByteArray(4096) { (it * 7).toByte() }
            val sha = LnsCrypto.sha256Hex(clip)
            val storage = FakeByteSource("Logos Storage")              // the node doesn't have it
            val gateway = FakeByteSource("Public gateway (byte source)")
            gateway.byName["web" to "zDvZClip0000001"] = clip
            val load = LnsFetchPath.Load()
            val sources = listOfNotNull(
                LnsFetchPath.wrap(storage, LnsFetchPath.Path.OWN_NODE, load),
                LnsFetchPath.wrap(gateway, LnsFetchPath.Path.GATEWAY, load),
            )
            val res = LnsMedia.downloadVerified("web", "zDvZClip0000001", sha, null, 10_000_000L, sources, dir, "tok")
            assertTrue(res.toString(), res is LnsMedia.Download.Ok)
            assertEquals("Public gateway (byte source)", (res as LnsMedia.Download.Ok).sourceLabel)
            assertEquals(listOf(gatewayLine), load.lines())
        } finally {
            dir.deleteRecursively()
        }
    }

    // ---- Test fixture builders (exact LEZ 0.4 Borsh + AES-GCM wire format) ----

    private fun makeLoader(
        chain: FakeChain,
        storage: LnsVerifier.ByteSource? = null,
        gateway: LnsVerifier.ByteSource? = null,
        cache: LnsVerifier.VerifiedCache = LnsVerifier.VerifiedCache(),
    ): LnsVerifier.SiteLoader {
        val resolver = LnsNameResolver(
            registry = registry,
            rpcHost = "lez.example",
            fetcher = chain,
            deriveFn = ::fastDerive,
            clockMs = { nowMs },
        )
        return LnsVerifier.SiteLoader(
            resolver = resolver,
            storageSourceProvider = { storage },
            gatewaySourceProvider = { gateway },
            cache = cache,
        )
    }

    private fun putRecord(
        chain: FakeChain,
        name: String,
        texts: Map<String, String>,
        expiresMs: Long = -1L,
    ) {
        val d = fastDerive(name)
        val profile = encodeProfile(name, texts)
        val nonce = ByteArray(12) { (it + 1).toByte() }
        val sealed = LnsCrypto.seal(d.key, profile, "record", nonce)
        val rec = encodeRecordV7(ByteArray(32) { 7 }, expiresMs, sealed)
        chain.put(LnsCrypto.recordAddress(registry, d.id), registry, rec)
    }

    private fun putPage(chain: FakeChain, name: String, contentType: String, body: ByteArray) {
        val d = fastDerive(name)
        val out = ByteArrayOutputStream()
        writeStr(out, contentType)
        writeVec(out, body)
        val nonce = ByteArray(12) { (it + 9).toByte() }
        val sealed = LnsCrypto.seal(d.key, out.toByteArray(), "page", nonce)
        val outer = ByteArrayOutputStream()
        outer.write(1)
        writeVec(outer, sealed)
        chain.put(LnsCrypto.pageAddress(registry, d.id), registry, outer.toByteArray())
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
        out.write(7) // version 7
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
}
