package com.cobblemonpaper.web

import com.cobblemonpaper.core.LogCategory
import com.cobblemonpaper.core.LogManager
import io.ktor.client.HttpClient
import io.ktor.client.plugins.timeout
import io.ktor.client.plugins.websocket.DefaultClientWebSocketSession
import io.ktor.client.plugins.websocket.webSocket
import io.ktor.client.request.header
import io.ktor.client.request.prepareGet
import io.ktor.client.request.request
import io.ktor.client.request.setBody
import io.ktor.client.statement.bodyAsBytes
import io.ktor.http.ContentType
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpMethod
import io.ktor.http.HttpStatusCode
import io.ktor.http.contentType
import io.ktor.server.application.ApplicationCall
import io.ktor.server.request.*
import io.ktor.server.websocket.DefaultWebSocketServerSession
import io.ktor.websocket.Frame
import io.ktor.websocket.close
import io.ktor.websocket.readBytes
import io.ktor.websocket.readText
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.launch
import kotlinx.coroutines.joinAll
import kotlinx.coroutines.runBlocking
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.Executors
import java.util.concurrent.ScheduledExecutorService
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean

data class UpstreamHealth(
    val route: String,
    val upstream: String,
    val healthy: Boolean,
    val lastStatus: Int?,
    val lastCheckAt: Long,
    val latencyMs: Long?,
    val lastError: String?
)

/**
 * Embedded reverse proxy: host + path routing, streaming HTTP forwarding,
 * WebSocket bridging, forwarded headers, pooling/timeouts through Ktor CIO and
 * configurable upstream health checks. No external nginx/caddy is required.
 */
class ReverseProxyManager(
    private val configProvider: () -> WebConfig,
    private val log: LogManager,
    private val httpClient: HttpClient
) {
    private data class HealthState(
        var healthy: Boolean = true,
        var lastStatus: Int? = null,
        var lastCheckAt: Long = 0L,
        var latencyMs: Long? = null,
        var lastError: String? = null,
        var consecutiveFailures: Int = 0
    )

    private val health = ConcurrentHashMap<String, HealthState>()
    @Volatile private var scheduler: ScheduledExecutorService? = null
    private val running = AtomicBoolean(false)

    fun start() {
        if (!running.compareAndSet(false, true)) return
        val exec = Executors.newSingleThreadScheduledExecutor { r ->
            Thread(r, "CobblemonPaper-ProxyHealth").apply { isDaemon = true }
        }
        scheduler = exec
        exec.scheduleWithFixedDelay({ healthTick() }, 5L, 5L, TimeUnit.SECONDS)
    }

    fun stop() {
        running.set(false)
        try { scheduler?.shutdownNow() } catch (_: Throwable) {}
        scheduler = null
    }

    fun match(info: RequestInfo): ProxyRouteConfig? {
        val cfg = configProvider()
        if (!cfg.proxy.enabled) return null
        return cfg.proxy.routes
            .filter { it.host.equals(info.host, true) }
            .filter { route ->
                val prefix = route.pathPrefix.trimEnd('/').ifEmpty { "/" }
                prefix == "/" || info.decodedPath == prefix || info.decodedPath.startsWith("$prefix/")
            }
            .maxByOrNull { it.pathPrefix.trimEnd('/').length }
    }

    fun targetPath(info: RequestInfo, route: ProxyRouteConfig): String {
        val prefix = route.pathPrefix
        val raw = info.rawPath.ifEmpty { "/" }
        val stripped = if (route.stripPrefix && prefix != "/" && raw.startsWith(prefix)) {
            raw.removePrefix(prefix).ifEmpty { "/" }
        } else raw
        return if (stripped.startsWith("/")) stripped else "/$stripped"
    }

    fun targetUrl(info: RequestInfo, route: ProxyRouteConfig): String {
        val path = targetPath(info, route)
        val query = if (info.rawQuery.isNotEmpty()) "?${info.rawQuery}" else ""
        return route.upstream.trimEnd('/') + path + query
    }

    suspend fun handleHttp(call: ApplicationCall, info: RequestInfo, route: ProxyRouteConfig) {
        val cfg = configProvider()
        val limit = minOf(cfg.proxy.maxBodyBytes, cfg.security.maxRequestSizeBytes)
        val contentLength = call.request.contentLength()
        if (contentLength != null && contentLength > limit) {
            WebResponses.error(call, WebResponses.httpStatus(413), "Payload too large", "The proxied request body is too large", null)
            return
        }
        val method = info.method.uppercase()
        val mayHaveBody = when (method) {
            "POST", "PUT", "PATCH" -> contentLength == null || contentLength > 0L
            "DELETE" -> contentLength != null && contentLength > 0L
            else -> contentLength != null && contentLength > 0L
        }
        val body = if (!mayHaveBody) ByteArray(0) else try {
            call.receive<ByteArray>()
        } catch (e: Exception) {
            WebResponses.error(call, HttpStatusCode.BadRequest, "Bad request", "The request body could not be read", null)
            return
        }
        if (body.size.toLong() > limit) {
            WebResponses.error(call, WebResponses.httpStatus(413), "Payload too large", "The proxied request body is too large", null)
            return
        }
        val url = targetUrl(info, route)
        val hopByHop = setOf(
            "connection", "keep-alive", "proxy-authenticate", "proxy-authorization", "te", "trailer",
            "transfer-encoding", "upgrade", "content-length", "host", "content-type"
        )
        val forwardingHeaders = setOf(
            "x-forwarded-for", "x-forwarded-proto", "x-forwarded-host", "x-forwarded-port",
            "x-real-ip", "forwarded"
        )
        val requestHeaders = LinkedHashMap<String, String>()
        for (name in call.request.headers.names()) {
            val lower = name.lowercase()
            if (lower in hopByHop) continue
            if (lower in forwardingHeaders) continue
            if (lower.startsWith("sec-websocket")) continue
            val value = (call.request.headers.getAll(name) ?: emptyList())
                .joinToString(", ").replace("\r", " ").replace("\n", " ").take(8192)
            requestHeaders[name] = value
        }
        val contentTypeRaw = call.request.headers[HttpHeaders.ContentType]
        val response = try {
            httpClient.request(url) {
                this.method = HttpMethod.parse(method)
                timeout {
                    requestTimeoutMillis = cfg.proxy.requestTimeoutSeconds * 1000L
                    connectTimeoutMillis = cfg.proxy.connectTimeoutSeconds * 1000L
                    socketTimeoutMillis = cfg.proxy.requestTimeoutSeconds * 1000L
                }
                for ((name, value) in requestHeaders) header(name, value)
                if (route.preserveHost) {
                    header(HttpHeaders.Host, ProxyHeaders.authority(info))
                }
                header("X-Forwarded-For", info.clientIp)
                header("X-Forwarded-Proto", info.scheme)
                header("X-Forwarded-Host", info.host)
                header("X-Forwarded-Port", info.port.toString())
                header("X-Real-IP", info.clientIp)
                val forwardedFor = if (info.clientIp.contains(':')) "for=\"[${info.clientIp}]\"" else "for=${info.clientIp}"
                header("Forwarded", "$forwardedFor;proto=${info.scheme};host=${info.host}")
                if (contentTypeRaw != null) {
                    val ct = try { ContentType.parse(contentTypeRaw) } catch (_: Throwable) { null }
                    if (ct != null) contentType(ct)
                }
                if (body.isNotEmpty()) setBody(body)
                else if (method == "POST" || method == "PUT" || method == "PATCH") setBody(ByteArray(0))
            }
        } catch (e: Throwable) {
            log.error(LogCategory.WEB, "Proxy request to ${route.upstream} failed: ${e.message}", e)
            WebResponses.error(call, WebResponses.httpStatus(502), "Bad gateway", "The upstream server could not be reached", null)
            return
        }
        val upstreamLength = response.headers[HttpHeaders.ContentLength]?.toLongOrNull()
        if (upstreamLength != null && upstreamLength > 64L * 1024L * 1024L) {
            WebResponses.error(call, WebResponses.httpStatus(502), "Bad gateway", "The upstream response is too large to proxy", null)
            return
        }
        val bytes = try {
            response.bodyAsBytes()
        } catch (e: Throwable) {
            log.error(LogCategory.WEB, "Failed to read upstream response from ${route.upstream}: ${e.message}", e)
            WebResponses.error(call, WebResponses.httpStatus(502), "Bad gateway", "The upstream response could not be read", null)
            return
        }
        val responseType = WebResponses.parseContentType(response.headers[HttpHeaders.ContentType], ContentType.parse("application/octet-stream"))
        val status = WebResponses.httpStatus(response.status.value)
        val responseHopByHop = hopByHop + setOf("content-encoding")
        val headerNames = HashSet<String>()
        for (name in response.headers.names()) {
            val lower = name.lowercase()
            if (lower in responseHopByHop) continue
            if (lower == "content-type") continue
            for (value in response.headers.getAll(name) ?: emptyList()) {
                if (!name.matches(Regex("^[!#$%&'*+.^_`|~0-9A-Za-z-]{1,100}$"))) continue
                if (value.any { it == '\r' || it == '\n' }) continue
                call.response.headers.append(name, value.take(8192))
                headerNames += lower
            }
        }
        if ("content-encoding" in response.headers.names().map { it.lowercase() }) {
            val encoding = response.headers[HttpHeaders.ContentEncoding]
            if (!encoding.isNullOrBlank()) call.response.headers.append(HttpHeaders.ContentEncoding, encoding.take(64))
        }
        if ("x-content-type-options" !in headerNames) call.response.headers.append("X-Content-Type-Options", "nosniff")
        WebResponses.respondBytes(call, bytes, responseType, status, method)
        log.debug(LogCategory.WEB, "Proxied $method ${info.decodedPath} -> ${route.upstream} (${response.status.value}, ${bytes.size} bytes)")
    }

    suspend fun proxyWebSocket(session: DefaultWebSocketServerSession, call: ApplicationCall, info: RequestInfo) {
        val cfg = configProvider()
        if (!cfg.proxy.enabled) {
            session.close(io.ktor.websocket.CloseReason(io.ktor.websocket.CloseReason.Codes.NORMAL, "Reverse proxy is disabled"))
            return
        }
        val route = match(info) ?: run {
            session.close(io.ktor.websocket.CloseReason(io.ktor.websocket.CloseReason.Codes.NORMAL, "No upstream route"))
            return
        }
        if (!route.websocket) {
            session.close(io.ktor.websocket.CloseReason(io.ktor.websocket.CloseReason.Codes.VIOLATED_POLICY, "WebSocket proxying is disabled for this route"))
            return
        }
        val httpUrl = targetUrl(info, route)
        val wsUrl = if (httpUrl.startsWith("https://")) "wss://" + httpUrl.removePrefix("https://")
        else if (httpUrl.startsWith("http://")) "ws://" + httpUrl.removePrefix("http://")
        else httpUrl
        val hopByHop = setOf(
            "connection", "keep-alive", "proxy-authenticate", "proxy-authorization", "te", "trailer",
            "transfer-encoding", "upgrade", "host", "content-length", "sec-websocket-key", "sec-websocket-version",
            "sec-websocket-extensions", "sec-websocket-protocol"
        )
        val wsForwarding = setOf("x-forwarded-for", "x-forwarded-proto", "x-forwarded-host", "x-forwarded-port", "x-real-ip", "forwarded")
        val wsHeaders = LinkedHashMap<String, String>()
        for (name in call.request.headers.names()) {
            val lower = name.lowercase()
            if (lower in hopByHop || lower.startsWith("sec-websocket")) continue
            if (lower in wsForwarding) continue
            val value = (call.request.headers.getAll(name) ?: emptyList())
                .joinToString(", ").replace("\r", " ").replace("\n", " ").take(8192)
            wsHeaders[name] = value
        }
        try {
            httpClient.webSocket(urlString = wsUrl, request = {
                timeout {
                    connectTimeoutMillis = cfg.proxy.connectTimeoutSeconds * 1000L
                    socketTimeoutMillis = 0L
                    requestTimeoutMillis = 0L
                }
                for ((name, value) in wsHeaders) header(name, value)
                header("X-Forwarded-For", info.clientIp)
                header("X-Forwarded-Proto", info.scheme)
                header("X-Forwarded-Host", info.host)
                header("X-Real-IP", info.clientIp)
            }) {
                bridgeWebSocket(session, this)
            }
        } catch (e: Throwable) {
            if (running.get()) {
                log.warn(LogCategory.WEB, "WebSocket proxy to ${route.upstream} closed or failed: ${e.message}")
            }
            runCatching {
                session.close(io.ktor.websocket.CloseReason(io.ktor.websocket.CloseReason.Codes.TRY_AGAIN_LATER, "Upstream unavailable"))
            }
        }
    }

    private suspend fun bridgeWebSocket(
        server: DefaultWebSocketServerSession,
        upstream: DefaultClientWebSocketSession
    ) = coroutineScope {
        val a = launch {
            try {
                for (frame in server.incoming) {
                    when (frame) {
                        is Frame.Text -> upstream.send(Frame.Text(frame.readText()))
                        is Frame.Binary -> upstream.send(Frame.Binary(true, frame.readBytes()))
                        else -> Unit
                    }
                }
            } catch (_: Throwable) {
            } finally {
                runCatching { upstream.close(io.ktor.websocket.CloseReason(io.ktor.websocket.CloseReason.Codes.NORMAL, "")) }
            }
        }
        val b = launch {
            try {
                for (frame in upstream.incoming) {
                    when (frame) {
                        is Frame.Text -> server.send(Frame.Text(frame.readText()))
                        is Frame.Binary -> server.send(Frame.Binary(true, frame.readBytes()))
                        else -> Unit
                    }
                }
            } catch (_: Throwable) {
            } finally {
                runCatching { server.close(io.ktor.websocket.CloseReason(io.ktor.websocket.CloseReason.Codes.NORMAL, "")) }
            }
        }
        joinAll(a, b)
    }

    fun healthSnapshot(): List<UpstreamHealth> {
        val cfg = configProvider()
        return cfg.proxy.routes.map { route ->
            val key = route.upstream
            val state = health[key]
            UpstreamHealth(
                route = "${route.host}${route.pathPrefix}",
                upstream = route.upstream,
                healthy = state?.healthy ?: true,
                lastStatus = state?.lastStatus,
                lastCheckAt = state?.lastCheckAt ?: 0L,
                latencyMs = state?.latencyMs,
                lastError = state?.lastError
            )
        }
    }

    private fun healthTick() {
        if (!running.get()) return
        try {
            val cfg = configProvider()
            if (!cfg.proxy.enabled || cfg.proxy.routes.isEmpty()) return
            val now = System.currentTimeMillis()
            val interval = cfg.proxy.healthCheckIntervalSeconds * 1000L
            for (route in cfg.proxy.routes) {
                val state = health.computeIfAbsent(route.upstream) { HealthState() }
                synchronized(state) {
                    if (now - state.lastCheckAt < interval) return@synchronized
                    state.lastCheckAt = now
                }
                checkUpstream(route, state, cfg, now)
            }
        } catch (e: Throwable) {
            log.warn(LogCategory.WEB, "Reverse proxy health check error: ${e.message}")
        }
    }

    private fun checkUpstream(route: ProxyRouteConfig, state: HealthState, cfg: WebConfig, now: Long) {
        val url = route.upstream
        val started = System.nanoTime()
        try {
            runBlocking {
                httpClient.prepareGet(url) {
                    timeout {
                        requestTimeoutMillis = cfg.proxy.healthCheckIntervalSeconds.coerceAtMost(10L) * 1000L
                        connectTimeoutMillis = cfg.proxy.connectTimeoutSeconds * 1000L
                        socketTimeoutMillis = 10_000L
                    }
                }.execute { response ->
                    val latency = (System.nanoTime() - started) / 1_000_000L
                    val healthy = response.status.value < 500
                    val changed = synchronized(state) {
                        val previous = state.healthy
                        state.healthy = healthy
                        state.lastStatus = response.status.value
                        state.latencyMs = latency
                        state.lastError = if (healthy) null else "HTTP ${response.status.value}"
                        state.consecutiveFailures = if (healthy) 0 else state.consecutiveFailures + 1
                        previous != healthy
                    }
                    if (changed) {
                        if (healthy) log.info(LogCategory.WEB, "Upstream ${route.host}${route.pathPrefix} recovered (HTTP ${response.status.value})")
                        else log.warn(LogCategory.WEB, "Upstream ${route.host}${route.pathPrefix} unhealthy: HTTP ${response.status.value}")
                    }
                }
            }
        } catch (e: Throwable) {
            val latency = (System.nanoTime() - started) / 1_000_000L
            val changed = synchronized(state) {
                val previous = state.healthy
                state.healthy = false
                state.lastStatus = null
                state.latencyMs = latency
                state.lastError = log.sanitize(e.message ?: e.javaClass.simpleName).take(300)
                state.consecutiveFailures++
                previous
            }
            if (changed) {
                log.warn(LogCategory.WEB, "Upstream ${route.host}${route.pathPrefix} is unreachable: ${state.lastError}")
            }
        }
    }
}
