package com.cobblemonpaper.web

import com.cobblemonpaper.core.LogCategory
import com.cobblemonpaper.core.LogManager
import io.ktor.http.HttpHeaders
import io.ktor.server.application.*
import io.ktor.server.plugins.*
import io.ktor.server.request.*
import java.net.InetAddress
import java.net.URLDecoder
import java.nio.charset.StandardCharsets

data class RequestInfo(
    val remoteSocketIp: String,
    val clientIp: String,
    val scheme: String,
    val host: String,
    val port: Int,
    val secure: Boolean,
    val rawPath: String,
    val decodedPath: String,
    val rawQuery: String,
    val method: String,
    val forwardedHeadersTrusted: Boolean,
    val hostHeaderValid: Boolean
) {
    val defaultPort: Int get() = if (scheme == "https") 443 else 80
}

/** Parses trusted proxy entries (IP or CIDR). Hostnames are never resolved. */
class TrustedProxies(entries: List<String>, private val log: LogManager) {
    private data class Cidr(val address: ByteArray, val prefix: Int) {
        fun matches(candidate: ByteArray): Boolean {
            val normalized = normalizeMapped(candidate)
            val own = normalizeMapped(address)
            if (normalized.size != own.size) return false
            var bits = prefix.coerceAtMost(normalized.size * 8)
            var index = 0
            while (bits >= 8) {
                if (normalized[index] != own[index]) return false
                index++
                bits -= 8
            }
            if (bits > 0) {
                val mask = (0xFF shl (8 - bits)) and 0xFF
                if ((normalized[index].toInt() and mask) != (own[index].toInt() and mask)) return false
            }
            return true
        }

        private fun normalizeMapped(bytes: ByteArray): ByteArray {
            if (bytes.size == 16) {
                var mapped = true
                for (i in 0 until 10) if (bytes[i].toInt() != 0) { mapped = false; break }
                if (mapped && bytes[10].toInt() == 0xFF.toByte().toInt() && bytes[11].toInt() == 0xFF.toByte().toInt()) {
                    return bytes.copyOfRange(12, 16)
                }
            }
            return bytes
        }
    }

    private val rawEntries: List<String> = entries.mapNotNull { entry ->
        if (parse(entry) != null) {
            entry
        } else {
            log.warn(LogCategory.SECURITY, "Ignoring invalid trusted proxy entry '${log.sanitize(entry)}'")
            null
        }
    }
    private val cidrs: List<Cidr> = rawEntries.mapNotNull { parse(it) }

    val size: Int get() = cidrs.size
    val entries: List<String> get() = rawEntries

    fun isTrusted(ip: String?): Boolean {
        if (ip.isNullOrBlank()) return false
        val bytes = parseIp(ip) ?: return false
        return cidrs.any { it.matches(bytes) }
    }

    private fun parse(entry: String): Cidr? {
        val trimmed = entry.trim()
        if (trimmed.isEmpty()) return null
        val parts = trimmed.split('/')
        if (parts.size > 2) return null
        val address = parseIp(parts[0]) ?: return null
        val maxPrefix = address.size * 8
        val prefix = if (parts.size == 2) {
            val value = parts[1].toIntOrNull() ?: return null
            if (value !in 0..maxPrefix) return null
            value
        } else maxPrefix
        return Cidr(address, prefix)
    }

    private fun parseIp(value: String): ByteArray? {
        var raw = value.trim()
        if (raw.startsWith("[") && raw.endsWith("]")) raw = raw.substring(1, raw.length - 1)
        if (raw.contains('%')) return null
        val isV4 = Regex("^\\d{1,3}(\\.\\d{1,3}){3}$").matches(raw)
        val isV6 = raw.contains(':') && Regex("^[0-9A-Fa-f:.]+$").matches(raw)
        if (!isV4 && !isV6) return null
        if (isV4 && raw.split('.').any { (it.toIntOrNull() ?: 256) !in 0..255 }) return null
        return try {
            InetAddress.getByName(raw).address
        } catch (_: Exception) {
            null
        }
    }
}

object ProxyHeaders {
    fun extract(call: ApplicationCall, config: ReverseProxyConfig, trusted: TrustedProxies): RequestInfo {
        val local = call.request.local
        val remoteIp = normalizeIp(local.remoteHost)
        val localScheme = local.scheme.lowercase().ifBlank { "http" }
        val localHost = local.serverHost.lowercase()
        val localPort = local.serverPort

        val hostHeader = call.request.headers[HttpHeaders.Host]
        val parsedHost = parseHostHeader(hostHeader)
        val hostHeaderValid = hostHeader == null || parsedHost != null
        var scheme = localScheme
        var host = parsedHost?.first?.lowercase() ?: localHost
        var portExplicit = parsedHost?.second != null
        var port = parsedHost?.second ?: defaultPort(scheme)
        var clientIp = remoteIp
        var forwardedUsed = false

        val trust = config.trustForwardedHeaders && trusted.isTrusted(remoteIp)
        if (trust) {
            val forwarded = call.request.headers["Forwarded"]
            if (forwarded != null) {
                val resolved = parseForwardedChain(forwarded, trusted)
                if (resolved != null) {
                    forwardedUsed = true
                    resolved.clientIp?.let { clientIp = it }
                    resolved.proto?.takeIf { it == "http" || it == "https" }?.let { scheme = it }
                    resolved.host?.let { h ->
                        val parsedForwardedHost = parseHostHeader(h)
                        if (parsedForwardedHost != null) {
                            host = parsedForwardedHost.first.lowercase()
                            portExplicit = parsedForwardedHost.second != null
                            port = parsedForwardedHost.second ?: defaultPort(scheme)
                        }
                    }
                }
            }
            val xff = call.request.headers["X-Forwarded-For"]
            if (xff != null) {
                val candidate = clientFromXff(xff, trusted)
                if (candidate != null) {
                    clientIp = candidate
                    forwardedUsed = true
                }
            }
            val xfp = call.request.headers["X-Forwarded-Proto"]?.substringBefore(',')?.trim()?.lowercase()
            if (xfp == "http" || xfp == "https") {
                scheme = xfp
                forwardedUsed = true
                if (!portExplicit) port = defaultPort(scheme)
            }
            val xfh = call.request.headers["X-Forwarded-Host"]?.substringBefore(',')?.trim()
            val parsedXfh = parseHostHeader(xfh)
            if (parsedXfh != null) {
                host = parsedXfh.first.lowercase()
                portExplicit = parsedXfh.second != null
                port = parsedXfh.second ?: defaultPort(scheme)
                forwardedUsed = true
            }
        }

        val uri = call.request.uri
        val rawPath = uri.substringBefore('?').ifEmpty { "/" }
        val rawQuery = uri.substringAfter('?', "")
        val decodedPath = try {
            URLDecoder.decode(rawPath.replace("+", "%2B"), StandardCharsets.UTF_8)
        } catch (_: Exception) {
            rawPath
        }
        val method = call.request.httpMethod.value
        return RequestInfo(
            remoteSocketIp = remoteIp,
            clientIp = clientIp,
            scheme = scheme,
            host = host,
            port = if (port in 1..65535) port else defaultPort(scheme),
            secure = scheme == "https",
            rawPath = rawPath,
            decodedPath = decodedPath,
            rawQuery = rawQuery,
            method = method,
            forwardedHeadersTrusted = forwardedUsed,
            hostHeaderValid = hostHeaderValid
        )
    }

    private data class ForwardedElement(val clientIp: String?, val proto: String?, val host: String?, val isTrustedProxy: Boolean)

    private data class ForwardedResult(val clientIp: String?, val proto: String?, val host: String?)

    private fun parseForwardedChain(header: String, trusted: TrustedProxies): ForwardedResult? {
        val elements = splitHeaderList(header).mapNotNull { parseForwardedElement(it, trusted) }
        if (elements.isEmpty()) return null
        val chosen = elements.asReversed().firstOrNull { !it.isTrustedProxy } ?: elements.first()
        return ForwardedResult(chosen.clientIp, chosen.proto, chosen.host)
    }

    private fun parseForwardedElement(value: String, trusted: TrustedProxies): ForwardedElement? {
        var forValue: String? = null
        var proto: String? = null
        var host: String? = null
        for (part in value.split(';')) {
            val trimmed = part.trim()
            if (trimmed.isEmpty()) continue
            val eq = trimmed.indexOf('=')
            if (eq <= 0) continue
            val key = trimmed.substring(0, eq).trim().lowercase()
            var v = trimmed.substring(eq + 1).trim()
            if (v.startsWith("\"") && v.endsWith("\"") && v.length >= 2) v = v.substring(1, v.length - 1)
            when (key) {
                "for" -> forValue = v
                "proto" -> proto = v.lowercase()
                "host" -> host = v
            }
        }
        val ip = forValue?.let { parseForToken(it) }
        return ForwardedElement(
            clientIp = ip,
            proto = proto,
            host = host,
            isTrustedProxy = ip != null && trusted.isTrusted(ip)
        )
    }

    private fun clientFromXff(header: String, trusted: TrustedProxies): String? {
        val values = header.split(',').map { it.trim() }.filter { it.isNotEmpty() }
        if (values.isEmpty()) return null
        for (i in values.indices.reversed()) {
            val ip = parseForToken(values[i]) ?: continue
            if (!trusted.isTrusted(ip)) return ip
        }
        return parseForToken(values.first())
    }

    private fun parseForToken(token: String): String? {
        var value = token.trim()
        if (value.isEmpty() || value.startsWith("_") || value.equals("unknown", true)) return null
        if (value.startsWith("\"") && value.endsWith("\"") && value.length >= 2) value = value.substring(1, value.length - 1)
        if (value.startsWith("[")) {
            val end = value.indexOf(']')
            if (end > 0) {
                val inner = value.substring(1, end)
                return normalizeIp(inner).takeIf { isIpLiteral(it) }
            }
        }
        if (value.contains(':') && value.count { it == ':' } == 1) {
            val host = value.substringBefore(':')
            if (isIpLiteral(host)) return host
        }
        return normalizeIp(value).takeIf { isIpLiteral(it) }
    }

    fun normalizeIp(value: String): String {
        var raw = value.trim()
        if (raw.startsWith("[") && raw.endsWith("]")) raw = raw.substring(1, raw.length - 1)
        if (raw.contains('%')) raw = raw.substringBefore('%')
        return raw
    }

    fun isIpLiteral(value: String): Boolean {
        val isV4 = Regex("^\\d{1,3}(\\.\\d{1,3}){3}$").matches(value) &&
            value.split('.').all { (it.toIntOrNull() ?: 256) in 0..255 }
        val isV6 = value.contains(':') && Regex("^[0-9A-Fa-f:.]+$").matches(value)
        if (!isV4 && !isV6) return false
        return try {
            InetAddress.getByName(value)
            true
        } catch (_: Exception) {
            false
        }
    }

    fun splitHeaderList(value: String): List<String> {
        val result = ArrayList<String>()
        val current = StringBuilder()
        var quoted = false
        for (ch in value) {
            when {
                ch == '"' -> { quoted = !quoted; current.append(ch) }
                ch == ',' && !quoted -> { result += current.toString(); current.setLength(0) }
                else -> current.append(ch)
            }
        }
        if (current.isNotEmpty()) result += current.toString()
        return result
    }

    fun parseHostHeader(value: String?): Pair<String, Int?>? {
        if (value.isNullOrBlank()) return null
        val trimmed = value.trim()
        if (trimmed.any { it.code < 0x20 } || trimmed.length > 300) return null
        if (trimmed.startsWith("[")) {
            val end = trimmed.indexOf(']')
            if (end <= 1) return null
            val host = trimmed.substring(1, end).lowercase()
            if (!validHostToken(host)) return null
            val rest = trimmed.substring(end + 1)
            if (rest.isEmpty()) return host to null
            if (!rest.startsWith(":")) return null
            val port = rest.substring(1).toIntOrNull()?.takeIf { it in 1..65535 } ?: return null
            return host to port
        }
        val colons = trimmed.count { it == ':' }
        if (colons > 1) {
            val host = trimmed.lowercase()
            return if (validHostToken(host)) host to null else null
        }
        if (colons == 1) {
            val host = trimmed.substringBefore(':').lowercase()
            if (!validHostToken(host)) return null
            val port = trimmed.substringAfter(':').toIntOrNull()?.takeIf { it in 1..65535 } ?: return null
            return host to port
        }
        val host = trimmed.lowercase()
        return if (validHostToken(host)) host to null else null
    }

    private fun validHostToken(host: String): Boolean =
        host.isNotEmpty() && host.length <= 253 &&
            Regex("^[0-9A-Za-z._~:-]+$").matches(host)

    fun defaultPort(scheme: String): Int = if (scheme.equals("https", true)) 443 else 80

    fun authority(info: RequestInfo): String {
        val host = if (info.host.contains(':') && !info.host.startsWith("[")) "[${info.host}]" else info.host
        val port = if (info.port != info.defaultPort) ":${info.port}" else ""
        return host + port
    }

    fun hostBelongsTo(host: String, hosts: Collection<String>): Boolean {
        val h = host.lowercase().trimEnd('.')
        return hosts.any { it.trim().trimEnd('.').equals(h, true) }
    }
}
