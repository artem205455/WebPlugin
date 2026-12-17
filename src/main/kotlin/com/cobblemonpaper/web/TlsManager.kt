package com.cobblemonpaper.web

import com.cobblemonpaper.core.DirectoryLayout
import com.cobblemonpaper.core.LogCategory
import com.cobblemonpaper.core.LogManager
import org.bouncycastle.asn1.pkcs.PrivateKeyInfo
import org.bouncycastle.cert.X509CertificateHolder
import org.bouncycastle.cert.jcajce.JcaX509CertificateConverter
import org.bouncycastle.openssl.PEMKeyPair
import org.bouncycastle.openssl.PEMParser
import org.bouncycastle.openssl.jcajce.JcaPEMKeyConverter
import java.io.StringReader
import java.nio.charset.StandardCharsets
import java.nio.file.Files
import java.nio.file.Path
import java.security.KeyStore
import java.security.PrivateKey
import java.security.SecureRandom
import java.security.Signature
import java.security.cert.X509Certificate
import java.security.MessageDigest
import java.util.Date

class TlsException(message: String) : RuntimeException(message)

data class TlsInfo(
    val enabled: Boolean,
    val mode: String,
    val subject: String?,
    val issuer: String?,
    val notBefore: Long?,
    val notAfter: Long?,
    val fingerprintSha256: String?,
    val chainLength: Int,
    val protocols: List<String>,
    val certificatePath: String?,
    val privateKeyPath: String?
)

class TlsMaterial(
    val keyStore: KeyStore,
    val password: CharArray,
    val alias: String,
    val info: TlsInfo
) {
    override fun toString(): String = "TlsMaterial(alias=$alias, info=$info, password=***)"
}

/** Loads and validates PEM certificates/private keys for the embedded HTTPS listener. */
class TlsManager(
    private val layout: DirectoryLayout,
    private val log: LogManager
) {
    fun load(config: WebConfig): TlsMaterial {
        if (!config.ssl.enabled) {
            return TlsMaterial(
                keyStore = KeyStore.getInstance("PKCS12").apply { load(null, null) },
                password = CharArray(0),
                alias = ALIAS,
                info = TlsInfo(
                    enabled = false, mode = config.ssl.mode, subject = null, issuer = null,
                    notBefore = null, notAfter = null, fingerprintSha256 = null, chainLength = 0,
                    protocols = config.ssl.protocols, certificatePath = config.ssl.certificate,
                    privateKeyPath = config.ssl.privateKey
                )
            )
        }
        if (config.ssl.mode == "reverse-proxy") {
            log.info(LogCategory.WEB, "TLS is terminated by an external reverse proxy; embedded listener speaks HTTP.")
            return TlsMaterial(
                keyStore = KeyStore.getInstance("PKCS12").apply { load(null, null) },
                password = CharArray(0),
                alias = ALIAS,
                info = TlsInfo(
                    enabled = false, mode = "reverse-proxy", subject = null, issuer = null,
                    notBefore = null, notAfter = null, fingerprintSha256 = null, chainLength = 0,
                    protocols = config.ssl.protocols, certificatePath = null, privateKeyPath = null
                )
            )
        }
        val pair = resolveCertificatePair(config)
        val certPath = pair.first
        val keyPath = pair.second
        val certs = parseCertificates(certPath)
        val privateKey = parsePrivateKey(keyPath, certPath)
        if (certs.isEmpty()) throw TlsException("No X.509 certificates found in $certPath")
        val now = Date()
        val chain = certs.toMutableList()
        for (cert in chain) {
            if (cert.notAfter.before(now)) {
                throw TlsException("SSL certificate '${cert.subjectX500Principal.name}' expired at ${cert.notAfter}")
            }
            if (cert.notBefore.after(now)) {
                throw TlsException("SSL certificate '${cert.subjectX500Principal.name}' is not valid before ${cert.notBefore}")
            }
        }
        val leafIndex = chain.indexOfFirst { keyMatches(it, privateKey) }
        if (leafIndex < 0) throw TlsException("The SSL private key does not match any certificate in $certPath")
        val leaf = chain.removeAt(leafIndex)
        val ordered = ArrayList<X509Certificate>()
        ordered += leaf
        val remaining = chain.toMutableList()
        var current: X509Certificate = leaf
        var guard = 0
        while (guard++ < 10) {
            val issuerCert = remaining.firstOrNull { it.subjectX500Principal == current.issuerX500Principal } ?: break
            val verified = try {
                current.verify(issuerCert.publicKey)
                true
            } catch (e: Exception) {
                false
            }
            if (!verified) {
                throw TlsException("SSL certificate chain verification failed between '${current.subjectX500Principal.name}' and '${issuerCert.subjectX500Principal.name}'")
            }
            ordered += issuerCert
            remaining.remove(issuerCert)
            current = issuerCert
        }
        if (remaining.isNotEmpty()) {
            log.warn(
                LogCategory.WEB,
                "Ignored ${remaining.size} unrelated certificate(s) in $certPath that are not part of the leaf's issuer chain"
            )
        }
        val password = CharArray(32) { ALPHABET[secureRandom().nextInt(ALPHABET.length)] }
        val keyStore = KeyStore.getInstance("PKCS12")
        keyStore.load(null, null)
        keyStore.setKeyEntry(ALIAS, privateKey, password, ordered.toTypedArray())
        val info = TlsInfo(
            enabled = true,
            mode = "certificate",
            subject = leaf.subjectX500Principal.name,
            issuer = leaf.issuerX500Principal.name,
            notBefore = leaf.notBefore.time,
            notAfter = leaf.notAfter.time,
            fingerprintSha256 = fingerprint(leaf),
            chainLength = ordered.size,
            protocols = config.ssl.protocols,
            certificatePath = certPath.toString(),
            privateKeyPath = keyPath.toString()
        )
        log.info(
            LogCategory.WEB,
            "Loaded TLS certificate for ${leaf.subjectX500Principal.name} (expires ${leaf.notAfter}, chain=${ordered.size}, protocols=${config.ssl.protocols.joinToString(",")})"
        )
        return TlsMaterial(keyStore, password, ALIAS, info)
    }

    private fun resolveCertificatePair(config: WebConfig): Pair<Path, Path> {
        val configuredCert = if (config.ssl.certificate.isBlank()) null else resolvePath(config.ssl.certificate)
        val configuredKey = if (config.ssl.privateKey.isBlank()) null else resolvePath(config.ssl.privateKey)
        val certExists = configuredCert != null && Files.isRegularFile(configuredCert)
        val keyExists = configuredKey != null && Files.isRegularFile(configuredKey)
        if (certExists && keyExists) return configuredCert!! to configuredKey!!

        if (config.ssl.autoDetect) {
            val discovered = discoverPair()
            if (discovered != null) {
                log.info(
                    LogCategory.WEB,
                    "TLS certificate auto-discovered in ${layout.tlsDir}: ${discovered.first.fileName} + ${discovered.second.fileName}"
                )
                return discovered
            }
        }
        val missing = ArrayList<String>()
        if (!certExists) {
            missing += if (configuredCert == null) "certificate path is empty"
            else "certificate '${config.ssl.certificate}' not found"
        }
        if (!keyExists) {
            missing += if (configuredKey == null) "private-key path is empty"
            else "private-key '${config.ssl.privateKey}' not found"
        }
        throw TlsException(
            "SSL certificate/private key unavailable: ${missing.joinToString("; ")}. " +
                "Place a PEM certificate chain and matching unencrypted PEM private key in ${layout.tlsDir} " +
                "(for example fullchain.pem + privkey.pem), or set web.ssl.certificate and web.ssl.private-key in web.yml."
        )
    }

    private fun discoverPair(): Pair<Path, Path>? {
        val dir = layout.tlsDir.toPath()
        if (!Files.isDirectory(dir)) return null
        val files = try {
            val stream = Files.list(dir)
            try {
                stream.filter { Files.isRegularFile(it) }
                    .sorted(
                        compareBy<Path> { priority(it.fileName.toString()) }
                            .thenBy { it.fileName.toString().lowercase() }
                    )
                    .toList()
            } finally {
                stream.close()
            }
        } catch (e: Exception) {
            log.warn(LogCategory.WEB, "Could not scan ${layout.tlsDir} for certificates: ${e.message}")
            return null
        }
        val certCandidates = files.filter { ext(it) in setOf("crt", "cer", "pem") }
        val keyCandidates = files.filter { ext(it) in setOf("key", "pem") }
        val parsedCerts = ArrayList<Pair<Path, List<X509Certificate>>>()
        for (certFile in certCandidates) {
            try {
                val certs = parseCertificates(certFile)
                if (certs.isNotEmpty()) parsedCerts += certFile to certs
            } catch (_: Throwable) {
                log.debug(LogCategory.WEB, "Skipping non-certificate TLS file ${certFile.fileName}")
            }
        }
        for ((certFile, certs) in parsedCerts) {
            for (keyFile in keyCandidates) {
                val key = try {
                    parsePrivateKey(keyFile, certFile)
                } catch (_: Throwable) {
                    continue
                }
                if (certs.any { keyMatches(it, key) }) {
                    return certFile to keyFile
                }
            }
        }
        return null
    }

    private fun priority(fileName: String): Int {
        val lower = fileName.lowercase()
        return when {
            lower.contains("fullchain") -> 0
            lower.startsWith("cert") || lower.contains("certificate") -> 1
            lower.contains("chain") -> 2
            lower.startsWith("privkey") || lower.contains("private-key") || lower.contains("private_key") -> 0
            lower.startsWith("key") || lower.contains("private") -> 1
            lower.startsWith("server") -> 3
            else -> 10
        }
    }

    private fun ext(path: Path): String {
        val name = path.fileName.toString().lowercase()
        val dot = name.lastIndexOf('.')
        if (dot < 0 || dot == name.length - 1) return ""
        return name.substring(dot + 1)
    }

    private fun resolvePath(value: String): Path {
        val path = Path.of(value)
        return if (path.isAbsolute) path.normalize() else layout.rootDir.toPath().resolve(path).normalize()
    }

    private fun parseCertificates(path: Path): List<X509Certificate> {
        val result = ArrayList<X509Certificate>()
        try {
            Files.newBufferedReader(path, StandardCharsets.UTF_8).use { reader ->
                PEMParser(reader).use { parser ->
                    while (true) {
                        val obj = parser.readObject() ?: break
                        if (obj is X509CertificateHolder) {
                            result += JcaX509CertificateConverter().getCertificate(obj)
                        }
                    }
                }
            }
        } catch (e: Exception) {
            throw TlsException("Failed to parse SSL certificate ${path.fileName}: ${e.message}")
        }
        return result
    }

    private fun parsePrivateKey(path: Path, certPath: Path): PrivateKey {
        val converter = JcaPEMKeyConverter()
        try {
            Files.newBufferedReader(path, StandardCharsets.UTF_8).use { reader ->
                PEMParser(reader).use { parser ->
                    while (true) {
                        val obj = parser.readObject() ?: break
                        when (obj) {
                            is PEMKeyPair -> return converter.getKeyPair(obj).private
                            is PrivateKeyInfo -> return converter.getPrivateKey(obj)
                            is X509CertificateHolder -> continue
                        }
                    }
                }
            }
        } catch (e: Exception) {
            throw TlsException("Failed to parse SSL private key ${path.fileName}: ${e.message}")
        }
        // Support classic PKCS#1 "BEGIN RSA PRIVATE KEY" blocks, which BouncyCastle may
        // expose as a PEMKeyPair; if none was found the file is not a usable key.
        throw TlsException("No private key found in ${path.fileName}. The certificate '${certPath.fileName}' was parsed, but the key file must contain an unencrypted PEM private key.")
    }

    private fun keyMatches(cert: X509Certificate, key: PrivateKey): Boolean {
        return try {
            val algorithm = when (key.algorithm.uppercase()) {
                "RSA" -> "SHA256withRSA"
                "EC", "ECDSA" -> "SHA256withECDSA"
                "ED25519", "EDDSA" -> "Ed25519"
                "DSA" -> "SHA256withDSA"
                else -> return false
            }
            val data = ByteArray(64) { 0x5A }
            val signer = Signature.getInstance(algorithm)
            signer.initSign(key)
            signer.update(data)
            val signature = signer.sign()
            val verifier = Signature.getInstance(algorithm)
            verifier.initVerify(cert.publicKey)
            verifier.update(data)
            verifier.verify(signature)
        } catch (_: Exception) {
            false
        }
    }

    private fun fingerprint(cert: X509Certificate): String {
        val digest = MessageDigest.getInstance("SHA-256").digest(cert.encoded)
        return digest.joinToString(":") { "%02X".format(it) }
    }

    private fun secureRandom(): SecureRandom = SecureRandom()

    companion object {
        private const val ALIAS = "cobblemon-web"
        private const val ALPHABET = "abcdefghijklmnopqrstuvwxyzABCDEFGHIJKLMNOPQRSTUVWXYZ0123456789-_"
    }
}
