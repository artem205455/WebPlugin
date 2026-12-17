package com.cobblemonpaper.web

import java.nio.file.Files
import java.nio.file.LinkOption
import java.nio.file.Path

class PathTraversalException(message: String) : RuntimeException(message)

/** Canonicalizes user supplied paths and guarantees they stay inside the web root. */
object PathSecurity {
    fun normalizeRelative(userPath: String): String {
        if (userPath.indexOf('\u0000') >= 0) throw PathTraversalException("Path contains a null byte")
        if (userPath.contains('\\')) throw PathTraversalException("Path contains a backslash")
        val segments = userPath.split('/')
        val clean = ArrayList<String>(segments.size)
        for (segment in segments) {
            if (segment.isEmpty() || segment == ".") continue
            if (segment == "..") throw PathTraversalException("Path traversal is not allowed")
            if (segment.any { it.code < 0x20 }) throw PathTraversalException("Path contains control characters")
            clean += segment
        }
        return clean.joinToString("/")
    }

    fun resolve(root: Path, userPath: String): Path {
        val rel = normalizeRelative(userPath)
        val rootAbs = root.toAbsolutePath().normalize()
        val candidate = rootAbs.resolve(rel).normalize()
        if (!candidate.startsWith(rootAbs)) throw PathTraversalException("Path escapes the web root")
        if (!Files.exists(rootAbs)) return candidate

        val rootReal = rootAbs.toRealPath()
        if (Files.exists(candidate, LinkOption.NOFOLLOW_LINKS)) {
            val real = candidate.toRealPath()
            if (!real.startsWith(rootReal)) throw PathTraversalException("Symlink escapes the web root")
            return candidate
        }
        var existing = candidate.parent
        while (existing != null && !Files.exists(existing, LinkOption.NOFOLLOW_LINKS)) {
            existing = existing.parent
        }
        if (existing != null) {
            val existingReal = existing.toRealPath()
            val relative = existing.relativize(candidate)
            val projected = existingReal.resolve(relative).normalize()
            if (!projected.startsWith(rootReal)) throw PathTraversalException("Symlinked directory escapes the web root")
        }
        return candidate
    }

    fun relativeTo(root: Path, path: Path): String {
        val rootAbs = root.toAbsolutePath().normalize()
        val normalized = path.toAbsolutePath().normalize()
        if (!normalized.startsWith(rootAbs)) throw PathTraversalException("Path is outside the web root")
        return rootAbs.relativize(normalized).toString().replace('\\', '/')
    }

    fun isInside(root: Path, candidate: Path): Boolean =
        candidate.toAbsolutePath().normalize().startsWith(root.toAbsolutePath().normalize())
}
