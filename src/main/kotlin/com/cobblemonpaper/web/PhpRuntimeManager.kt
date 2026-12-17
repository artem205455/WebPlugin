package com.cobblemonpaper.web

import com.cobblemonpaper.core.DirectoryLayout
import com.cobblemonpaper.core.LogCategory
import com.cobblemonpaper.core.LogManager
import java.io.File
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.ServerSocket
import java.net.Socket
import java.nio.charset.StandardCharsets
import java.nio.file.Files
import java.nio.file.Path
import java.util.concurrent.Executors
import java.util.concurrent.ScheduledExecutorService
import java.util.concurrent.TimeUnit
import java.util.concurrent.locks.ReentrantLock
import kotlin.concurrent.withLock
import kotlin.math.max

enum class PhpState { DISABLED, DETECTING, STARTING, READY, ERROR, STOPPED }

data class PhpStatus(
    val enabled: Boolean,
    val available: Boolean,
    val state: PhpState,
    val mode: String,
    val executable: String?,
    val version: String?,
    val processAlive: Boolean,
    val pid: Long?,
    val port: Int,
    val workers: Int,
    val lastError: String?,
    val lastCheckedAt: Long,
    val timeoutSeconds: Long,
    val maxBodyBytes: Long,
    val instructions: String?
)

/**
 * Detects and manages a real local PHP runtime process (php-cgi FastCGI worker
 * pool preferred; php built-in HTTP server only as an explicit fallback). The
 * plugin never implements PHP itself and never launches a process per request.
 */
class PhpRuntimeManager(
    private val layout: DirectoryLayout,
    private val log: LogManager
) {
    private val lifecycleLock = ReentrantLock()
    private val fastCgi = FastCgiClient(log)

    @Volatile private var state: PhpState = PhpState.DISABLED
    @Volatile private var process: Process? = null
    @Volatile private var mode: String = "none"
    @Volatile private var port: Int = 0
    @Volatile private var executable: String? = null
    @Volatile private var version: String? = null
    @Volatile private var lastError: String? = null
    @Volatile private var lastCheckedAt: Long = 0L
    @Volatile private var workers: Int = 2
    @Volatile private var currentConfig: WebConfig? = null
    @Volatile private var running: Boolean = false
    @Volatile private var timeoutSeconds: Long = 30L
    @Volatile private var maxBodyBytes: Long = 8L * 1024L * 1024L

    private var monitor: ScheduledExecutorService? = null
    private var restartAttempts = 0
    private var lastRestartAt = 0L

    fun start(config: WebConfig) {
        lifecycleLock.withLock {
            if (!config.php.enabled) {
                running = false
                currentConfig = config
                stopProcessLocked()
                stopMonitorLocked()
                state = PhpState.DISABLED
                mode = "none"
                port = 0
                lastError = "PHP is disabled in web.yml"
                lastCheckedAt = System.currentTimeMillis()
                log.info(LogCategory.PHP, "PHP integration is disabled in web.yml; .php pages will return a clear 503 message.")
                return
            }
            val samePhpConfig = currentConfig?.php == config.php &&
                currentConfig?.security?.maxUploadSizeBytes == config.security.maxUploadSizeBytes
            if (running && state == PhpState.READY && samePhpConfig && process?.isAlive == true) return
            currentConfig = config
            running = true
            restartAttempts = 0
            lastRestartAt = 0L
            timeoutSeconds = config.php.timeoutSeconds
            maxBodyBytes = config.php.maxBodyBytes
            workers = config.php.workers
            stopProcessLocked()
            ensureMonitorLocked()
            state = PhpState.STARTING
            lastCheckedAt = System.currentTimeMillis()
            try {
                startInternal(config)
            } catch (e: Throwable) {
                failLocked(e)
            }
        }
    }

    fun stop() {
        lifecycleLock.withLock {
            running = false
            stopMonitorLocked()
            stopProcessLocked()
            state = PhpState.STOPPED
            mode = "none"
            port = 0
            lastError = null
            lastCheckedAt = System.currentTimeMillis()
        }
        log.info(LogCategory.PHP, "PHP runtime manager stopped.")
    }

    fun isAvailable(): Boolean = state == PhpState.READY && process?.isAlive == true

    fun currentMode(): String = mode
    fun currentPort(): Int = port

    fun executeFastCgi(params: Map<String, String>, body: ByteArray, timeoutSeconds: Long, maxResponse: Long): PhpResponse =
        fastCgi.execute("127.0.0.1", port, params, body, timeoutSeconds * 1000L, maxResponse)

    fun status(): PhpStatus {
        val p = process
        return PhpStatus(
            enabled = currentConfig?.php?.enabled ?: false,
            available = isAvailable(),
            state = state,
            mode = mode,
            executable = executable,
            version = version,
            processAlive = p?.isAlive == true,
            pid = p?.let { runCatching { it.pid() }.getOrNull() },
            port = port,
            workers = workers,
            lastError = lastError,
            lastCheckedAt = lastCheckedAt,
            timeoutSeconds = timeoutSeconds,
            maxBodyBytes = maxBodyBytes,
            instructions = if (state == PhpState.ERROR || state == PhpState.DETECTING) PHP_INSTRUCTIONS else null
        )
    }

    private fun startInternal(config: WebConfig) {
        val cfg = config.php
        state = PhpState.STARTING
        val detected = detectPhp(cfg)
        executable = detected.path.toString()
        version = detected.version
        val selectedMode = when (cfg.mode) {
            "fastcgi" -> {
                if (detected.type != "fastcgi") {
                    throw PhpException(
                        "web.php.mode is 'fastcgi', but '${detected.path}' reports SAPI '${detected.sapi}'. " +
                            "Install php-cgi and enable autodetection, or set web.php.mode to 'auto'."
                    )
                }
                "fastcgi"
            }
            "builtin" -> {
                if (detected.type != "builtin") {
                    throw PhpException(
                        "web.php.mode is 'builtin', but '${detected.path}' is not the PHP CLI executable " +
                            "(SAPI '${detected.sapi}'). Set web.php.mode to 'auto' or point executable at php-cgi."
                    )
                }
                "builtin"
            }
            else -> detected.type
        }
        mode = selectedMode
        port = freeLoopbackPort()
        val phpLogFile = log.logFile(LogCategory.PHP)
        phpLogFile.parentFile?.mkdirs()
        layout.phpSessionsDir.mkdirs()
        layout.phpUploadsDir.mkdirs()
        val uploadBytes = config.security.maxUploadSizeBytes.coerceAtLeast(1024L)
            .coerceAtMost(cfg.maxBodyBytes.coerceAtLeast(1024L))
        val uploadMb = max(1, ((uploadBytes + 1024L * 1024L - 1) / (1024L * 1024L)).toInt())
        val postMb = max(uploadMb, ((cfg.maxBodyBytes + 1024L * 1024L - 1) / (1024L * 1024L)).toInt().coerceAtLeast(1))
        val command = ArrayList<String>()
        command += detected.path.toString()
        command += listOf(
            "-d", "memory_limit=${cfg.memoryLimit}",
            "-d", "max_execution_time=${cfg.maxExecutionTime}",
            "-d", "display_errors=${if (cfg.displayErrors) "1" else "0"}",
            "-d", "log_errors=${if (cfg.logErrors) "1" else "0"}",
            "-d", "error_log=${phpLogFile.absolutePath}",
            "-d", "session.save_path=${layout.phpSessionsDir.absolutePath}",
            "-d", "upload_tmp_dir=${layout.phpUploadsDir.absolutePath}",
            "-d", "file_uploads=1",
            "-d", "upload_max_filesize=${uploadMb}M",
            "-d", "post_max_size=${postMb}M"
        )
        if (selectedMode == "fastcgi") {
            command += listOf("-b", "127.0.0.1:$port")
        } else {
            command += listOf("-S", "127.0.0.1:$port", "-t", layout.webDir.absolutePath)
        }
        val pb = ProcessBuilder(command)
        pb.directory(layout.webDir)
        pb.redirectErrorStream(true)
        pb.redirectOutput(ProcessBuilder.Redirect.appendTo(phpLogFile))
        val env = pb.environment()
        if (selectedMode == "fastcgi") {
            env["PHP_FCGI_CHILDREN"] = workers.coerceIn(1, 16).toString()
            env["PHP_FCGI_MAX_REQUESTS"] = "500"
        } else {
            env["PHP_CLI_SERVER_WORKERS"] = workers.coerceIn(1, 16).toString()
        }
        val started = try {
            pb.start()
        } catch (e: Exception) {
            throw PhpException("Failed to start PHP executable '${detected.path}': ${e.message}", e)
        }
        process = started
        val ready = waitForPort(started, port, 8000L)
        if (!ready) {
            val code = runCatching { started.exitValue() }.getOrNull()
            stopProcessLocked()
            state = PhpState.ERROR
            throw PhpException(
                if (code != null) "PHP runtime exited during startup with code $code. See logs/php.log."
                else "PHP runtime did not start listening on 127.0.0.1:$port within 8 seconds. See logs/php.log."
            )
        }
        state = PhpState.READY
        lastError = null
        lastCheckedAt = System.currentTimeMillis()
        restartAttempts = 0
        log.info(
            LogCategory.PHP,
            "PHP runtime ready: ${detected.version} ($selectedMode) using ${detected.path} on 127.0.0.1:$port, workers=$workers"
        )
        if (selectedMode == "builtin") {
            log.warn(
                LogCategory.PHP,
                "PHP built-in server mode is a fallback. For production hosting install php-cgi (preferred FastCGI worker pool)."
            )
        }
    }

    private data class DetectedPhp(val path: Path, val version: String, val sapi: String, val type: String)

    private fun detectPhp(cfg: PhpConfig): DetectedPhp {
        val names = LinkedHashSet<String>()
        val paths = LinkedHashSet<Path>()
        val cgiMode = cfg.cgiMode.ifBlank { "php-cgi" }
        val windows = System.getProperty("os.name", "").lowercase().contains("win")

        fun addName(name: String) {
            if (name.isBlank()) return
            if (name.contains('/') || name.contains('\\')) {
                resolveFilePath(name)?.let { paths.add(it) }
            } else {
                names.add(name)
                if (windows && !name.lowercase().endsWith(".exe")) names.add("$name.exe")
            }
        }

        if (cfg.executable.isNotBlank()) {
            if (cfg.executable.contains('/') || cfg.executable.contains('\\')) {
                val explicit = resolveFilePath(cfg.executable)
                if (explicit == null) {
                    throw PhpException("web.php.executable points to '${cfg.executable}', which does not exist")
                }
                if (cfg.autoDetect && cfg.mode != "builtin") {
                    val sibling = explicit.parent?.resolve(if (windows) "php-cgi.exe" else "php-cgi")
                    if (sibling != null && Files.isRegularFile(sibling)) paths.add(sibling)
                }
                paths.add(explicit)
            } else {
                if (cfg.autoDetect) {
                    if (cfg.mode != "builtin") {
                        addName(cgiMode)
                        addName("php-cgi")
                    }
                    if (cfg.mode != "fastcgi") addName(cfg.executable)
                } else {
                    addName(cfg.executable)
                }
            }
        }
        if (cfg.autoDetect) {
            if (cfg.mode != "builtin") {
                addName(cgiMode)
                addName("php-cgi")
            }
            if (cfg.mode != "fastcgi") {
                addName("php")
            }
        }
        if (paths.isEmpty() && names.isEmpty()) addName("php-cgi")

        val candidates = LinkedHashSet<Path>()
        candidates.addAll(paths)
        for (name in names) {
            resolveOnPath(name)?.let { candidates.add(it) }
        }
        if (candidates.isEmpty()) {
            throw PhpException(
                "PHP executable not found. Tried ${names.joinToString(", ").ifEmpty { cfg.executable }}. " +
                    "Install a PHP runtime (php-cgi recommended) or set web.php.executable in web.yml."
            )
        }
        val errors = mutableListOf<String>()
        for (candidate in candidates) {
            if (!Files.isRegularFile(candidate)) continue
            val probe = probeVersion(candidate)
            if (probe == null) {
                errors += "$candidate: could not run -v"
                continue
            }
            val sapiLower = probe.second.lowercase()
            val type = when {
                sapiLower.contains("cgi-fcgi") -> "fastcgi"
                sapiLower.contains("cli") -> "builtin"
                sapiLower.contains("fpm") -> {
                    errors += "$candidate: SAPI '${probe.second}' is php-fpm and cannot be managed with -b/-S"
                    continue
                }
                else -> if (candidate.fileName.toString().lowercase().contains("cgi")) "fastcgi" else "builtin"
            }
            if (cfg.mode == "fastcgi" && type != "fastcgi") {
                errors += "$candidate: not a php-cgi executable"
                continue
            }
            if (cfg.mode == "builtin" && type != "builtin") {
                errors += "$candidate: not a PHP CLI executable"
                continue
            }
            return DetectedPhp(candidate, probe.first, probe.second, type)
        }
        throw PhpException(
            "No usable PHP runtime found. " + errors.joinToString("; ").take(600) +
                ". Install php-cli/php-cgi and set web.php.executable if needed."
        )
    }

    private fun probeVersion(path: Path): Pair<String, String>? {
        return try {
            val pb = ProcessBuilder(path.toString(), "-v")
            pb.directory(layout.webDir)
            pb.redirectErrorStream(true)
            val p = pb.start()
            val finished = p.waitFor(5, TimeUnit.SECONDS)
            if (!finished) {
                p.destroyForcibly()
                return null
            }
            val output = p.inputStream.bufferedReader(StandardCharsets.UTF_8).use { it.readText().take(8192) }
            val line = output.lineSequence().firstOrNull { it.startsWith("PHP ") } ?: return null
            val match = Regex("^PHP\\s+([^\\s]+)\\s+\\(([^)]+)\\)").find(line) ?: return null
            val version = match.groupValues[1]
            val sapi = match.groupValues[2]
            version to sapi
        } catch (_: Exception) {
            null
        }
    }

    private fun resolveFilePath(value: String): Path? {
        val raw = Path.of(value)
        val candidates = listOf(
            if (raw.isAbsolute) raw else layout.rootDir.toPath().resolve(raw),
            if (raw.isAbsolute) raw else Path.of("").toAbsolutePath().resolve(raw)
        )
        for (candidate in candidates) {
            val normalized = candidate.normalize()
            if (Files.isRegularFile(normalized)) return normalized
        }
        return null
    }

    private fun resolveOnPath(name: String): Path? {
        val pathEnv = System.getenv("PATH") ?: return null
        for (dir in pathEnv.split(File.pathSeparator)) {
            if (dir.isBlank()) continue
            val candidate = File(dir, name).toPath().normalize()
            if (Files.isRegularFile(candidate)) return candidate
        }
        return null
    }

    private fun freeLoopbackPort(): Int {
        ServerSocket(0, 50, InetAddress.getLoopbackAddress()).use { return it.localPort }
    }

    private fun waitForPort(p: Process, port: Int, timeoutMillis: Long): Boolean {
        val deadline = System.currentTimeMillis() + timeoutMillis
        while (System.currentTimeMillis() < deadline) {
            if (!p.isAlive) return false
            try {
                Socket().use { socket ->
                    socket.connect(InetSocketAddress("127.0.0.1", port), 250)
                    return true
                }
            } catch (_: Exception) {
                try {
                    Thread.sleep(100L)
                } catch (_: InterruptedException) {
                    Thread.currentThread().interrupt()
                    return false
                }
            }
        }
        return false
    }

    private fun failLocked(e: Throwable) {
        stopProcessLocked()
        state = PhpState.ERROR
        mode = "none"
        port = 0
        lastError = log.sanitize(e.message ?: e.javaClass.simpleName).take(500)
        lastCheckedAt = System.currentTimeMillis()
        log.error(LogCategory.PHP, "PHP runtime unavailable: $lastError. $PHP_INSTRUCTIONS")
    }

    private fun stopProcessLocked() {
        val p = process
        process = null
        if (p != null) {
            val descendants = runCatching { p.descendants().toList() }.getOrDefault(emptyList())
            try { p.destroy() } catch (_: Throwable) {}
            descendants.forEach { runCatching { it.destroy() } }
            try {
                if (!p.waitFor(2, TimeUnit.SECONDS)) p.destroyForcibly()
            } catch (_: InterruptedException) {
                try { p.destroyForcibly() } catch (_: Throwable) {}
                Thread.currentThread().interrupt()
            } catch (_: Throwable) {
                try { p.destroyForcibly() } catch (_: Throwable) {}
            }
            descendants.forEach { runCatching { it.destroyForcibly() } }
        }
    }

    private fun ensureMonitorLocked() {
        if (monitor != null && !monitor!!.isShutdown) return
        val exec = Executors.newSingleThreadScheduledExecutor { r ->
            Thread(r, "CobblemonPaper-PHP-Monitor").apply { isDaemon = true }
        }
        monitor = exec
        exec.scheduleWithFixedDelay({ monitorTick() }, 10L, 10L, TimeUnit.SECONDS)
    }

    private fun stopMonitorLocked() {
        try { monitor?.shutdownNow() } catch (_: Throwable) {}
        monitor = null
    }

    private fun monitorTick() {
        lifecycleLock.withLock {
            if (!running) return
            val cfg = currentConfig ?: return
            val p = process
            if (p != null && p.isAlive) return
            if (state == PhpState.DETECTING || state == PhpState.STARTING) return
            val exitCode = p?.let { runCatching { it.exitValue() }.getOrNull() }
            lastCheckedAt = System.currentTimeMillis()
            val now = System.currentTimeMillis()
            if (now - lastRestartAt > 300_000L) {
                restartAttempts = 0
                lastRestartAt = 0L
            }
            if (restartAttempts >= 3) {
                state = PhpState.ERROR
                lastError = "PHP runtime exited repeatedly (last code=$exitCode); automatic restart limit reached"
                log.error(LogCategory.PHP, "$lastError. $PHP_INSTRUCTIONS")
                return
            }
            restartAttempts++
            lastRestartAt = now
            log.warn(LogCategory.PHP, "PHP runtime exited (code=$exitCode); restart attempt $restartAttempts/3")
            stopProcessLocked()
            try {
                startInternal(cfg)
            } catch (e: Throwable) {
                failLocked(e)
            }
        }
    }

    companion object {
        val PHP_INSTRUCTIONS: String =
            "PHP is optional. Install PHP 8.x with php-cgi (recommended) and make sure 'php-cgi -v' works; " +
                "for example on Debian/Ubuntu install php-cli and php-cgi, on Windows add the PHP directory to PATH. " +
                "Alternatively set web.php.executable in web.yml to the absolute path of php-cgi. " +
                "HTML/CSS/JavaScript continue to work without PHP. After installing or changing PHP, restart Paper."
    }
}
