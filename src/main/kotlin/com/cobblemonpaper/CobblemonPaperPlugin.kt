package com.cobblemonpaper

import com.cobblemonpaper.core.ConfigManager
import com.cobblemonpaper.core.DirectoryLayout
import com.cobblemonpaper.core.LogCategory
import com.cobblemonpaper.core.LogManager
import com.cobblemonpaper.web.PhpRuntimeManager
import com.cobblemonpaper.web.WebServerManager
import com.cobblemonpaper.web.WebsiteFileManager
import org.bukkit.plugin.java.JavaPlugin

/**
 * Wires the embedded web hosting components into Paper's plugin lifecycle.
 * The web server starts on enable and stops on disable. No commands, permissions,
 * gameplay systems, player/statistics features or management API are registered.
 */
class CobblemonPaperPlugin : JavaPlugin() {
    private var context: PluginContext? = null

    override fun onEnable() {
        val ctx = PluginContext(this)
        context = ctx
        ctx.enable()
    }

    override fun onDisable() {
        context?.disable()
        context = null
    }
}

class PluginContext(val plugin: CobblemonPaperPlugin) {
    private val logger = plugin.logger
    private val layout = DirectoryLayout(plugin.dataFolder, plugin)

    @Volatile private var phpManagerInternal: PhpRuntimeManager? = null
    @Volatile private var webServerInternal: WebServerManager? = null
    @Volatile private var stopping: Boolean = false
    private val stateLock = Any()

    private val startupExecutor: java.util.concurrent.ThreadPoolExecutor = java.util.concurrent.ThreadPoolExecutor(
        1, 1, 60L, java.util.concurrent.TimeUnit.SECONDS,
        java.util.concurrent.LinkedBlockingQueue(2),
        object : java.util.concurrent.ThreadFactory {
            override fun newThread(runnable: Runnable): Thread =
                Thread(runnable, "CobblemonPaper-Startup").apply { isDaemon = false }
        },
        java.util.concurrent.ThreadPoolExecutor.AbortPolicy()
    ).apply { allowCoreThreadTimeOut(true) }

    /**
     * Starts all file and config work on a dedicated background thread so the
     * Paper main thread never performs filesystem or network operations.
     */
    fun enable() {
        stopping = false
        try {
            startupExecutor.submit {
                try {
                    layout.ensure()
                    val logs = LogManager(plugin, layout.logsDir, false)
                    val config = ConfigManager(plugin, layout, logs)
                    logs.debugEnabled = config.generalSettings.debug
                    val files = WebsiteFileManager(layout)
                    val php = PhpRuntimeManager(layout, logs)
                    val web = WebServerManager(
                        plugin, config, layout, logs, files, php
                    )
                    val abort = synchronized(stateLock) {
                        if (stopping) {
                            true
                        } else {
                            phpManagerInternal = php
                            webServerInternal = web
                            false
                        }
                    }
                    if (abort) {
                        try { web.shutdownBlocking(4L) } catch (_: Throwable) {}
                        try { php.stop() } catch (_: Throwable) {}
                        return@submit
                    }
                    web.startAsync { result ->
                        if (stopping) return@startAsync
                        when {
                            result.ok -> logs.info(LogCategory.WEB, "Web server startup finished: ${result.message}")
                            !config.webConfig.enabled -> logs.info(LogCategory.WEB, "Web server is disabled in web.yml.")
                            else -> logs.warn(LogCategory.WEB, "Web server startup did not complete: ${result.message}")
                        }
                    }
                } catch (e: Throwable) {
                    val failure = e.message ?: e.javaClass.simpleName
                    if (!stopping) {
                        logger.log(java.util.logging.Level.SEVERE, "CobblemonPaper startup failed: $failure", e)
                        cleanupAfterStartupFailure()
                    }
                }
            }
        } catch (e: Throwable) {
            val failure = e.message ?: e.javaClass.simpleName
            if (!stopping) {
                logger.log(java.util.logging.Level.SEVERE, "CobblemonPaper startup task was rejected: $failure", e)
            }
        }
    }

    private fun cleanupAfterStartupFailure() {
        val web: WebServerManager?
        val php: PhpRuntimeManager?
        synchronized(stateLock) {
            web = webServerInternal
            php = phpManagerInternal
            webServerInternal = null
            phpManagerInternal = null
        }
        try { web?.shutdownBlocking(4L) } catch (_: Throwable) {}
        if (web == null) {
            try { php?.stop() } catch (_: Throwable) {}
        }
    }

    fun disable() {
        stopping = true
        try {
            startupExecutor.shutdown()
            try {
                if (!startupExecutor.awaitTermination(5L, java.util.concurrent.TimeUnit.SECONDS)) {
                    startupExecutor.shutdownNow()
                }
            } catch (_: InterruptedException) {
                startupExecutor.shutdownNow()
                Thread.currentThread().interrupt()
            }
        } catch (_: Throwable) {
        }
        val web: WebServerManager?
        val php: PhpRuntimeManager?
        synchronized(stateLock) {
            web = webServerInternal
            php = phpManagerInternal
            webServerInternal = null
            phpManagerInternal = null
        }
        if (web != null) {
            val result = web.shutdownBlocking(10L)
            if (!result.ok) {
                logger.warning("CobblemonPaper web shutdown: ${result.message}")
            }
        } else {
            try { php?.stop() } catch (_: Throwable) {}
        }
    }
}
