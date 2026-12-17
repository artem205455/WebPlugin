package com.cobblemonpaper.web

import com.cobblemonpaper.core.LogCategory
import com.cobblemonpaper.core.LogManager
import io.ktor.http.HttpStatusCode
import io.ktor.server.application.ApplicationCall
import io.ktor.server.request.*
import io.ktor.server.websocket.DefaultWebSocketServerSession
import io.ktor.websocket.CloseReason
import io.ktor.websocket.close
import kotlinx.coroutines.CancellationException
import java.util.Locale
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicLong

/**
 * Central request pipeline for a single embedded HTTP listener:
 * path/Host validation -> rate limit -> request size -> canonical/TLS redirects ->
 * embedded reverse proxy -> PHP -> static website files.
 */
class WebGateway(
    private val configProvider: () -> WebConfig,
    private val log: LogManager,
    private val domainManager: DomainManager,
    private val fileManager: WebsiteFileManager,
    private val staticHandler: StaticContentHandler,
    private val phpHandler: PhpRequestHandler,
    private val proxyManager: ReverseProxyManager,
    private val trustedProxiesProvider: () -> TrustedProxies
) {
    private val rateLimiter = RequestRateLimiter()

    /** Both listeners share one gateway; the local connector is identified by its distinct port. */
    private fun isLocalListener(call: ApplicationCall, cfg: WebConfig): Boolean =
        cfg.localListener.enabled && call.request.local.serverPort == cfg.localListener.port

    suspend fun handle(call: ApplicationCall) {
        val cfg = configProvider()
        val localListener = isLocalListener(call, cfg)
        val info = ProxyHeaders.extract(call, cfg.reverseProxy, trustedProxiesProvider())
        try {
            val segments = info.decodedPath.split('/')
            if (info.decodedPath.contains('\\') || info.decodedPath.any { it.code < 0x20 } || segments.any { it == ".." }) {
                log.security("Blocked path traversal attempt '${log.sanitize(info.decodedPath)}' from ${log.sanitize(info.clientIp)}")
                WebResponses.error(call, HttpStatusCode.Forbidden, "Forbidden", "Invalid request path", fileManager)
                return
            }
            if (!info.hostHeaderValid) {
                log.security("Rejected malformed Host header from ${log.sanitize(info.clientIp)}")
                WebResponses.error(call, HttpStatusCode.BadRequest, "Bad request", "Malformed Host header", fileManager)
                return
            }
            val retryAfter = rateLimiter.check(
                "web:${info.clientIp.lowercase(Locale.ROOT)}",
                cfg.security.rateLimitPerMinute,
                System.currentTimeMillis()
            )
            if (retryAfter != null) {
                call.response.headers.append("Retry-After", retryAfter.toString())
                WebResponses.error(call, WebResponses.httpStatus(429), "Too many requests", "Rate limit exceeded. Try again later.", fileManager)
                return
            }
            val contentLength = call.request.contentLength()
            if (contentLength != null && contentLength > cfg.security.maxRequestSizeBytes) {
                log.security("Rejected oversized request ($contentLength bytes) from ${log.sanitize(info.clientIp)}")
                WebResponses.error(call, WebResponses.httpStatus(413), "Payload too large", "Request body exceeds the configured limit", fileManager)
                return
            }
            when (val hostDecision = domainManager.evaluate(info, localListener)) {
                is HostDecision.Reject -> {
                    WebResponses.error(call, WebResponses.httpStatus(hostDecision.status), "Misdirected request", hostDecision.message, fileManager)
                    return
                }
                is HostDecision.Redirect -> {
                    WebResponses.redirect(call, hostDecision.location, permanent = true)
                    return
                }
                HostDecision.Allowed -> Unit
            }
            val httpsRedirect = domainManager.canonicalHttpRedirect(info)
            if (httpsRedirect != null) {
                WebResponses.redirect(call, httpsRedirect, permanent = true)
                return
            }
            val method = info.method.uppercase(Locale.ROOT)
            val allowedMethods = setOf("GET", "HEAD", "POST", "PUT", "PATCH", "DELETE", "OPTIONS")
            if (method !in allowedMethods) {
                call.response.headers.append("Allow", "GET, HEAD, POST, PUT, PATCH, DELETE, OPTIONS")
                WebResponses.error(call, HttpStatusCode.MethodNotAllowed, "Method not allowed", "This HTTP method is not supported", fileManager)
                return
            }
            if (method == "OPTIONS") {
                call.response.headers.append("Allow", "GET, HEAD, POST, PUT, PATCH, DELETE, OPTIONS")
                WebResponses.respondBytes(call, ByteArray(0), io.ktor.http.ContentType.parse("text/plain; charset=utf-8"), HttpStatusCode.NoContent, "OPTIONS")
                return
            }
            if (cfg.proxy.enabled) {
                val route = proxyManager.match(info)
                if (route != null) {
                    proxyManager.handleHttp(call, info, route)
                    return
                }
            }
            if (info.decodedPath.lowercase(Locale.ROOT).endsWith(".php")) {
                phpHandler.handle(call, info, info.decodedPath)
                return
            }
            if (info.decodedPath == "/" || info.decodedPath.endsWith("/")) {
                val indexHtml = if (info.decodedPath == "/") "index.html" else info.decodedPath.removePrefix("/") + "index.html"
                val indexPhp = if (info.decodedPath == "/") "index.php" else info.decodedPath.removePrefix("/") + "index.php"
                if (!fileManager.exists(indexHtml) && fileManager.exists(indexPhp)) {
                    phpHandler.handle(call, info, "/$indexPhp")
                    return
                }
            }
            staticHandler.handle(call, info)
        } catch (e: CancellationException) {
            throw e
        } catch (e: Throwable) {
            log.error(LogCategory.WEB, "Request failed for ${info.method} ${info.decodedPath}: ${e.message}", e)
            runCatching {
                WebResponses.error(call, HttpStatusCode.InternalServerError, "Server error", "An unexpected error occurred while handling the request.", fileManager)
            }
        }
    }

    suspend fun handleWebSocket(session: DefaultWebSocketServerSession, call: ApplicationCall) {
        val cfg = configProvider()
        val localListener = isLocalListener(call, cfg)
        val info = ProxyHeaders.extract(call, cfg.reverseProxy, trustedProxiesProvider())
        try {
            val segments = info.decodedPath.split('/')
            if (info.decodedPath.contains('\\') || info.decodedPath.any { it.code < 0x20 } || segments.any { it == ".." }) {
                log.security("Blocked WebSocket path traversal attempt '${log.sanitize(info.decodedPath)}' from ${log.sanitize(info.clientIp)}")
                session.close(CloseReason(CloseReason.Codes.VIOLATED_POLICY, "Invalid path"))
                return
            }
            if (!info.hostHeaderValid) {
                session.close(CloseReason(CloseReason.Codes.VIOLATED_POLICY, "Malformed Host header"))
                return
            }
            val retryAfter = rateLimiter.check(
                "ws:${info.clientIp.lowercase(Locale.ROOT)}",
                cfg.security.rateLimitPerMinute,
                System.currentTimeMillis()
            )
            if (retryAfter != null) {
                session.close(CloseReason(CloseReason.Codes.TRY_AGAIN_LATER, "Rate limit exceeded"))
                return
            }
            when (val hostDecision = domainManager.evaluate(info, localListener)) {
                is HostDecision.Reject -> {
                    session.close(CloseReason(CloseReason.Codes.VIOLATED_POLICY, hostDecision.message.take(100)))
                    return
                }
                is HostDecision.Redirect -> {
                    session.close(CloseReason(CloseReason.Codes.VIOLATED_POLICY, "Use the canonical URL"))
                    return
                }
                HostDecision.Allowed -> Unit
            }
            if (!cfg.proxy.enabled) {
                session.close(CloseReason(CloseReason.Codes.NORMAL, "Reverse proxy is disabled"))
                return
            }
            proxyManager.proxyWebSocket(session, call, info)
        } catch (e: CancellationException) {
            throw e
        } catch (e: Throwable) {
            log.error(LogCategory.WEB, "WebSocket request failed for ${info.decodedPath}: ${e.message}", e)
            runCatching {
                session.close(CloseReason(CloseReason.Codes.INTERNAL_ERROR, "Proxy error"))
            }
        }
    }
}

/** Per-IP fixed-window request limiter for the public website. */
private class RequestRateLimiter {
    private data class Window(var start: Long, var count: Int)

    private val windows = ConcurrentHashMap<String, Window>()
    private val lastCleanup = AtomicLong(0L)

    fun check(key: String, limit: Int, now: Long): Long? {
        cleanupIfNeeded(now)
        if (limit <= 0) return null
        val window = windows.compute(key) { _, existing ->
            if (existing == null || now - existing.start >= 60_000L) Window(now, 0) else existing
        } ?: return null
        synchronized(window) {
            window.count++
            if (window.count > limit) {
                val remaining = 60_000L - (now - window.start)
                return ((remaining + 999L) / 1000L).coerceAtLeast(1L)
            }
        }
        return null
    }

    private fun cleanupIfNeeded(now: Long) {
        val last = lastCleanup.get()
        if (now - last < 120_000L) return
        if (!lastCleanup.compareAndSet(last, now)) return
        val stale = windows.entries.filter { now - it.value.start > 120_000L }.map { it.key }
        stale.forEach { windows.remove(it) }
    }
}
