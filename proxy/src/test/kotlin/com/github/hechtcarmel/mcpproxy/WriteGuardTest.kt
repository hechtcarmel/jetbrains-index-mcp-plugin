package com.github.hechtcarmel.mcpproxy

import junit.framework.TestCase

class WriteGuardTest : TestCase() {

    fun testRetryableToolIdentified() {
        val client = fakeClient(setOf("ide_find_references"))
        val guard = WriteGuard(client)
        val body = """{"jsonrpc":"2.0","id":1,"method":"tools/call","params":{"name":"ide_find_references","arguments":{}}}"""
        assertTrue(guard.isRetryable(body))
    }

    fun testWriteToolIdentified() {
        val client = fakeClient(setOf("ide_find_references"))
        val guard = WriteGuard(client)
        val body = """{"jsonrpc":"2.0","id":1,"method":"tools/call","params":{"name":"ide_refactor_rename","arguments":{}}}"""
        assertFalse(guard.isRetryable(body))
    }

    fun testUnknownToolDefaultsToWrite() {
        val client = fakeClient(setOf("ide_find_references"))
        val guard = WriteGuard(client)
        val body = """{"jsonrpc":"2.0","id":1,"method":"tools/call","params":{"name":"ide_unknown_future_tool","arguments":{}}}"""
        assertFalse(guard.isRetryable(body))
    }

    fun testMalformedJsonDefaultsToWrite() {
        val client = fakeClient(setOf("ide_find_references"))
        val guard = WriteGuard(client)
        assertFalse(guard.isRetryable("not json"))
    }

    fun testNoMetadataDefaultsToWrite() {
        val client = fakeClient(null)
        val guard = WriteGuard(client)
        val body = """{"jsonrpc":"2.0","id":1,"method":"tools/call","params":{"name":"ide_find_references","arguments":{}}}"""
        assertFalse(guard.isRetryable(body))
    }

    private fun fakeClient(retryable: Set<String>?): ToolMetadataClient {
        val client = ToolMetadataClient("", 0)
        if (retryable != null) {
            client.setMetadataForTest(ToolMetadata(retryable, ToolMetadataClient.DEFAULT_EDT_PREFIX))
        }
        return client
    }
}
