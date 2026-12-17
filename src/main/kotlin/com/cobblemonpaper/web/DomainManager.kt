package com.cobblemonpaper.web

import com.cobblemonpaper.core.LogCategory
import com.cobblemonpaper.core.LogManager
import java.net.URI
import java.util.Locale

sealed class HostDecision {
    data object Allowed : HostDecision()
    data class Reject(val status: Int, val message: String) : HostDecision()
    data class Redirect(val location: String) : HostDecision()
}

class DomainManager(
    private val configProvider: () -> WebConfig,
    private val log: LogManager
) {
    fun evaluate(info: RequestInfo, localAccess: Boolean = false): HostDecision {
        val cfg = configProvider()
        val domain = cfg.domain
        if (!domain.enabled) return HostDecision.Allowed
        val host = info.host.trim().lowercase(Locale.ROOT).trimEnd('.')
        val allowed = allowedHosts(domain)
        if (!ProxyHeaders.hostBelongsTo(host, allowed)) {
            log.security("Rejected unexpected Host '${log.sanitize(host)}' from ${info.clientIp} (expected ${domain.hostname})")
            return HostDecision.Reject(421, "Misdirected request: unexpected Host header")
        }
        // Loopback access on the dedicated local listener must not be redirected
        // to the public canonical URL; Host validation above still applies.
        if (localAccess && domain.allowLocalhost && isLoopbackHost(host)) return HostDecision.Allowed
        if (!domain.redirectToCanonical || domain.canonicalUrl.isBlank()) return HostDecision.Allowed
        val canonical = try { URI(domain.canonicalUrl) } catch (_: Exception) { return HostDecision.Allowed }
        val canonicalScheme = canonical.scheme?.lowercase(Locale.ROOT) ?: return HostDecision.Allowed
        val canonicalHost = canonical.host?.lowercase(Locale.ROOT) ?: return HostDecision.Allowed
        val canonicalPort = if (canonical.port != -1) canonical.port else ProxyHeaders.defaultPort(canonicalScheme)
        val schemeMatches = info.scheme.equals(canonicalScheme, true)
        val hostMatches = info.host.trimEnd('.').equals(canonicalHost, true)
        val portMatches = info.port == canonicalPort
        if (schemeMatches && hostMatches && portMatches) return HostDecision.Allowed
        val base = domain.canonicalUrl.trimEnd('/')
        val query = if (info.rawQuery.isNotEmpty()) "?${info.rawQuery}" else ""
        val location = base + info.rawPath + query
        if (location.any { it == '\r' || it == '\n' }) {
            return HostDecision.Reject(400, "Invalid request path")
        }
        log.debug(LogCategory.WEB, "Canonical redirect to $location")
        return HostDecision.Redirect(location)
    }

    private fun isLoopbackHost(host: String): Boolean =
        host == "localhost" || host == "127.0.0.1" || host == "::1"

    fun allowedHosts(domain: DomainConfig): List<String> {
        val hosts = ArrayList<String>()
        if (domain.hostname.isNotBlank()) hosts += domain.hostname.lowercase(Locale.ROOT)
        domain.allowedHosts.forEach { hosts += it.lowercase(Locale.ROOT) }
        if (domain.allowLocalhost) {
            hosts += "localhost"
            hosts += "127.0.0.1"
            hosts += "::1"
        }
        return hosts.distinct()
    }

    fun canonicalHttpRedirect(info: RequestInfo): String? {
        val cfg = configProvider()
        if (!cfg.ssl.enabled || cfg.ssl.mode != "certificate" || !cfg.ssl.redirectHttpToHttps) return null
        if (info.secure) return null
        val query = if (info.rawQuery.isNotEmpty()) "?${info.rawQuery}" else ""
        if (cfg.domain.enabled && cfg.domain.canonicalUrl.isNotBlank()) {
            val canonical = cfg.domain.canonicalUrl.trimEnd('/')
            val location = canonical + info.rawPath + query
            if (location.any { it == '\r' || it == '\n' }) return null
            return location
        }
        val host = if (info.host.contains(':') && !info.host.startsWith("[")) "[${info.host}]" else info.host
        val portPart = if (cfg.publicListener.port != 443) ":${cfg.publicListener.port}" else ""
        return "https://$host$portPart${info.rawPath}$query"
    }
}
