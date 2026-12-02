package com.pocketdav.app.smb

import org.junit.Assert.assertEquals
import org.junit.Test

class SmbCryptoTest {
    private fun ByteArray.hex() = joinToString("") { "%02x".format(it) }

    @Test fun md4_rfc1320_vectors() {
        assertEquals("31d6cfe0d16ae931b73c59d7e0c089c0", SmbCrypto.md4(ByteArray(0)).hex())
        assertEquals("a448017aaf21d8525fc10ae87aa6729d", SmbCrypto.md4("abc".toByteArray()).hex())
        assertEquals(
            "e33b4ddc9c38f2199c3e7b164fcc0536",
            SmbCrypto.md4("12345678901234567890123456789012345678901234567890123456789012345678901234567890".toByteArray()).hex(),
        )
    }

    // MS-NLMP 4.2.4.1.1
    @Test fun ntowfv2_ms_nlmp_vector() {
        assertEquals("0c868a403bfd7a93a3001ef22ef02e3f", SmbCrypto.ntowfv2("Password", "User", "Domain").hex())
    }

    private fun hex(s: String) = ByteArray(s.length / 2) { s.substring(it * 2, it * 2 + 2).toInt(16).toByte() }

    // RFC 4493 section 4
    @Test fun aes_cmac_rfc4493_vectors() {
        val key = hex("2b7e151628aed2a6abf7158809cf4f3c")
        val m = hex(
            "6bc1bee22e409f96e93d7e117393172aae2d8a571e03ac9c9eb76fac45af8e51" +
                "30c81c46a35ce411e5fbc1191a0a52eff69f2445df4f9b17ad2b417be66c3710",
        )
        assertEquals("bb1d6929e95937287fa37d129b756746", SmbCrypto.aesCmac(key, m, 0, 0).hex())
        assertEquals("070a16b46b4d4144f79bdd9dd04a287c", SmbCrypto.aesCmac(key, m, 0, 16).hex())
        assertEquals("dfa66747de9ae63030ca32611497c827", SmbCrypto.aesCmac(key, m, 0, 40).hex())
        assertEquals("51f0bebf7e3b9d92fc49741779363cfe", SmbCrypto.aesCmac(key, m, 0, 64).hex())
        // Same result when the message sits at an offset inside a bigger buffer.
        assertEquals("dfa66747de9ae63030ca32611497c827", SmbCrypto.aesCmac(key, ByteArray(7) + m, 7, 40).hex())
    }

    @Test fun rc4_vector() {
        assertEquals("bbf316e8d940af0ad3", SmbCrypto.rc4("Key".toByteArray(), "Plaintext".toByteArray()).hex())
    }
}
