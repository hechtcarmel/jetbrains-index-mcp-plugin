package com.github.hechtcarmel.mcpproxy

import io.ktor.http.ContentType
import io.ktor.server.cio.CIO
import io.ktor.server.engine.embeddedServer
import io.ktor.server.response.respondText
import io.ktor.server.routing.get
import io.ktor.server.routing.routing
import junit.framework.TestCase
import kotlinx.coroutines.runBlocking

class HealthMonitorTest : TestCase() {

    fun testDetectsHealthyState() = runBlocking {
        val backend = embeddedServer(CIO, port = 0, host = "127.0.0.1") {
            routing {
                get("/index-mcp/health") {
                    call.respondText(
                        """{"edtLastHeartbeatAgoMs":500,"edtResponsive":true}""",
                        ContentType.Application.Json
                    )
                }
            }
        }.start(wait = false)
        val port = runBlocking { backend.engine.resolvedConnectors().first().port }

        try {
            val monitor = HealthMonitor(
                ProxyConfig(listenPort = 0, targetPort = port),
                onFrozen = { fail("Should not trigger frozen") }
            )
            val agoMs = monitor.pollHeartbeat()
            assertNotNull(agoMs)
            assertEquals(500L, agoMs)
            monitor.close()
        } finally {
            backend.stop(500, 1000)
        }
    }

    fun testDetectsFrozenState() = runBlocking {
        val backend = embeddedServer(CIO, port = 0, host = "127.0.0.1") {
            routing {
                get("/index-mcp/health") {
                    call.respondText(
                        """{"edtLastHeartbeatAgoMs":150000,"edtResponsive":false}""",
                        ContentType.Application.Json
                    )
                }
            }
        }.start(wait = false)
        val port = runBlocking { backend.engine.resolvedConnectors().first().port }

        try {
            val monitor = HealthMonitor(
                ProxyConfig(listenPort = 0, targetPort = port),
                onFrozen = { fail("Should not trigger from poll alone") }
            )
            val agoMs = monitor.pollHeartbeat()
            assertNotNull(agoMs)
            assertTrue("Should exceed threshold", agoMs!! > 120_000)
            monitor.close()
        } finally {
            backend.stop(500, 1000)
        }
    }

    fun testUnreachableReturnsNull() = runBlocking {
        val monitor = HealthMonitor(
            ProxyConfig(listenPort = 0, targetPort = 59999),
            onFrozen = {}
        )
        val agoMs = monitor.pollHeartbeat()
        assertNull("Unreachable server should return null", agoMs)
        monitor.close()
    }
}
