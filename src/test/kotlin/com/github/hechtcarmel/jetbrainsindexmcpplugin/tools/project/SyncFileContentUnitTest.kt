package com.github.hechtcarmel.jetbrainsindexmcpplugin.tools.project

import junit.framework.TestCase
import java.nio.charset.StandardCharsets
import java.nio.file.Files

class SyncFileContentUnitTest : TestCase() {
    private fun checkText(disk: String, loaded: List<String>, expected: Boolean, charset: java.nio.charset.Charset = StandardCharsets.UTF_8) {
        val path = Files.createTempFile("sync-content-", ".txt")
        try {
            Files.write(path, disk.toByteArray(charset))
            assertEquals(expected, SyncFileContent.matches(path, charset, loaded))
            assertEquals("Comparison must not change disk bytes", disk, String(Files.readAllBytes(path), charset))
        } finally { Files.deleteIfExists(path) }
    }

    fun testSameLengthStaleDocumentIsDetected() = checkText("class Sample { int after_; }", listOf("class Sample { int before; }"), false)
    fun testStalePsiIsDetectedEvenWhenDocumentMatchesDisk() = checkText("after", listOf("after", "prior"), false)
    fun testMatchingDocumentAndPsiAreAccepted() = checkText("current", listOf("current", "current"), true)
    fun testCrLfAndBomMatchNormalizedIdeText() = checkText("\uFEFFfirst\r\nsecond\rthird\n", listOf("first\nsecond\nthird\n"), true)
    fun testUtf16BomIsDecoded() = checkText("first\r\nsecond", listOf("first\nsecond"), true, StandardCharsets.UTF_16)
    fun testShorterDiskIsDetected() = checkText("", listOf("nonempty"), false)
    fun testLongerDiskIsDetected() = checkText("prefix-more", listOf("prefix"), false)
    fun testEmptyTextIsAccepted() = checkText("", listOf("", ""), true)
}
