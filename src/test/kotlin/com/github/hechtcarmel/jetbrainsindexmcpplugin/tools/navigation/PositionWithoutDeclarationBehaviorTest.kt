package com.github.hechtcarmel.jetbrainsindexmcpplugin.tools.navigation

import com.github.hechtcarmel.jetbrainsindexmcpplugin.constants.ErrorMessages
import com.github.hechtcarmel.jetbrainsindexmcpplugin.testutil.McpPlatformTestCase
import com.github.hechtcarmel.jetbrainsindexmcpplugin.testutil.isFailure
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put

/**
 * A position with no enclosing declaration must be reported as such. Walking up from the leaf
 * used to continue past the file to its `PsiDirectory`, which is a named element, so the tools
 * answered about the folder instead (issue #477).
 */
class PositionWithoutDeclarationBehaviorTest : McpPlatformTestCase() {

    private fun position(file: String, line: Int, column: Int) = buildJsonObject {
        put("file", file)
        put("line", line)
        put("column", column)
    }

    /** Stands in for a language the IDE has no PSI support for: the file is one text leaf. */
    private fun writeTextFixture() {
        registerSourceRoot("plain-src")
        writeProjectFile("plain-src/lib/image-cache.txt", "export function getImageCacheStats() {}\n")
    }

    /** A blank line between the package statement and the class. */
    private fun writeJavaFixture() {
        registerSourceRoot("blank-src")
        writeProjectFile("blank-src/lib/Cache.java", "package lib;\n\npublic class Cache {\n}\n")
    }

    fun testFindReferencesInTextFileDoesNotTargetTheDirectory() = runBlocking {
        writeTextFixture()

        val result = FindUsagesTool().execute(project, position("plain-src/lib/image-cache.txt", 1, 17))

        assertTrue("Expected an error, got: ${toolText(result)}", result.isFailure)
        assertEquals(ErrorMessages.NO_NAMED_ELEMENT, toolText(result))
    }

    fun testFindReferencesOnBlankLineDoesNotTargetTheDirectory() = runBlocking {
        writeJavaFixture()

        val result = FindUsagesTool().execute(project, position("blank-src/lib/Cache.java", 2, 1))

        assertTrue("Expected an error, got: ${toolText(result)}", result.isFailure)
        assertEquals(ErrorMessages.NO_NAMED_ELEMENT, toolText(result))
    }

    fun testFindDefinitionInTextFileDoesNotReturnTheDirectory() = runBlocking {
        writeTextFixture()

        val result = FindDefinitionTool().execute(project, position("plain-src/lib/image-cache.txt", 1, 17))

        assertTrue("Expected an error, got: ${toolText(result)}", result.isFailure)
        assertEquals(ErrorMessages.SYMBOL_NOT_RESOLVED, toolText(result))
    }

    fun testSymbolInfoInTextFileDoesNotDescribeTheDirectory() = runBlocking {
        writeTextFixture()

        val result = SymbolInfoTool().execute(project, position("plain-src/lib/image-cache.txt", 1, 17))

        assertTrue("Expected an error, got: ${toolText(result)}", result.isFailure)
        assertEquals(ErrorMessages.SYMBOL_NOT_RESOLVED, toolText(result))
    }
}
