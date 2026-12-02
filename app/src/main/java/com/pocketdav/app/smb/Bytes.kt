package com.pocketdav.app.smb

internal fun ByteArray.u8(o: Int): Int = this[o].toInt() and 0xFF
internal fun ByteArray.u16(o: Int): Int = u8(o) or (u8(o + 1) shl 8)
internal fun ByteArray.u32(o: Int): Int = u16(o) or (u16(o + 2) shl 16)
internal fun ByteArray.u64(o: Int): Long = (u32(o).toLong() and 0xFFFFFFFFL) or (u32(o + 4).toLong() shl 32)
internal fun ByteArray.utf16(o: Int, len: Int): String = String(this, o, len, Charsets.UTF_16LE)
internal fun String.utf16(): ByteArray = toByteArray(Charsets.UTF_16LE)

/** Growable little-endian byte writer. */
internal class Out(capacity: Int = 256) {
    var buf = ByteArray(capacity)
        private set
    var size = 0
        private set

    private fun ensure(n: Int) {
        if (size + n > buf.size) buf = buf.copyOf(maxOf(buf.size * 2, size + n))
    }

    fun u8(v: Int): Out {
        ensure(1); buf[size++] = v.toByte(); return this
    }

    fun u16(v: Int): Out {
        ensure(2); buf[size++] = v.toByte(); buf[size++] = (v shr 8).toByte(); return this
    }

    fun u32(v: Int): Out {
        ensure(4)
        buf[size++] = v.toByte(); buf[size++] = (v shr 8).toByte()
        buf[size++] = (v shr 16).toByte(); buf[size++] = (v shr 24).toByte()
        return this
    }

    fun u64(v: Long): Out {
        u32(v.toInt()); u32((v ushr 32).toInt()); return this
    }

    fun bytes(b: ByteArray, off: Int = 0, len: Int = b.size): Out {
        ensure(len); System.arraycopy(b, off, buf, size, len); size += len; return this
    }

    fun zeros(n: Int): Out {
        ensure(n); java.util.Arrays.fill(buf, size, size + n, 0); size += n; return this
    }

    fun alignTo(n: Int): Out {
        val pad = (n - size % n) % n
        return if (pad > 0) zeros(pad) else this
    }

    fun putU32(at: Int, v: Int) {
        buf[at] = v.toByte(); buf[at + 1] = (v shr 8).toByte()
        buf[at + 2] = (v shr 16).toByte(); buf[at + 3] = (v shr 24).toByte()
    }

    fun toByteArray(): ByteArray = buf.copyOf(size)
}
