package com.github.hechtcarmel.mcpproxy

import io.ktor.http.ContentType
import io.ktor.server.cio.CIO
import io.ktor.server.engine.embeddedServer
import io.ktor.server.response.respondText
import io.ktor.server.routing.get
import io.ktor.server.routing.routing
import junit.framework.TestCase
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger

class KillRelaunchTest : TestCase() {

    fun testHealthMonitorTriggersOnFrozenForHighHeartbeat() = runBlocking {
        val frozenTriggered = CountDownLatch(1)
        val backend = embeddedServer(CIO, port = 0, host = "127.0.0.1") {
            routing {
                get("/index-mcp/health") {
                    call.respondText(
                        """{"edtLastHeartbeatAgoMs":200000,"edtResponsive":false}""",
                        ContentType.Application.Json
                    )
                }
            }
        }.start(wait = false)
        val port = backend.engine.resolvedConnectors().first().port

        val monitor = HealthMonitor(
            ProxyConfig(
                listenPort = 0,
                targetPort = port,
                killThresholdMs = 100_000,
                healthPollIntervalMs = 200,
            ),
            onFrozen = { frozenTriggered.countDown() }
        )
        monitor.start()

        try {
            assertTrue("onFrozen should fire within 5 seconds", frozenTriggered.await(5, TimeUnit.SECONDS))
        } finally {
            monitor.close()
            backend.stop(500, 1000)
        }
    }

    fun testHealthMonitorDoesNotTriggerForHealthyState() = runBlocking {
        val frozenTriggered = AtomicBoolean(false)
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
        val port = backend.engine.resolvedConnectors().first().port

        val monitor = HealthMonitor(
            ProxyConfig(
                listenPort = 0,
                targetPort = port,
                killThresholdMs = 100_000,
                healthPollIntervalMs = 200,
            ),
            onFrozen = { frozenTriggered.set(true) }
        )
        monitor.start()

        try {
            delay(1500)
            assertFalse("onFrozen should not fire for healthy state", frozenTriggered.get())
        } finally {
            monitor.close()
            backend.stop(500, 1000)
        }
    }

    fun testHealthMonitorDebouncesRepeatedFreezeDetections() = runBlocking {
        val triggerCount = AtomicInteger(0)
        val backend = embeddedServer(CIO, port = 0, host = "127.0.0.1") {
            routing {
                get("/index-mcp/health") {
                    call.respondText(
                        """{"edtLastHeartbeatAgoMs":200000,"edtResponsive":false}""",
                        ContentType.Application.Json
                    )
                }
            }
        }.start(wait = false)
        val port = backend.engine.resolvedConnectors().first().port

        val monitor = HealthMonitor(
            ProxyConfig(
                listenPort = 0,
                targetPort = port,
                killThresholdMs = 100_000,
                healthPollIntervalMs = 200,
            ),
            onFrozen = { triggerCount.incrementAndGet() }
        )
        monitor.start()

        try {
            delay(2000)
            assertEquals("onFrozen should fire exactly once due to debounce", 1, triggerCount.get())
        } finally {
            monitor.close()
            backend.stop(500, 1000)
        }
    }

    fun testHealthMonitorDoesNotTriggerForUnreachableBackend() = runBlocking {
        val frozenTriggered = AtomicBoolean(false)
        val monitor = HealthMonitor(
            ProxyConfig(
                listenPort = 0,
                targetPort = 59998,
                killThresholdMs = 100_000,
                healthPollIntervalMs = 200,
            ),
            onFrozen = { frozenTriggered.set(true) }
        )
        monitor.start()

        try {
            delay(1500)
            assertFalse("onFrozen should not fire for unreachable backend (null heartbeat)", frozenTriggered.get())
        } finally {
            monitor.close()
        }
    }
}
