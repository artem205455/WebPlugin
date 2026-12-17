package com.cobblemonpaper.core

import com.cobblemonpaper.CobblemonPaperPlugin
import java.io.File
import java.nio.charset.StandardCharsets
import java.nio.file.Files
import java.nio.file.StandardCopyOption
import java.time.Instant
import java.util.concurrent.locks.ReentrantLock
import kotlin.concurrent.withLock

enum class LogCategory(val fileName: String) {
    PLUGIN("plugin.log"),
    WEB("web.log"),
    PHP("php.log"),
    SECURITY("security.log"),
    ERRORS("errors.log")
}

/**
 * Thread-safe file logging with size-based rotation. Secrets are never passed to
 * this class; sanitize() is an extra guard for arbitrary text such as headers.
 */
class LogManager(
    private val plugin: CobblemonPaperPlugin,
    private val logsDir: File,
    initialDebug: Boolean
) {
    @Volatile
    var debugEnabled: Boolean = initialDebug
    private val lock = ReentrantLock()
    private val maxBytes: Long = 5L * 1024L * 1024L
    private val maxBackups = 5
    private val headerSecretPattern = Regex(
        "(?i)\\b(authorization|proxy-authorization|cookie|set-cookie)\\s*[:=]\\s*[^\\r\\n]+"
    )
    private val sanitizePattern = Regex(
        "(?i)(password|passwd|pwd|token|secret|private[-_ ]?key|api[-_ ]?key|access[-_ ]?token)(\\s*[=:]\\s*)([^\\s,;\\r\\n]+)"
    )

    init {
        logsDir.mkdirs()
    }

    fun info(category: LogCategory, message: String) = write(category, "INFO", message, null)
    fun warn(category: LogCategory, message: String) = write(category, "WARN", message, null)
    fun error(category: LogCategory, message: String, throwable: Throwable? = null) {
        write(category, "ERROR", message, throwable)
        if (category != LogCategory.ERRORS) write(LogCategory.ERRORS, "ERROR", "[$category] $message", throwable)
        plugin.logger.severe("[$category] ${sanitize(message)}")
        throwable?.let { plugin.logger.log(java.util.logging.Level.SEVERE, "[$category] ${sanitize(message)}", it) }
    }
    fun debug(category: LogCategory, message: String) {
        if (debugEnabled) write(category, "DEBUG", message, null)
    }
    fun security(message: String) = write(LogCategory.SECURITY, "SECURITY", message, null)

    private fun write(category: LogCategory, level: String, message: String, throwable: Throwable?) {
        val line = buildString {
            append(Instant.now().toString())
            append(" [").append(level).append("] ")
            append(sanitize(message))
            append('\n')
            if (throwable != null) {
                append(throwable.javaClass.name).append(": ")
                append(sanitize(throwable.message ?: "")).append('\n')
                throwable.stackTrace.take(25).forEach { append("    at ").append(it.toString()).append('\n') }
            }
        }
        val file = File(logsDir, category.fileName)
        lock.withLock {
            try {
                rotateIfNeeded(file, line.toByteArray(StandardCharsets.UTF_8).size.toLong())
                Files.writeString(
                    file.toPath(),
                    line,
                    StandardCharsets.UTF_8,
                    java.nio.file.StandardOpenOption.CREATE,
                    java.nio.file.StandardOpenOption.APPEND
                )
            } catch (_: Throwable) {
                // Never crash the server because a log file failed.
            }
        }
    }

    private fun rotateIfNeeded(file: File, incoming: Long) {
        if (!file.exists() || file.length() + incoming <= maxBytes) return
        val path = file.toPath()
        for (index in maxBackups downTo 1) {
            val source = file.parentFile.toPath().resolve("${file.name}.$index")
            if (index == maxBackups) Files.deleteIfExists(source)
            if (index > 1) {
                val older = file.parentFile.toPath().resolve("${file.name}.${index - 1}")
                if (Files.exists(older)) {
                    try {
                        Files.move(older, source, StandardCopyOption.REPLACE_EXISTING)
                    } catch (_: Throwable) {
                    }
                }
            }
        }
        try {
            Files.move(path, file.parentFile.toPath().resolve("${file.name}.1"), StandardCopyOption.REPLACE_EXISTING)
        } catch (_: Throwable) {
        }
    }

    fun sanitize(text: String): String {
        val withoutHeaders = headerSecretPattern.replace(text) { match ->
            "${match.groupValues[1]}: ***"
        }
        return sanitizePattern.replace(withoutHeaders, "$1$2***")
    }

    fun logFile(category: LogCategory): File = File(logsDir, category.fileName)
}
