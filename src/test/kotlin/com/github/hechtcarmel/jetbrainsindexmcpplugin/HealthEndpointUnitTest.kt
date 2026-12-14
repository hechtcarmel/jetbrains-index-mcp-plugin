package com.github.hechtcarmel.jetbrainsindexmcpplugin

import junit.framework.TestCase

class HealthEndpointUnitTest : TestCase() {

    fun testHealthEndpointPathConstant() {
        assertEquals(
            "/index-mcp/health",
            McpConstants.HEALTH_ENDPOINT_PATH
        )
    }

    fun testToolMetadataEndpointPathConstant() {
        assertEquals(
            "/index-mcp/tool-metadata",
            McpConstants.TOOL_METADATA_ENDPOINT_PATH
        )
    }
}
