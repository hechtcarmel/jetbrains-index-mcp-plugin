package com.github.hechtcarmel.jetbrainsindexmcpplugin.tools.project

/** Project service registered only in IDEs with the bundled Maven plugin enabled. */
internal fun interface MavenReloadSupport {
    fun schedule(): MavenReloadStatus
}

internal enum class MavenReloadStatus { SCHEDULED, NO_LINKED_MODEL, UNTRUSTED, UNAVAILABLE }
