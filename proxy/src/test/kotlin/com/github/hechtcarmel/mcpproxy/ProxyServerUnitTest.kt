package com.github.hechtcarmel.mcpproxy

import junit.framework.TestCase

class ProxyServerUnitTest : TestCase() {

    fun testExtractNumericId() {
        val body = """{"jsonrpc":"2.0","id":42,"method":"tools/call","params":{}}"""
        assertEquals("42", extractJsonRpcId(body))
    }

    fun testExtractStringId() {
        val body = """{"jsonrpc":"2.0","id":"req-abc-123","method":"tools/call","params":{}}"""
        assertEquals("\"req-abc-123\"", extractJsonRpcId(body))
    }

    fun testExtractNullId() {
        val body = """{"jsonrpc":"2.0","id":null,"method":"notifications/initialized","params":{}}"""
        assertEquals("null", extractJsonRpcId(body))
    }

    fun testExtractMissingId() {
        val body = """{"jsonrpc":"2.0","method":"notifications/initialized","params":{}}"""
        assertEquals("null", extractJsonRpcId(body))
    }

    fun testExtractIdFromMalformedJson() {
        assertEquals("null", extractJsonRpcId("not json"))
    }

    fun testErrorResponseWithNumericId() {
        val response = errorResponse("42", "test error")
        assertTrue("Should contain id:42", response.contains("\"id\":42"))
        assertTrue("Should contain error text", response.contains("test error"))
        assertTrue("Should be valid JSON structure", response.contains("\"isError\":true"))
    }

    fun testErrorResponseWithStringId() {
        val response = errorResponse("\"req-abc\"", "test error")
        assertTrue("Should contain quoted string id", response.contains("\"id\":\"req-abc\""))
    }

    fun testParseArgsDefaultRetryBudget() {
        val config = parseArgs(arrayOf("--listen", "9999", "--target", "9998"))
        assertEquals("Default retry budget should be 40s", 40_000L, config.retryBudgetMs)
    }

    fun testParseArgsCustomRetryBudget() {
        val config = parseArgs(arrayOf("--listen", "9999", "--target", "9998", "--retry-budget", "30"))
        assertEquals("Custom retry budget should be 30s", 30_000L, config.retryBudgetMs)
    }
}
