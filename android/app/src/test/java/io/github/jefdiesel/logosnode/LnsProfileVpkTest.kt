package io.github.jefdiesel.logosnode

import org.junit.Assert.assertEquals
import org.junit.Test
import java.io.ByteArrayOutputStream
import java.nio.ByteBuffer
import java.nio.ByteOrder

/**
 * A LEZ 0.4 profile carries a 1184-byte viewing public key (an ML-KEM-768 encapsulation key). The phone's decoder capped
 * that field at 1024 bytes, so every such name decoded as having no records and lns://roykeane showed "no site"
 * (2026-12-05). Layout: name (string), account (option 32), npk (option 32), vpk (Vec<u8>), texts (Vec<(String, String)>).
 */
class LnsProfileVpkTest {
    private fun u32(out: ByteArrayOutputStream, v: Int) =
        out.write(ByteBuffer.allocate(4).order(ByteOrder.LITTLE_ENDIAN).putInt(v).array())

    private fun str(out: ByteArrayOutputStream, s: String) {
        val b = s.toByteArray(Charsets.UTF_8); u32(out, b.size); out.write(b)
    }

    @Test
    fun profileWithLez04ViewingKeyKeepsItsTexts() {
        val out = ByteArrayOutputStream()
        str(out, "roykeane")
        out.write(0)                       // no public account
        out.write(0)                       // no nullifier public key
        u32(out, 1184); out.write(ByteArray(1184) { (it % 251).toByte() })
        u32(out, 1)
        str(out, "cid"); str(out, "zz3MgqSM4zcwmcCFLDHN9wwn7eaEB1in92mAp7cbr3c73yr3ispNb")
        out.write(ByteArray(64))           // zero-block padding, ignored
        val p = LnsNameResolver.decodeProfile(out.toByteArray())
        assertEquals("roykeane", p.name)
        assertEquals("zz3MgqSM4zcwmcCFLDHN9wwn7eaEB1in92mAp7cbr3c73yr3ispNb", p.texts["cid"])
        assertEquals(1184 * 2, p.vpk!!.length)
    }
}
