package com.cobblemonpaper.core

import com.cobblemonpaper.CobblemonPaperPlugin
import com.cobblemonpaper.web.WebConfig
import com.cobblemonpaper.web.WebConfigParser
import org.bukkit.configuration.ConfigurationSection
import org.bukkit.configuration.file.YamlConfiguration
import java.io.File
import java.nio.charset.StandardCharsets
import java.nio.file.AtomicMoveNotSupportedException
import java.nio.file.Files
import java.nio.file.StandardCopyOption
import java.util.concurrent.locks.ReentrantLock
import kotlin.concurrent.withLock

class ConfigValidationException(message: String) : RuntimeException(message)

/**
 * Loads YAML configuration at startup with in-memory defaults merging and
 * versioned migrations. User values are preserved; only missing defaults are
 * added in memory and files are rewritten only when a version migration occurs.
 */
class ConfigManager(
    private val plugin: CobblemonPaperPlugin,
    private val layout: DirectoryLayout,
    private val log: LogManager
) {
    private val lock = ReentrantLock()
    private val defaults = mutableMapOf<String, YamlConfiguration>()

    @Volatile
    var generalSettings: GeneralSettings = GeneralSettings()
        private set
    @Volatile
    var webConfig: WebConfig = fallbackDisabledWebConfig()
        private set
    @Volatile
    var webConfigError: String? = null
        private set

    init {
        loadInitial()
    }

    private fun loadInitial() {
        lock.withLock {
            layout.ensure()
            fun loadSafe(name: String): LoadedFile = try {
                readWithDefaults(name)
            } catch (e: Exception) {
                val message = "$name is invalid: ${e.message}. Using bundled defaults in memory; the file was not modified."
                log.error(LogCategory.PLUGIN, message)
                val fallback = freshDefault(name)
                mergeDefaults(fallback, defaultYaml(name), mutableListOf(), "")
                LoadedFile(fallback, listOf(message), emptyList())
            }
            val configLoaded = loadSafe("config.yml")
            var webLoaded: LoadedFile? = null
            var webLoadError: String? = null
            try {
                webLoaded = readWithDefaults("web.yml")
            } catch (e: Exception) {
                webLoadError = e.message ?: "YAML syntax error"
                log.error(LogCategory.WEB, "web.yml is invalid: $webLoadError. The web server is disabled and the file was not modified.")
            }

            generalSettings = GeneralSettings.parse(configLoaded.yaml)
            if (webLoaded == null) {
                webConfigError = webLoadError ?: "Invalid web.yml"
                webConfig = fallbackDisabledWebConfig()
            } else {
                try {
                    webConfig = WebConfigParser.parse(webLoaded.yaml)
                    webConfigError = null
                } catch (e: Exception) {
                    webConfigError = e.message ?: "Invalid web.yml"
                    webConfig = fallbackDisabledWebConfig()
                    log.error(LogCategory.WEB, "web.yml is invalid: ${e.message}. The web server is disabled until it is fixed.")
                }
            }
            val notes = configLoaded.migrationNotes + listOfNotNull(webLoaded?.migrationNotes).flatten()
            notes.forEach { log.info(LogCategory.PLUGIN, it) }
            (configLoaded.warnings + listOfNotNull(webLoaded?.warnings).flatten())
                .forEach { log.warn(LogCategory.PLUGIN, it) }
        }
    }

    private fun readWithDefaults(name: String): LoadedFile {
        val file = File(layout.rootDir, name)
        layout.ensureDefaultConfig(name)
        val defaultsYaml = defaultYaml(name)
        val existingText = try {
            if (file.exists()) Files.readString(file.toPath(), StandardCharsets.UTF_8) else ""
        } catch (e: Exception) {
            throw ConfigValidationException("Cannot read $name: ${e.message}")
        }
        val yaml = YamlConfiguration()
        if (existingText.isNotBlank()) {
            try {
                yaml.loadFromString(existingText)
            } catch (e: Exception) {
                throw ConfigValidationException("YAML syntax error in $name: ${e.message}")
            }
        }
        val warnings = mutableListOf<String>()
        val migrationNotes = mutableListOf<String>()
        mergeDefaults(yaml, defaultsYaml, warnings, "")
        val existingVersion = if (yaml.contains("config-version")) yaml.getInt("config-version") else 1
        val defaultVersion = defaultsYaml.getInt("config-version", 1)
        var migrated = false
        if (existingVersion < defaultVersion) {
            if (name == "web.yml" && existingVersion < 3) {
                removeLegacyWebKeys(yaml)
            }
            if (name == "web.yml" && existingVersion < 4) {
                migrateLegacyWebListeners(yaml)
            }
            yaml.set("config-version", defaultVersion)
            migrationNotes += "$name migrated from config-version $existingVersion to $defaultVersion (user values preserved)"
            migrated = true
        } else if (existingVersion > defaultVersion) {
            warnings += "$name has config-version $existingVersion, newer than this plugin's $defaultVersion; preserved"
        }
        if (migrated) {
            saveAtomic(file, yaml)
        }
        return LoadedFile(yaml = yaml, warnings = warnings, migrationNotes = migrationNotes)
    }

    /**
     * Moves the pre-4 single-listener web.host/web.port values to the public
     * listener. The local listener keeps its safe 127.0.0.1 defaults.
     */
    private fun migrateLegacyWebListeners(yaml: YamlConfiguration) {
        if (yaml.contains("web.host")) {
            val legacyHost = yaml.getString("web.host")?.trim()
            if (!legacyHost.isNullOrEmpty()) yaml.set("web.public.host", legacyHost)
            yaml.set("web.host", null)
        }
        if (yaml.contains("web.port")) {
            val legacyPort = yaml.get("web.port")
            if (legacyPort != null) yaml.set("web.public.port", legacyPort)
            yaml.set("web.port", null)
        }
    }

    /** Drops settings that belonged to the removed web panel/API/commands. */
    private fun removeLegacyWebKeys(yaml: YamlConfiguration) {
        listOf(
            "web.security.authentication",
            "web.security.username",
            "web.security.session-timeout",
            "web.security.csrf-protection",
            "web.security.login-attempts",
            "web.security.login-window-seconds",
            "web.security.login-lockout-seconds",
            "web.api"
        ).forEach { path ->
            if (yaml.contains(path)) yaml.set(path, null)
        }
    }

    private fun mergeDefaults(
        target: ConfigurationSection,
        defaultsSection: ConfigurationSection,
        warnings: MutableList<String>,
        prefix: String
    ) {
        for (key in defaultsSection.getKeys(false)) {
            val full = if (prefix.isEmpty()) key else "$prefix.$key"
            val default = defaultsSection.get(key)
            if (!target.contains(key)) {
                target.set(key, deepCopy(default))
                continue
            }
            if (default is ConfigurationSection) {
                val existing = target.get(key)
                if (existing is ConfigurationSection) {
                    mergeDefaults(existing, default, warnings, full)
                } else {
                    warnings += "Preserved user value at '$full' (expected a section); defaults below it were not merged"
                }
            } else if (target.get(key) is ConfigurationSection) {
                warnings += "Preserved user section at '$full' (expected a scalar); defaults were not applied"
            }
        }
    }

    private fun deepCopy(value: Any?): Any? = when (value) {
        is ConfigurationSection -> {
            val map = LinkedHashMap<String, Any?>()
            for (key in value.getKeys(false)) map[key] = deepCopy(value.get(key))
            map
        }
        is Map<*, *> -> {
            val map = LinkedHashMap<String, Any?>()
            for ((k, v) in value) map[k.toString()] = deepCopy(v)
            map
        }
        is List<*> -> value.map { deepCopy(it) }
        else -> value
    }

    private fun defaultYaml(name: String): YamlConfiguration =
        defaults.getOrPut(name) {
            freshDefault(name)
        }

    private fun freshDefault(name: String): YamlConfiguration {
        val resource = plugin.getResource("defaults/$name")
            ?: throw ConfigValidationException("Bundled default defaults/$name is missing")
        val text = resource.bufferedReader(StandardCharsets.UTF_8).use { it.readText() }
        return YamlConfiguration().apply { loadFromString(text) }
    }

    private fun saveAtomic(file: File, yaml: YamlConfiguration) {
        file.parentFile?.mkdirs()
        val temp = File(file.parentFile, ".${file.name}.${System.nanoTime()}.tmp")
        val content = yaml.saveToString()
        Files.writeString(temp.toPath(), content, StandardCharsets.UTF_8)
        try {
            Files.move(temp.toPath(), file.toPath(), StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING)
        } catch (_: AtomicMoveNotSupportedException) {
            Files.move(temp.toPath(), file.toPath(), StandardCopyOption.REPLACE_EXISTING)
        } catch (e: Exception) {
            Files.deleteIfExists(temp.toPath())
            throw e
        }
    }

    private data class LoadedFile(
        val yaml: YamlConfiguration,
        val warnings: List<String>,
        val migrationNotes: List<String>
    )

    companion object {
        fun fallbackDisabledWebConfig(): WebConfig = WebConfig(
            configVersion = 4,
            enabled = false,
            localListener = com.cobblemonpaper.web.ListenerConfig(true, "127.0.0.1", 8081),
            publicListener = com.cobblemonpaper.web.ListenerConfig(true, "0.0.0.0", 8080),
            domain = com.cobblemonpaper.web.DomainConfig(
                enabled = false, hostname = "example.com", canonicalUrl = "",
                allowedHosts = emptyList(), redirectToCanonical = false, allowLocalhost = true
            ),
            ssl = com.cobblemonpaper.web.SslConfig(
                enabled = false, mode = "certificate", certificate = "", privateKey = "",
                redirectHttpToHttps = false, redirectPort = 80, protocols = listOf("TLSv1.2")
            ),
            reverseProxy = com.cobblemonpaper.web.ReverseProxyConfig(false, emptyList()),
            proxy = com.cobblemonpaper.web.ProxyConfig(false, 30, 5, 30, 8388608L, emptyList()),
            php = com.cobblemonpaper.web.PhpConfig(
                true, "php", true, "auto", "php-cgi", 30, "128M", 30, false, true, 2, 8388608L
            ),
            security = com.cobblemonpaper.web.SecurityConfig(60, 10485760L, 5242880L),
            staticFiles = com.cobblemonpaper.web.StaticFilesConfig(true, true, true, 300, 1024, 0),
            workerThreads = 8,
            requestTimeoutSeconds = 30
        )
    }
}
