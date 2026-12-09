package com.github.hechtcarmel.jetbrainsindexmcpplugin.tools.project

import com.github.hechtcarmel.jetbrainsindexmcpplugin.testutil.isFailure
import com.github.hechtcarmel.jetbrainsindexmcpplugin.testutil.text
import com.intellij.openapi.application.EDT
import com.intellij.openapi.application.readAction
import com.intellij.openapi.components.service
import com.intellij.openapi.externalSystem.autoimport.ExternalSystemProjectTrackerSettings
import com.intellij.openapi.module.ModuleManager
import com.intellij.openapi.project.Project
import com.intellij.openapi.vfs.LocalFileSystem
import com.intellij.testFramework.HeavyPlatformTestCase
import com.intellij.testFramework.PlatformTestUtil
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import org.jetbrains.idea.maven.buildtool.MavenSyncSpec
import org.jetbrains.idea.maven.project.MavenProjectsManager
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.buildJsonObject
import java.nio.file.Files
import java.nio.file.Path

class MavenReloadIntegrationTest : HeavyPlatformTestCase() {
    override fun runInDispatchThread(): Boolean = false
    override fun isCreateDirectoryBasedProject(): Boolean = true

    fun testUnlinkedPomDoesNotDispatchMaven() = runBlocking {
        writeProjectFile("pom.xml", "<project/>")
        // Exercise the real Maven adapter. A missing optional descriptor must not make this pass.
        assertTrue(project.service<MavenReloadSupport>() is MavenReloadSupportImpl)
        val result = ReloadProjectTool().execute(project, buildJsonObject {})
        assertTrue(result.text, result.text.contains("no linked Maven model"))
        assertTrue(result.text, result.isFailure)
        assertFalse(result.text, result.text.contains("reload scheduled"))
    }

    fun testReloadImportsOnlyTheSelectedProjectUntilItsNeighborIsRequested() = runBlocking {
        val neighborDir = Files.createTempDirectory("maven-reload-neighbor")
        Files.createDirectories(neighborDir.resolve(".idea"))
        val neighbor = withContext(Dispatchers.EDT) {
            PlatformTestUtil.loadAndOpenProject(neighborDir, testRootDisposable)
        }
        try {
            seedFixture(project)
            seedFixture(neighbor)
            assertFalse(hasModule(project, "added"))
            assertFalse(hasModule(neighbor, "added"))
            val updatedModules = "<module>base</module><module>added</module>"
            writeProjectFile("pom.xml", parentPom(updatedModules), project)
            writeProjectFile("pom.xml", parentPom(updatedModules), neighbor)
            delay(750)
            assertFalse("Auto-import must not add a module", hasModule(project, "added"))
            assertFalse("Auto-import must not add a module", hasModule(neighbor, "added"))

            assertReloadScheduled(project)
            awaitModule(project, "added")
            assertFalse("Neighbor must be untouched until its own reload", hasModule(neighbor, "added"))
            assertReloadScheduled(neighbor)
            awaitModule(neighbor, "added")
        } finally {
            withContext(Dispatchers.EDT) { PlatformTestUtil.forceCloseProjectWithoutSaving(neighbor) }
        }
    }

    private suspend fun seedFixture(target: Project) {
        val manager = MavenProjectsManager.getInstance(target)
        val root = writeProjectFile("pom.xml", parentPom("<module>base</module>"), target)
        writeProjectFile("base/pom.xml", childPom("base"), target)
        writeProjectFile("added/pom.xml", childPom("added"), target)
        val settings = writeProjectFile("settings.xml", "<settings/>", target)
        val pom = requireNotNull(LocalFileSystem.getInstance().findFileByNioFile(root))
        withContext(Dispatchers.EDT) {
            ExternalSystemProjectTrackerSettings.getInstance(target).autoReloadType =
                ExternalSystemProjectTrackerSettings.AutoReloadType.NONE
            manager.generalSettings.isWorkOffline = true
            manager.generalSettings.setLocalRepository(root.parent.resolve("test-local-m2").toString())
            manager.generalSettings.setUserSettingsFile(settings.toString())
            manager.addManagedFilesOrUnignoreNoUpdate(listOf(pom))
        }
        manager.updateAllMavenProjects(MavenSyncSpec.full("reload fixture", true))
        awaitModule(target, "base")
    }

    private suspend fun assertReloadScheduled(target: Project) {
        val result = ReloadProjectTool().execute(target, buildJsonObject {})
        assertFalse(result.text, result.isFailure)
        assertTrue(result.text, result.text.contains("Maven: reload scheduled"))
    }

    private suspend fun awaitModule(target: Project, name: String) = withTimeout(30_000) {
        while (!hasModule(target, name)) delay(100)
    }

    private suspend fun hasModule(target: Project, name: String): Boolean = readAction {
        ModuleManager.getInstance(target).modules.any { it.name == name || it.name.endsWith(".$name") }
    }

    private fun writeProjectFile(name: String, content: String, target: Project = project): Path {
        val file = Path.of(requireNotNull(target.basePath)).resolve(name)
        Files.createDirectories(file.parent)
        Files.writeString(file, content)
        requireNotNull(LocalFileSystem.getInstance().refreshAndFindFileByNioFile(file))
        return file
    }

    private fun parentPom(modules: String) = """
        <project xmlns="http://maven.apache.org/POM/4.0.0">
          <modelVersion>4.0.0</modelVersion><groupId>local.fixture</groupId>
          <artifactId>fixture</artifactId><version>1</version><packaging>pom</packaging>
          <modules>$modules</modules>
        </project>
    """.trimIndent()

    private fun childPom(name: String) = """
        <project xmlns="http://maven.apache.org/POM/4.0.0">
          <modelVersion>4.0.0</modelVersion>
          <parent><groupId>local.fixture</groupId><artifactId>fixture</artifactId><version>1</version></parent>
          <artifactId>$name</artifactId>
        </project>
    """.trimIndent()
}
