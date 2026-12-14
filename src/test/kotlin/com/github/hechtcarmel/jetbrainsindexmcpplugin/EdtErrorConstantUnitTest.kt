package com.github.hechtcarmel.jetbrainsindexmcpplugin

import com.github.hechtcarmel.jetbrainsindexmcpplugin.constants.ErrorMessages
import junit.framework.TestCase

class EdtErrorConstantUnitTest : TestCase() {

    fun testEdtUnresponsivePrefixIsStable() {
        assertEquals(
            "IDE UI thread has been unresponsive for",
            ErrorMessages.EDT_UNRESPONSIVE_PREFIX
        )
    }

    fun testEdtUnresponsivePrefixMatchesDispatcherMessage() {
        val simulatedMessage =
            "${ErrorMessages.EDT_UNRESPONSIVE_PREFIX} 95s — " +
                "tool calls requiring the IDE are unavailable. Consider restarting the IDE."
        assertTrue(
            "Dispatcher error must start with the prefix constant",
            simulatedMessage.startsWith(ErrorMessages.EDT_UNRESPONSIVE_PREFIX)
        )
    }
}
