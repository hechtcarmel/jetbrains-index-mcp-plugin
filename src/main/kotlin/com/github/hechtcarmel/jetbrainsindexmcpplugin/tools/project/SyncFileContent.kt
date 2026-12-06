package com.github.hechtcarmel.jetbrainsindexmcpplugin.tools.project

import java.nio.charset.Charset
import java.nio.file.Files
import java.nio.file.Path

/** Compare disk text with already-loaded IDE text, without reading through the VFS cache.
 * Disk work is bounded by the loaded text length plus one character. Documents use LF and
 * omit a leading BOM, independently of the file's encoding and line separator convention.
 */
internal object SyncFileContent {
    fun matches(path: Path, charset: Charset, loaded: List<CharSequence>): Boolean {
        require(loaded.isNotEmpty())
        return Files.newBufferedReader(path, charset).use { reader ->
            var offset = 0
            var next = reader.read()
            if (next == 0xFEFF) next = reader.read()
            while (next != -1) {
                val char = if (next == '\r'.code) '\n' else next.toChar()
                if (loaded.any { offset >= it.length || it[offset] != char }) return@use false
                offset++
                if (next == '\r'.code) {
                    next = reader.read()
                    if (next == '\n'.code) next = reader.read()
                } else {
                    next = reader.read()
                }
            }
            loaded.all { it.length == offset }
        }
    }
}
