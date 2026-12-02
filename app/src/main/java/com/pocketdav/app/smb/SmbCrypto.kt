package com.pocketdav.app.smb

import javax.crypto.Cipher
import javax.crypto.Mac
import javax.crypto.spec.IvParameterSpec
import javax.crypto.spec.SecretKeySpec

/** The handful of primitives NTLMv2 and SMB2 signing need. Pure JVM so it can be unit-tested. */
internal object SmbCrypto {

    fun hmacMd5(key: ByteArray, vararg data: ByteArray): ByteArray = hmac("HmacMD5", key, *data)

    fun hmacSha256(key: ByteArray, data: ByteArray, off: Int, len: Int): ByteArray {
        val mac = Mac.getInstance("HmacSHA256")
        mac.init(SecretKeySpec(key, "HmacSHA256"))
        mac.update(data, off, len)
        return mac.doFinal()
    }

    private fun hmac(alg: String, key: ByteArray, vararg data: ByteArray): ByteArray {
        val mac = Mac.getInstance(alg)
        mac.init(SecretKeySpec(key, alg))
        data.forEach { mac.update(it) }
        return mac.doFinal()
    }

    /** SMB 3.0 signing key: SP800-108 counter-mode KDF over the NTLM session key. */
    fun smb3SigningKey(sessionKey: ByteArray): ByteArray {
        val mac = Mac.getInstance("HmacSHA256")
        mac.init(SecretKeySpec(sessionKey, "HmacSHA256"))
        mac.update(byteArrayOf(0, 0, 0, 1))
        mac.update("SMB2AESCMAC\u0000".toByteArray(Charsets.US_ASCII))
        mac.update(0.toByte())
        mac.update("SmbSign\u0000".toByteArray(Charsets.US_ASCII))
        mac.update(byteArrayOf(0, 0, 0, 0x80.toByte()))
        return mac.doFinal().copyOf(16)
    }

    /** AES-128-CMAC (RFC 4493), the SMB 3.0 signature algorithm. */
    fun aesCmac(key: ByteArray, data: ByteArray, off: Int, len: Int): ByteArray = Cmac(key).mac(data, off, len)

    /**
     * AES-CMAC with the ciphers and subkeys prepared once per key. Creating a Cipher is slow on
     * Android, and every signed request needs two signatures. Not thread-safe.
     */
    class Cmac(key: ByteArray) {
        private val spec = SecretKeySpec(key, "AES")
        private val ecb = Cipher.getInstance("AES/ECB/NoPadding").apply { init(Cipher.ENCRYPT_MODE, spec) }
        private val cbc = Cipher.getInstance("AES/CBC/NoPadding")
        private val zeroIv = IvParameterSpec(ByteArray(16))
        private val k1 = dbl(ecb.doFinal(ByteArray(16)))
        private val k2 = dbl(k1)
        private val scratch = ByteArray(1 shl 16)

        fun mac(data: ByteArray, off: Int, len: Int): ByteArray {
            val blocks = if (len == 0) 1 else (len + 15) / 16
            val head = (blocks - 1) * 16
            // CBC-MAC over everything except the last block; only the final cipher block matters.
            val x = ByteArray(16)
            if (head > 0) {
                cbc.init(Cipher.ENCRYPT_MODE, spec, zeroIv)
                var p = 0
                while (p < head) {
                    val n = minOf(scratch.size, head - p)
                    val w = cbc.update(data, off + p, n, scratch)
                    if (w >= 16) System.arraycopy(scratch, w - 16, x, 0, 16)
                    p += n
                }
            }
            val last = ByteArray(16)
            val rem = len - head
            System.arraycopy(data, off + head, last, 0, rem)
            val k = if (rem == 16) k1 else k2.also { last[rem] = 0x80.toByte() }
            for (i in 0 until 16) last[i] = (last[i].toInt() xor k[i].toInt() xor x[i].toInt()).toByte()
            return ecb.doFinal(last)
        }
    }

    private fun dbl(b: ByteArray): ByteArray {
        val out = ByteArray(16)
        var carry = 0
        for (i in 15 downTo 0) {
            val v = b[i].toInt() and 0xFF
            out[i] = ((v shl 1) or carry).toByte()
            carry = v ushr 7
        }
        if (carry != 0) out[15] = (out[15].toInt() xor 0x87).toByte()
        return out
    }

    /** NTOWFv2: the NTLMv2 password hash. */
    fun ntowfv2(password: String, user: String, domain: String): ByteArray =
        hmacMd5(md4(password.utf16()), (user.uppercase() + domain).utf16())

    fun rc4(key: ByteArray, data: ByteArray): ByteArray {
        val s = IntArray(256) { it }
        var j = 0
        for (i in 0 until 256) {
            j = (j + s[i] + (key[i % key.size].toInt() and 0xFF)) and 0xFF
            val t = s[i]; s[i] = s[j]; s[j] = t
        }
        val out = ByteArray(data.size)
        var a = 0
        var b = 0
        for (n in data.indices) {
            a = (a + 1) and 0xFF
            b = (b + s[a]) and 0xFF
            val t = s[a]; s[a] = s[b]; s[b] = t
            out[n] = (data[n].toInt() xor s[(s[a] + s[b]) and 0xFF]).toByte()
        }
        return out
    }

    /** MD4 (RFC 1320). Not available from Android's crypto providers, so implemented here. */
    fun md4(input: ByteArray): ByteArray {
        val padLen = ((55 - input.size % 64) + 64) % 64 + 1
        val msg = ByteArray(input.size + padLen + 8)
        System.arraycopy(input, 0, msg, 0, input.size)
        msg[input.size] = 0x80.toByte()
        val bits = input.size.toLong() * 8
        for (i in 0 until 8) msg[msg.size - 8 + i] = (bits ushr (8 * i)).toByte()

        var a = 0x67452301
        var b = 0xefcdab89.toInt()
        var c = 0x98badcfe.toInt()
        var d = 0x10325476
        val x = IntArray(16)
        val s1 = intArrayOf(3, 7, 11, 19)
        val s2 = intArrayOf(3, 5, 9, 13)
        val s3 = intArrayOf(3, 9, 11, 15)
        val k2 = intArrayOf(0, 4, 8, 12, 1, 5, 9, 13, 2, 6, 10, 14, 3, 7, 11, 15)
        val k3 = intArrayOf(0, 8, 4, 12, 2, 10, 6, 14, 1, 9, 5, 13, 3, 11, 7, 15)

        var off = 0
        while (off < msg.size) {
            for (i in 0 until 16) x[i] = msg.u32(off + i * 4)
            val aa = a; val bb = b; val cc = c; val dd = d
            for (i in 0 until 16) {
                val t = Integer.rotateLeft(a + ((b and c) or (b.inv() and d)) + x[i], s1[i % 4])
                a = d; d = c; c = b; b = t
            }
            for (i in 0 until 16) {
                val t = Integer.rotateLeft(a + ((b and c) or (b and d) or (c and d)) + x[k2[i]] + 0x5a827999, s2[i % 4])
                a = d; d = c; c = b; b = t
            }
            for (i in 0 until 16) {
                val t = Integer.rotateLeft(a + (b xor c xor d) + x[k3[i]] + 0x6ed9eba1, s3[i % 4])
                a = d; d = c; c = b; b = t
            }
            a += aa; b += bb; c += cc; d += dd
            off += 64
        }
        return Out(16).u32(a).u32(b).u32(c).u32(d).toByteArray()
    }
}
