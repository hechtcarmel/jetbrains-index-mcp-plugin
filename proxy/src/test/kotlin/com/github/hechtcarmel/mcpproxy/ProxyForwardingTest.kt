package com.github.hechtcarmel.mcpproxy

import io.ktor.client.HttpClient
import io.ktor.client.engine.cio.CIO as ClientCIO
import io.ktor.client.request.headers
import io.ktor.client.request.post as clientPost
import io.ktor.client.request.setBody
import io.ktor.client.statement.bodyAsText
import io.ktor.http.ContentType
import io.ktor.http.contentType
import io.ktor.serialization.kotlinx.json.json
import io.ktor.server.application.install
import io.ktor.server.cio.CIO
import io.ktor.server.engine.embeddedServer
import io.ktor.server.plugins.contentnegotiation.ContentNegotiation
import io.ktor.server.request.receiveText
import io.ktor.server.response.respondText
import io.ktor.server.routing.post
import io.ktor.server.routing.routing
import junit.framework.TestCase
import kotlinx.coroutines.runBlocking

class ProxyForwardingTest : TestCase() {

    fun testForwardsRequestAndResponse() = runBlocking {
        val backend = embeddedServer(CIO, port = 0, host = "127.0.0.1") {
            install(ContentNegotiation) { json() }
            routing {
                post("/index-mcp/streamable-http") {
                    val body = call.receiveText()
                    call.respondText(
                        """{"jsonrpc":"2.0","id":1,"result":{"content":[{"type":"text","text":"echo:$body"}]}}""",
                        ContentType.Application.Json
                    )
                }
            }
        }.start(wait = false)

        val backendPort = backend.engine.resolvedConnectors().first().port
        val proxyServer = ProxyServer(ProxyConfig(listenPort = 0, targetPort = backendPort))
        proxyServer.start()

        try {
            val client = HttpClient(ClientCIO)
            val response = client.clientPost("http://127.0.0.1:${proxyServer.resolvedPort}/index-mcp/streamable-http") {
                contentType(ContentType.Application.Json)
                headers { append("Accept", "application/json, text/event-stream") }
                setBody("""{"jsonrpc":"2.0","id":1,"method":"tools/list","params":{}}""")
            }
            val responseBody = response.bodyAsText()
            assertTrue("Response should contain echoed content", responseBody.contains("echo:"))
            assertEquals(200, response.status.value)
            client.close()
        } finally {
            proxyServer.close()
            backend.stop(1000, 2000)
        }
    }

    fun testConnectionFailedReturnsGracefulError() = runBlocking {
        val proxyServer = ProxyServer(ProxyConfig(listenPort = 0, targetPort = 19999))
        proxyServer.start()

        try {
            val client = HttpClient(ClientCIO)
            val response = client.clientPost("http://127.0.0.1:${proxyServer.resolvedPort}/index-mcp/streamable-http") {
                contentType(ContentType.Application.Json)
                headers { append("Accept", "application/json, text/event-stream") }
                setBody("""{"jsonrpc":"2.0","id":1,"method":"tools/call","params":{"name":"ide_find_class","arguments":{"query":"Foo"}}}""")
            }
            val responseBody = response.bodyAsText()
            assertEquals(200, response.status.value)
            assertTrue("Should return error", responseBody.contains("isError"))
            assertTrue("Should mention unavailable", responseBody.contains("unavailable"))
            client.close()
        } finally {
            proxyServer.close()
        }
    }
}
