package com.github.hechtcarmel.mcpproxy

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.boolean

class ResponseInspector(private val metadataClient: ToolMetadataClient) {

    private val json = Json { ignoreUnknownKeys = true }

    fun isEdtError(responseBody: String): Boolean {
        val prefix = metadataClient.metadata?.edtErrorPrefix
            ?: ToolMetadataClient.DEFAULT_EDT_PREFIX
        return try {
            val root = json.parseToJsonElement(responseBody).jsonObject
            val result = root["result"]?.jsonObject ?: return false
            val isError = result["isError"]?.jsonPrimitive?.boolean ?: return false
            if (!isError) return false
            val content = result["content"]?.jsonArray ?: return false
            val text = content.firstOrNull()?.jsonObject
                ?.get("text")?.jsonPrimitive?.content ?: return false
            text.startsWith(prefix)
        } catch (_: Exception) {
            false
        }
    }
}
