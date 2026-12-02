package com.pocketdav.app.server

import java.io.ByteArrayOutputStream
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.TimeZone

object DavPaths {

    private const val HEX = "0123456789ABCDEF"

    /** Percent-decodes a URL path. Unlike URLDecoder, '+' stays a plus sign. */
    fun decode(raw: String): String {
        if (raw.indexOf('%') < 0) return raw
        val out = ByteArrayOutputStream(raw.length)
        var i = 0
        while (i < raw.length) {
            val c = raw[i]
            if (c == '%' && i + 2 < raw.length) {
                val hi = Character.digit(raw[i + 1], 16)
                val lo = Character.digit(raw[i + 2], 16)
                if (hi >= 0 && lo >= 0) {
                    out.write((hi shl 4) or lo)
                    i += 3
                    continue
                }
            }
            val cp = raw.codePointAt(i)
            out.write(String(Character.toChars(cp)).toByteArray(Charsets.UTF_8))
            i += Character.charCount(cp)
        }
        return out.toString(Charsets.UTF_8.name())
    }

    /** Percent-encodes one path segment (keeps RFC 3986 unreserved characters). */
    fun encodeSegment(segment: String): String {
        val sb = StringBuilder(segment.length + 8)
        for (b in segment.toByteArray(Charsets.UTF_8)) {
            val v = b.toInt() and 0xFF
            val ch = v.toChar()
            if (ch in 'A'..'Z' || ch in 'a'..'z' || ch in '0'..'9' || ch == '-' || ch == '.' || ch == '_' || ch == '~') {
                sb.append(ch)
            } else {
                sb.append('%').append(HEX[v shr 4]).append(HEX[v and 0x0F])
            }
        }
        return sb.toString()
    }

    /** Splits a decoded path into clean segments, or null if it tries to escape the root. */
    fun segments(decodedPath: String): List<String>? {
        val segs = decodedPath.split('/').filter { it.isNotEmpty() && it != "." }
        if (segs.any { it == ".." || it.contains('\\') || it.contains('\u0000') }) return null
        return segs
    }

    fun href(segments: List<String>, isDir: Boolean): String {
        val base = "/" + segments.joinToString("/") { encodeSegment(it) }
        return if (isDir && !base.endsWith("/")) "$base/" else base
    }

    /** Extracts the path part from a Destination header (absolute URL or absolute path). */
    fun destinationPath(header: String): String {
        var s = header.trim()
        val scheme = s.indexOf("://")
        if (scheme >= 0) {
            val slash = s.indexOf('/', scheme + 3)
            s = if (slash >= 0) s.substring(slash) else "/"
        }
        s = s.substringBefore('?').substringBefore('#')
        return decode(s)
    }

    private val httpDate = ThreadLocal.withInitial {
        SimpleDateFormat("EEE, dd MMM yyyy HH:mm:ss 'GMT'", Locale.US).apply { timeZone = TimeZone.getTimeZone("GMT") }
    }
    private val isoDate = ThreadLocal.withInitial {
        SimpleDateFormat("yyyy-MM-dd'T'HH:mm:ss'Z'", Locale.US).apply { timeZone = TimeZone.getTimeZone("UTC") }
    }

    fun httpDate(millis: Long): String = httpDate.get()!!.format(Date(millis))
    fun isoDate(millis: Long): String = isoDate.get()!!.format(Date(millis))
    fun parseHttpDate(value: String): Long? = runCatching { httpDate.get()!!.parse(value.trim())?.time }.getOrNull()
}
