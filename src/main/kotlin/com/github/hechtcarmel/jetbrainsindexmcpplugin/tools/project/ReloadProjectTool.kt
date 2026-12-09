package com.github.hechtcarmel.jetbrainsindexmcpplugin.tools.project

import io.modelcontextprotocol.kotlin.sdk.types.CallToolResult
import com.github.hechtcarmel.jetbrainsindexmcpplugin.tools.AbstractMcpTool
import com.github.hechtcarmel.jetbrainsindexmcpplugin.tools.schema.SchemaBuilder
import io.modelcontextprotocol.kotlin.sdk.types.ToolSchema
import com.intellij.openapi.externalSystem.model.ProjectSystemId
import com.intellij.openapi.externalSystem.service.project.ProjectDataManager
import com.intellij.openapi.externalSystem.util.ExternalSystemUtil
import com.intellij.openapi.externalSystem.importing.ImportSpecBuilder
import com.intellij.openapi.project.Project
import kotlinx.serialization.json.JsonObject
import java.io.File

class ReloadProjectTool internal constructor(
    private val linkedCount: (Project, ProjectSystemId) -> Int = { project, systemId ->
        ProjectDataManager.getInstance().getExternalProjectsData(project, systemId).size
    },
    private val refresh: (Project, ProjectSystemId) -> Unit = { project, systemId ->
        ExternalSystemUtil.refreshProjects(ImportSpecBuilder(project, systemId))
    },
    private val reloadMaven: (Project) -> MavenReloadStatus = { project ->
        project.getService(MavenReloadSupport::class.java)?.schedule() ?: MavenReloadStatus.UNAVAILABLE
    }
) : AbstractMcpTool() {

    override val requiresPsiSync = false
    override val participatesInLifecycle = false

    override val name = "ide_reload_project"

    override val description = """
        Force-reload the project's build model (Maven, Gradle, or both).

        Equivalent to clicking "Reload All Maven Projects" or "Reload Gradle Project"
        in the IDE. Use this after modifying pom.xml, build.gradle, build.gradle.kts,
        settings.gradle, or any dependency configuration file so that IntelliJ resolves
        the updated dependencies before running diagnostics or builds.

        Only reloads build systems that are actually linked in IntelliJ — if a pom.xml
        exists but the Maven project was never imported, it reports that and skips it.

        The reload is scheduled asynchronously — IntelliJ resolves dependencies in the
        background. On large projects allow 10-30 seconds before calling ide_build_project
        or ide_diagnostics.

        Parameters:
        - project_path (optional): selects the project when multiple are open

        Example: { }
    """.trimIndent()

    override val inputSchema: ToolSchema = SchemaBuilder.tool()
        .projectPath()
        .build()

    override suspend fun doExecute(project: Project, arguments: JsonObject): CallToolResult {
        val lines = mutableListOf<String>()
        val maven = edtAction { reloadMaven(project) }
        when (maven) {
            MavenReloadStatus.SCHEDULED -> lines.add("Maven: reload scheduled")
            MavenReloadStatus.UNTRUSTED -> lines.add("Maven: skipped — project is not trusted in IntelliJ.")
            MavenReloadStatus.NO_LINKED_MODEL, MavenReloadStatus.UNAVAILABLE -> {
                if (hasRootFile(project, "pom.xml")) {
                    lines.add(if (maven == MavenReloadStatus.UNAVAILABLE) {
                        "Maven: skipped — Maven support is unavailable in this IDE."
                    } else {
                        "Maven: skipped — no linked Maven model is loaded. " +
                            "If an import is running, retry after it finishes. Otherwise use ide_link_build_system."
                    })
                }
            }
        }

        val mavenSkipped = maven != MavenReloadStatus.SCHEDULED && lines.isNotEmpty()
        val linked = linkedCount(project, GRADLE)
        if (linked > 0) {
            edtAction { refresh(project, GRADLE) }
            lines.add("Gradle: reload scheduled ($linked linked project(s))")
        } else if (GRADLE_FILES.any { hasRootFile(project, it) }) {
            lines.add(
                "Gradle: skipped — build file found on disk but project is not linked in IntelliJ. " +
                    "Use ide_link_build_system to link it, or use ide_open_project with autoLink: true."
            )
        }

        return if (lines.isEmpty()) {
            createErrorResult("No linked Maven model or Gradle build was found in '${project.name}'.")
        } else if (linked == 0 && mavenSkipped) {
            createErrorResult(lines.joinToString("\n"))
        } else {
            createSuccessResult(lines.joinToString("\n"))
        }
    }

    private fun hasRootFile(project: Project, name: String): Boolean =
        project.basePath?.let { File(it, name).isFile } == true

    private companion object {
        val GRADLE = ProjectSystemId("GRADLE")
        val GRADLE_FILES = listOf("build.gradle", "build.gradle.kts", "settings.gradle", "settings.gradle.kts")
    }
}
