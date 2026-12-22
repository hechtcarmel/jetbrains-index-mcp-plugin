package com.github.hechtcarmel.mcpproxy

import io.ktor.client.HttpClient
import io.ktor.client.engine.cio.CIO
import io.ktor.client.request.get
import io.ktor.client.statement.bodyAsText
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.long
import java.io.Closeable

class HealthMonitor(
    private val config: ProxyConfig,
    private val onFrozen: () -> Unit,
) : Closeable {

    private val client = HttpClient(CIO) {
        engine { requestTimeout = config.healthPollTimeoutMs }
    }
    private val json = Json { ignoreUnknownKeys = true }
    private val scope = CoroutineScope(Dispatchers.IO + SupervisorJob())

    @Volatile
    private var lastFrozenTriggerMs: Long = 0

    fun start() {
        scope.launch {
            while (isActive) {
                delay(config.healthPollIntervalMs)
                val agoMs = pollHeartbeat()
                if (agoMs != null && agoMs > config.killThresholdMs) {
                    val now = System.currentTimeMillis()
                    if (now - lastFrozenTriggerMs > config.killThresholdMs) {
                        lastFrozenTriggerMs = now
                        onFrozen()
                    }
                }
            }
        }
    }

    internal suspend fun pollHeartbeat(): Long? {
        return try {
            val response = client.get("http://${config.targetHost}:${config.targetPort}/index-mcp/health")
            val body = json.parseToJsonElement(response.bodyAsText()).jsonObject
            body["edtLastHeartbeatAgoMs"]?.jsonPrimitive?.long
        } catch (_: Exception) {
            null
        }
    }

    override fun close() {
        scope.cancel()
        client.close()
    }
}
