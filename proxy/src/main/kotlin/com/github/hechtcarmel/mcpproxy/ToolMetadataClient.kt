package com.github.hechtcarmel.mcpproxy

import io.ktor.client.HttpClient
import io.ktor.client.engine.cio.CIO
import io.ktor.client.request.get
import io.ktor.client.statement.bodyAsText
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.boolean
import java.io.Closeable

data class ToolMetadata(
    val retryableTools: Set<String>,
    val edtErrorPrefix: String,
)

open class ToolMetadataClient(
    private val targetHost: String,
    private val targetPort: Int,
) : Closeable {

    private val client = HttpClient(CIO) {
        engine { requestTimeout = 10_000 }
    }
    private val json = Json { ignoreUnknownKeys = true }

    @Volatile
    var metadata: ToolMetadata? = null
        private set

    suspend fun fetch(): ToolMetadata? {
        return try {
            val response = client.get("http://$targetHost:$targetPort/index-mcp/tool-metadata")
            val body = json.parseToJsonElement(response.bodyAsText()).jsonObject
            val tools = body["tools"]!!.jsonArray
            val retryable = tools
                .map { it.jsonObject }
                .filter { it["retryable"]?.jsonPrimitive?.boolean == true }
                .map { it["name"]!!.jsonPrimitive.content }
                .toSet()
            val prefix = body["edtErrorPrefix"]?.jsonPrimitive?.content
                ?: DEFAULT_EDT_PREFIX
            val result = ToolMetadata(retryable, prefix)
            metadata = result
            result
        } catch (_: Exception) {
            null
        }
    }

    internal fun setMetadataForTest(value: ToolMetadata?) {
        metadata = value
    }

    override fun close() {
        client.close()
    }

    companion object {
        const val DEFAULT_EDT_PREFIX = "IDE UI thread has been unresponsive for"
    }
}
