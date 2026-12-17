package com.cobblemonpaper.web

import java.nio.file.Files
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class PathSecurityTest {
    @Test
    fun normalizesSimpleRelativePaths() {
        assertEquals("index.html", PathSecurity.normalizeRelative("index.html"))
        assertEquals("css/app.css", PathSecurity.normalizeRelative("/css//app.css"))
        assertEquals("pages/about.html", PathSecurity.normalizeRelative("pages/./about.html"))
        assertEquals("", PathSecurity.normalizeRelative("/"))
    }

    @Test
    fun rejectsTraversalAndBackslashes() {
        assertFailsWith<PathTraversalException> { PathSecurity.normalizeRelative("../secret.txt") }
        assertFailsWith<PathTraversalException> { PathSecurity.normalizeRelative("css/../../secret.txt") }
        assertFailsWith<PathTraversalException> { PathSecurity.normalizeRelative("css\\app.css") }
        assertFailsWith<PathTraversalException> { PathSecurity.normalizeRelative("bad\u0000name") }
    }

    @Test
    fun resolvesOnlyInsideTheRoot() {
        val root = Files.createTempDirectory("cp-web-root").toRealPath()
        try {
            val resolved = PathSecurity.resolve(root, "css/app.css")
            assertTrue(PathSecurity.isInside(root, resolved))
            assertEquals("css/app.css", PathSecurity.relativeTo(root, resolved))
            assertFalse(PathSecurity.isInside(root, root.resolveSibling("other")))
            assertFailsWith<PathTraversalException> { PathSecurity.resolve(root, "../secret.txt") }
            assertFailsWith<PathTraversalException> { PathSecurity.relativeTo(root, root.resolveSibling("x")) }
        } finally {
            Files.deleteIfExists(root)
        }
    }
}
