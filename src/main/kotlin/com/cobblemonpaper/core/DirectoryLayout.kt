package com.cobblemonpaper.core

import com.cobblemonpaper.CobblemonPaperPlugin
import java.io.File
import java.nio.file.Files
import java.nio.file.StandardCopyOption

/**
 * Owns the on-disk layout under plugins/CobblemonPaper. Defaults are copied
 * only when the target is missing, so user website files and configuration
 * are never overwritten by a plugin update.
 */
class DirectoryLayout(val rootDir: File, private val plugin: CobblemonPaperPlugin) {
    val configFile = File(rootDir, "config.yml")
    val webConfigFile = File(rootDir, "web.yml")

    val logsDir = File(rootDir, "logs")
    val tlsDir = File(rootDir, "tls")
    val phpDir = File(rootDir, "php")

    val phpSessionsDir = File(phpDir, "sessions")
    val phpUploadsDir = File(phpDir, "uploads")
    val phpTempDir = File(phpDir, "tmp")

    val webDir = File(rootDir, "web")
    val webAssetsDir = File(webDir, "assets")
    val webCssDir = File(webAssetsDir, "css")
    val webJsDir = File(webAssetsDir, "js")
    val webImagesDir = File(webAssetsDir, "images")
    val webFontsDir = File(webAssetsDir, "fonts")

    private val defaultWebsiteFiles = listOf(
        "web/index.html",
        "web/404.html",
        "web/500.html",
        "web/assets/css/app.css",
        "web/assets/css/bootstrap.min.css",
        "web/assets/js/site.js",
        "web/assets/js/bootstrap.bundle.min.js",
        "web/assets/images/logo.svg"
    )

    fun ensure() {
        listOf(
            rootDir, logsDir, tlsDir, phpDir, phpSessionsDir, phpUploadsDir, phpTempDir,
            webDir, webAssetsDir, webCssDir, webJsDir, webImagesDir, webFontsDir
        ).forEach { it.mkdirs() }

        defaultWebsiteFiles.forEach { resource ->
            ensureFile(resource, File(rootDir, resource))
        }
    }

    /** Copies a bundled web file if missing; never overwrites existing user content. */
    fun ensureFile(resourcePath: String, destination: File) {
        if (destination.exists()) return
        val input = plugin.getResource(resourcePath) ?: return
        input.use { stream ->
            destination.parentFile?.mkdirs()
            Files.copy(stream, destination.toPath(), StandardCopyOption.REPLACE_EXISTING)
        }
    }

    fun ensureDefaultConfig(fileName: String): File {
        val destination = File(rootDir, fileName)
        ensureFile("defaults/$fileName", destination)
        return destination
    }
}
