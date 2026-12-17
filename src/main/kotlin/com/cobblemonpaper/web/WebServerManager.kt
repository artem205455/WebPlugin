package com.cobblemonpaper.web

import com.cobblemonpaper.CobblemonPaperPlugin
import com.cobblemonpaper.core.ConfigManager
import com.cobblemonpaper.core.DirectoryLayout
import com.cobblemonpaper.core.LogCategory
import com.cobblemonpaper.core.LogManager
import io.ktor.client.HttpClient
import io.ktor.client.engine.cio.CIO as ClientCIO
import io.ktor.client.plugins.HttpTimeout
import io.ktor.client.plugins.websocket.WebSockets as ClientWebSockets
import io.ktor.server.application.*
import io.ktor.server.netty.Netty
import io.ktor.server.netty.NettyApplicationEngine
import io.ktor.server.engine.*
import io.ktor.server.routing.*
import io.ktor.server.websocket.WebSockets as ServerWebSockets
import io.ktor.server.websocket.webSocket
import kotlinx.coroutines.TimeoutCancellationException
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.slf4j.LoggerFactory
import java.net.InetSocketAddress
import java.net.ServerSocket
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.RejectedExecutionException
import java.util.concurrent.ThreadPoolExecutor
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.locks.ReentrantLock
import kotlin.concurrent.withLock

data class ControlResult(val ok: Boolean, val message: String)

/**
 * Owns the complete embedded web hosting lifecycle: Ktor HTTP/HTTPS listener,
 * file watcher, reverse proxy and PHP runtime.
 * All lifecycle and network work runs on a dedicated control thread; nothing
 * here performs blocking network/file operations on the Minecraft main thread.
 */
class WebServerManager(
    private val plugin: CobblemonPaperPlugin,
    private val config: ConfigManager,
    private val layout: DirectoryLayout,
    private val log: LogManager,
    private val fileManager: WebsiteFileManager,
    private val phpManager: PhpRuntimeManager
) {
    private val configProvider: () -> WebConfig = { config.webConfig }
    private val watcher = WebsiteWatcher(layout.webDir.toPath(), log)
    private val tlsManager = TlsManager(layout, log)
    private val controlLock = ReentrantLock()
    private val controlExecutor: ThreadPoolExecutor = ThreadPoolExecutor(
        1, 1, 60L, TimeUnit.SECONDS, LinkedBlockingQueue(16),
        object : java.util.concurrent.ThreadFactory {
            private val counter = AtomicInteger(1)
            override fun newThread(runnable: Runnable): Thread =
                Thread(runnable, "CobblemonPaper-WebControl-${counter.getAndIncrement()}").apply { isDaemon = false }
        },
        ThreadPoolExecutor.AbortPolicy()
    ).apply { allowCoreThreadTimeOut(true) }

    @Volatile private var server: EmbeddedServer<*, *>? = null
    @Volatile private var httpClient: HttpClient? = null
    @Volatile private var proxyManager: ReverseProxyManager? = null
    @Volatile private var gateway: WebGateway? = null
    @Volatile private var staticHandler: StaticContentHandler? = null
    @Volatile private var phpHandler: PhpRequestHandler? = null
    @Volatile private var domainManager: DomainManager? = null
    @Volatile private var tlsMaterial: TlsMaterial? = null
    @Volatile private var trustedProxies: TrustedProxies = TrustedProxies(emptyList(), log)
    @Volatile private var runningConfig: WebConfig? = null
    @Volatile private var running: Boolean = false
    @Volatile private var state: String = "stopped"
    @Volatile private var lastError: String? = null
    @Volatile private var startedAt: Long = 0L

    init {
        fileManager.watcher = watcher
    }

    // ------------------------------------------------------------ public async control

    fun startAsync(callback: ((ControlResult) -> Unit)? = null) {
        submitControl("start") {
            val result = startOnControlThread()
            callback?.invoke(result)
        }
    }

    /** Called from onDisable; waits briefly for the control thread to stop the listener and PHP. */
    fun shutdownBlocking(timeoutSeconds: Long = 10L): ControlResult {
        if (controlExecutor.isShutdown) {
            return ControlResult(true, "Web server control thread is already stopped.")
        }
        val future = try {
            controlExecutor.submit<ControlResult> { stopOnControlThread() }
        } catch (e: RejectedExecutionException) {
            return ControlResult(false, "Web server control thread rejected the shutdown task.")
        }
        controlExecutor.shutdown()
        return try {
            val result = future.get(timeoutSeconds.coerceAtLeast(1L), TimeUnit.SECONDS)
            if (!controlExecutor.awaitTermination(2L, TimeUnit.SECONDS)) controlExecutor.shutdownNow()
            result
        } catch (e: Exception) {
            controlExecutor.shutdownNow()
            log.warn(LogCategory.WEB, "Web server did not stop within ${timeoutSeconds}s: ${e.message}")
            ControlResult(false, "Web server did not stop cleanly within ${timeoutSeconds}s (${e.message})")
        }
    }

    private fun submitControl(label: String, task: () -> Unit) {
        if (controlExecutor.isShutdown) {
            log.debug(LogCategory.WEB, "Ignoring control task '$label': control executor is shut down")
            return
        }
        try {
            controlExecutor.submit {
                try {
                    task()
                } catch (e: Throwable) {
                    log.error(LogCategory.WEB, "Control task '$label' failed: ${e.message}", e)
                    lastError = log.sanitize(e.message ?: e.javaClass.simpleName).take(400)
                }
            }
        } catch (e: RejectedExecutionException) {
            log.warn(LogCategory.WEB, "Control task '$label' was rejected (queue full or executor stopped)")
        }
    }

    // ------------------------------------------------------------ status

    fun status(): WebStatus {
        val live = config.webConfig
        val run = runningConfig ?: live
        val listenerScheme = if (run.ssl.enabled && run.ssl.mode == "certificate") "https" else "http"
        val listenerMode = when {
            run.ssl.enabled && run.ssl.mode == "certificate" && run.ssl.redirectHttpToHttps -> "https-direct+http-redirect"
            run.ssl.enabled && run.ssl.mode == "certificate" -> "https-direct"
            run.ssl.enabled && run.ssl.mode == "reverse-proxy" -> "http-behind-tls-proxy"
            else -> "http"
        }
        val php = phpManager.status()
        val startTime = startedAt
        val now = System.currentTimeMillis()
        return WebStatus(
            enabled = live.enabled,
            running = running,
            state = state,
            localEnabled = run.localListener.enabled,
            localHost = run.localListener.host,
            localPort = run.localListener.port,
            publicEnabled = run.publicListener.enabled,
            host = run.publicListener.host,
            port = run.publicListener.port,
            scheme = listenerScheme,
            sslEnabled = run.ssl.enabled,
            sslMode = run.ssl.mode,
            redirectHttpToHttps = run.ssl.redirectHttpToHttps,
            redirectPort = if (run.ssl.redirectHttpToHttps) run.ssl.redirectPort else null,
            domainEnabled = live.domain.enabled,
            hostname = live.domain.hostname,
            canonicalUrl = live.domain.canonicalUrl,
            phpAvailable = php.available,
            phpState = php.state.name,
            phpMode = php.mode,
            phpVersion = php.version,
            watcherRunning = watcher.isRunning,
            watchGeneration = watcher.generation,
            startedAt = startTime,
            uptimeSeconds = if (startTime > 0L) ((now - startTime) / 1000L).coerceAtLeast(0L) else 0L,
            lastError = lastError,
            configError = config.webConfigError,
            listenerMode = listenerMode
        )
    }

    // ------------------------------------------------------------ lifecycle internals

    private fun startOnControlThread(): ControlResult = controlLock.withLock {
        if (running) return@withLock ControlResult(true, "The embedded web server is already running.")
        val cfg = config.webConfig
        if (config.webConfigError != null) {
            val message = "web.yml is invalid: ${config.webConfigError}"
            lastError = message
            state = "error"
            log.error(LogCategory.WEB, message)
            return@withLock ControlResult(false, message)
        }
        if (!cfg.enabled) {
            state = "disabled"
            runningConfig = cfg
            lastError = "The embedded web server is disabled in web.yml."
            return@withLock ControlResult(false, "The embedded web server is disabled in web.yml.")
        }
        state = "starting"
        lastError = null
        try {
            layout.ensure()
            val bindError = preflightBind(cfg)
            if (bindError != null) {
                throw IllegalStateException(bindError)
            }
            val tls = if (cfg.ssl.enabled && cfg.ssl.mode == "certificate") {
                try {
                    tlsManager.load(cfg)
                } catch (e: Throwable) {
                    val message = "TLS configuration failed: ${e.message}"
                    throw IllegalStateException(message, e)
                }
            } else {
                if (cfg.ssl.enabled && cfg.ssl.mode == "reverse-proxy") {
                    if (!cfg.reverseProxy.trustForwardedHeaders) {
                        log.warn(
                            LogCategory.WEB,
                            "web.ssl.mode is 'reverse-proxy' but reverse-proxy.trust-forwarded-headers is false; " +
                                "HTTPS and client IPs from the proxy will not be detected."
                        )
                    }
                    log.info(LogCategory.WEB, "TLS mode 'reverse-proxy': embedded listener speaks HTTP behind a trusted TLS terminator.")
                }
                tlsManager.load(cfg)
            }
            tlsMaterial = tls
            trustedProxies = TrustedProxies(cfg.reverseProxy.trustedProxies, log)
            fileManager.watcher = watcher
            watcher.start()
            val client = buildHttpClient(cfg)
            httpClient = client
            val staticH = StaticContentHandler(configProvider, log, fileManager)
            staticHandler = staticH
            val phpH = PhpRequestHandler(
                configProvider, log, fileManager, phpManager, client, layout, serverSoftware()
            )
            phpHandler = phpH
            val proxy = ReverseProxyManager(configProvider, log, client)
            proxyManager = proxy
            val domain = DomainManager(configProvider, log)
            domainManager = domain
            val gw = WebGateway(
                configProvider = configProvider,
                log = log,
                domainManager = domain,
                fileManager = fileManager,
                staticHandler = staticH,
                phpHandler = phpH,
                proxyManager = proxy,
                trustedProxiesProvider = { trustedProxies }
            )
            gateway = gw

            val environment = applicationEnvironment {
                log = LoggerFactory.getLogger("CobblemonPaper-Web")
            }
            val secure = cfg.ssl.enabled && cfg.ssl.mode == "certificate"
            val engineConfig: NettyApplicationEngine.Configuration.() -> Unit = {
                // Keep the original HTTP/1.1-only behavior of the embedded listener:
                // Ktor Netty enables HTTP/2 by default, but the gateway and WebSocket
                // upgrade path were written for HTTP/1.1 Host/Upgrade semantics.
                enableHttp2 = false
                val workers = cfg.workerThreads.coerceIn(1, 64)
                connectionGroupSize = maxOf(1, workers / 2)
                workerGroupSize = workers
                callGroupSize = maxOf(1, workers * 2)
                shutdownGracePeriod = 1000L
                shutdownTimeout = 4000L
                val material = tlsMaterial
                // Both listeners share this engine, gateway and website pipeline.
                for (listener in listOf(cfg.localListener, cfg.publicListener)) {
                    if (!listener.enabled) continue
                    if (secure && material != null) {
                        sslConnector(
                            keyStore = material.keyStore,
                            keyAlias = material.alias,
                            keyStorePassword = { material.password.copyOf() },
                            privateKeyPassword = { material.password.copyOf() }
                        ) {
                            port = listener.port
                            host = listener.host
                            enabledProtocols = cfg.ssl.protocols
                        }
                    } else {
                        connectors.add(EngineConnectorBuilder().apply {
                            port = listener.port
                            host = listener.host
                        })
                    }
                }
                if (secure && material != null && cfg.ssl.redirectHttpToHttps && cfg.publicListener.enabled) {
                    connectors.add(EngineConnectorBuilder().apply {
                        port = cfg.ssl.redirectPort
                        host = cfg.publicListener.host
                    })
                }
            }
            val serverLog = log
            val newServer = try {
                embeddedServer(Netty, environment = environment, configure = engineConfig) {
                    install(ServerWebSockets)
                    routing {
                        webSocket("{...}") {
                            gw.handleWebSocket(this, call)
                        }
                        route("{...}") {
                            handle {
                                val requestTimeoutMs = config.webConfig.requestTimeoutSeconds.coerceIn(1L, 300L) * 1000L
                                try {
                                    withTimeout(requestTimeoutMs) {
                                        gw.handle(call)
                                    }
                                } catch (e: TimeoutCancellationException) {
                                    serverLog.warn(LogCategory.WEB, "Request timed out after ${requestTimeoutMs}ms: ${call.request.local.uri.take(200)}")
                                    runCatching {
                                        WebResponses.error(
                                            call, WebResponses.httpStatus(504), "Request timeout",
                                            "The request exceeded the configured timeout.", fileManager
                                        )
                                    }
                                }
                            }
                        }
                    }
                }
            } catch (e: Throwable) {
                throw IllegalStateException("Could not create the embedded Ktor server: ${e.message}", e)
            }
            server = newServer
            try {
                newServer.start(wait = false)
                runBlocking {
                    withTimeout(5000L) { newServer.engine.resolvedConnectors() }
                }
            } catch (e: Throwable) {
                try { newServer.stop(500, 1500) } catch (_: Throwable) {}
                server = null
                throw IllegalStateException(
                    "The embedded listeners could not start (${listenerSummary(cfg)}): ${e.message}", e
                )
            }
            try {
                proxy.start()
            } catch (e: Throwable) {
                log.warn(LogCategory.WEB, "Reverse proxy health scheduler did not start: ${e.message}")
            }
            startedAt = System.currentTimeMillis()
            running = true
            runningConfig = cfg
            state = "running"
            lastError = null
            val listenerText = listenerSummary(cfg)
            log.info(
                LogCategory.WEB,
                "Embedded web server listening on $listenerText " +
                    "(mode=${status().listenerMode}, watcher=true, documentRoot=${fileManager.rootPath})"
            )
            if (cfg.domain.enabled) {
                log.info(LogCategory.WEB, "Domain routing enabled for '${cfg.domain.hostname}' (canonical=${cfg.domain.canonicalUrl})")
            } else {
                log.debug(LogCategory.WEB, "Domain/Host validation is disabled in web.yml")
            }
            log.info(
                LogCategory.WEB,
                "External access is not created automatically: use web.public.host 0.0.0.0 in a container/NAT environment " +
                    "(or an assigned interface address) and configure DNS + port mapping/NAT or a trusted reverse proxy."
            )
            try {
                phpManager.start(cfg)
            } catch (e: Throwable) {
                log.error(LogCategory.PHP, "PHP runtime failed to start: ${e.message}. Static hosting remains available.", e)
            }
            return@withLock ControlResult(true, "Web server started on $listenerText")
        } catch (e: Throwable) {
            val message = log.sanitize(e.message ?: e.javaClass.simpleName).take(400)
            lastError = message
            state = "error"
            running = false
            log.error(LogCategory.WEB, "Web server failed to start: $message", e)
            cleanupAfterFailedStart()
            return@withLock ControlResult(false, message)
        }
    }

    private fun stopOnControlThread(): ControlResult = controlLock.withLock {
        if (!running && server == null && !watcher.isRunning && phpManager.status().state == PhpState.STOPPED) {
            state = "stopped"
            return@withLock ControlResult(true, "The embedded web server is already stopped.")
        }
        state = "stopping"
        val s = server
        server = null
        if (s != null) {
            try {
                s.stop(1000, 4000)
            } catch (e: Throwable) {
                log.warn(LogCategory.WEB, "Web listener stop reported: ${e.message}")
            }
        }
        val proxy = proxyManager
        proxyManager = null
        try { proxy?.stop() } catch (_: Throwable) {}
        gateway = null
        staticHandler = null
        phpHandler = null
        domainManager = null
        try { watcher.stop() } catch (_: Throwable) {}
        try { phpManager.stop() } catch (_: Throwable) {}
        val client = httpClient
        httpClient = null
        try { client?.close() } catch (_: Throwable) {}
        trustedProxies = TrustedProxies(emptyList(), log)
        tlsMaterial = null
        running = false
        startedAt = 0L
        lastError = null
        state = "stopped"
        runningConfig = config.webConfig
        log.info(LogCategory.WEB, "Embedded web server stopped; listener, PHP runtime and watcher were released.")
        return@withLock ControlResult(true, "Web server stopped.")
    }

    private fun cleanupAfterFailedStart() {
        try { proxyManager?.stop() } catch (_: Throwable) {}
        proxyManager = null
        gateway = null
        staticHandler = null
        phpHandler = null
        domainManager = null
        val s = server
        server = null
        if (s != null) runCatching { s.stop(500, 1500) }
        val client = httpClient
        httpClient = null
        if (client != null) runCatching { client.close() }
        runCatching { watcher.stop() }
        runCatching { phpManager.stop() }
        trustedProxies = TrustedProxies(emptyList(), log)
        tlsMaterial = null
        running = false
        startedAt = 0L
        runningConfig = config.webConfig
    }

    // ------------------------------------------------------------ helpers

    private fun preflightBind(cfg: WebConfig): String? {
        for ((label, listener) in listOf("local" to cfg.localListener, "public" to cfg.publicListener)) {
            if (!listener.enabled) continue
            bindProbe(listener.host, listener.port)?.let {
                return "Cannot bind $label listener ${listener.host}:${listener.port}: $it"
            }
        }
        if (cfg.ssl.enabled && cfg.ssl.mode == "certificate" && cfg.ssl.redirectHttpToHttps && cfg.publicListener.enabled) {
            bindProbe(cfg.publicListener.host, cfg.ssl.redirectPort)?.let {
                return "Cannot bind HTTP redirect port ${cfg.publicListener.host}:${cfg.ssl.redirectPort}: $it"
            }
        }
        return null
    }

    private fun listenerSummary(cfg: WebConfig): String {
        val scheme = if (cfg.ssl.enabled && cfg.ssl.mode == "certificate") "https" else "http"
        val listeners = ArrayList<String>()
        if (cfg.localListener.enabled) {
            listeners += "local $scheme://${cfg.localListener.host}:${cfg.localListener.port}"
        }
        if (cfg.publicListener.enabled) {
            listeners += "public $scheme://${cfg.publicListener.host}:${cfg.publicListener.port}"
        }
        if (cfg.ssl.enabled && cfg.ssl.mode == "certificate" && cfg.ssl.redirectHttpToHttps && cfg.publicListener.enabled) {
            listeners += "HTTP redirect http://${cfg.publicListener.host}:${cfg.ssl.redirectPort}"
        }
        return if (listeners.isEmpty()) "no listeners" else listeners.joinToString(", ")
    }

    private fun bindProbe(host: String, port: Int): String? = try {
        ServerSocket().use { socket ->
            socket.reuseAddress = true
            socket.bind(InetSocketAddress(host, port))
        }
        null
    } catch (e: Throwable) {
        log.sanitize(e.message ?: e.javaClass.simpleName)
    }

    private fun buildHttpClient(cfg: WebConfig): HttpClient = HttpClient(ClientCIO) {
        expectSuccess = false
        followRedirects = false
        engine {
            maxConnectionsCount = 128
            requestTimeout = cfg.requestTimeoutSeconds * 1000L
            endpoint.maxConnectionsPerRoute = 32
            endpoint.connectTimeout = cfg.proxy.connectTimeoutSeconds * 1000L
            endpoint.socketTimeout = cfg.requestTimeoutSeconds * 1000L
            endpoint.keepAliveTime = 5000L
        }
        install(HttpTimeout) {
            requestTimeoutMillis = cfg.requestTimeoutSeconds * 1000L
            connectTimeoutMillis = cfg.proxy.connectTimeoutSeconds * 1000L
            socketTimeoutMillis = cfg.requestTimeoutSeconds * 1000L
        }
        install(ClientWebSockets)
    }

    private fun serverSoftware(): String = "CobblemonPaper/${plugin.pluginMeta.version} (Paper)"
}
