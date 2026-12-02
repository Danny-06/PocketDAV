package com.pocketdav.app.server

import android.util.Xml
import org.xmlpull.v1.XmlPullParser
import java.io.StringReader

object DavXml {

    const val HEADER = "<?xml version=\"1.0\" encoding=\"utf-8\"?>\n"

    fun esc(s: String): String {
        val sb = StringBuilder(s.length + 16)
        for (c in s) {
            when (c) {
                '&' -> sb.append("&amp;")
                '<' -> sb.append("&lt;")
                '>' -> sb.append("&gt;")
                '"' -> sb.append("&quot;")
                '\'' -> sb.append("&apos;")
                else -> if (c.code >= 0x20 || c == '\t' || c == '\n' || c == '\r') sb.append(c)
            }
        }
        return sb.toString()
    }

    /** Renders a property element. DAV: properties use the "D:" prefix, others declare their own namespace. */
    fun element(name: PropName, inner: String = ""): String {
        val (open, close) = if (name.ns == PropName.DAV) {
            "D:${name.name}" to "D:${name.name}"
        } else {
            "x:${name.name} xmlns:x=\"${esc(name.ns)}\"" to "x:${name.name}"
        }
        return if (inner.isEmpty()) "<$open/>" else "<$open>$inner</$close>"
    }

    private fun parser(body: String): XmlPullParser? {
        if (body.isBlank()) return null
        return Xml.newPullParser().apply {
            setFeature(XmlPullParser.FEATURE_PROCESS_NAMESPACES, true)
            setInput(StringReader(body))
        }
    }

    fun parsePropfind(body: String): PropfindRequest {
        val p = runCatching { parser(body) }.getOrNull() ?: return PropfindRequest.AllProp
        val names = mutableListOf<PropName>()
        var inProp = false
        var depthInProp = 0
        try {
            while (true) {
                when (p.next()) {
                    XmlPullParser.END_DOCUMENT -> break
                    XmlPullParser.START_TAG -> {
                        val ns = p.namespace ?: ""
                        if (!inProp) {
                            if (ns == PropName.DAV) when (p.name) {
                                "allprop" -> return PropfindRequest.AllProp
                                "propname" -> return PropfindRequest.PropNames
                                "prop" -> { inProp = true; depthInProp = p.depth }
                            }
                        } else if (p.depth == depthInProp + 1) {
                            names += PropName(ns, p.name)
                        }
                    }
                    XmlPullParser.END_TAG -> if (inProp && p.depth == depthInProp) inProp = false
                }
            }
        } catch (_: Exception) {
            return PropfindRequest.AllProp
        }
        return if (names.isEmpty()) PropfindRequest.AllProp else PropfindRequest.Props(names)
    }

    fun parsePropPatch(body: String): List<PropPatchOp> {
        val p = runCatching { parser(body) }.getOrNull() ?: return emptyList()
        val ops = mutableListOf<PropPatchOp>()
        var mode: String? = null // "set" or "remove"
        var propDepth = -1
        var current: PropName? = null
        val text = StringBuilder()
        try {
            while (true) {
                when (p.next()) {
                    XmlPullParser.END_DOCUMENT -> break
                    XmlPullParser.START_TAG -> {
                        val ns = p.namespace ?: ""
                        when {
                            ns == PropName.DAV && (p.name == "set" || p.name == "remove") && mode == null -> mode = p.name
                            mode != null && propDepth < 0 && ns == PropName.DAV && p.name == "prop" -> propDepth = p.depth
                            propDepth >= 0 && p.depth == propDepth + 1 -> {
                                current = PropName(ns, p.name); text.setLength(0)
                            }
                        }
                    }
                    XmlPullParser.TEXT -> if (current != null) text.append(p.text)
                    XmlPullParser.END_TAG -> {
                        val cur = current
                        when {
                            cur != null && p.depth == propDepth + 1 -> {
                                ops += PropPatchOp(cur, if (mode == "set") text.toString().trim() else null)
                                current = null
                            }
                            propDepth >= 0 && p.depth == propDepth -> propDepth = -1
                            p.namespace == PropName.DAV && (p.name == "set" || p.name == "remove") -> mode = null
                        }
                    }
                }
            }
        } catch (_: Exception) {
        }
        return ops
    }

    fun parseLockInfo(body: String): LockRequest? {
        val p = runCatching { parser(body) }.getOrNull() ?: return null
        var exclusive = true
        var inOwner = false
        val owner = StringBuilder()
        try {
            while (true) {
                when (p.next()) {
                    XmlPullParser.END_DOCUMENT -> break
                    XmlPullParser.START_TAG -> if (p.namespace == PropName.DAV) when (p.name) {
                        "shared" -> exclusive = false
                        "exclusive" -> exclusive = true
                        "owner" -> inOwner = true
                    }
                    XmlPullParser.TEXT -> if (inOwner) owner.append(p.text)
                    XmlPullParser.END_TAG -> if (p.namespace == PropName.DAV && p.name == "owner") inOwner = false
                }
            }
        } catch (_: Exception) {
        }
        return LockRequest(exclusive, owner.toString().trim().ifEmpty { null })
    }

    fun lockDiscovery(lock: ActiveLock, rootHref: String): String = buildString {
        append("<D:lockdiscovery><D:activelock>")
        append("<D:locktype><D:write/></D:locktype>")
        append(if (lock.exclusive) "<D:lockscope><D:exclusive/></D:lockscope>" else "<D:lockscope><D:shared/></D:lockscope>")
        append("<D:depth>").append(if (lock.depthInfinity) "infinity" else "0").append("</D:depth>")
        lock.owner?.let { append("<D:owner><D:href>").append(esc(it)).append("</D:href></D:owner>") }
        append("<D:timeout>Second-").append(((lock.expiresAt - System.currentTimeMillis()) / 1000).coerceAtLeast(0)).append("</D:timeout>")
        append("<D:locktoken><D:href>").append(esc(lock.token)).append("</D:href></D:locktoken>")
        append("<D:lockroot><D:href>").append(esc(rootHref)).append("</D:href></D:lockroot>")
        append("</D:activelock></D:lockdiscovery>")
    }

    const val SUPPORTED_LOCK =
        "<D:lockentry><D:lockscope><D:exclusive/></D:lockscope><D:locktype><D:write/></D:locktype></D:lockentry>" +
            "<D:lockentry><D:lockscope><D:shared/></D:lockscope><D:locktype><D:write/></D:locktype></D:lockentry>"
}
