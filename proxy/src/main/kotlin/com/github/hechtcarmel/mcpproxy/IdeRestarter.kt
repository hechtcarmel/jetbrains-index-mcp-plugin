package com.github.hechtcarmel.mcpproxy

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.int
import java.io.File
import java.util.concurrent.Executors
import kotlin.system.exitProcess

class IdeRestarter(
    private val config: ProxyConfig,
) {
    private val executor = Executors.newSingleThreadExecutor { r ->
        Thread(r, "ide-restarter").apply { isDaemon = true }
    }
    private val stateFile = File("/tmp/mcp-proxy-${config.listenPort}.state")
    private val backoffMs = listOf(5_000L, 15_000L, 30_000L)
    private val json = Json { ignoreUnknownKeys = true }

    internal var restartCount: Int = loadRestartCount()
        private set

    @Volatile
    var circuitOpen: Boolean = false
        private set

    fun triggerRestart() {
        executor.submit {
            if (config.ideRestartCmd == null) {
                System.err.println("IDE frozen but no restart command available — manual restart required")
                return@submit
            }

            restartCount++
            saveRestartCount(restartCount)

            if (restartCount > 3) {
                System.err.println("IDE restart loop detected — proxy degrading to pass-through (manual IDE restart required)")
                circuitOpen = true
                return@submit
            }

            val pid = config.parentPid ?: return@submit
            ProcessHandle.of(pid).ifPresent { it.destroyForcibly() }

            val delay = backoffMs.getOrElse(restartCount - 1) { backoffMs.last() }
            Thread.sleep(delay)

            ProcessBuilder(config.ideRestartCmd.split(" "))
                .inheritIO()
                .start()

            exitProcess(0)
        }
    }

    private fun loadRestartCount(): Int {
        return try {
            if (!stateFile.exists()) return 0
            val root = json.parseToJsonElement(stateFile.readText()).jsonObject
            root["killCount"]?.jsonPrimitive?.int ?: 0
        } catch (_: Exception) {
            0
        }
    }

    private fun saveRestartCount(count: Int) {
        stateFile.writeText("""{"killCount":$count}""")
    }

    fun shutdown() {
        executor.shutdownNow()
    }
}
