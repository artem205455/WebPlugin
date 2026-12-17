package com.cobblemonpaper.web

data class WebStatus(
    val enabled: Boolean,
    val running: Boolean,
    val state: String,
    val host: String,
    val port: Int,
    val scheme: String,
    val sslEnabled: Boolean,
    val sslMode: String,
    val redirectHttpToHttps: Boolean,
    val redirectPort: Int?,
    val domainEnabled: Boolean,
    val hostname: String,
    val canonicalUrl: String,
    val phpAvailable: Boolean,
    val phpState: String,
    val phpMode: String,
    val phpVersion: String?,
    val watcherRunning: Boolean,
    val watchGeneration: Long,
    val startedAt: Long,
    val uptimeSeconds: Long,
    val lastError: String?,
    val configError: String?,
    val listenerMode: String
)
