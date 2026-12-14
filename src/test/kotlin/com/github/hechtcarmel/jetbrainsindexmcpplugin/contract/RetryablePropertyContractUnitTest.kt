package com.github.hechtcarmel.jetbrainsindexmcpplugin.contract

import com.github.hechtcarmel.jetbrainsindexmcpplugin.tools.ToolRegistry
import junit.framework.TestCase

class RetryablePropertyContractUnitTest : TestCase() {

    private val EXPECTED_RETRYABLE = setOf(
        "ide_find_references", "ide_find_definition", "ide_symbol_info",
        "ide_find_class", "ide_find_file", "ide_find_symbol",
        "ide_search_text", "ide_index_status", "ide_diagnostics",
        "ide_project_diagnostics", "ide_type_hierarchy", "ide_call_hierarchy",
        "ide_find_implementations", "ide_find_super_methods",
        "ide_file_structure", "ide_read_file", "ide_get_active_file",
        "ide_list_tests", "ide_project_status", "ide_get_project_modes",
        "ide_lifecycle_log", "ide_sync_files"
    )

    fun testRetryableToolsMatchExpected() {
        val registry = ToolRegistry()
        registry.registerBuiltInTools()
        val actual = registry.getAllTools()
            .filter { it.retryable }
            .map { it.name }
            .toSet()
        assertEquals(
            "Retryable tools set mismatch — update this test when adding new read-only tools",
            EXPECTED_RETRYABLE,
            actual
        )
    }

    fun testDefaultRetryableIsFalse() {
        val registry = ToolRegistry()
        registry.registerBuiltInTools()
        val nonRetryable = registry.getAllTools().filter { !it.retryable }
        assertTrue(
            "Most tools should default to non-retryable (write)",
            nonRetryable.size > EXPECTED_RETRYABLE.size
        )
    }
}
