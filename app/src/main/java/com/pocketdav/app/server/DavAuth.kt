package com.pocketdav.app.server

import android.util.Base64
import java.security.MessageDigest
import java.security.SecureRandom

/**
 * HTTP Digest (MD5, qop=auth) + Basic authentication.
 *
 * Windows' WebDAV client (WebClient service) refuses Basic auth over plain HTTP by default,
 * but happily uses Digest — so Digest is offered first.
 */
class DavAuth(private val user: String, private val pass: String) {

    enum class Result { OK, DENIED, STALE }

    private val realm = "PocketDAV"
    private val secret = ByteArray(24).also { SecureRandom().nextBytes(it) }.toHex()
    private val opaque = md5Hex("opaque:$secret")

    fun check(header: String?, method: String): Result {
        if (header.isNullOrBlank()) return Result.DENIED
        val trimmed = header.trim()
        val scheme = trimmed.substringBefore(' ')
        val rest = trimmed.substringAfter(' ', "").trim()
        return when (scheme.lowercase()) {
            "basic" -> basic(rest)
            "digest" -> digest(rest, method)
            else -> Result.DENIED
        }
    }

    fun challenges(stale: Boolean): List<String> = listOf(
        buildString {
            append("Digest realm=\"").append(realm).append("\", qop=\"auth\", algorithm=MD5, nonce=\"")
            append(newNonce()).append("\", opaque=\"").append(opaque).append('"')
            if (stale) append(", stale=TRUE")
        },
        "Basic realm=\"$realm\", charset=\"UTF-8\"",
    )

    private fun basic(token: String): Result {
        val decoded = runCatching { String(Base64.decode(token, Base64.DEFAULT), Charsets.UTF_8) }.getOrNull()
            ?: return Result.DENIED
        val u = decoded.substringBefore(':')
        val p = decoded.substringAfter(':', "")
        return if (safeEquals(u, user) && safeEquals(p, pass)) Result.OK else Result.DENIED
    }

    private fun digest(paramString: String, method: String): Result {
        val p = parseParams(paramString)
        val username = p["username"] ?: return Result.DENIED
        val nonce = p["nonce"] ?: return Result.DENIED
        val uri = p["uri"] ?: return Result.DENIED
        val response = p["response"]?.lowercase() ?: return Result.DENIED
        if (!safeEquals(username, user)) return Result.DENIED

        var ha1 = md5Hex("$user:$realm:$pass")
        if (p["algorithm"].equals("MD5-sess", ignoreCase = true)) {
            ha1 = md5Hex("$ha1:$nonce:${p["cnonce"].orEmpty()}")
        }
        val ha2 = md5Hex("$method:$uri")
        val qop = p["qop"]
        val expected = if (qop != null) {
            md5Hex("$ha1:$nonce:${p["nc"].orEmpty()}:${p["cnonce"].orEmpty()}:$qop:$ha2")
        } else {
            md5Hex("$ha1:$nonce:$ha2")
        }
        if (!safeEquals(expected, response)) return Result.DENIED
        return when (nonceState(nonce)) {
            NonceState.VALID -> Result.OK
            NonceState.EXPIRED -> Result.STALE
            NonceState.FORGED -> Result.DENIED
        }
    }

    private enum class NonceState { VALID, EXPIRED, FORGED }

    private fun newNonce(): String {
        val ts = System.currentTimeMillis().toString(16)
        return ts + "-" + md5Hex("$ts:$secret")
    }

    private fun nonceState(nonce: String): NonceState {
        val ts = nonce.substringBefore('-', "")
        val sig = nonce.substringAfter('-', "")
        if (ts.isEmpty() || !safeEquals(sig, md5Hex("$ts:$secret"))) return NonceState.FORGED
        val time = ts.toLongOrNull(16) ?: return NonceState.FORGED
        return if (System.currentTimeMillis() - time < NONCE_LIFETIME_MS) NonceState.VALID else NonceState.EXPIRED
    }

    private fun parseParams(s: String): Map<String, String> {
        val map = HashMap<String, String>()
        PARAM.findAll(s).forEach { m ->
            val key = m.groupValues[1].lowercase()
            val value = if (m.groups[2] != null) m.groupValues[2] else m.groupValues[3]
            map[key] = value
        }
        return map
    }

    companion object {
        private const val NONCE_LIFETIME_MS = 12L * 60 * 60 * 1000
        private val PARAM = Regex("""([A-Za-z0-9_-]+)\s*=\s*(?:"((?:[^"\\]|\\.)*)"|([^,\s]*))""")

        private fun md5Hex(s: String): String =
            MessageDigest.getInstance("MD5").digest(s.toByteArray(Charsets.UTF_8)).toHex()

        private fun ByteArray.toHex(): String = joinToString("") { "%02x".format(it) }

        private fun safeEquals(a: String, b: String): Boolean =
            MessageDigest.isEqual(a.toByteArray(Charsets.UTF_8), b.toByteArray(Charsets.UTF_8))
    }
}
