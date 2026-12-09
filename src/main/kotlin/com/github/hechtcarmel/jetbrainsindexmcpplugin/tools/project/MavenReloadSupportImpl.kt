package com.github.hechtcarmel.jetbrainsindexmcpplugin.tools.project

import com.intellij.ide.trustedProjects.TrustedProjects
import com.intellij.openapi.project.Project
import com.intellij.openapi.vfs.LocalFileSystem
import org.jetbrains.idea.maven.buildtool.MavenSyncSpec
import org.jetbrains.idea.maven.project.MavenProjectsManager

internal class MavenReloadSupportImpl(private val project: Project) : MavenReloadSupport {
    override fun schedule(): MavenReloadStatus {
        val manager = MavenProjectsManager.getInstanceIfCreated(project)
        if (manager == null || !manager.isMavenizedProject) return MavenReloadStatus.NO_LINKED_MODEL
        if (manager.projectsFiles.none(manager::isManagedFile)) {
            // A freshly linked root POM can be managed before the imported project list is populated.
            val rootPom = project.basePath?.let { LocalFileSystem.getInstance().findFileByPath("$it/pom.xml") }
            if (rootPom == null || !manager.isManagedFile(rootPom)) return MavenReloadStatus.NO_LINKED_MODEL
        }
        if (!TrustedProjects.isProjectTrusted(project)) return MavenReloadStatus.UNTRUSTED

        // Schedule only existing managed POMs. The toolbar action also saves all open documents
        // and can discover and link POMs when the project isn't Mavenized.
        manager.scheduleUpdateAllMavenProjects(MavenSyncSpec.full("ide_reload_project", true))
        return MavenReloadStatus.SCHEDULED
    }
}
