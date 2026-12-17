package com.cobblemonpaper.web

import org.bukkit.configuration.ConfigurationSection
import java.net.URI

class WebConfigException(message: String) : RuntimeException(message)

data class ListenerConfig(
    val enabled: Boolean,
    val host: String,
    val port: Int
)

data class DomainConfig(
    val enabled: Boolean,
    val hostname: String,
    val canonicalUrl: String,
    val allowedHosts: List<String>,
    val redirectToCanonical: Boolean,
    val allowLocalhost: Boolean
)

data class SslConfig(
    val enabled: Boolean,
    val mode: String,
    val certificate: String,
    val privateKey: String,
    val redirectHttpToHttps: Boolean,
    val redirectPort: Int,
    val protocols: List<String>,
    val autoDetect: Boolean = true
)

data class ReverseProxyConfig(
    val trustForwardedHeaders: Boolean,
    val trustedProxies: List<String>
)

data class ProxyRouteConfig(
    val host: String,
    val pathPrefix: String,
    val upstream: String,
    val websocket: Boolean,
    val preserveHost: Boolean,
    val stripPrefix: Boolean
)

data class ProxyConfig(
    val enabled: Boolean,
    val healthCheckIntervalSeconds: Long,
    val connectTimeoutSeconds: Long,
    val requestTimeoutSeconds: Long,
    val maxBodyBytes: Long,
    val routes: List<ProxyRouteConfig>
)

data class PhpConfig(
    val enabled: Boolean,
    val executable: String,
    val autoDetect: Boolean,
    val mode: String,
    val cgiMode: String,
    val timeoutSeconds: Long,
    val memoryLimit: String,
    val maxExecutionTime: Int,
    val displayErrors: Boolean,
    val logErrors: Boolean,
    val workers: Int,
    val maxBodyBytes: Long
)

data class SecurityConfig(
    val rateLimitPerMinute: Int,
    val maxRequestSizeBytes: Long,
    val maxUploadSizeBytes: Long
)

data class StaticFilesConfig(
    val enabled: Boolean,
    val cache: Boolean,
    val gzip: Boolean,
    val cacheMaxAgeSeconds: Int,
    val gzipMinBytes: Int,
    val maxAgeHtmlSeconds: Int
)

data class WebConfig(
    val configVersion: Int,
    val enabled: Boolean,
    val localListener: ListenerConfig,
    val publicListener: ListenerConfig,
    val domain: DomainConfig,
    val ssl: SslConfig,
    val reverseProxy: ReverseProxyConfig,
    val proxy: ProxyConfig,
    val php: PhpConfig,
    val security: SecurityConfig,
    val staticFiles: StaticFilesConfig,
    val workerThreads: Int,
    val requestTimeoutSeconds: Long
) {
    /** Backward-compatible aliases for the public listener. */
    val host: String get() = publicListener.host
    val port: Int get() = publicListener.port
}

object WebConfigParser {
    private val hostnameRegex = Regex("^(?=.{1,253}$)([a-z0-9](?:[a-z0-9-]{0,61}[a-z0-9])?)(\\.[a-z0-9](?:[a-z0-9-]{0,61}[a-z0-9])?)*$")
    private val hostRegex = Regex("^[0-9A-Za-z:.\\-\\[\\]]{1,253}$")
    private val pathRegex = Regex("^/[A-Za-z0-9_\\-./~%]{0,200}$")

    fun parse(yaml: ConfigurationSection): WebConfig {
        val root = yaml.getConfigurationSection("web")
            ?: throw WebConfigException("web.yml is missing the 'web' section")
        val domain = root.getConfigurationSection("domain")
        val ssl = root.getConfigurationSection("ssl")
        val reverse = root.getConfigurationSection("reverse-proxy")
        val proxy = root.getConfigurationSection("proxy")
        val php = root.getConfigurationSection("php")
        val security = root.getConfigurationSection("security")
        val statics = root.getConfigurationSection("static-files")
        val server = yaml.getConfigurationSection("server")

        val enabled = root.getBoolean("enabled", true)
        val localSection = root.getConfigurationSection("local")
        val publicSection = root.getConfigurationSection("public")

        val localEnabled = localSection?.getBoolean("enabled", true) ?: true
        val localHost = (localSection?.getString("host", "127.0.0.1") ?: "127.0.0.1").trim()
        if (!hostRegex.matches(localHost)) throw WebConfigException("web.local.host '$localHost' is not a valid bind address")
        val localPort = localSection?.getInt("port", 8081) ?: 8081
        if (localPort !in 1..65535) throw WebConfigException("web.local.port must be between 1 and 65535")

        val publicEnabled = publicSection?.getBoolean("enabled", true) ?: true
        val publicHostRaw = when {
            publicSection?.contains("host") == true -> publicSection.getString("host", "0.0.0.0") ?: "0.0.0.0"
            root.contains("host") -> root.getString("host", "0.0.0.0") ?: "0.0.0.0"
            else -> "0.0.0.0"
        }
        val publicHost = publicHostRaw.trim()
        if (!hostRegex.matches(publicHost)) throw WebConfigException("web.public.host '$publicHost' is not a valid bind address")
        val publicPort = when {
            publicSection?.contains("port") == true -> publicSection.getInt("port", 8080)
            root.contains("port") -> root.getInt("port", 8080)
            else -> 8080
        }
        if (publicPort !in 1..65535) throw WebConfigException("web.public.port must be between 1 and 65535")

        if (enabled && !localEnabled && !publicEnabled) {
            throw WebConfigException("web.local.enabled and web.public.enabled cannot both be false while web.enabled is true")
        }
        if (localEnabled && publicEnabled && localPort == publicPort) {
            throw WebConfigException("web.local.port and web.public.port must differ when both listeners are enabled")
        }

        val domainEnabled = domain?.getBoolean("enabled", false) ?: false
        val hostname = (domain?.getString("hostname", "example.com") ?: "").trim().lowercase()
        if (domainEnabled && !validHostname(hostname)) {
            throw WebConfigException("web.domain.hostname '$hostname' is not a valid hostname")
        }
        val allowedHosts = (domain?.getStringList("allowed-hosts") ?: emptyList())
            .map { it.trim().lowercase() }
            .filter { it.isNotEmpty() }
        allowedHosts.forEach { if (!validHostname(it)) throw WebConfigException("web.domain.allowed-hosts contains invalid hostname '$it'") }
        val canonicalRaw = (domain?.getString("canonical-url", "") ?: "").trim()
        val sslEnabled = ssl?.getBoolean("enabled", false) ?: false
        val sslMode = (ssl?.getString("mode", "certificate") ?: "certificate").trim().lowercase()
        if (sslEnabled && sslMode !in setOf("certificate", "reverse-proxy")) {
            throw WebConfigException("web.ssl.mode must be 'certificate' or 'reverse-proxy'")
        }
        val canonical = canonicalRaw
        if (canonicalRaw.isNotEmpty()) {
            validateHttpUrl(canonical, "web.domain.canonical-url", allowPath = false)
        }

        val redirect = domain?.getBoolean("redirect-to-canonical", false) ?: false
        if (redirect && domainEnabled) {
            if (canonicalRaw.isEmpty()) {
                throw WebConfigException("web.domain.canonical-url is required when redirect-to-canonical is true")
            }
            validateHttpUrl(canonical, "web.domain.canonical-url", allowPath = false)
        }

        val sslAutoDetect = ssl?.getBoolean("auto-detect", true) ?: true
        val cert = (ssl?.getString("certificate", "tls/fullchain.pem") ?: "").trim()
        val key = (ssl?.getString("private-key", "tls/privkey.pem") ?: "").trim()
        if (sslEnabled && sslMode == "certificate" && !sslAutoDetect && (cert.isEmpty() || key.isEmpty())) {
            throw WebConfigException("web.ssl.certificate and web.ssl.private-key are required when SSL auto-detect is false")
        }
        val protocols = (ssl?.getStringList("protocols") ?: listOf("TLSv1.3", "TLSv1.2"))
            .map { it.trim() }
            .filter { it in setOf("TLSv1.2", "TLSv1.3") }
            .distinct()
            .ifEmpty { listOf("TLSv1.2") }
        val redirectPort = ssl?.getInt("redirect-port", 80) ?: 80
        if (redirectPort !in 1..65535) throw WebConfigException("web.ssl.redirect-port is invalid")
        val redirectHttp = ssl?.getBoolean("redirect-http-to-https", false) ?: false
        if (redirectHttp && (!sslEnabled || sslMode != "certificate")) {
            throw WebConfigException("web.ssl.redirect-http-to-https requires ssl.enabled with mode 'certificate'")
        }
        if (redirectHttp && publicEnabled && redirectPort == publicPort) {
            throw WebConfigException("web.ssl.redirect-port must differ from web.public.port")
        }
        if (redirectHttp && localEnabled && redirectPort == localPort) {
            throw WebConfigException("web.ssl.redirect-port must differ from web.local.port")
        }

        val routes = mutableListOf<ProxyRouteConfig>()
        val routeList = proxy?.getMapList("routes") ?: emptyList()
        for (entry in routeList) {
            val routeHost = entry["host"]?.toString()?.trim()?.lowercase().orEmpty()
            if (!validHostname(routeHost)) throw WebConfigException("web.proxy.routes contains invalid host '$routeHost'")
            val prefix = (entry["path-prefix"]?.toString() ?: "/").trim().ifEmpty { "/" }
            if (!prefix.startsWith("/") || !pathRegex.matches(prefix)) {
                throw WebConfigException("web.proxy.routes path-prefix '$prefix' is invalid")
            }
            val upstream = entry["upstream"]?.toString()?.trim().orEmpty()
            validateHttpUrl(upstream, "web.proxy.routes upstream", allowPath = true)
            routes += ProxyRouteConfig(
                host = routeHost,
                pathPrefix = prefix,
                upstream = upstream.trimEnd('/'),
                websocket = entry["websocket"]?.toString()?.toBooleanStrictOrNull() ?: false,
                preserveHost = entry["preserve-host"]?.toString()?.toBooleanStrictOrNull() ?: true,
                stripPrefix = entry["strip-prefix"]?.toString()?.toBooleanStrictOrNull() ?: false
            )
        }
        if (proxy?.getBoolean("enabled", false) == true && routes.isEmpty()) {
            throw WebConfigException("web.proxy.enabled is true but web.proxy.routes is empty")
        }

        val phpMode = (php?.getString("mode", "auto") ?: "auto").trim().lowercase()
        if (phpMode !in setOf("auto", "fastcgi", "builtin")) {
            throw WebConfigException("web.php.mode must be 'auto', 'fastcgi' or 'builtin'")
        }
        val workers = (php?.getInt("workers", 2) ?: 2).coerceIn(1, 16)
        val phpMaxBody = (php?.getLong("max-body-bytes", 8388608L) ?: 8388608L).coerceIn(1024L, 104857600L)
        val memoryLimit = (php?.getString("memory-limit", "128M") ?: "128M").trim()
        if (!Regex("^[0-9]{1,6}[KkMmGg]?$").matches(memoryLimit)) {
            throw WebConfigException("web.php.memory-limit '$memoryLimit' is invalid (example: 128M)")
        }
        val maxExec = (php?.getInt("max-execution-time", 30) ?: 30).coerceIn(1, 3600)

        val rateLimit = (security?.getInt("rate-limit", 60) ?: 60).coerceIn(1, 100000)
        val maxRequest = (security?.getLong("max-request-size", 10485760L) ?: 10485760L).coerceIn(1024L, 104857600L)
        val maxUploadRaw = security?.getLong("max-upload-size", 5242880L) ?: 5242880L
        if (maxUploadRaw < 0L || maxUploadRaw > maxRequest) {
            throw WebConfigException("web.security.max-upload-size must be between 0 and web.security.max-request-size")
        }
        val maxUpload = maxUploadRaw

        return WebConfig(
            configVersion = yaml.getInt("config-version", 1),
            enabled = enabled,
            localListener = ListenerConfig(localEnabled, localHost, localPort),
            publicListener = ListenerConfig(publicEnabled, publicHost, publicPort),
            domain = DomainConfig(
                enabled = domainEnabled,
                hostname = hostname,
                canonicalUrl = canonical,
                allowedHosts = allowedHosts,
                redirectToCanonical = redirect,
                allowLocalhost = domain?.getBoolean("allow-localhost", true) ?: true
            ),
            ssl = SslConfig(
                enabled = sslEnabled,
                mode = if (sslEnabled) sslMode else "certificate",
                certificate = cert,
                privateKey = key,
                redirectHttpToHttps = redirectHttp,
                redirectPort = redirectPort,
                protocols = protocols,
                autoDetect = sslAutoDetect
            ),
            reverseProxy = ReverseProxyConfig(
                trustForwardedHeaders = reverse?.getBoolean("trust-forwarded-headers", false) ?: false,
                trustedProxies = reverse?.getStringList("trusted-proxies") ?: emptyList()
            ),
            proxy = ProxyConfig(
                enabled = proxy?.getBoolean("enabled", false) ?: false,
                healthCheckIntervalSeconds = (proxy?.getLong("health-check-interval-seconds", 30L) ?: 30L).coerceIn(5L, 3600L),
                connectTimeoutSeconds = (proxy?.getLong("connect-timeout-seconds", 5L) ?: 5L).coerceIn(1L, 60L),
                requestTimeoutSeconds = (proxy?.getLong("request-timeout-seconds", 30L) ?: 30L).coerceIn(1L, 300L),
                maxBodyBytes = (proxy?.getLong("max-body-bytes", 8388608L) ?: 8388608L).coerceIn(1024L, 104857600L),
                routes = routes
            ),
            php = PhpConfig(
                enabled = php?.getBoolean("enabled", true) ?: true,
                executable = (php?.getString("executable", "php") ?: "php").trim().ifEmpty { "php" },
                autoDetect = php?.getBoolean("auto-detect", true) ?: true,
                mode = phpMode,
                cgiMode = (php?.getString("cgi-mode", "php-cgi") ?: "php-cgi").trim(),
                timeoutSeconds = (php?.getLong("timeout-seconds", 30L) ?: 30L).coerceIn(1L, 300L),
                memoryLimit = memoryLimit,
                maxExecutionTime = maxExec,
                displayErrors = php?.getBoolean("display-errors", false) ?: false,
                logErrors = php?.getBoolean("log-errors", true) ?: true,
                workers = workers,
                maxBodyBytes = phpMaxBody
            ),
            security = SecurityConfig(
                rateLimitPerMinute = rateLimit,
                maxRequestSizeBytes = maxRequest,
                maxUploadSizeBytes = maxUpload
            ),
            staticFiles = StaticFilesConfig(
                enabled = statics?.getBoolean("enabled", true) ?: true,
                cache = statics?.getBoolean("cache", true) ?: true,
                gzip = statics?.getBoolean("gzip", true) ?: true,
                cacheMaxAgeSeconds = (statics?.getInt("cache-max-age-seconds", 300) ?: 300).coerceIn(0, 86400),
                gzipMinBytes = (statics?.getInt("gzip-min-bytes", 1024) ?: 1024).coerceIn(0, 10485760),
                maxAgeHtmlSeconds = (statics?.getInt("max-age-html-seconds", 0) ?: 0).coerceIn(0, 86400)
            ),
            workerThreads = (server?.getInt("worker-threads", 8) ?: 8).coerceIn(1, 64),
            requestTimeoutSeconds = (server?.getLong("request-timeout-seconds", 30L) ?: 30L).coerceIn(1L, 300L)
        )
    }

    fun validHostname(value: String): Boolean = hostnameRegex.matches(value.lowercase())

    fun validateHttpUrl(value: String, field: String, allowPath: Boolean) {
        if (value.isBlank()) throw WebConfigException("$field is empty")
        val uri = try {
            URI(value)
        } catch (e: Exception) {
            throw WebConfigException("$field is not a valid URL: ${e.message}")
        }
        if (uri.scheme?.lowercase() !in setOf("http", "https")) {
            throw WebConfigException("$field must use http:// or https://")
        }
        if (uri.host.isNullOrBlank()) throw WebConfigException("$field must contain a host")
        if (uri.rawQuery != null) throw WebConfigException("$field must not contain a query string")
        if (uri.rawFragment != null) throw WebConfigException("$field must not contain a fragment")
        if (!allowPath && uri.path?.isNotEmpty() == true && uri.path != "/") {
            throw WebConfigException("$field must not contain a path")
        }
        if (uri.userInfo != null) throw WebConfigException("$field must not contain credentials")
    }
}
