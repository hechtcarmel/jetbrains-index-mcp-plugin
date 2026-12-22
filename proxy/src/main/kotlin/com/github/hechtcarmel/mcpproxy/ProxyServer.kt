package com.github.hechtcarmel.mcpproxy

import io.ktor.http.ContentType
import io.ktor.http.HttpStatusCode
import io.ktor.server.cio.CIO
import io.ktor.server.engine.embeddedServer
import io.ktor.server.request.receiveText
import io.ktor.server.response.respondText
import io.ktor.server.routing.post
import io.ktor.server.routing.routing
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import java.io.Closeable

class ProxyServer(private val config: ProxyConfig) : Closeable {

    private val forwarder = RequestForwarder(config.targetHost, config.targetPort)
    private val metadataClient = ToolMetadataClient(config.targetHost, config.targetPort)
    private val writeGuard = WriteGuard(metadataClient)
    private val responseInspector = ResponseInspector(metadataClient)

    private val server = embeddedServer(CIO, port = config.listenPort, host = config.listenHost) {
        routing {
            post("/index-mcp/streamable-http") {
                val body = call.receiveText()
                val headers = call.request.headers.entries()
                    .associate { (k, v) -> k to v.first() }
                val requestId = extractJsonRpcId(body)
                val retryable = writeGuard.isRetryable(body)
                val deadline = System.currentTimeMillis() + config.retryBudgetMs

                while (System.currentTimeMillis() < deadline) {
                    val result = forwarder.forward("/index-mcp/streamable-http", body, headers)

                    when {
                        result is ForwardResult.Success && !responseInspector.isEdtError(result.body) -> {
                            call.respondText(result.body, ContentType.Application.Json, HttpStatusCode.fromValue(result.statusCode))
                            return@post
                        }
                        result is ForwardResult.Success && responseInspector.isEdtError(result.body) && !retryable -> {
                            call.respondText(result.body, ContentType.Application.Json, HttpStatusCode.OK)
                            return@post
                        }
                        result is ForwardResult.ConnectionFailed && !retryable -> {
                            call.respondText(errorResponse(requestId, "IDE unavailable — write tool not retried."), ContentType.Application.Json, HttpStatusCode.OK)
                            return@post
                        }
                        else -> {
                            kotlinx.coroutines.delay(2000)
                        }
                    }
                }

                call.respondText(
                    errorResponse(requestId, "IDE temporarily unavailable — recovering. Retry shortly."),
                    ContentType.Application.Json,
                    HttpStatusCode.OK
                )
            }
        }
    }

    @Volatile
    var resolvedPort: Int = config.listenPort
        private set

    fun start() {
        kotlinx.coroutines.runBlocking { metadataClient.fetch() }
        server.start(wait = false)
        resolvedPort = kotlinx.coroutines.runBlocking { server.engine.resolvedConnectors().first().port }
    }

    override fun close() {
        metadataClient.close()
        forwarder.close()
        server.stop(1000, 2000)
    }
}

private val jsonParser = Json { ignoreUnknownKeys = true }

internal fun extractJsonRpcId(requestBody: String): String {
    return try {
        val root = jsonParser.parseToJsonElement(requestBody).jsonObject
        root["id"]?.jsonPrimitive?.content ?: "null"
    } catch (_: Exception) {
        "null"
    }
}

internal fun errorResponse(id: String, message: String): String =
    """{"jsonrpc":"2.0","id":$id,"result":{"content":[{"type":"text","text":"$message"}],"isError":true}}"""
