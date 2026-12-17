package com.cobblemonpaper.web

import io.ktor.http.ContentType
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpStatusCode
import io.ktor.http.content.OutgoingContent
import io.ktor.server.application.ApplicationCall
import io.ktor.server.request.httpMethod
import io.ktor.server.response.respond
import io.ktor.server.response.respondBytes
import java.nio.charset.StandardCharsets

/** Safe baseline response headers for the hosted website and error pages. */
object SecurityHeaders {
    fun apply(call: ApplicationCall) {
        val headers = call.response.headers
        if (headers["X-Content-Type-Options"] == null) {
            headers.append("X-Content-Type-Options", "nosniff")
        }
        if (headers["Referrer-Policy"] == null) {
            headers.append("Referrer-Policy", "strict-origin-when-cross-origin")
        }
    }
}

object WebResponses {
    suspend fun respondBytes(
        call: ApplicationCall,
        bytes: ByteArray,
        contentType: ContentType,
        status: HttpStatusCode,
        method: String
    ) {
        if (status.value == 204 || status.value == 304) {
            call.respond(status)
            return
        }
        if (method.equals("HEAD", true)) {
            val responseStatus = status
            val responseType = contentType
            val responseLength = bytes.size.toLong()
            val content = object : OutgoingContent.ByteArrayContent() {
                override val status: HttpStatusCode get() = responseStatus
                override val contentType: ContentType get() = responseType
                override val contentLength: Long get() = responseLength
                override fun bytes(): ByteArray = ByteArray(0)
            }
            call.respond(content)
            return
        }
        call.respondBytes(bytes, contentType, status)
    }

    suspend fun redirect(call: ApplicationCall, location: String, permanent: Boolean = true) {
        if (location.any { it == '\r' || it == '\n' }) {
            error(call, HttpStatusCode.BadRequest, "Bad request", "Invalid redirect location", null)
            return
        }
        call.response.headers.append(HttpHeaders.Location, location)
        call.respond(if (permanent) HttpStatusCode.PermanentRedirect else HttpStatusCode.Found)
    }

    suspend fun error(
        call: ApplicationCall,
        status: HttpStatusCode,
        title: String,
        message: String,
        fileManager: WebsiteFileManager?
    ) {
        SecurityHeaders.apply(call)
        call.response.headers.append(HttpHeaders.CacheControl, "no-store")
        val html = if (fileManager != null) {
            val rel = when (status.value) {
                404 -> "404.html"
                500 -> "500.html"
                else -> null
            }
            if (rel != null) {
                try {
                    if (fileManager.exists(rel)) {
                        String(fileManager.readBytes(rel), StandardCharsets.UTF_8)
                    } else null
                } catch (_: Throwable) {
                    null
                }
            } else null
        } else null
        val body = html ?: fallbackHtml(status, title, message)
        val type = ContentType.parse("text/html; charset=utf-8")
        val statusOut = try { HttpStatusCode.fromValue(status.value) } catch (_: Throwable) { HttpStatusCode.InternalServerError }
        respondBytes(call, body.toByteArray(StandardCharsets.UTF_8), type, statusOut, call.request.httpMethod.value)
    }

    fun fallbackHtml(status: HttpStatusCode, title: String, message: String): String {
        val safeTitle = escapeHtml(title)
        val safeMessage = escapeHtml(message)
        return "<!doctype html><html lang=\"en\"><head><meta charset=\"utf-8\">" +
            "<meta name=\"viewport\" content=\"width=device-width, initial-scale=1\">" +
            "<title>${status.value} - $safeTitle</title></head>" +
            "<body style=\"font-family:system-ui,sans-serif;background:#16181d;color:#e6e8eb;margin:0;padding:3rem\">" +
            "<main style=\"max-width:52rem;margin:0 auto\">" +
            "<p style=\"color:#5b9dff;letter-spacing:.14em;text-transform:uppercase;font-size:.75rem\">HTTP ${status.value}</p>" +
            "<h1>$safeTitle</h1><p style=\"color:#a8b0bb;line-height:1.6\">$safeMessage</p>" +
            "</main></body></html>"
    }

    fun escapeHtml(value: String): String = buildString(value.length + 16) {
        for (ch in value) {
            when (ch) {
                '&' -> append("&amp;")
                '<' -> append("&lt;")
                '>' -> append("&gt;")
                '"' -> append("&quot;")
                '\'' -> append("&#39;")
                else -> append(ch)
            }
        }
    }

    fun httpStatus(code: Int): HttpStatusCode =
        if (code in 100..599) runCatching { HttpStatusCode.fromValue(code) }.getOrNull() ?: HttpStatusCode.InternalServerError
        else HttpStatusCode.InternalServerError

    fun parseContentType(value: String?, fallback: ContentType = ContentType.parse("text/html; charset=utf-8")): ContentType {
        if (value.isNullOrBlank()) return fallback
        return try { ContentType.parse(value) } catch (_: Throwable) { fallback }
    }
}
