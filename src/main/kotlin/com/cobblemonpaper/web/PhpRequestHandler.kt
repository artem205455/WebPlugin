package com.cobblemonpaper.web

import com.cobblemonpaper.core.DirectoryLayout
import com.cobblemonpaper.core.LogCategory
import com.cobblemonpaper.core.LogManager
import io.ktor.client.HttpClient
import io.ktor.client.plugins.timeout
import io.ktor.client.request.header
import io.ktor.client.request.request
import io.ktor.client.request.setBody
import io.ktor.client.statement.bodyAsBytes
import io.ktor.http.ContentType
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpMethod
import io.ktor.http.HttpStatusCode
import io.ktor.http.contentType
import io.ktor.server.application.ApplicationCall
import io.ktor.server.request.contentLength
import io.ktor.server.request.httpMethod
import io.ktor.server.request.httpVersion
import io.ktor.server.request.receive
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.nio.file.Files
import java.nio.file.Path
import java.util.concurrent.atomic.AtomicLong
import kotlin.math.max

/**
 * Executes .php files through the managed PHP runtime. FastCGI is the preferred
 * path; a managed `php -S` loopback process is the fallback when only the PHP
 * CLI binary exists. No PHP code is interpreted in Java.
 */
class PhpRequestHandler(
    private val configProvider: () -> WebConfig,
    private val log: LogManager,
    private val fileManager: WebsiteFileManager,
    private val phpManager: PhpRuntimeManager,
    private val httpClient: HttpClient,
    private val layout: DirectoryLayout,
    private val serverSoftware: String
) {
    private val lastUnavailableLogAt = AtomicLong(0L)

    suspend fun handle(call: ApplicationCall, info: RequestInfo, requestPath: String) {
        val cfg = configProvider()
        if (!cfg.php.enabled) {
            WebResponses.error(
                call, WebResponses.httpStatus(503), "PHP is disabled",
                "PHP support is disabled in web.yml. Enable web.php.enabled to run .php pages. HTML, CSS and JavaScript hosting is unaffected.",
                fileManager
            )
            return
        }
        val normalized = try {
            PathSecurity.normalizeRelative(requestPath)
        } catch (_: PathTraversalException) {
            WebResponses.error(call, HttpStatusCode.Forbidden, "Forbidden", "Invalid file path", fileManager)
            return
        }
        if (normalized.isEmpty() || !normalized.lowercase().endsWith(".php")) {
            WebResponses.error(call, HttpStatusCode.NotFound, "Not found", "The requested PHP page was not found", fileManager)
            return
        }
        val script: Path = try {
            fileManager.resolveSafe(normalized)
        } catch (_: PathTraversalException) {
            WebResponses.error(call, HttpStatusCode.Forbidden, "Forbidden", "Invalid file path", fileManager)
            return
        }
        if (!Files.isRegularFile(script)) {
            WebResponses.error(call, HttpStatusCode.NotFound, "Not found", "The requested PHP page was not found", fileManager)
            log.debug(LogCategory.PHP, "PHP file not found: $normalized")
            return
        }
        val status = phpManager.status()
        if (!status.available) {
            val now = System.currentTimeMillis()
            val last = lastUnavailableLogAt.get()
            if (now - last > 60_000L && lastUnavailableLogAt.compareAndSet(last, now)) {
                log.warn(
                    LogCategory.PHP,
                    "A .php request arrived while PHP is unavailable (${status.state}: ${status.lastError ?: "not ready"}). " +
                        "Static HTML/CSS/JS hosting is still working."
                )
            }
            val instructions = status.instructions ?: PhpRuntimeManager.PHP_INSTRUCTIONS
            WebResponses.error(
                call, WebResponses.httpStatus(503), "PHP runtime unavailable",
                "PHP execution is unavailable right now (${status.lastError ?: status.state.name}). $instructions",
                fileManager
            )
            return
        }

        val limit = minOf(cfg.php.maxBodyBytes, cfg.security.maxRequestSizeBytes)
        val contentLength = call.request.contentLength()
        if (contentLength != null && contentLength > limit) {
            WebResponses.error(call, WebResponses.httpStatus(413), "Payload too large", "The request body exceeds the configured PHP limit", fileManager)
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
            WebResponses.error(call, HttpStatusCode.BadRequest, "Bad request", "The request body could not be read", fileManager)
            return
        }
        if (body.size.toLong() > limit) {
            WebResponses.error(call, WebResponses.httpStatus(413), "Payload too large", "The request body exceeds the configured PHP limit", fileManager)
            return
        }

        val params = buildParams(call, info, cfg, script, normalized, body.size)
        val response = try {
            if (status.mode == "fastcgi") {
                withContext(Dispatchers.IO) {
                    phpManager.executeFastCgi(params, body, cfg.php.timeoutSeconds, 16L * 1024L * 1024L)
                }
            } else {
                executeBuiltin(call, info, cfg, body)
            }
        } catch (e: PhpException) {
            log.error(LogCategory.PHP, "PHP request failed for $normalized: ${e.message}", e)
            WebResponses.error(
                call, HttpStatusCode.InternalServerError, "PHP execution failed",
                "The PHP runtime could not complete this request. Check logs/php.log and logs/errors.log.",
                fileManager
            )
            return
        } catch (e: Throwable) {
            log.error(LogCategory.PHP, "Unexpected PHP request failure for $normalized: ${e.message}", e)
            WebResponses.error(
                call, HttpStatusCode.InternalServerError, "PHP execution failed",
                "The PHP runtime could not complete this request. Check logs/php.log and logs/errors.log.",
                fileManager
            )
            return
        }
        sendPhpResponse(call, info, response)
        log.debug(LogCategory.PHP, "PHP ${info.method} $normalized -> ${response.status} (${response.body.size} bytes)")
    }

    private fun buildParams(
        call: ApplicationCall,
        info: RequestInfo,
        cfg: WebConfig,
        script: Path,
        normalized: String,
        bodySize: Int
    ): Map<String, String> {
        val params = LinkedHashMap<String, String>()
        val scriptName = "/$normalized"
        val requestUri = info.rawPath + if (info.rawQuery.isNotEmpty()) "?${info.rawQuery}" else ""
        params["GATEWAY_INTERFACE"] = "CGI/1.1"
        params["REDIRECT_STATUS"] = "1"
        params["REQUEST_METHOD"] = info.method
        params["REQUEST_URI"] = requestUri
        params["QUERY_STRING"] = info.rawQuery
        params["SCRIPT_FILENAME"] = script.toAbsolutePath().toString()
        params["SCRIPT_NAME"] = scriptName
        params["PHP_SELF"] = scriptName
        params["DOCUMENT_ROOT"] = fileManager.rootPath.toString()
        params["SERVER_PROTOCOL"] = runCatching { call.request.httpVersion }.getOrDefault("HTTP/1.1")
        params["SERVER_SOFTWARE"] = serverSoftware
        params["SERVER_NAME"] = info.host
        params["SERVER_PORT"] = info.port.toString()
        params["SERVER_ADDR"] = runCatching { call.request.local.serverHost }.getOrDefault(info.host)
        params["REMOTE_ADDR"] = info.clientIp
        params["REMOTE_HOST"] = info.clientIp
        params["REQUEST_SCHEME"] = info.scheme
        params["HTTPS"] = if (info.secure) "on" else "off"
        params["HTTP_HOST"] = ProxyHeaders.authority(info)

        val contentTypeHeader = call.request.headers[HttpHeaders.ContentType]
        if (contentTypeHeader != null) params["CONTENT_TYPE"] = contentTypeHeader
        val method = info.method.uppercase()
        if (bodySize > 0 || method == "POST" || method == "PUT" || method == "PATCH") {
            params["CONTENT_LENGTH"] = bodySize.toString()
        }

        val hopByHop = setOf(
            "connection", "keep-alive", "proxy-authenticate", "proxy-authorization", "te", "trailer",
            "transfer-encoding", "upgrade", "content-length", "content-type", "host", "expect"
        )
        val forwardingHeaders = setOf("x-forwarded-for", "x-forwarded-proto", "x-forwarded-host", "forwarded", "x-real-ip")
        for (rawName in call.request.headers.names()) {
            val lower = rawName.lowercase()
            if (lower in hopByHop) continue
            if (lower in forwardingHeaders && !info.forwardedHeadersTrusted) continue
            if (lower.startsWith("sec-websocket")) continue
            val envName = "HTTP_" + lower.uppercase().replace('-', '_')
            if (!Regex("^[A-Z0-9_]{1,120}$").matches(envName)) continue
            val value = (call.request.headers.getAll(rawName) ?: emptyList())
                .joinToString(", ").replace("\r", " ").replace("\n", " ").take(4096)
            params[envName] = value
        }
        if (!info.forwardedHeadersTrusted) {
            params.remove("HTTP_X_FORWARDED_FOR")
            params.remove("HTTP_X_FORWARDED_PROTO")
            params.remove("HTTP_X_FORWARDED_HOST")
            params.remove("HTTP_FORWARDED")
            params.remove("HTTP_X_REAL_IP")
        }
        return params
    }

    private suspend fun executeBuiltin(
        call: ApplicationCall,
        info: RequestInfo,
        cfg: WebConfig,
        body: ByteArray
    ): PhpResponse {
        val port = phpManager.currentPort()
        if (port <= 0) throw PhpException("PHP built-in server port is not available")
        val query = if (info.rawQuery.isNotEmpty()) "?${info.rawQuery}" else ""
        val url = "http://127.0.0.1:$port${info.rawPath}$query"
        val requestHeaders = LinkedHashMap<String, String>()
        val hopByHop = setOf(
            "connection", "keep-alive", "proxy-authenticate", "proxy-authorization", "te", "trailer",
            "transfer-encoding", "upgrade", "content-length", "host", "accept-encoding", "expect"
        )
        val forwardingHeaders = setOf("x-forwarded-for", "x-forwarded-proto", "x-forwarded-host", "forwarded", "x-real-ip")
        for (name in call.request.headers.names()) {
            val lower = name.lowercase()
            if (lower in hopByHop) continue
            if (lower in forwardingHeaders) continue
            if (lower == "content-type") continue
            val value = (call.request.headers.getAll(name) ?: emptyList())
                .joinToString(", ").replace("\r", " ").replace("\n", " ").take(4096)
            requestHeaders[name] = value
        }
        val contentTypeRaw = call.request.headers[HttpHeaders.ContentType]
        val response = try {
            httpClient.request(url) {
                method = HttpMethod.parse(info.method)
                timeout {
                    requestTimeoutMillis = cfg.php.timeoutSeconds.coerceIn(1L, 300L) * 1000L
                    connectTimeoutMillis = 3000L
                    socketTimeoutMillis = cfg.php.timeoutSeconds.coerceIn(1L, 300L) * 1000L
                }
                for ((name, value) in requestHeaders) header(name, value)
                header(HttpHeaders.Host, ProxyHeaders.authority(info))
                header("X-Forwarded-For", info.clientIp)
                header("X-Forwarded-Proto", info.scheme)
                header("X-Forwarded-Host", info.host)
                header("X-Real-IP", info.clientIp)
                if (contentTypeRaw != null) {
                    val ct = try { ContentType.parse(contentTypeRaw) } catch (_: Throwable) { null }
                    if (ct != null) contentType(ct)
                }
                if (body.isNotEmpty()) setBody(body)
            }
        } catch (e: Throwable) {
            throw PhpException("PHP built-in server request failed: ${e.message ?: e.javaClass.simpleName}", e)
        }
        val bytes = response.bodyAsBytes()
        val headers = ArrayList<Pair<String, String>>()
        for (name in response.headers.names()) {
            for (value in response.headers.getAll(name) ?: emptyList()) headers += name to value
        }
        return PhpResponse(response.status.value, headers, bytes)
    }

    private suspend fun sendPhpResponse(call: ApplicationCall, info: RequestInfo, php: PhpResponse) {
        val status = WebResponses.httpStatus(php.status)
        val hopByHop = setOf(
            "connection", "keep-alive", "proxy-authenticate", "proxy-authorization", "te", "trailer",
            "transfer-encoding", "upgrade", "content-length"
        )
        var contentType: ContentType? = null
        val headerNames = HashSet<String>()
        for ((name, value) in php.headers) {
            val lower = name.lowercase()
            if (lower == "status") continue
            if (lower in hopByHop) continue
            if (lower == "content-type") {
                if (contentType == null) contentType = WebResponses.parseContentType(value)
                continue
            }
            if (!name.matches(Regex("^[!#$%&'*+.^_`|~0-9A-Za-z-]{1,100}$"))) continue
            if (value.any { it == '\r' || it == '\n' }) continue
            call.response.headers.append(name, value.take(8192))
            headerNames += lower
        }
        val ct = contentType ?: ContentType.parse("text/html; charset=UTF-8")
        if ("x-content-type-options" !in headerNames) {
            call.response.headers.append("X-Content-Type-Options", "nosniff")
        }
        if ("referrer-policy" !in headerNames) {
            call.response.headers.append("Referrer-Policy", "strict-origin-when-cross-origin")
        }
        call.response.headers.append("X-Powered-By", "CobblemonPaper")
        WebResponses.respondBytes(call, php.body, ct, status, info.method)
    }
}
