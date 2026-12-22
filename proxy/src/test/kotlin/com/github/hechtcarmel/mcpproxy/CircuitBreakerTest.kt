package com.github.hechtcarmel.mcpproxy

import junit.framework.TestCase
import java.io.File

class CircuitBreakerTest : TestCase() {

    fun testLoadsPreviousRestartCount() {
        val stateFile = File("/tmp/mcp-proxy-19999.state")
        try {
            stateFile.writeText("""{"killCount":2}""")
            val restarter = IdeRestarter(ProxyConfig(
                listenPort = 19999,
                targetPort = 20000,
                parentPid = -1,
            ))
            assertEquals(2, restarter.restartCount)
            restarter.shutdown()
        } finally {
            stateFile.delete()
        }
    }

    fun testFreshStartHasZeroCount() {
        val stateFile = File("/tmp/mcp-proxy-19998.state")
        stateFile.delete()
        val restarter = IdeRestarter(ProxyConfig(
            listenPort = 19998,
            targetPort = 20000,
        ))
        assertEquals(0, restarter.restartCount)
        restarter.shutdown()
    }

    fun testNoRestartCommandDoesNotCrash() {
        val restarter = IdeRestarter(ProxyConfig(
            listenPort = 19997,
            targetPort = 20000,
            ideRestartCmd = null,
        ))
        restarter.triggerRestart()
        Thread.sleep(200)
        restarter.shutdown()
    }

    fun testCircuitOpensAfterThreeRestarts() {
        val stateFile = File("/tmp/mcp-proxy-19996.state")
        try {
            stateFile.writeText("""{"killCount":3}""")
            val restarter = IdeRestarter(ProxyConfig(
                listenPort = 19996,
                targetPort = 20000,
                ideRestartCmd = "echo test",
            ))
            assertFalse("Circuit should be closed initially", restarter.circuitOpen)
            restarter.triggerRestart()
            Thread.sleep(500)
            assertTrue("Circuit should open after exceeding 3 restarts", restarter.circuitOpen)
            assertEquals(4, restarter.restartCount)
            restarter.shutdown()
        } finally {
            stateFile.delete()
        }
    }
}
