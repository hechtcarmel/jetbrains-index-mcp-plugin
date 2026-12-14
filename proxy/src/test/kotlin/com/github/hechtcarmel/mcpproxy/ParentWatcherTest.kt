package com.github.hechtcarmel.mcpproxy

import junit.framework.TestCase

class ParentWatcherTest : TestCase() {

    fun testCurrentProcessIsAlive() {
        val myPid = ProcessHandle.current().pid()
        assertTrue(
            "Current process should be alive",
            ParentWatcher.isParentAlive(myPid)
        )
    }

    fun testNonExistentPidIsNotAlive() {
        assertFalse(
            "Non-existent PID should not be alive",
            ParentWatcher.isParentAlive(Long.MAX_VALUE)
        )
    }
}
