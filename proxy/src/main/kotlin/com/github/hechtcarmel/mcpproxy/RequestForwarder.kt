package com.github.hechtcarmel.mcpproxy

import io.ktor.client.HttpClient
import io.ktor.client.engine.cio.CIO
import io.ktor.client.request.headers
import io.ktor.client.request.post
import io.ktor.client.request.setBody
import io.ktor.client.statement.bodyAsText
import io.ktor.http.ContentType
import io.ktor.http.contentType
import java.io.Closeable

class RequestForwarder(
    private val targetHost: String,
    private val targetPort: Int,
) : Closeable {

    private val client = HttpClient(CIO) {
        engine {
            requestTimeout = 60_000
        }
    }

    suspend fun forward(
        path: String,
        body: String,
        requestHeaders: Map<String, String>
    ): ForwardResult {
        return try {
            val response = client.post("http://$targetHost:$targetPort$path") {
                contentType(ContentType.Application.Json)
                headers {
                    requestHeaders.forEach { (k, v) ->
                        if (!k.equals("Host", ignoreCase = true) &&
                            !k.equals("Content-Length", ignoreCase = true)
                        ) {
                            append(k, v)
                        }
                    }
                }
                setBody(body)
            }
            ForwardResult.Success(response.status.value, response.bodyAsText())
        } catch (_: Exception) {
            ForwardResult.ConnectionFailed
        }
    }

    override fun close() {
        client.close()
    }
}

sealed class ForwardResult {
    data class Success(val statusCode: Int, val body: String) : ForwardResult()
    data object ConnectionFailed : ForwardResult()
}
