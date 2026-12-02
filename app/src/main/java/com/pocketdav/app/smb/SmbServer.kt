package com.pocketdav.app.smb

import java.io.File
import java.io.IOException
import java.net.InetSocketAddress
import java.net.ServerSocket
import java.net.Socket
import java.util.Collections
import java.util.UUID
import kotlin.concurrent.thread

data class SmbConfig(
    val port: Int,
    val root: File,
    val readOnly: Boolean,
    val username: String,
    val password: String,
    val shareName: String = DEFAULT_SHARE,
) {
    companion object {
        const val DEFAULT_SHARE = "Phone"
    }
}

/** What a client did to a file; reported once per finished operation. */
data class SmbEvent(val kind: Kind, val path: String, val client: String, val bytesIn: Long = 0, val bytesOut: Long = 0) {
    enum class Kind { READ, WRITE, DELETE, MKDIR, RENAME }
}

fun interface SmbListener {
    fun onEvent(event: SmbEvent)
}

/**
 * A small SMB 2.1 file server. Android apps can't bind port 445, so it listens on a high port;
 * Windows 11 24H2+ can connect to it with `net use X: \\ip\share /TCPPORT:port`.
 */
class SmbServer(private val config: SmbConfig, private val listener: SmbListener) {

    private var serverSocket: ServerSocket? = null
    private val sockets = Collections.synchronizedSet(HashSet<Socket>())
    internal val guid: UUID = UUID.randomUUID()
    internal val startTime = System.currentTimeMillis()

    fun start() {
        val ss = try {
            ServerSocket().apply {
                reuseAddress = true
                bind(InetSocketAddress("0.0.0.0", config.port))
            }
        } catch (e: IOException) {
            throw IOException("SMB port ${config.port} is already in use. Pick another one in Settings.", e)
        }
        serverSocket = ss
        thread(name = "smb-accept", isDaemon = true) {
            while (!ss.isClosed) {
                val socket = try {
                    ss.accept()
                } catch (_: IOException) {
                    break
                }
                sockets += socket
                thread(name = "smb-client", isDaemon = true) {
                    try {
                        socket.tcpNoDelay = true
                        socket.sendBufferSize = 1 shl 20
                        SmbConnection(socket, config, this, listener).run()
                    } catch (_: Throwable) {
                    } finally {
                        sockets -= socket
                        runCatching { socket.close() }
                    }
                }
            }
        }
    }

    fun stop() {
        runCatching { serverSocket?.close() }
        serverSocket = null
        synchronized(sockets) { sockets.toList() }.forEach { runCatching { it.close() } }
    }
}
