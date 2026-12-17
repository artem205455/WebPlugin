package com.cobblemonpaper.web

import com.cobblemonpaper.core.LogCategory
import com.cobblemonpaper.core.LogManager
import io.ktor.http.ContentType
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpStatusCode
import io.ktor.server.application.ApplicationCall
import io.ktor.server.request.httpMethod
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.io.ByteArrayOutputStream
import java.nio.file.Files
import java.nio.file.Path
import java.time.ZoneOffset
import java.time.ZonedDateTime
import java.time.format.DateTimeFormatter
import java.util.Locale
import java.util.zip.GZIPOutputStream

/**
 * Serves the editable web/ document root: HTML/CSS/JS/Bootstrap/images/fonts,
 * ETag + Last-Modified validation, gzip and byte ranges.
 */
class StaticContentHandler(
    private val configProvider: () -> WebConfig,
    private val log: LogManager,
    private val fileManager: WebsiteFileManager
) {
    suspend fun handle(call: ApplicationCall, info: RequestInfo) {
        val cfg = configProvider()
        val statics = cfg.staticFiles
        if (!statics.enabled) {
            WebResponses.error(
                call, HttpStatusCode.NotFound, "Static files are disabled",
                "Static file serving is disabled in web.yml.", fileManager
            )
            return
        }
        val method = info.method.uppercase(Locale.ROOT)
        if (method != "GET" && method != "HEAD") {
            call.response.headers.append(HttpHeaders.Allow, "GET, HEAD")
            WebResponses.error(call, HttpStatusCode.MethodNotAllowed, "Method not allowed", "Static files only support GET and HEAD", fileManager)
            return
        }
        var pathText = info.decodedPath
        if (pathText.isEmpty() || pathText == "/") pathText = "/index.html"
        if (pathText.endsWith("/")) pathText += "index.html"
        val normalized = try {
            PathSecurity.normalizeRelative(pathText)
        } catch (_: PathTraversalException) {
            log.security("Blocked path traversal attempt '${log.sanitize(info.decodedPath)}' from ${info.clientIp}")
            WebResponses.error(call, HttpStatusCode.Forbidden, "Forbidden", "Invalid file path", fileManager)
            return
        }
        val resolved = try {
            fileManager.resolveSafe(normalized)
        } catch (_: PathTraversalException) {
            log.security("Blocked path traversal attempt '${log.sanitize(info.decodedPath)}' from ${info.clientIp}")
            WebResponses.error(call, HttpStatusCode.Forbidden, "Forbidden", "Invalid file path", fileManager)
            return
        }
        var effective = normalized
        var path: Path = resolved
        if (Files.isDirectory(path)) {
            val indexRel = if (effective.isEmpty()) "index.html" else "$effective/index.html"
            path = fileManager.resolveSafe(indexRel)
            effective = indexRel
        } else if (!Files.exists(path)) {
            // Simple clean-URL fallback for extensionless page names.
            val fileName = path.fileName?.toString().orEmpty()
            if (!fileName.contains('.')) {
                val htmlRel = "$normalized.html"
                val htmlPath = fileManager.resolveSafe(htmlRel)
                if (Files.isRegularFile(htmlPath)) {
                    path = htmlPath
                    effective = htmlRel
                }
            }
        }
        if (!Files.isRegularFile(path)) {
            WebResponses.error(call, HttpStatusCode.NotFound, "Page not found", "The requested page was not found on this server.", fileManager)
            return
        }
        val meta = try {
            withContext(Dispatchers.IO) { fileManager.metadata(effective) }
        } catch (e: Exception) {
            log.error(LogCategory.WEB, "Failed to read metadata for $effective: ${e.message}", e)
            WebResponses.error(call, HttpStatusCode.InternalServerError, "Server error", "The file could not be served", fileManager)
            return
        }
        if (meta == null) {
            WebResponses.error(call, HttpStatusCode.NotFound, "Page not found", "The requested page was not found on this server.", fileManager)
            return
        }
        val headers = call.response.headers
        headers.append(HttpHeaders.LastModified, HTTP_DATE.format(
            ZonedDateTime.ofInstant(java.time.Instant.ofEpochMilli(meta.lastModified), ZoneOffset.UTC)
        ))
        headers.append(HttpHeaders.AcceptRanges, "bytes")
        SecurityHeaders.apply(call)
        val compressible = isCompressible(meta.contentType)
        if (statics.gzip && compressible) headers.append(HttpHeaders.Vary, "Accept-Encoding")
        headers.append(HttpHeaders.CacheControl, cacheControl(meta))

        val ifNoneMatch = call.request.headers[HttpHeaders.IfNoneMatch]
        if (ifNoneMatch != null) {
            if (etagMatches(ifNoneMatch, meta.etag)) {
                headers.append(HttpHeaders.ETag, meta.etag)
                WebResponses.respondBytes(call, ByteArray(0), meta.contentType, HttpStatusCode.NotModified, method)
                return
            }
        } else {
            val ifModifiedSince = call.request.headers[HttpHeaders.IfModifiedSince]
            if (ifModifiedSince != null) {
                val since = parseDate(ifModifiedSince)
                if (since != null && (meta.lastModified / 1000L) <= (since / 1000L)) {
                    headers.append(HttpHeaders.ETag, meta.etag)
                    WebResponses.respondBytes(call, ByteArray(0), meta.contentType, HttpStatusCode.NotModified, method)
                    return
                }
            }
        }

        val rangeHeader = call.request.headers[HttpHeaders.Range]
        if (rangeHeader != null) {
            val range = parseSingleRange(rangeHeader, meta.size)
            when {
                range == null && isMultipleRange(rangeHeader) -> Unit // Serve the full representation.
                range == null -> {
                    headers.append(HttpHeaders.ContentRange, "bytes */${meta.size}")
                    WebResponses.error(call, WebResponses.httpStatus(416), "Range not satisfiable", "The requested byte range is invalid", fileManager)
                    return
                }
                else -> {
                    val length = range.second - range.first + 1
                    headers.append(HttpHeaders.ContentRange, "bytes ${range.first}-${range.second}/${meta.size}")
                    headers.append(HttpHeaders.ETag, meta.etag)
                    val bytes = try {
                        withContext(Dispatchers.IO) { readRange(path, range.first, length) }
                    } catch (e: FileTooLargeException) {
                        WebResponses.error(call, WebResponses.httpStatus(413), "File too large", "The requested range exceeds the static serving limit", fileManager)
                        return
                    } catch (e: Exception) {
                        log.error(LogCategory.WEB, "Failed to read range from $effective: ${e.message}", e)
                        WebResponses.error(call, HttpStatusCode.InternalServerError, "Server error", "The file could not be served", fileManager)
                        return
                    }
                    WebResponses.respondBytes(call, bytes, meta.contentType, HttpStatusCode.PartialContent, method)
                    return
                }
            }
        }

        val rawBytes = try {
            withContext(Dispatchers.IO) { fileManager.readBytes(effective) }
        } catch (e: FileTooLargeException) {
            WebResponses.error(call, WebResponses.httpStatus(413), "File too large", "The requested file exceeds the static serving limit", fileManager)
            return
        } catch (e: Exception) {
            log.error(LogCategory.WEB, "Failed to read $effective: ${e.message}", e)
            WebResponses.error(call, HttpStatusCode.InternalServerError, "Server error", "The file could not be served", fileManager)
            return
        }
        var responseBytes = rawBytes
        var etag = meta.etag
        if (statics.gzip && compressible && rawBytes.size >= statics.gzipMinBytes && acceptsGzip(call)) {
            responseBytes = gzip(rawBytes)
            headers.append(HttpHeaders.ContentEncoding, "gzip")
            if (!etag.startsWith("W/")) etag = "\"${etag.trim('"')}-gzip\""
        }
        headers.append(HttpHeaders.ETag, etag)
        WebResponses.respondBytes(call, responseBytes, meta.contentType, HttpStatusCode.OK, method)
    }

    private fun readRange(path: Path, start: Long, length: Long): ByteArray {
        if (length <= 0L) return ByteArray(0)
        if (length > fileManager.maxStaticBytes) throw FileTooLargeException("Range exceeds static serving limit")
        val result = ByteArray(length.toInt())
        Files.newInputStream(path).use { input ->
            var skipped = 0L
            while (skipped < start) {
                val n = input.skip(start - skipped)
                if (n <= 0) break
                skipped += n
            }
            var offset = 0
            while (offset < result.size) {
                val read = input.read(result, offset, result.size - offset)
                if (read < 0) break
                offset += read
            }
            if (offset < result.size) return result.copyOf(offset)
        }
        return result
    }

    private fun parseSingleRange(header: String, size: Long): Pair<Long, Long>? {
        val trimmed = header.trim()
        if (!trimmed.startsWith("bytes=")) return null
        val spec = trimmed.substringAfter("bytes=").trim()
        if (spec.isEmpty() || spec.contains(',')) return null
        if (size <= 0L) return null
        val dash = spec.indexOf('-')
        if (dash < 0) return null
        val startText = spec.substring(0, dash).trim()
        val endText = spec.substring(dash + 1).trim()
        if (startText.isEmpty() && endText.isEmpty()) return null
        if (startText.isEmpty()) {
            val suffix = endText.toLongOrNull() ?: return null
            if (suffix <= 0L) return null
            val start = if (suffix >= size) 0L else size - suffix
            return start to (size - 1)
        }
        val start = startText.toLongOrNull() ?: return null
        if (start < 0L || start >= size) return null
        if (endText.isEmpty()) return start to (size - 1)
        val endRaw = endText.toLongOrNull() ?: return null
        if (endRaw < start) return null
        val end = minOf(endRaw, size - 1)
        return start to end
    }

    private fun isMultipleRange(header: String): Boolean = header.contains(',')

    private fun etagMatches(ifNoneMatch: String, etag: String): Boolean {
        val base = normalizeEtag(etag)
        for (token in ifNoneMatch.split(',')) {
            val trimmed = token.trim()
            if (trimmed == "*") return true
            if (normalizeEtag(trimmed) == base) return true
        }
        return false
    }

    private fun normalizeEtag(value: String): String =
        value.trim().removePrefix("W/").trim('"').removeSuffix("-gzip")

    private fun parseDate(value: String): Long? = try {
        ZonedDateTime.parse(value.trim(), DateTimeFormatter.RFC_1123_DATE_TIME).toInstant().toEpochMilli()
    } catch (_: Exception) {
        null
    }

    private fun cacheControl(meta: FileMetadata): String {
        val cfg = configProvider().staticFiles
        if (!cfg.cache) return "no-store"
        val type = meta.contentType.toString().substringBefore(';').lowercase()
        if (type == "text/html") {
            return if (cfg.maxAgeHtmlSeconds <= 0) "no-cache" else "public, max-age=${cfg.maxAgeHtmlSeconds}"
        }
        return "public, max-age=${cfg.cacheMaxAgeSeconds}"
    }

    private fun isCompressible(type: ContentType): Boolean {
        val value = type.toString().substringBefore(';').lowercase()
        return value.startsWith("text/") || value in setOf(
            "application/json", "application/javascript", "application/xml", "application/wasm", "image/svg+xml"
        )
    }

    private fun acceptsGzip(call: ApplicationCall): Boolean {
        val header = call.request.headers[HttpHeaders.AcceptEncoding] ?: return false
        for (token in header.split(',')) {
            val parts = token.trim().split(';')
            if (parts.isEmpty()) continue
            val coding = parts[0].trim().lowercase()
            if (coding != "gzip" && coding != "x-gzip" && coding != "*") continue
            val q = parts.drop(1).firstOrNull { it.trim().lowercase().startsWith("q=") }
                ?.trim()?.substringAfter("q=")?.toDoubleOrNull()
            if (q == null || q > 0.0) return true
        }
        return false
    }

    private fun gzip(bytes: ByteArray): ByteArray {
        val out = ByteArrayOutputStream(bytes.size)
        GZIPOutputStream(out).use { it.write(bytes) }
        return out.toByteArray()
    }

    companion object {
        private val HTTP_DATE: DateTimeFormatter = DateTimeFormatter.RFC_1123_DATE_TIME
    }
}
