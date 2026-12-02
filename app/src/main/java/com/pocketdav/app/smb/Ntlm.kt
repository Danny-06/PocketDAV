package com.pocketdav.app.smb

import java.security.MessageDigest
import java.security.SecureRandom

/** Minimal SPNEGO (RFC 4178) wrapping: just enough DER to carry NTLMSSP tokens. */
internal object Spnego {
    private val SPNEGO_OID = byteArrayOf(0x06, 0x06, 0x2b, 0x06, 0x01, 0x05, 0x05, 0x02)
    private val NTLM_OID = byteArrayOf(0x06, 0x0a, 0x2b, 0x06, 0x01, 0x04, 0x01, 0x82.toByte(), 0x37, 0x02, 0x02, 0x0a)
    private val MAGIC = "NTLMSSP\u0000".toByteArray(Charsets.US_ASCII)

    private fun der(tag: Int, vararg parts: ByteArray): ByteArray {
        val len = parts.sumOf { it.size }
        val w = Out(len + 4).u8(tag)
        when {
            len < 0x80 -> w.u8(len)
            len < 0x100 -> w.u8(0x81).u8(len)
            else -> w.u8(0x82).u8(len shr 8).u8(len)
        }
        parts.forEach { w.bytes(it) }
        return w.toByteArray()
    }

    /** Sent in the NEGOTIATE response: "this server speaks NTLM". */
    val negTokenInit: ByteArray =
        der(0x60, SPNEGO_OID, der(0xA0, der(0x30, der(0xA0, der(0x30, NTLM_OID)))))

    fun challenge(token: ByteArray): ByteArray = der(
        0xA1,
        der(0x30, der(0xA0, byteArrayOf(0x0A, 1, 1)), der(0xA1, NTLM_OID), der(0xA2, der(0x04, token))),
    )

    val accepted: ByteArray = der(0xA1, der(0x30, der(0xA0, byteArrayOf(0x0A, 1, 0))))

    /** Offset of the embedded NTLMSSP message, or -1. */
    fun findNtlm(b: ByteArray, off: Int, len: Int): Int {
        val last = off + len - MAGIC.size
        var i = off
        outer@ while (i <= last) {
            for (j in MAGIC.indices) if (b[i + j] != MAGIC[j]) {
                i++; continue@outer
            }
            return i
        }
        return -1
    }
}

/** Server side of one NTLMv2 handshake. */
internal class NtlmServer(private val user: String, private val password: String) {

    private val serverChallenge = ByteArray(8).also { SecureRandom().nextBytes(it) }

    fun challengeMessage(clientFlags: Int): ByteArray {
        val name = SERVER_NAME.utf16()
        val info = Out(128)
        fun av(id: Int, v: ByteArray) = info.u16(id).u16(v.size).bytes(v)
        av(2, name); av(1, name); av(4, name); av(3, name)
        av(7, Out(8).u64((System.currentTimeMillis() + 11644473600000L) * 10000L).toByteArray())
        av(0, ByteArray(0))

        val flags = UNICODE or REQUEST_TARGET or NTLM or ALWAYS_SIGN or TARGET_TYPE_SERVER or
            EXTENDED_SECURITY or TARGET_INFO or VERSION or
            (clientFlags and (SIGN or SEAL or KEY_EXCH or KEY_128 or KEY_56))

        return Out(56 + name.size + info.size)
            .bytes("NTLMSSP\u0000".toByteArray(Charsets.US_ASCII)).u32(2)
            .u16(name.size).u16(name.size).u32(56)
            .u32(flags)
            .bytes(serverChallenge).zeros(8)
            .u16(info.size).u16(info.size).u32(56 + name.size)
            .u8(10).u8(0).u16(19041).zeros(3).u8(15)
            .bytes(name).bytes(info.buf, 0, info.size)
            .toByteArray()
    }

    /** Checks an AUTHENTICATE message at [o]. Returns the session key, or null if sign-in fails. */
    fun authenticate(b: ByteArray, o: Int, end: Int): ByteArray? {
        fun field(at: Int): ByteArray? {
            val len = b.u16(o + at)
            val off = o + b.u32(o + at + 4)
            if (off < o || off + len > end) return null
            return b.copyOfRange(off, off + len)
        }
        val nt = field(20) ?: return null
        val domain = field(28)?.let { String(it, Charsets.UTF_16LE) } ?: return null
        val name = field(36)?.let { String(it, Charsets.UTF_16LE) } ?: return null
        val encKey = field(52) ?: return null
        val flags = b.u32(o + 60)

        if (nt.size < 24 || !name.equals(user, ignoreCase = true)) return null
        val hash = SmbCrypto.ntowfv2(password, name, domain)
        val proof = nt.copyOfRange(0, 16)
        val blob = nt.copyOfRange(16, nt.size)
        if (!MessageDigest.isEqual(proof, SmbCrypto.hmacMd5(hash, serverChallenge, blob))) return null

        val baseKey = SmbCrypto.hmacMd5(hash, proof)
        return if (flags and KEY_EXCH != 0 && encKey.size == 16) SmbCrypto.rc4(baseKey, encKey) else baseKey
    }

    companion object {
        const val SERVER_NAME = "POCKETDAV"
        private const val UNICODE = 0x1
        private const val REQUEST_TARGET = 0x4
        private const val SIGN = 0x10
        private const val SEAL = 0x20
        private const val NTLM = 0x200
        private const val ALWAYS_SIGN = 0x8000
        private const val TARGET_TYPE_SERVER = 0x20000
        private const val EXTENDED_SECURITY = 0x80000
        private const val TARGET_INFO = 0x800000
        private const val VERSION = 0x02000000
        private const val KEY_128 = 0x20000000
        private const val KEY_EXCH = 0x40000000
        private const val KEY_56 = 0x80000000.toInt()
    }
}
