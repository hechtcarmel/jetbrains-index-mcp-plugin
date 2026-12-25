package com.github.hechtcarmel.mcpproxy

import io.ktor.client.HttpClient
import io.ktor.client.engine.cio.CIO as ClientCIO
import io.ktor.client.request.headers
import io.ktor.client.request.post as clientPost
import io.ktor.client.request.setBody
import io.ktor.client.statement.bodyAsText
import io.ktor.http.ContentType
import io.ktor.http.contentType
import io.ktor.server.cio.CIO
import io.ktor.server.engine.embeddedServer
import io.ktor.server.request.receiveText
import io.ktor.server.response.respondText
import io.ktor.server.routing.get
import io.ktor.server.routing.post
import io.ktor.server.routing.routing
import junit.framework.TestCase
import kotlinx.coroutines.runBlocking
import java.util.concurrent.atomic.AtomicInteger

class ResilienceBehaviorTest : TestCase() {

    fun testReadToolRetriedOnConnectionFailure() = runBlocking {
        val backend = startMetadataBackend { _ ->
            """{"jsonrpc":"2.0","id":1,"result":{"content":[{"type":"text","text":"ok"}]}}"""
        }
        val backendPort = backend.engine.resolvedConnectors().first().port
        val proxy = ProxyServer(ProxyConfig(
            listenPort = 0,
            targetPort = backendPort,
            retryBudgetMs = 500,
        ))
        proxy.start()
        backend.stop(100, 500)

        val startTime = System.currentTimeMillis()
        try {
            val client = HttpClient(ClientCIO)
            val response = client.clientPost("http://127.0.0.1:${proxy.resolvedPort}/index-mcp/streamable-http") {
                contentType(ContentType.Application.Json)
                headers { append("Accept", "application/json, text/event-stream") }
                setBody(toolCallRequest("ide_find_references"))
            }
            val elapsed = System.currentTimeMillis() - startTime
            val body = response.bodyAsText()
            assertEquals(200, response.status.value)
            assertTrue("Should indicate recovery attempt: $body", body.contains("recovering"))
            assertTrue("Should have waited for retry delay (elapsed ${elapsed}ms)", elapsed >= 2000)
            client.close()
        } finally {
            proxy.close()
        }
    }

    fun testWriteToolFailsFastOnConnectionFailure() = runBlocking {
        val backend = startMetadataBackend { _ ->
            """{"jsonrpc":"2.0","id":1,"result":{"content":[{"type":"text","text":"ok"}]}}"""
        }
        val backendPort = backend.engine.resolvedConnectors().first().port
        val proxy = ProxyServer(ProxyConfig(
            listenPort = 0,
            targetPort = backendPort,
            retryBudgetMs = 10_000,
        ))
        proxy.start()
        backend.stop(100, 500)

        val startTime = System.currentTimeMillis()
        try {
            val client = HttpClient(ClientCIO)
            val response = client.clientPost("http://127.0.0.1:${proxy.resolvedPort}/index-mcp/streamable-http") {
                contentType(ContentType.Application.Json)
                headers { append("Accept", "application/json, text/event-stream") }
                setBody(toolCallRequest("ide_refactor_rename"))
            }
            val elapsed = System.currentTimeMillis() - startTime
            val body = response.bodyAsText()
            assertEquals(200, response.status.value)
            assertTrue("Should indicate write not retried: $body", body.contains("write tool not retried"))
            assertTrue("Should return immediately (elapsed ${elapsed}ms)", elapsed < 2000)
            client.close()
        } finally {
            proxy.close()
        }
    }

    fun testReadToolRetriedOnEdtErrorThenRecovers() = runBlocking {
        val callCount = AtomicInteger(0)
        val backend = startMetadataBackend { _ ->
            if (callCount.getAndIncrement() == 0) {
                edtErrorResponse()
            } else {
                """{"jsonrpc":"2.0","id":1,"result":{"content":[{"type":"text","text":"found 5 references"}]}}"""
            }
        }
        val backendPort = backend.engine.resolvedConnectors().first().port
        val proxy = ProxyServer(ProxyConfig(
            listenPort = 0,
            targetPort = backendPort,
            retryBudgetMs = 10_000,
        ))
        proxy.start()

        try {
            val client = HttpClient(ClientCIO)
            val response = client.clientPost("http://127.0.0.1:${proxy.resolvedPort}/index-mcp/streamable-http") {
                contentType(ContentType.Application.Json)
                headers { append("Accept", "application/json, text/event-stream") }
                setBody(toolCallRequest("ide_find_references"))
            }
            assertEquals(200, response.status.value)
            val body = response.bodyAsText()
            assertTrue("Should recover and return success: $body", body.contains("found 5 references"))
            assertTrue("Should have retried at least once", callCount.get() >= 2)
            client.close()
        } finally {
            proxy.close()
            backend.stop(500, 1000)
        }
    }

    fun testWriteToolPassesThroughEdtError() = runBlocking {
        val callCount = AtomicInteger(0)
        val backend = startMetadataBackend { _ ->
            callCount.getAndIncrement()
            edtErrorResponse()
        }
        val backendPort = backend.engine.resolvedConnectors().first().port
        val proxy = ProxyServer(ProxyConfig(listenPort = 0, targetPort = backendPort))
        proxy.start()

        try {
            val client = HttpClient(ClientCIO)
            val response = client.clientPost("http://127.0.0.1:${proxy.resolvedPort}/index-mcp/streamable-http") {
                contentType(ContentType.Application.Json)
                headers { append("Accept", "application/json, text/event-stream") }
                setBody(toolCallRequest("ide_refactor_rename"))
            }
            assertEquals(200, response.status.value)
            assertTrue("Should pass through EDT error", response.bodyAsText().contains("IDE UI thread has been unresponsive"))
            assertEquals("Should call backend exactly once", 1, callCount.get())
            client.close()
        } finally {
            proxy.close()
            backend.stop(500, 1000)
        }
    }

    private fun startMetadataBackend(handler: (String) -> String) =
        embeddedServer(CIO, port = 0, host = "127.0.0.1") {
            routing {
                get("/index-mcp/tool-metadata") {
                    call.respondText(TOOL_METADATA_JSON, ContentType.Application.Json)
                }
                post("/index-mcp/streamable-http") {
                    val body = call.receiveText()
                    call.respondText(handler(body), ContentType.Application.Json)
                }
            }
        }.start(wait = false)

    private fun toolCallRequest(toolName: String): String =
        """{"jsonrpc":"2.0","id":1,"method":"tools/call","params":{"name":"$toolName","arguments":{}}}"""

    private fun edtErrorResponse(): String =
        """{"jsonrpc":"2.0","id":1,"result":{"content":[{"type":"text","text":"IDE UI thread has been unresponsive for 95s — tool calls requiring the IDE are unavailable."}],"isError":true}}"""

    companion object {
        private val TOOL_METADATA_JSON = """{"tools":[{"name":"ide_find_references","retryable":true},{"name":"ide_find_class","retryable":true},{"name":"ide_refactor_rename","retryable":false}],"edtErrorPrefix":"IDE UI thread has been unresponsive for"}"""
    }
}
