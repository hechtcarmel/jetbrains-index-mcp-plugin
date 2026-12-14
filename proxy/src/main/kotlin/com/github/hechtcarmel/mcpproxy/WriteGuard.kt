package com.github.hechtcarmel.mcpproxy

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive

class WriteGuard(private val metadataClient: ToolMetadataClient) {

    private val json = Json { ignoreUnknownKeys = true }

    fun isRetryable(requestBody: String): Boolean {
        val toolName = extractToolName(requestBody) ?: return false
        val metadata = metadataClient.metadata ?: return false
        return toolName in metadata.retryableTools
    }

    fun extractToolName(requestBody: String): String? {
        return try {
            val root = json.parseToJsonElement(requestBody).jsonObject
            val params = root["params"]?.jsonObject ?: return null
            params["name"]?.jsonPrimitive?.content
        } catch (_: Exception) {
            null
        }
    }
}
