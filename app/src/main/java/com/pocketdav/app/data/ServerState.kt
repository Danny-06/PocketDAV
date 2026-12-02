package com.pocketdav.app.data

import com.pocketdav.app.server.RequestEvent
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update

enum class ServerStatus { STOPPED, STARTING, RUNNING, ERROR }

data class NetAddress(val ip: String, val label: String)

data class ServerInfo(
    val status: ServerStatus = ServerStatus.STOPPED,
    val port: Int = 0,
    val rootPath: String = "",
    val addresses: List<NetAddress> = emptyList(),
    val error: String? = null,
    val startedAt: Long = 0L,
    val requireAuth: Boolean = false,
    val readOnly: Boolean = false,
    val smbPort: Int = 0,          // 0 = SMB not running
    val smbError: String? = null,
    val username: String = "",
)

data class TransferStats(
    val requests: Long = 0,
    val bytesIn: Long = 0,
    val bytesOut: Long = 0,
    val clients: Set<String> = emptySet(),
)

/** Process-wide state shared between the foreground service and the UI. */
object ServerState {
    private const val MAX_LOG = 300

    private val _info = MutableStateFlow(ServerInfo())
    val info: StateFlow<ServerInfo> = _info.asStateFlow()

    private val _log = MutableStateFlow<List<RequestEvent>>(emptyList())
    val log: StateFlow<List<RequestEvent>> = _log.asStateFlow()

    private val _stats = MutableStateFlow(TransferStats())
    val stats: StateFlow<TransferStats> = _stats.asStateFlow()

    fun setInfo(transform: (ServerInfo) -> ServerInfo) = _info.update(transform)

    private val seq = java.util.concurrent.atomic.AtomicLong()

    fun record(raw: RequestEvent) {
        // WebDAV and SMB both report here, so ids are assigned centrally to stay unique.
        val event = raw.copy(id = seq.incrementAndGet())
        _log.update { (listOf(event) + it).take(MAX_LOG) }
        _stats.update {
            it.copy(
                requests = it.requests + 1,
                bytesIn = it.bytesIn + event.bytesIn,
                bytesOut = it.bytesOut + event.bytesOut,
                clients = if (event.status in 200..399) it.clients + event.client else it.clients,
            )
        }
    }

    fun resetStats() {
        _stats.value = TransferStats()
    }

    fun clearLog() {
        _log.value = emptyList()
    }
}
