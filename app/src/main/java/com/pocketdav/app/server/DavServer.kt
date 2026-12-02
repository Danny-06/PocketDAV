package com.pocketdav.app.server

import io.ktor.server.application.ApplicationCallPipeline
import io.ktor.server.application.call
import io.ktor.server.cio.CIO
import io.ktor.server.engine.EmbeddedServer
import io.ktor.server.engine.embeddedServer
import java.io.IOException
import java.net.InetSocketAddress
import java.net.ServerSocket

class DavServer(private val config: ServerConfig, listener: DavListener) {

    private val handler = DavHandler(config, listener)
    private var server: EmbeddedServer<*, *>? = null

    /** Starts listening on all interfaces. Throws IOException if the port can't be used. */
    fun start() {
        ensurePortFree(config.port)
        server = embeddedServer(CIO, port = config.port, host = "0.0.0.0") {
            intercept(ApplicationCallPipeline.Call) {
                handler.handle(call)
                finish()
            }
        }.start(wait = false)
    }

    fun stop() {
        server?.stop(gracePeriodMillis = 300, timeoutMillis = 1500)
        server = null
    }

    private fun ensurePortFree(port: Int) {
        try {
            ServerSocket().use {
                it.reuseAddress = true
                it.bind(InetSocketAddress("0.0.0.0", port))
            }
        } catch (e: IOException) {
            throw IOException("Port $port is already in use. Pick another port in Settings.", e)
        }
    }
}
