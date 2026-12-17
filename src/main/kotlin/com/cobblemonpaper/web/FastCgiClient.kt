package com.cobblemonpaper.web

import com.cobblemonpaper.core.LogCategory
import com.cobblemonpaper.core.LogManager
import java.io.BufferedInputStream
import java.io.BufferedOutputStream
import java.io.ByteArrayOutputStream
import java.io.EOFException
import java.io.InputStream
import java.net.InetSocketAddress
import java.net.Socket
import java.nio.charset.StandardCharsets

class PhpException(message: String, cause: Throwable? = null) : RuntimeException(message, cause)

data class PhpResponse(
    val status: Int,
    val headers: List<Pair<String, String>>,
    val body: ByteArray
)

/**
 * Minimal but real FastCGI responder client used to talk to a managed php-cgi
 * worker pool. Connections are opened per request to the persistent loopback
 * worker; no PHP interpreter is implemented in Java.
 */
class FastCgiClient(private val log: LogManager) {
    private val version = 1
    private val beginRequest = 1
    private val endRequest = 3
    private val paramsType = 4
    private val stdinType = 5
    private val stdoutType = 6
    private val stderrType = 7

    fun execute(
        host: String,
        port: Int,
        params: Map<String, String>,
        body: ByteArray,
        timeoutMillis: Long,
        maxResponseBytes: Long = 16L * 1024L * 1024L
    ): PhpResponse {
        val timeout = timeoutMillis.coerceIn(100L, 300_000L)
        try {
            Socket().use { socket ->
                socket.tcpNoDelay = true
                socket.connect(InetSocketAddress(host, port), timeout.toInt())
                socket.soTimeout = timeout.toInt()
                val output = BufferedOutputStream(socket.getOutputStream())
                val input = BufferedInputStream(socket.getInputStream())

                writeRecord(output, beginRequest, 1, byteArrayOf(0, 1, 0, 0, 0, 0, 0, 0))
                val paramBytes = encodeParams(params)
                writeContent(output, paramsType, 1, paramBytes)
                writeRecord(output, paramsType, 1, ByteArray(0))
                writeContent(output, stdinType, 1, body)
                writeRecord(output, stdinType, 1, ByteArray(0))
                output.flush()

                val stdout = ByteArrayOutputStream()
                val stderr = ByteArrayOutputStream()
                var finished = false
                while (!finished) {
                    val header = readFully(input, 8)
                    val headerVersion = header[0].toInt() and 0xFF
                    if (headerVersion != version) throw PhpException("Unsupported FastCGI version $headerVersion")
                    val type = header[1].toInt() and 0xFF
                    val contentLength = ((header[4].toInt() and 0xFF) shl 8) or (header[5].toInt() and 0xFF)
                    val paddingLength = header[6].toInt() and 0xFF
                    val content = if (contentLength > 0) readFully(input, contentLength) else ByteArray(0)
                    if (paddingLength > 0) readFully(input, paddingLength)
                    when (type) {
                        stdoutType -> {
                            if (stdout.size().toLong() + content.size > maxResponseBytes) {
                                throw PhpException("PHP response exceeded ${maxResponseBytes / (1024 * 1024)}MB")
                            }
                            stdout.write(content)
                        }
                        stderrType -> {
                            if (stderr.size() < 64 * 1024) {
                                stderr.write(content, 0, content.size.coerceAtMost(64 * 1024 - stderr.size()))
                            }
                        }
                        endRequest -> finished = true
                        else -> Unit
                    }
                }
                val errText = stderr.toString(StandardCharsets.UTF_8)
                if (errText.isNotBlank()) {
                    log.warn(LogCategory.PHP, "php-cgi stderr: ${log.sanitize(errText.trim().take(2000))}")
                }
                return parseCgiOutput(stdout.toByteArray())
            }
        } catch (e: PhpException) {
            throw e
        } catch (e: Throwable) {
            throw PhpException("FastCGI request to 127.0.0.1:$port failed: ${e.message ?: e.javaClass.simpleName}", e)
        }
    }

    private fun encodeParams(params: Map<String, String>): ByteArray {
        val out = ByteArrayOutputStream()
        for ((name, value) in params) {
            val nameBytes = name.toByteArray(StandardCharsets.UTF_8)
            val valueBytes = value.toByteArray(StandardCharsets.UTF_8)
            writeLength(out, nameBytes.size)
            writeLength(out, valueBytes.size)
            out.write(nameBytes)
            out.write(valueBytes)
        }
        return out.toByteArray()
    }

    private fun writeLength(out: ByteArrayOutputStream, length: Int) {
        if (length < 128) {
            out.write(length)
        } else {
            out.write(((length shr 24) or 0x80) and 0xFF)
            out.write((length shr 16) and 0xFF)
            out.write((length shr 8) and 0xFF)
            out.write(length and 0xFF)
        }
    }

    private fun writeContent(out: BufferedOutputStream, type: Int, requestId: Int, content: ByteArray) {
        if (content.isEmpty()) return
        var offset = 0
        while (offset < content.size) {
            val chunkSize = (content.size - offset).coerceAtMost(65535)
            val chunk = content.copyOfRange(offset, offset + chunkSize)
            writeRecord(out, type, requestId, chunk)
            offset += chunkSize
        }
    }

    private fun writeRecord(out: BufferedOutputStream, type: Int, requestId: Int, content: ByteArray) {
        val contentLength = content.size
        val padding = (8 - (contentLength % 8)) % 8
        val header = ByteArray(8)
        header[0] = version.toByte()
        header[1] = type.toByte()
        header[2] = ((requestId shr 8) and 0xFF).toByte()
        header[3] = (requestId and 0xFF).toByte()
        header[4] = ((contentLength shr 8) and 0xFF).toByte()
        header[5] = (contentLength and 0xFF).toByte()
        header[6] = padding.toByte()
        header[7] = 0
        out.write(header)
        if (contentLength > 0) out.write(content)
        if (padding > 0) out.write(ByteArray(padding))
    }

    private fun readFully(input: InputStream, size: Int): ByteArray {
        val buffer = ByteArray(size)
        var offset = 0
        while (offset < size) {
            val read = input.read(buffer, offset, size - offset)
            if (read < 0) throw EOFException("Unexpected end of FastCGI stream")
            offset += read
        }
        return buffer
    }

    private fun parseCgiOutput(bytes: ByteArray): PhpResponse {
        val separator = findHeaderSeparator(bytes)
        if (separator == null) {
            return PhpResponse(200, listOf("Content-Type" to "text/html; charset=UTF-8"), bytes)
        }
        val headerText = String(bytes, 0, separator.first, StandardCharsets.ISO_8859_1)
        val body = bytes.copyOfRange(separator.second, bytes.size)
        var status = 200
        val headers = ArrayList<Pair<String, String>>()
        for (rawLine in headerText.split("\r\n", "\n")) {
            val line = rawLine.trimEnd('\r')
            if (line.isEmpty()) continue
            val colon = line.indexOf(':')
            if (colon <= 0) continue
            val name = line.substring(0, colon).trim()
            val value = line.substring(colon + 1).trim()
            if (name.equals("Status", ignoreCase = true)) {
                val code = value.substringBefore(' ').toIntOrNull()
                if (code != null && code in 100..599) status = code
                continue
            }
            if (!name.matches(Regex("^[!#$%&'*+.^_`|~0-9A-Za-z-]{1,100}$"))) continue
            if (value.any { it == '\r' || it == '\n' }) continue
            headers += name to value
        }
        return PhpResponse(status, headers, body)
    }

    private fun findHeaderSeparator(bytes: ByteArray): Pair<Int, Int>? {
        for (i in 0 until bytes.size - 3) {
            if (bytes[i] == '\r'.code.toByte() && bytes[i + 1] == '\n'.code.toByte() &&
                bytes[i + 2] == '\r'.code.toByte() && bytes[i + 3] == '\n'.code.toByte()
            ) {
                return i to (i + 4)
            }
        }
        for (i in 0 until bytes.size - 1) {
            if (bytes[i] == '\n'.code.toByte() && bytes[i + 1] == '\n'.code.toByte()) {
                return i to (i + 2)
            }
        }
        return null
    }
}
