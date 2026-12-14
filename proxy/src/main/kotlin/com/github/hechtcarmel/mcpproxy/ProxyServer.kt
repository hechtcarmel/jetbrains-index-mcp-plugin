package com.github.hechtcarmel.mcpproxy

import io.ktor.http.ContentType
import io.ktor.http.HttpStatusCode
import io.ktor.serialization.kotlinx.json.json
import io.ktor.server.application.install
import io.ktor.server.cio.CIO
import io.ktor.server.engine.embeddedServer
import io.ktor.server.plugins.contentnegotiation.ContentNegotiation
import io.ktor.server.request.receiveText
import io.ktor.server.response.respondText
import io.ktor.server.routing.post
import io.ktor.server.routing.routing
import java.io.Closeable

class ProxyServer(private val config: ProxyConfig) : Closeable {

    private val forwarder = RequestForwarder(config.targetHost, config.targetPort)

    private val server = embeddedServer(CIO, port = config.listenPort, host = config.listenHost) {
        install(ContentNegotiation) { json() }

        routing {
            post("/index-mcp/streamable-http") {
                val body = call.receiveText()
                val headers = call.request.headers.entries()
                    .associate { (k, v) -> k to v.first() }

                val result = forwarder.forward("/index-mcp/streamable-http", body, headers)
                when (result) {
                    is ForwardResult.Success -> {
                        call.respondText(
                            result.body,
                            ContentType.Application.Json,
                            HttpStatusCode.fromValue(result.statusCode)
                        )
                    }
                    is ForwardResult.ConnectionFailed -> {
                        call.respondText(
                            errorResponse("IDE temporarily unavailable — recovering. Retry shortly."),
                            ContentType.Application.Json,
                            HttpStatusCode.OK
                        )
                    }
                }
            }
        }
    }

    @Volatile
    var resolvedPort: Int = config.listenPort
        private set

    fun start() {
        server.start(wait = false)
        resolvedPort = kotlinx.coroutines.runBlocking { server.engine.resolvedConnectors().first().port }
    }

    override fun close() {
        forwarder.close()
        server.stop(1000, 2000)
    }
}

internal fun errorResponse(message: String): String =
    """{"jsonrpc":"2.0","id":null,"result":{"content":[{"type":"text","text":"$message"}],"isError":true}}"""
