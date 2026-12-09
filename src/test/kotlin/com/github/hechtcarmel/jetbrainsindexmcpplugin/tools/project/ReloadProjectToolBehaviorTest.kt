package com.github.hechtcarmel.jetbrainsindexmcpplugin.tools.project

import com.github.hechtcarmel.jetbrainsindexmcpplugin.testutil.McpPlatformTestCase
import com.github.hechtcarmel.jetbrainsindexmcpplugin.testutil.isFailure
import com.github.hechtcarmel.jetbrainsindexmcpplugin.testutil.text
import com.intellij.openapi.application.ApplicationManager
import com.intellij.openapi.application.ModalityState
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.buildJsonObject

class ReloadProjectToolBehaviorTest : McpPlatformTestCase() {
    override fun runInDispatchThread(): Boolean = false

    fun testLinkedMavenAndGradleDispatchOnSelectedProjectNonModalEdt() = runBlocking {
        var mavenCalls = 0
        val testMavenService = MavenReloadSupport {
            assertNonModalEdt()
            mavenCalls++
            MavenReloadStatus.SCHEDULED
        }
        var gradleCalls = 0
        val tool = ReloadProjectTool(
            reloadMaven = { selected -> assertSame(project, selected); testMavenService.schedule() },
            linkedCount = { selected, id ->
                assertSame(project, selected)
                assertEquals("GRADLE", id.id)
                1
            },
            refresh = { selected, id ->
                assertSame(project, selected)
                assertEquals("GRADLE", id.id)
                assertNonModalEdt()
                gradleCalls++
            }
        )
        val result = tool.execute(project, buildJsonObject {})
        assertFalse(result.text, result.isFailure)
        assertTrue(result.text, result.text.contains("Maven: reload scheduled"))
        assertTrue(result.text, result.text.contains("Gradle: reload scheduled (1 linked project(s))"))
        assertEquals(1, mavenCalls)
        assertEquals(1, gradleCalls)
    }

    fun testUnavailableMavenAndPomCannotReportDispatch() = runBlocking {
        writeProjectFile("pom.xml", "<project/>")
        val tool = ReloadProjectTool(reloadMaven = { MavenReloadStatus.UNAVAILABLE })
        val result = tool.execute(project, buildJsonObject {})
        assertTrue(result.text, result.text.contains("Maven support is unavailable"))
        assertTrue(result.text, result.isFailure)
        assertFalse(result.text, result.text.contains("reload scheduled"))
    }

    private fun assertNonModalEdt() {
        assertTrue(ApplicationManager.getApplication().isDispatchThread)
        assertEquals(ModalityState.nonModal(), ModalityState.current())
    }
}
