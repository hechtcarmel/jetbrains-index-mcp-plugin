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

class ProxyEndToEndTest : TestCase() {

    fun testReadToolForwardedWithMetadata() = runBlocking {
        val backend = startMetadataBackend { _ ->
            """{"jsonrpc":"2.0","id":1,"result":{"content":[{"type":"text","text":"found 5 references"}]}}"""
        }
        val backendPort = backend.engine.resolvedConnectors().first().port
        val proxy = ProxyServer(ProxyConfig(listenPort = 0, targetPort = backendPort))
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
            assertTrue("Should contain tool result", body.contains("found 5 references"))
            assertFalse("Should not contain error flag", body.contains("\"isError\":true"))
            client.close()
        } finally {
            proxy.close()
            backend.stop(500, 1000)
        }
    }

    fun testWriteToolForwardedWithMetadata() = runBlocking {
        val backend = startMetadataBackend { _ ->
            """{"jsonrpc":"2.0","id":1,"result":{"content":[{"type":"text","text":"renamed ok"}]}}"""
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
            assertTrue("Should contain rename result", response.bodyAsText().contains("renamed ok"))
            client.close()
        } finally {
            proxy.close()
            backend.stop(500, 1000)
        }
    }

    fun testNonToolCallMethodForwarded() = runBlocking {
        val backend = startMetadataBackend { _ ->
            """{"jsonrpc":"2.0","id":1,"result":{"tools":[{"name":"ide_find_references","description":"Find refs"}]}}"""
        }
        val backendPort = backend.engine.resolvedConnectors().first().port
        val proxy = ProxyServer(ProxyConfig(listenPort = 0, targetPort = backendPort))
        proxy.start()

        try {
            val client = HttpClient(ClientCIO)
            val response = client.clientPost("http://127.0.0.1:${proxy.resolvedPort}/index-mcp/streamable-http") {
                contentType(ContentType.Application.Json)
                headers { append("Accept", "application/json, text/event-stream") }
                setBody("""{"jsonrpc":"2.0","id":1,"method":"tools/list","params":{}}""")
            }
            assertEquals(200, response.status.value)
            assertTrue("Should forward tools/list response", response.bodyAsText().contains("ide_find_references"))
            client.close()
        } finally {
            proxy.close()
            backend.stop(500, 1000)
        }
    }

    fun testRequestHeadersForwardedToBackend() = runBlocking {
        var capturedHeaders: Map<String, String> = emptyMap()
        val backend = embeddedServer(CIO, port = 0, host = "127.0.0.1") {
            routing {
                get("/index-mcp/tool-metadata") {
                    call.respondText(TOOL_METADATA_JSON, ContentType.Application.Json)
                }
                post("/index-mcp/streamable-http") {
                    capturedHeaders = call.request.headers.entries().associate { (k, v) -> k to v.first() }
                    call.respondText(
                        """{"jsonrpc":"2.0","id":1,"result":{"content":[{"type":"text","text":"ok"}]}}""",
                        ContentType.Application.Json
                    )
                }
            }
        }.start(wait = false)
        val backendPort = backend.engine.resolvedConnectors().first().port
        val proxy = ProxyServer(ProxyConfig(listenPort = 0, targetPort = backendPort))
        proxy.start()

        try {
            val client = HttpClient(ClientCIO)
            client.clientPost("http://127.0.0.1:${proxy.resolvedPort}/index-mcp/streamable-http") {
                contentType(ContentType.Application.Json)
                headers {
                    append("Accept", "application/json, text/event-stream")
                    append("X-Custom-Test", "proxy-forwarded")
                }
                setBody(toolCallRequest("ide_find_references"))
            }
            assertTrue("Custom header should be forwarded", capturedHeaders.containsKey("X-Custom-Test"))
            assertEquals("proxy-forwarded", capturedHeaders["X-Custom-Test"])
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

    companion object {
        private val TOOL_METADATA_JSON = """{"tools":[{"name":"ide_find_references","retryable":true},{"name":"ide_find_class","retryable":true},{"name":"ide_refactor_rename","retryable":false}],"edtErrorPrefix":"IDE UI thread has been unresponsive for"}"""
    }
}
