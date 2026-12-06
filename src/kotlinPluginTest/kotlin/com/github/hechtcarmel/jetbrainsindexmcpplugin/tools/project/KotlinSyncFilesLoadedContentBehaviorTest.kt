package com.github.hechtcarmel.jetbrainsindexmcpplugin.tools.project

import com.github.hechtcarmel.jetbrainsindexmcpplugin.util.PluginDetectors

class KotlinSyncFilesLoadedContentBehaviorTest : SyncFilesLoadedContentBehaviorTest() {
    override val extension = "kt"
    override fun source(member: String) = "class Sample { val $member = 1 }\n"
    override fun setUp() {
        super.setUp()
        assertTrue("Real Kotlin runtime required", PluginDetectors.kotlin.isAvailable)
    }
}
