package com.github.hechtcarmel.mcpproxy

import junit.framework.TestCase

class EdtErrorRetryTest : TestCase() {

    fun testDetectsEdtError() {
        val client = fakeClient(setOf("ide_find_references"))
        val inspector = ResponseInspector(client)
        val body = """{"jsonrpc":"2.0","id":1,"result":{"content":[{"type":"text","text":"IDE UI thread has been unresponsive for 95s — tool calls requiring the IDE are unavailable. Consider restarting the IDE."}],"isError":true}}"""
        assertTrue(inspector.isEdtError(body))
    }

    fun testNonEdtErrorPassesThrough() {
        val client = fakeClient(setOf("ide_find_references"))
        val inspector = ResponseInspector(client)
        val body = """{"jsonrpc":"2.0","id":1,"result":{"content":[{"type":"text","text":"Tool not found: ide_foo"}],"isError":true}}"""
        assertFalse(inspector.isEdtError(body))
    }

    fun testSuccessResponseIsNotEdtError() {
        val client = fakeClient(setOf("ide_find_references"))
        val inspector = ResponseInspector(client)
        val body = """{"jsonrpc":"2.0","id":1,"result":{"content":[{"type":"text","text":"found 5 references"}]}}"""
        assertFalse(inspector.isEdtError(body))
    }

    private fun fakeClient(retryable: Set<String>?): ToolMetadataClient {
        val client = ToolMetadataClient("", 0)
        if (retryable != null) {
            client.setMetadataForTest(ToolMetadata(retryable, ToolMetadataClient.DEFAULT_EDT_PREFIX))
        }
        return client
    }
}
