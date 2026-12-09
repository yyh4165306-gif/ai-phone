package com.yyh.aiphone.asr

import java.io.File
import java.nio.file.Files
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class ArchivePathGuardTest {

    @get:Rule
    val temporaryFolder = TemporaryFolder()

    private lateinit var root: File

    @Before
    fun setUp() {
        root = temporaryFolder.newFolder("root")
    }

    @Test
    fun `accepts nested relative entries`() {
        val target = ArchivePathGuard.resolve(root, "model/encoder.int8.onnx")
        assertNotNull(target)
        assertTrue(target!!.path.startsWith(root.canonicalPath + File.separator))
    }

    @Test
    fun `normalizes backslashes`() {
        val target = ArchivePathGuard.resolve(root, "model\\tokens.txt")
        assertNotNull(target)
        assertEquals(File(root.canonicalFile, "model/tokens.txt"), target)
    }

    @Test
    fun `rejects absolute paths and drive letters`() {
        assertNull(ArchivePathGuard.resolve(root, "/etc/passwd"))
        assertNull(ArchivePathGuard.resolve(root, "C:/Windows/system32"))
        assertNull(ArchivePathGuard.resolve(root, "\\\\server\\share"))
    }

    @Test
    fun `rejects parent traversal`() {
        assertNull(ArchivePathGuard.resolve(root, "../evil.txt"))
        assertNull(ArchivePathGuard.resolve(root, "model/../../evil.txt"))
        assertNull(ArchivePathGuard.resolve(root, "..\\evil.txt"))
        assertNull(ArchivePathGuard.resolve(root, "model/../other.txt"))
    }

    @Test
    fun `rejects blank and nul entries`() {
        assertNull(ArchivePathGuard.resolve(root, ""))
        assertNull(ArchivePathGuard.resolve(root, "   "))
        assertNull(ArchivePathGuard.resolve(root, "model/\u0000evil"))
    }

    @Test
    fun `rejects symlink escapes`() {
        val outside = temporaryFolder.newFolder("outside")
        val link = File(root, "link")
        Files.createSymbolicLink(link.toPath(), outside.toPath())

        assertNull(ArchivePathGuard.resolve(root, "link/evil.txt"))
    }
}
