package com.github.hechtcarmel.jetbrainsindexmcpplugin.proxy

import junit.framework.TestCase

class ProxySettingsUnitTest : TestCase() {

    fun testPortOffsetIs100() {
        val field = ProxySettings::class.java.getDeclaredField("PORT_OFFSET")
        field.isAccessible = true
        assertEquals(100, field.getInt(null))
    }
}
