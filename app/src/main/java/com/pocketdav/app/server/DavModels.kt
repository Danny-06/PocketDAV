package com.pocketdav.app.server

import java.io.File

data class ServerConfig(
    val port: Int,
    val root: File,
    val readOnly: Boolean,
    val requireAuth: Boolean,
    val username: String,
    val password: String,
)

data class RequestEvent(
    val id: Long,
    val time: Long,
    val method: String,
    val path: String,
    val status: Int,
    val client: String,
    val bytesIn: Long,
    val bytesOut: Long,
    val durationMs: Long,
)

fun interface DavListener {
    fun onRequest(event: RequestEvent)
}

/** A WebDAV property name: namespace URI + local name. */
data class PropName(val ns: String, val name: String) {
    companion object {
        const val DAV = "DAV:"
        const val MS = "urn:schemas-microsoft-com:"
        fun dav(name: String) = PropName(DAV, name)
    }
}

sealed interface PropfindRequest {
    data object AllProp : PropfindRequest
    data object PropNames : PropfindRequest
    data class Props(val names: List<PropName>) : PropfindRequest
}

data class PropPatchOp(val name: PropName, val value: String?)

data class LockRequest(val exclusive: Boolean, val owner: String?)

data class ActiveLock(
    val token: String,
    val path: String,
    val exclusive: Boolean,
    val owner: String?,
    val depthInfinity: Boolean,
    var expiresAt: Long,
)
