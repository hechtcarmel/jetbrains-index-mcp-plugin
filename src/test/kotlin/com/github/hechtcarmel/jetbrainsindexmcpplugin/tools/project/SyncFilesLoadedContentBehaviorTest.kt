package com.github.hechtcarmel.jetbrainsindexmcpplugin.tools.project

import com.github.hechtcarmel.jetbrainsindexmcpplugin.handlers.LanguageHandlerRegistry
import com.github.hechtcarmel.jetbrainsindexmcpplugin.testutil.McpPlatformTestCase
import com.github.hechtcarmel.jetbrainsindexmcpplugin.tools.navigation.FileStructureTool
import com.intellij.openapi.application.ApplicationManager
import com.intellij.openapi.command.WriteCommandAction
import com.intellij.openapi.fileEditor.FileDocumentManager
import com.intellij.openapi.fileEditor.FileEditorManager
import com.intellij.openapi.vfs.LocalFileSystem
import com.intellij.psi.PsiManager
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import java.nio.file.Files
import java.nio.file.StandardCopyOption
import java.nio.file.attribute.FileTime

/** Also inherited by the opt-in real-Kotlin runtime fixture. No watcher/event pumping after writes. */
open class SyncFilesLoadedContentBehaviorTest : McpPlatformTestCase() {
    override fun setUp() {
        super.setUp()
        LanguageHandlerRegistry.registerHandlers()
    }

    override fun tearDown() {
        try {
            LanguageHandlerRegistry.clear()
        } finally {
            super.tearDown()
        }
    }

    protected open val extension = "java"
    protected open fun source(member: String) = "class Sample { int $member; }\n"

    fun testInPlaceSameMetadataReportsStale() = checkSaved(atomic = false, sameMetadata = true)
    fun testAtomicSameMetadataReportsStale() = checkSaved(atomic = true, sameMetadata = true)
    fun testInPlaceChangedTimestampIsCurrent() = checkSaved(atomic = false, sameMetadata = false)
    fun testAtomicChangedTimestampIsCurrent() = checkSaved(atomic = true, sameMetadata = false)

    private fun checkSaved(atomic: Boolean, sameMetadata: Boolean) = runBlocking {
        val relative = "sync-loaded/Sample.$extension"
        val before = source("before")
        val after = source("after_")
        val path = writeProjectFile(relative, before)
        val vf = requireNotNull(LocalFileSystem.getInstance().findFileByNioFile(path))
        val manager = FileDocumentManager.getInstance()
        val document = requireNotNull(manager.getDocument(vf))
        val psi = requireNotNull(PsiManager.getInstance(project).findFile(vf))
        assertEquals(before, psi.text)
        ApplicationManager.getApplication().invokeAndWait { FileEditorManager.getInstance(project).openFile(vf, false) }
        val timestamp = Files.getLastModifiedTime(path)
        assertEquals(before.length, after.length)
        if (atomic) {
            val replacement = path.resolveSibling("replacement.tmp")
            Files.writeString(replacement, after)
            Files.setLastModifiedTime(replacement, if (sameMetadata) timestamp else FileTime.fromMillis(timestamp.toMillis() + 10_000))
            Files.move(replacement, path, StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING)
        } else {
            Files.writeString(path, after)
            Files.setLastModifiedTime(path, if (sameMetadata) timestamp else FileTime.fromMillis(timestamp.toMillis() + 10_000))
        }
        assertEquals("The loaded view must start stale", before, document.text)
        assertEquals(before, psi.text)
        val result = SyncFilesTool().execute(project, buildJsonObject {
            put("paths", buildJsonArray { add(JsonPrimitive(relative)) })
        })
        if (sameMetadata) {
            assertToolFailed("A known stale loaded view must not be reported synchronized", result)
            assertTrue(toolText(result).contains(relative))
            assertTrue(toolText(result).contains("still differs from disk"))
            assertEquals(before, document.text)
            assertEquals(before, psi.text)
        } else {
            assertToolSucceeded("One scoped refresh must update a saved view", result)
            assertEquals(after, document.text)
            assertEquals(after, psi.text)
            val structure = FileStructureTool().execute(project, buildJsonObject { put("file", relative) })
            assertToolSucceeded("The immediate subsequent read must work", structure)
            assertTrue(toolText(structure).contains("after_"))
        }
        assertEquals("Sync must never write the file", after, Files.readString(path))
        assertEquals("Sync must not manufacture timestamps",
            if (sameMetadata) timestamp else FileTime.fromMillis(timestamp.toMillis() + 10_000), Files.getLastModifiedTime(path))
        assertFalse(manager.isDocumentUnsaved(document))
    }

    fun testDirtyInPlaceSameMetadataPreservesBothVersions() = checkDirty(false, true)
    fun testDirtyAtomicSameMetadataPreservesBothVersions() = checkDirty(true, true)
    fun testDirtyInPlaceChangedTimestampPreservesBothVersions() = checkDirty(false, false)
    fun testDirtyAtomicChangedTimestampPreservesBothVersions() = checkDirty(true, false)

    private fun checkDirty(atomic: Boolean, sameMetadata: Boolean) = runBlocking {
        val relative = "sync-dirty/Sample.$extension"
        val path = writeProjectFile(relative, source("before"))
        val vf = requireNotNull(LocalFileSystem.getInstance().findFileByNioFile(path))
        val manager = FileDocumentManager.getInstance()
        val document = requireNotNull(manager.getDocument(vf))
        ApplicationManager.getApplication().invokeAndWait {
            FileEditorManager.getInstance(project).openFile(vf, false)
            WriteCommandAction.runWriteCommandAction(project) { document.setText(source("typed_")) }
        }
        val timestamp = Files.getLastModifiedTime(path)
        val disk = source("after_")
        if (atomic) {
            val replacement = path.resolveSibling("replacement.tmp")
            Files.writeString(replacement, disk)
            Files.setLastModifiedTime(replacement, if (sameMetadata) timestamp else FileTime.fromMillis(timestamp.toMillis() + 10_000))
            Files.move(replacement, path, StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING)
        } else {
            Files.writeString(path, disk)
            Files.setLastModifiedTime(path, if (sameMetadata) timestamp else FileTime.fromMillis(timestamp.toMillis() + 10_000))
        }
        val result = SyncFilesTool().execute(project, buildJsonObject {
            put("paths", buildJsonArray { add(JsonPrimitive(relative)) })
        })
        assertToolFailed("Dirty documents must be preserved, never implicitly reconciled", result)
        assertTrue(toolText(result).contains("unsaved IDE document"))
        assertEquals(source("typed_"), document.text)
        assertEquals(disk, Files.readString(path))
        assertTrue(manager.isDocumentUnsaved(document))
        // The two versions were asserted before fixture-only cleanup; never save the dirty text.
        ApplicationManager.getApplication().invokeAndWait { manager.reloadFromDisk(document) }
    }

    fun testUnchangedCleanFileDoesNotReportStale() = runBlocking {
        val relative = "sync-unchanged/Sample.$extension"
        val path = writeProjectFile(relative, source("before"))
        val vf = requireNotNull(LocalFileSystem.getInstance().findFileByNioFile(path))
        requireNotNull(FileDocumentManager.getInstance().getDocument(vf))
        assertToolSucceeded("An unchanged loaded file is synchronized", SyncFilesTool().execute(project, buildJsonObject {
            put("paths", buildJsonArray { add(JsonPrimitive(relative)) })
        }))
    }

    fun testUnloadedFileIsNotLoadedForVerification() = runBlocking {
        val relative = "sync-unloaded/plain.txt"
        val path = writeProjectFile(relative, "before")
        val vf = requireNotNull(LocalFileSystem.getInstance().findFileByNioFile(path))
        val manager = FileDocumentManager.getInstance()
        assertNull(manager.getCachedDocument(vf))
        Files.writeString(path, "after_")
        assertToolSucceeded("Unloaded files keep ordinary refresh behavior", SyncFilesTool().execute(project, buildJsonObject {
            put("paths", buildJsonArray { add(JsonPrimitive(relative)) })
        }))
        assertNull("Verification must not create a document", manager.getCachedDocument(vf))
        assertEquals("after_", Files.readString(path))
    }

    fun testDirtyOnlyIsNotClaimedToBeAnExternalConflict() = runBlocking {
        val relative = "sync-typing/Sample.$extension"
        val path = writeProjectFile(relative, source("before"))
        val vf = requireNotNull(LocalFileSystem.getInstance().findFileByNioFile(path))
        val manager = FileDocumentManager.getInstance()
        val document = requireNotNull(manager.getDocument(vf))
        ApplicationManager.getApplication().invokeAndWait {
            WriteCommandAction.runWriteCommandAction(project) { document.setText(source("typed_")) }
        }
        val result = SyncFilesTool().execute(project, buildJsonObject {
            put("paths", buildJsonArray { add(JsonPrimitive(relative)) })
        })
        assertToolFailed("Unsaved text is not a synchronized disk view", result)
        assertTrue(toolText(result).contains("unsaved IDE document"))
        assertFalse(toolText(result).contains("still differs from disk"))
        assertEquals(source("typed_"), document.text)
        assertEquals(source("before"), Files.readString(path))
        ApplicationManager.getApplication().invokeAndWait { manager.reloadFromDisk(document) }
    }
    fun testDirtyMixedBatchRefusesBeforeRefreshingCleanFile() = runBlocking {
        val cleanPath = writeProjectFile("mixed/clean.txt", "before")
        val dirtyPath = writeProjectFile("mixed/dirty.txt", "before")
        val manager = FileDocumentManager.getInstance()
        val clean = requireNotNull(manager.getDocument(requireNotNull(LocalFileSystem.getInstance().findFileByNioFile(cleanPath))))
        val dirty = requireNotNull(manager.getDocument(requireNotNull(LocalFileSystem.getInstance().findFileByNioFile(dirtyPath))))
        ApplicationManager.getApplication().invokeAndWait { WriteCommandAction.runWriteCommandAction(project) { dirty.setText("typed_") } }
        val timestamp = Files.getLastModifiedTime(cleanPath)
        Files.writeString(cleanPath, "after_")
        Files.setLastModifiedTime(cleanPath, FileTime.fromMillis(timestamp.toMillis() + 10_000))
        val result = SyncFilesTool().execute(project, buildJsonObject { put("paths", buildJsonArray {
            add(JsonPrimitive("mixed/clean.txt")); add(JsonPrimitive("mixed/dirty.txt"))
        }) })
        assertToolFailed("Dirty preflight must refuse the entire batch", result)
        assertTrue(toolText(result).contains("No requested paths were refreshed"))
        assertEquals("before", clean.text)
        assertEquals("typed_", dirty.text)
        assertEquals("after_", Files.readString(cleanPath))
        assertEquals("before", Files.readString(dirtyPath))
        ApplicationManager.getApplication().invokeAndWait { manager.reloadFromDisk(dirty) }
    }

    fun testStaleMixedBatchReportsRefreshWasAttempted() = runBlocking {
        val manager = FileDocumentManager.getInstance()
        val paths = listOf("mixed-stale/current.txt", "mixed-stale/stale.txt").map { writeProjectFile(it, "before") }
        val documents = paths.map { requireNotNull(manager.getDocument(requireNotNull(LocalFileSystem.getInstance().findFileByNioFile(it)))) }
        paths.forEachIndexed { index, path ->
            val timestamp = Files.getLastModifiedTime(path)
            Files.writeString(path, "after_")
            Files.setLastModifiedTime(path, if (index == 0) FileTime.fromMillis(timestamp.toMillis() + 10_000) else timestamp)
        }
        val result = SyncFilesTool().execute(project, buildJsonObject { put("paths", buildJsonArray {
            add(JsonPrimitive("mixed-stale/current.txt")); add(JsonPrimitive("mixed-stale/stale.txt"))
        }) })
        assertToolFailed("Partial freshness must not become batch success", result)
        assertTrue(toolText(result).contains("Refresh was attempted"))
        assertTrue(toolText(result).contains("mixed-stale/stale.txt"))
        assertEquals("after_", documents[0].text)
        assertEquals("before", documents[1].text)
        paths.forEach { assertEquals("after_", Files.readString(it)) }
    }

    fun testCrLfNonAsciiUsesFileCharsetRatherThanProjectDefault() = runBlocking {
        val encoding = com.intellij.openapi.vfs.encoding.EncodingProjectManager.getInstance(project)
        val previous = encoding.defaultCharsetName
        try {
            encoding.setDefaultCharsetName("ISO-8859-1")
            val normalized = source("café")
            val path = writeProjectFile("encoded/Sample.$extension", normalized.replace("\n", "\r\n"))
            val vf = requireNotNull(LocalFileSystem.getInstance().findFileByNioFile(path))
            vf.charset = Charsets.UTF_8
            val document = requireNotNull(FileDocumentManager.getInstance().getDocument(vf))
            assertEquals(normalized, document.text)
            val result = SyncFilesTool().execute(project, buildJsonObject { put("paths", buildJsonArray { add(JsonPrimitive("encoded/Sample.$extension")) }) })
            assertToolSucceeded("CRLF and UTF-8 must not falsely look stale under Latin-1 project defaults", result)
            assertEquals(normalized.replace("\n", "\r\n"), Files.readString(path))
        } finally { encoding.setDefaultCharsetName(previous) }
    }

}
