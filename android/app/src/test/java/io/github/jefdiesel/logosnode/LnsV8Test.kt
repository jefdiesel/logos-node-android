package io.github.jefdiesel.logosnode

import org.junit.Assert.assertEquals
import org.junit.Assert.assertThrows
import org.junit.Test

/** LNS v8 (the official LEZ v0.4.1 testnet's registry), against names.js (logos-names c16c1ef) and the live chain. */
class LnsV8Test {
    private fun hex(s: String) = ByteArray(s.length / 2) { s.substring(it * 2, it * 2 + 2).toInt(16).toByte() }
    private val registry = "7UDc3BkLYFtZnzrztiui4zZidXAcGYg1LVGbk3xqTB3U"
    // `helloworld`'s id (deriveName), and its record as read from https://testnet.lez.logos.co/ on 2026-12-02
    private val helloworldId = hex("12b8289480a970faa2bca369f7b49de1d264efa06b50d87f857d9aee0d95c872")
    private val helloworldRecord = hex("080e22de17168689cd3cbe14db931b2df5ded9a9e1dacc1acf78f7ebdbfdb64ac7ffffffffffffffff1c01000066d76e35ced00c2a287ff758973e2e2ccba413d37bcbefbfb695119476e833af4d6f97a7c4e9ea654b570874abc342f2bd3d93795c31c47399ce963cc15421a34c41ede636b4b7a59f86fbcaa1faea7d8644e330f9b7e1549c248f0344fddcf7fd0c7a76c991e4feec10a03cf7d103ad2d599109e7d1dc7a9fc7277855178e6e48a1f15651d7b1c19a177daa201736730827aadc96da709bb3b86a411c900dda07b816db85feabc8233461626e6ad512d4fceea8ba4df60a51fc418bb767046cdd394f55074e0b19e87918b107bf960822dbd909243e9ec696cb250e8fedc52d01380c45e8d503e4c77485e8ca0220ad5efc18fcf7c1744fa0c0fa61bb58fc5cd09aa0c92dba757fef722a49cf503f1de073051b9ee6c90b662544ba010241b1742a32fef03ff310317c1cf07cbd19b6af68cc629e3242e192538cb7b52d00381f6b6101c9becd442fdcd737b6f76933e6b27bc4124fba8e67284e339963990000000000000000000000")

    @Test
    fun theTieredSlotAndItsRecordAccountAreNamesJs() {
        assertEquals(2, LnsCrypto.priceTierForLen(10))
        assertEquals(0, LnsCrypto.priceTierForLen(5))
        assertEquals(1, LnsCrypto.priceTierForLen(7))
        val slot = LnsCrypto.tieredId(helloworldId, LnsCrypto.priceTierForLen("helloworld".length))
        assertEquals("ff37d9ee3c7b0ceb8138062cacf2ac4112ea18d6584e96e5d09a34db03268ffc", LnsCrypto.toHex(slot))
        assertEquals("4GSehBskLifkqm3oAmbsiqXuKTLNK5KBSnfP68hTh1mg", LnsCrypto.recordAddress(registry, slot))
    }

    @Test
    fun aLiveV8RecordDecodesToItsEnd() {
        val rec = LnsNameResolver.decodeNameRecord(helloworldRecord, legacy = false)
        assertEquals(8, rec.version)
        assertEquals(0x11c, rec.sealed.size)
        // read as a record of a registry from before tiers (a v7 deed), it doesn't fit
        assertThrows(IllegalArgumentException::class.java) { LnsNameResolver.decodeNameRecord(helloworldRecord, legacy = true) }
    }
}
