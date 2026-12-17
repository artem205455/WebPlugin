package com.cobblemonpaper.web

import com.cobblemonpaper.core.LogCategory
import com.cobblemonpaper.core.LogManager
import java.io.IOException
import java.nio.file.ClosedWatchServiceException
import java.nio.file.FileSystems
import java.nio.file.FileVisitResult
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.SimpleFileVisitor
import java.nio.file.StandardWatchEventKinds
import java.nio.file.WatchKey
import java.nio.file.WatchService
import java.nio.file.attribute.BasicFileAttributes
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicLong

/**
 * Recursive NIO file watcher for the website document root. Every change
 * increments a generation counter which invalidates the in-memory ETag cache,
 * so the next browser request serves the new content without any restart.
 */
class WebsiteWatcher(
    private val webRoot: Path,
    private val log: LogManager
) {
    private val generationValue = AtomicLong(0L)
    private val running = AtomicBoolean(false)
    private val watched = ConcurrentHashMap.newKeySet<Path>()
    @Volatile private var watchService: WatchService? = null
    @Volatile private var thread: Thread? = null

    val generation: Long get() = generationValue.get()
    val isRunning: Boolean get() = running.get()

    fun start() {
        if (!running.compareAndSet(false, true)) return
        try {
            val ws = FileSystems.getDefault().newWatchService()
            watchService = ws
            registerRecursive(webRoot, ws)
            val worker = Thread({ loop(ws) }, "CobblemonPaper-WebWatcher").apply { isDaemon = true }
            thread = worker
            worker.start()
            log.info(LogCategory.WEB, "Website watcher started for ${webRoot.toAbsolutePath()} (${watched.size} directories)")
        } catch (e: Throwable) {
            running.set(false)
            log.error(LogCategory.WEB, "Website watcher could not start: ${e.message}", e)
            try { watchService?.close() } catch (_: Throwable) {}
            watchService = null
        }
    }

    private fun registerRecursive(directory: Path, ws: WatchService) {
        if (!Files.isDirectory(directory)) return
        try {
            Files.walkFileTree(directory, object : SimpleFileVisitor<Path>() {
                override fun preVisitDirectory(dir: Path, attrs: BasicFileAttributes): FileVisitResult {
                    register(dir, ws)
                    return FileVisitResult.CONTINUE
                }

                override fun visitFileFailed(file: Path, exc: IOException): FileVisitResult =
                    FileVisitResult.CONTINUE
            })
        } catch (e: Throwable) {
            log.warn(LogCategory.WEB, "Could not register all website directories: ${e.message}")
        }
    }

    private fun register(dir: Path, ws: WatchService) {
        try {
            dir.register(
                ws,
                StandardWatchEventKinds.ENTRY_CREATE,
                StandardWatchEventKinds.ENTRY_DELETE,
                StandardWatchEventKinds.ENTRY_MODIFY
            )
            watched.add(dir)
        } catch (_: Throwable) {
        }
    }

    private fun loop(ws: WatchService) {
        try {
            while (running.get()) {
                val key = ws.take()
                var changed = false
                for (event in key.pollEvents()) {
                    val kind = event.kind()
                    if (kind == StandardWatchEventKinds.OVERFLOW) {
                        changed = true
                        continue
                    }
                    val parent = key.watchable() as? Path ?: continue
                    val context = event.context() as? Path ?: continue
                    val child = parent.resolve(context)
                    if (kind == StandardWatchEventKinds.ENTRY_CREATE && Files.isDirectory(child)) {
                        registerRecursive(child, ws)
                    } else if (kind == StandardWatchEventKinds.ENTRY_DELETE) {
                        watched.remove(child)
                    }
                    changed = true
                }
                if (changed) {
                    generationValue.incrementAndGet()
                    log.debug(LogCategory.WEB, "Website change detected; cache generation=${generationValue.get()}")
                }
                if (!key.reset()) {
                    val watchable = key.watchable() as? Path
                    if (watchable != null) watched.remove(watchable)
                }
            }
        } catch (_: ClosedWatchServiceException) {
            // Shutdown.
        } catch (e: InterruptedException) {
            Thread.currentThread().interrupt()
        } catch (e: Throwable) {
            if (running.get()) log.warn(LogCategory.WEB, "Website watcher stopped unexpectedly: ${e.message}")
        }
    }

    fun stop() {
        if (!running.compareAndSet(true, false)) return
        try { watchService?.close() } catch (_: Throwable) {}
        watchService = null
        try { thread?.interrupt() } catch (_: Throwable) {}
        try { thread?.join(2000L) } catch (_: InterruptedException) { Thread.currentThread().interrupt() }
        thread = null
        watched.clear()
        log.info(LogCategory.WEB, "Website watcher stopped.")
    }
}
