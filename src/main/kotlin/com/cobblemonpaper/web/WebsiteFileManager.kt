package com.cobblemonpaper.web

import com.cobblemonpaper.core.DirectoryLayout
import io.ktor.http.ContentType
import java.nio.file.Files
import java.nio.file.Path
import java.security.MessageDigest
import java.util.Locale
import java.util.concurrent.ConcurrentHashMap

class FileTooLargeException(message: String) : RuntimeException(message)

data class FileMetadata(
    val relativePath: String,
    val size: Long,
    val lastModified: Long,
    val etag: String,
    val contentType: ContentType
)

/**
 * Read-only view of the editable web/ document root: safe path resolution,
 * metadata/ETag cache invalidated by the website watcher generation, and file
 * reads for static/PHP/error responses. Files are edited on disk; there is no
 * web-side write path or file API.
 */
class WebsiteFileManager(
    private val layout: DirectoryLayout
) {
    private data class CachedFile(
        val size: Long,
        val lastModified: Long,
        val etag: String,
        val contentType: ContentType,
        val generation: Long
    )

    private val cache = ConcurrentHashMap<String, CachedFile>()
    @Volatile var watcher: WebsiteWatcher? = null

    val rootPath: Path get() = layout.webDir.toPath().toAbsolutePath().normalize()
    val maxStaticBytes: Long = 64L * 1024L * 1024L

    fun resolveSafe(rel: String): Path = PathSecurity.resolve(rootPath, rel)

    fun normalize(rel: String): String = PathSecurity.normalizeRelative(rel)

    fun exists(rel: String): Boolean = try { Files.exists(resolveSafe(rel)) } catch (_: Exception) { false }

    fun metadata(rel: String): FileMetadata? {
        val normalized = normalize(rel)
        val path = PathSecurity.resolve(rootPath, normalized)
        if (!Files.exists(path) || !Files.isRegularFile(path)) return null
        val size = Files.size(path)
        val modified = Files.getLastModifiedTime(path).toMillis()
        val generation = watcher?.generation ?: 0L
        val cached = cache[normalized]
        if (cached != null && cached.size == size && cached.lastModified == modified && cached.generation == generation) {
            return FileMetadata(normalized, size, modified, cached.etag, cached.contentType)
        }
        val contentType = mediaType(path.fileName.toString())
        val etag = if (size > 32L * 1024L * 1024L) {
            "W/\"${size.toHexString()}-${(modified / 1000L).toHexString()}\""
        } else {
            "\"${sha256(path)}\""
        }
        cache[normalized] = CachedFile(size, modified, etag, contentType, generation)
        return FileMetadata(normalized, size, modified, etag, contentType)
    }

    fun readBytes(rel: String): ByteArray {
        val path = resolveSafe(rel)
        if (!Files.isRegularFile(path)) throw java.nio.file.NoSuchFileException(rel)
        val size = Files.size(path)
        if (size > maxStaticBytes) throw FileTooLargeException("Static file exceeds ${maxStaticBytes / (1024 * 1024)}MB")
        return Files.readAllBytes(path)
    }

    fun mediaType(fileName: String): ContentType {
        val ext = extension(fileName)
        val value = when (ext) {
            "html", "htm" -> "text/html; charset=utf-8"
            "css" -> "text/css; charset=utf-8"
            "js", "mjs" -> "text/javascript; charset=utf-8"
            "json", "map" -> "application/json; charset=utf-8"
            "txt", "md" -> "text/plain; charset=utf-8"
            "xml" -> "application/xml; charset=utf-8"
            "svg" -> "image/svg+xml"
            "png" -> "image/png"
            "jpg", "jpeg" -> "image/jpeg"
            "gif" -> "image/gif"
            "webp" -> "image/webp"
            "ico" -> "image/x-icon"
            "bmp" -> "image/bmp"
            "woff" -> "font/woff"
            "woff2" -> "font/woff2"
            "ttf" -> "font/ttf"
            "otf" -> "font/otf"
            "eot" -> "application/vnd.ms-fontobject"
            "pdf" -> "application/pdf"
            "zip" -> "application/zip"
            "wasm" -> "application/wasm"
            "mp3" -> "audio/mpeg"
            "mp4" -> "video/mp4"
            "webm" -> "video/webm"
            else -> "application/octet-stream"
        }
        return try { ContentType.parse(value) } catch (_: Throwable) { ContentType.parse("application/octet-stream") }
    }

    fun extension(fileName: String): String {
        val dot = fileName.lastIndexOf('.')
        if (dot < 0 || dot == fileName.length - 1) return ""
        return fileName.substring(dot + 1).lowercase(Locale.ROOT)
    }

    private fun sha256(path: Path): String {
        val digest = MessageDigest.getInstance("SHA-256")
        Files.newInputStream(path).use { input ->
            val buffer = ByteArray(8192)
            while (true) {
                val read = input.read(buffer)
                if (read < 0) break
                digest.update(buffer, 0, read)
            }
        }
        return digest.digest().joinToString("") { "%02x".format(it) }
    }

    private fun Long.toHexString(): String = java.lang.Long.toHexString(this)
}
