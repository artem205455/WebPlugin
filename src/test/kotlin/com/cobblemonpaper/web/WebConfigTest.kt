package com.cobblemonpaper.web

import org.bukkit.configuration.file.YamlConfiguration
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class WebConfigTest {
    private fun defaults(): YamlConfiguration = YamlConfiguration().apply {
        val stream = javaClass.getResourceAsStream("/defaults/web.yml")
            ?: error("defaults/web.yml resource is missing")
        val text = stream.bufferedReader(Charsets.UTF_8).use { it.readText() }
        loadFromString(text)
    }

    @Test
    fun `bundled defaults parse`() {
        val config = WebConfigParser.parse(defaults())
        assertEquals(4, config.configVersion)
        assertTrue(config.enabled)
        assertTrue(config.localListener.enabled)
        assertEquals("127.0.0.1", config.localListener.host)
        assertEquals(8081, config.localListener.port)
        assertTrue(config.publicListener.enabled)
        assertEquals("0.0.0.0", config.publicListener.host)
        assertEquals(8080, config.publicListener.port)
        assertFalse(config.domain.enabled)
        assertFalse(config.ssl.enabled)
        assertFalse(config.proxy.enabled)
        assertTrue(config.php.enabled)
        assertEquals("auto", config.php.mode)
        assertEquals(8, config.workerThreads)
        assertEquals(30L, config.requestTimeoutSeconds)
    }

    @Test
    fun `old web config without listener sections stays compatible`() {
        val yaml = defaults()
        yaml.set("web.local", null)
        yaml.set("web.public", null)
        yaml.set("web.host", "192.168.1.10")
        yaml.set("web.port", 9090)

        val config = WebConfigParser.parse(yaml)
        assertTrue(config.publicListener.enabled)
        assertEquals("192.168.1.10", config.publicListener.host)
        assertEquals(9090, config.publicListener.port)
        assertTrue(config.localListener.enabled)
        assertEquals("127.0.0.1", config.localListener.host)
        assertEquals(8081, config.localListener.port)
    }

    @Test
    fun `invalid values are rejected`() {
        fun invalid(mutate: (YamlConfiguration) -> Unit) {
            val yaml = defaults()
            mutate(yaml)
            assertFailsWith<WebConfigException> { WebConfigParser.parse(yaml) }
        }
        invalid { it.set("web.public.port", 0) }
        invalid { it.set("web.public.host", "not a host") }
        invalid { it.set("web.local.port", 0) }
        invalid { it.set("web.local.host", "not a host") }
        invalid { it.set("web.local.port", 8080) }
        invalid {
            it.set("web.local.enabled", false)
            it.set("web.public.enabled", false)
        }
        invalid {
            it.set("web.domain.enabled", true)
            it.set("web.domain.hostname", "bad host")
        }
        invalid {
            it.set("web.domain.enabled", true)
            it.set("web.domain.redirect-to-canonical", true)
        }
        invalid {
            it.set("web.domain.canonical-url", "https://example.com/path")
        }
        invalid {
            it.set("web.ssl.enabled", true)
            it.set("web.ssl.redirect-http-to-https", true)
            it.set("web.ssl.redirect-port", 8080)
        }
        invalid {
            it.set("web.ssl.enabled", true)
            it.set("web.ssl.redirect-http-to-https", true)
            it.set("web.ssl.redirect-port", 8081)
        }
        invalid {
            it.set("web.proxy.enabled", true)
            it.set("web.proxy.routes", emptyList<Any>())
        }
        invalid {
            it.set("web.proxy.enabled", true)
            it.set(
                "web.proxy.routes",
                listOf(mapOf("host" to "bad host", "path-prefix" to "/", "upstream" to "http://127.0.0.1:3000")),
            )
        }
        invalid {
            it.set("web.security.max-request-size", 1024)
            it.set("web.security.max-upload-size", 2048)
        }
        invalid { it.set("web.php.memory-limit", "lots") }
    }

    @Test
    fun `arbitrary allocated ports parse without default or redirect ports`() {
        val yaml = defaults()
        yaml.set("web.local.enabled", true)
        yaml.set("web.local.host", "127.0.0.1")
        yaml.set("web.local.port", 23000)
        yaml.set("web.public.enabled", true)
        yaml.set("web.public.host", "0.0.0.0")
        yaml.set("web.public.port", 23001)
        yaml.set("web.ssl.enabled", false)
        yaml.set("web.ssl.redirect-http-to-https", false)

        val config = WebConfigParser.parse(yaml)
        assertTrue(config.localListener.enabled)
        assertEquals(23000, config.localListener.port)
        assertTrue(config.publicListener.enabled)
        assertEquals(23001, config.publicListener.port)
        assertFalse(config.ssl.redirectHttpToHttps)
    }

    @Test
    fun `allocated redirect port may also be arbitrary`() {
        val yaml = defaults()
        yaml.set("web.local.port", 23100)
        yaml.set("web.public.port", 23101)
        yaml.set("web.ssl.enabled", true)
        yaml.set("web.ssl.redirect-http-to-https", true)
        yaml.set("web.ssl.redirect-port", 23102)
        yaml.set("web.ssl.auto-detect", true)

        val config = WebConfigParser.parse(yaml)
        assertTrue(config.ssl.redirectHttpToHttps)
        assertEquals(23102, config.ssl.redirectPort)
    }

    @Test
    fun `valid custom web configuration parses`() {
        val yaml = defaults()
        yaml.set("web.local.enabled", true)
        yaml.set("web.local.host", "127.0.0.1")
        yaml.set("web.local.port", 8082)
        yaml.set("web.public.enabled", true)
        yaml.set("web.public.host", "0.0.0.0")
        yaml.set("web.public.port", 8443)
        yaml.set("web.domain.enabled", true)
        yaml.set("web.domain.hostname", "example.com")
        yaml.set("web.domain.canonical-url", "https://example.com")
        yaml.set("web.domain.redirect-to-canonical", true)
        yaml.set("web.domain.allowed-hosts", listOf("www.example.com"))
        yaml.set("web.ssl.enabled", true)
        yaml.set("web.ssl.mode", "certificate")
        yaml.set("web.ssl.auto-detect", false)
        yaml.set("web.ssl.certificate", "tls/fullchain.pem")
        yaml.set("web.ssl.private-key", "tls/privkey.pem")
        yaml.set("web.ssl.redirect-http-to-https", true)
        yaml.set("web.ssl.redirect-port", 8081)
        yaml.set("web.ssl.protocols", listOf("TLSv1.3", "TLSv1.2", "SSLv3"))
        yaml.set("web.reverse-proxy.trust-forwarded-headers", true)
        yaml.set("web.reverse-proxy.trusted-proxies", listOf("127.0.0.1", "10.0.0.0/8"))
        yaml.set("web.proxy.enabled", true)
        yaml.set(
            "web.proxy.routes",
            listOf(
                mapOf(
                    "host" to "app.example.com",
                    "path-prefix" to "/app",
                    "upstream" to "http://127.0.0.1:3000/",
                    "websocket" to true,
                    "preserve-host" to false,
                    "strip-prefix" to true,
                )
            ),
        )
        yaml.set("web.php.mode", "fastcgi")
        yaml.set("web.php.workers", 4)
        yaml.set("web.security.rate-limit", 120)

        val config = WebConfigParser.parse(yaml)
        assertTrue(config.localListener.enabled)
        assertEquals("127.0.0.1", config.localListener.host)
        assertEquals(8082, config.localListener.port)
        assertTrue(config.publicListener.enabled)
        assertEquals("0.0.0.0", config.publicListener.host)
        assertEquals(8443, config.publicListener.port)
        assertTrue(config.ssl.enabled)
        assertEquals(8081, config.ssl.redirectPort)
        assertEquals(listOf("TLSv1.3", "TLSv1.2"), config.ssl.protocols)
        assertTrue(config.reverseProxy.trustForwardedHeaders)
        assertEquals(2, config.reverseProxy.trustedProxies.size)
        assertTrue(config.proxy.enabled)
        val route = config.proxy.routes.single()
        assertEquals("app.example.com", route.host)
        assertEquals("/app", route.pathPrefix)
        assertEquals("http://127.0.0.1:3000", route.upstream)
        assertTrue(route.websocket)
        assertFalse(route.preserveHost)
        assertTrue(route.stripPrefix)
        assertEquals("fastcgi", config.php.mode)
        assertEquals(4, config.php.workers)
        assertEquals(120, config.security.rateLimitPerMinute)
    }
}
