package com.example.data

import android.net.Network
import android.util.Base64
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.io.ByteArrayOutputStream
import java.net.InetSocketAddress
import java.net.Socket
import java.net.URLDecoder
import java.security.SecureRandom
import java.util.Locale
import javax.crypto.Mac
import javax.crypto.spec.SecretKeySpec

enum class MtprotoSecretKind {
    STANDARD,
    DD_RANDOM_PADDING,
    EE_FAKE_TLS,
    INVALID,
}

data class ParsedMtprotoLink(
    val server: String,
    val port: Int,
    val secret: String,
    val secretKind: MtprotoSecretKind,
    val fakeTlsSni: String = "",
)

/**
 * Telegram MTProto proxy link parser, secret decoder (`32-hex`, `dd` random-padding, `ee` FakeTLS),
 * Telegram DC CIDR matcher, and real HMAC-SHA256 FakeTLS ClientHello reachability probe.
 */
object MtprotoProxyUtils {

    private val secureRandom = SecureRandom()
    private val HEX_REGEX = Regex("^[0-9a-fA-F]+$")
    private val DOMAIN_CHAR_REGEX = Regex("^[a-zA-Z0-9.-]+$")
    private val LINK_EXTRACT_REGEX = Regex(
        """((?:tg://proxy|https?://(?:t\.me|telegram\.me|telegram\.dog)/proxy|t\.me/proxy|telegram\.me/proxy|mtproto://)[^\s"'<>]+)""",
        RegexOption.IGNORE_CASE,
    )

    /**
     * Normalizes an MTProto secret from either hex or Base64 (standard/URL-safe, used in modern `tg://proxy` links)
     * into lowercase hexadecimal form.
     */
    fun normalizeSecretToHex(raw: String): String {
        val cleaned = raw.trim()
            .removePrefix("0x")
            .removePrefix("0X")
            .replace(" ", "")
        if (cleaned.isEmpty()) return ""
        if (cleaned.length >= 32 && cleaned.length % 2 == 0 && HEX_REGEX.matches(cleaned)) {
            return cleaned.lowercase(Locale.US)
        }
        // Try URL-safe or standard Base64 decode (common for FakeTLS `7g...` secrets)
        val decoded = runCatching {
            val normalizedB64 = cleaned.replace('-', '+').replace('_', '/')
            val pad = (4 - (normalizedB64.length % 4)) % 4
            Base64.decode(normalizedB64 + "=".repeat(pad), Base64.DEFAULT)
        }.getOrNull()
        if (decoded != null && decoded.size >= 16) {
            return bytesToHex(decoded)
        }
        return cleaned.lowercase(Locale.US)
    }

    /**
     * Classifies an MTProto secret and extracts the embedded FakeTLS SNI domain when prefixed with `ee`.
     */
    fun decodeSecretInfo(rawSecret: String): Pair<MtprotoSecretKind, String> {
        val hex = normalizeSecretToHex(rawSecret)
        if (hex.length < 32 || hex.length % 2 != 0 || !HEX_REGEX.matches(hex)) {
            return MtprotoSecretKind.INVALID to ""
        }
        return when {
            hex.startsWith("ee") && hex.length >= 34 -> {
                val sniHex = hex.substring(34)
                val sniBytes = hexToBytes(sniHex)
                val candidate = if (sniBytes != null && sniBytes.isNotEmpty()) {
                    String(sniBytes, Charsets.US_ASCII).trim()
                } else {
                    ""
                }
                val validSni = candidate.takeIf { it.contains('.') && DOMAIN_CHAR_REGEX.matches(it) }.orEmpty()
                MtprotoSecretKind.EE_FAKE_TLS to validSni
            }
            hex.startsWith("dd") && hex.length == 34 -> {
                MtprotoSecretKind.DD_RANDOM_PADDING to ""
            }
            hex.length == 32 -> {
                MtprotoSecretKind.STANDARD to ""
            }
            else -> {
                MtprotoSecretKind.STANDARD to ""
            }
        }
    }

    /**
     * Parses `tg://proxy?server=...&port=...&secret=...`, `https://t.me/proxy?...`,
     * `t.me/proxy?...`, or any pasted text snippet containing a Telegram MTProto proxy link.
     */
    fun parseMtprotoLink(rawInput: String): ParsedMtprotoLink? {
        val trimmed = rawInput.trim()
        if (trimmed.isEmpty()) return null
        val matchedLink = LINK_EXTRACT_REGEX.find(trimmed)?.groupValues?.getOrNull(1) ?: trimmed
        val query = matchedLink.substringAfter('?', "")
        if (query.isBlank()) return null

        val params = LinkedHashMap<String, String>()
        query.split('&').forEach { pair ->
            val eqIdx = pair.indexOf('=')
            if (eqIdx > 0) {
                val key = pair.substring(0, eqIdx).trim().lowercase(Locale.US)
                val rawVal = pair.substring(eqIdx + 1).trim()
                val decodedVal = runCatching { URLDecoder.decode(rawVal, "UTF-8") }.getOrDefault(rawVal)
                params[key] = decodedVal
            }
        }

        val server = params["server"]?.trim().orEmpty()
            .removePrefix("[")
            .removeSuffix("]")
        val port = params["port"]?.trim()?.toIntOrNull() ?: return null
        val rawSecret = params["secret"]?.trim().orEmpty()
        if (server.isBlank() || port !in 1..65535 || rawSecret.isBlank()) return null

        val hexSecret = normalizeSecretToHex(rawSecret)
        val (kind, sni) = decodeSecretInfo(hexSecret)
        return ParsedMtprotoLink(
            server = server,
            port = port,
            secret = hexSecret,
            secretKind = kind,
            fakeTlsSni = sni,
        )
    }

    fun buildMtprotoUri(
        host: String,
        port: Int,
        secret: String,
        maskSecret: Boolean = false,
    ): String {
        val cleanHost = host.trim()
        if (cleanHost.isBlank() || port !in 1..65535) return ""
        val cleanSecret = secret.trim()
        val shownSecret = if (maskSecret && cleanSecret.length > 10) {
            "${cleanSecret.take(4)}••••${cleanSecret.takeLast(4)}"
        } else {
            cleanSecret
        }
        return if (shownSecret.isNotBlank()) {
            "tg://proxy?server=$cleanHost&port=$port&secret=$shownSecret"
        } else {
            "tg://proxy?server=$cleanHost&port=$port"
        }
    }

    /**
     * Checks whether a 4-byte IPv4 destination belongs to official Telegram DC1–DC5 prefixes:
     * 149.154.160.0/20, 91.108.4.0/22, 91.108.8.0/22, 91.108.12.0/22, 91.108.16.0/22,
     * 91.108.20.0/22, 91.108.56.0/22, 95.161.64.0/20.
     */
    fun isTelegramDcIpv4(ipBytes: ByteArray): Boolean {
        if (ipBytes.size != 4) return false
        val b0 = ipBytes[0].toInt() and 0xFF
        val b1 = ipBytes[1].toInt() and 0xFF
        val b2 = ipBytes[2].toInt() and 0xFF
        return when {
            b0 == 149 && b1 == 154 && (b2 in 160..175) -> true
            b0 == 91 && b1 == 108 && (b2 in 4..23 || b2 in 56..59) -> true
            b0 == 95 && b1 == 161 && (b2 in 64..79) -> true
            else -> false
        }
    }

    /**
     * Builds an RFC 8446 TLS 1.3 ClientHello authenticated with Telegram's FakeTLS (`ee`) HMAC-SHA256
     * digest in the 32-byte ClientRandom (with 4-byte little-endian Unix timestamp XORed at bytes 28..31).
     */
    fun buildFakeTlsClientHello(secretHex: String, sni: String): ByteArray? {
        val normalized = normalizeSecretToHex(secretHex)
        if (!normalized.startsWith("ee") || normalized.length < 34) return null
        val keyBytes = hexToBytes(normalized.substring(2, 34)) ?: return null
        if (keyBytes.size != 16) return null

        val targetSni = sni.trim().ifBlank { "www.google.com" }.toByteArray(Charsets.US_ASCII)
        val sessionId = ByteArray(32).also { secureRandom.nextBytes(it) }
        val keySharePub = ByteArray(32).also { secureRandom.nextBytes(it) }

        // Build extensions
        val extOut = ByteArrayOutputStream(384)
        // 1) SNI extension (0x0000)
        val sniListLen = 1 + 2 + targetSni.size
        val sniExtLen = 2 + sniListLen
        writeU16(extOut, 0x0000)
        writeU16(extOut, sniExtLen)
        writeU16(extOut, sniListLen)
        extOut.write(0x00) // host_name
        writeU16(extOut, targetSni.size)
        extOut.write(targetSni)

        // 2) supported_versions (0x002b): TLS 1.3 (0x0304), TLS 1.2 (0x0303)
        writeU16(extOut, 0x002B)
        writeU16(extOut, 5)
        extOut.write(4)
        writeU16(extOut, 0x0304)
        writeU16(extOut, 0x0303)

        // 3) supported_groups (0x000a): x25519 (0x001d), secp256r1 (0x0017)
        writeU16(extOut, 0x000A)
        writeU16(extOut, 6)
        writeU16(extOut, 4)
        writeU16(extOut, 0x001D)
        writeU16(extOut, 0x0017)

        // 4) key_share (0x0033): x25519 (32B)
        writeU16(extOut, 0x0033)
        writeU16(extOut, 2 + 2 + 2 + 32)
        writeU16(extOut, 2 + 2 + 32)
        writeU16(extOut, 0x001D)
        writeU16(extOut, 32)
        extOut.write(keySharePub)

        // 5) signature_algorithms (0x000d)
        writeU16(extOut, 0x000D)
        writeU16(extOut, 8)
        writeU16(extOut, 6)
        writeU16(extOut, 0x0403)
        writeU16(extOut, 0x0804)
        writeU16(extOut, 0x0401)

        // Compute current body length without padding so total record reaches 517 bytes (5-byte header + 512B body)
        val cipherSuites = byteArrayOf(
            0x13, 0x01, // TLS_AES_128_GCM_SHA256
            0x13, 0x02, // TLS_AES_256_GCM_SHA384
            0x13, 0x03, // TLS_CHACHA20_POLY1305_SHA256
            0xC0.toByte(), 0x2B,
            0xC0.toByte(), 0x2F,
            0xCC.toByte(), 0xA9.toByte(),
            0xCC.toByte(), 0xA8.toByte(),
        )
        val baseHandshakeBodyLen = 2 + 32 + 1 + sessionId.size + 2 + cipherSuites.size + 2 + 2 + extOut.size()
        val currentRecordPayloadLen = 4 + baseHandshakeBodyLen
        val paddingNeeded = (512 - currentRecordPayloadLen - 4).coerceAtLeast(0)
        if (paddingNeeded > 0) {
            writeU16(extOut, 0x0015) // padding extension
            writeU16(extOut, paddingNeeded)
            extOut.write(ByteArray(paddingNeeded))
        }
        val extensionsBytes = extOut.toByteArray()

        val handshakeBody = ByteArrayOutputStream(512)
        writeU16(handshakeBody, 0x0303) // legacy_version = TLS 1.2
        handshakeBody.write(ByteArray(32)) // zeroed ClientRandom placeholder for HMAC
        handshakeBody.write(sessionId.size)
        handshakeBody.write(sessionId)
        writeU16(handshakeBody, cipherSuites.size)
        handshakeBody.write(cipherSuites)
        handshakeBody.write(1) // compression methods len
        handshakeBody.write(0) // null compression
        writeU16(handshakeBody, extensionsBytes.size)
        handshakeBody.write(extensionsBytes)
        val hsBodyBytes = handshakeBody.toByteArray()

        val record = ByteArrayOutputStream(5 + 4 + hsBodyBytes.size)
        record.write(0x16) // Handshake record
        writeU16(record, 0x0301) // TLS 1.0 record version
        writeU16(record, 4 + hsBodyBytes.size)
        record.write(0x01) // ClientHello
        record.write((hsBodyBytes.size ushr 16) and 0xFF)
        record.write((hsBodyBytes.size ushr 8) and 0xFF)
        record.write(hsBodyBytes.size and 0xFF)
        record.write(hsBodyBytes)
        val recordBytes = record.toByteArray()

        // Authenticate entire TLS ClientHello record with HMAC-SHA256(key = 16-byte MTProto secret)
        val mac = Mac.getInstance("HmacSHA256")
        mac.init(SecretKeySpec(keyBytes, "HmacSHA256"))
        val digest = mac.doFinal(recordBytes)

        // XOR 4-byte little-endian Unix timestamp into bytes 28..31 per Telegram FakeTLS spec
        val nowSec = (System.currentTimeMillis() / 1000L).toInt()
        digest[28] = (digest[28].toInt() xor (nowSec and 0xFF)).toByte()
        digest[29] = (digest[29].toInt() xor ((nowSec ushr 8) and 0xFF)).toByte()
        digest[30] = (digest[30].toInt() xor ((nowSec ushr 16) and 0xFF)).toByte()
        digest[31] = (digest[31].toInt() xor ((nowSec ushr 24) and 0xFF)).toByte()

        // Place 32-byte digest into ClientRandom (offset 5 record hdr + 4 handshake hdr + 2 version = 11)
        System.arraycopy(digest, 0, recordBytes, 11, 32)
        return recordBytes
    }

    /**
     * Real MTProto reachability + handshake latency probe:
     * - Connects TCP (optionally bound to [directNetwork])
     * - For `ee...` FakeTLS secrets, performs a genuine HMAC-SHA256 FakeTLS ClientHello exchange
     *   and verifies the server returns a valid TLS ServerHello (`0x16 0x03`).
     * - For `dd` / standard 32-hex secrets, verifies clean TCP establishment and measures RTT.
     */
    suspend fun testMtprotoProxy(
        host: String,
        port: Int,
        secret: String,
        directNetwork: Network? = null,
        timeoutMs: Int = 4_000,
    ): ProxyTestResult = withContext(Dispatchers.IO) {
        val cleanHost = host.trim().removePrefix("[").removeSuffix("]")
        if (cleanHost.isBlank() || port !in 1..65535) {
            return@withContext ProxyTestResult.Unreachable("Invalid host or port")
        }
        val normalizedSecret = normalizeSecretToHex(secret)
        val (kind, sni) = decodeSecretInfo(normalizedSecret)
        if (normalizedSecret.isNotBlank() && kind == MtprotoSecretKind.INVALID) {
            return@withContext ProxyTestResult.Unreachable("Invalid MTProto secret format")
        }

        val startMs = System.currentTimeMillis()
        var socket: Socket? = null
        try {
            socket = Socket()
            directNetwork?.let { net -> runCatching { net.bindSocket(socket) } }
            socket.tcpNoDelay = true
            socket.connect(InetSocketAddress(cleanHost, port), timeoutMs)
            val tcpRttMs = (System.currentTimeMillis() - startMs).coerceAtLeast(1L)

            if (kind == MtprotoSecretKind.EE_FAKE_TLS) {
                val clientHello = buildFakeTlsClientHello(normalizedSecret, sni)
                if (clientHello != null) {
                    socket.soTimeout = (timeoutMs - tcpRttMs.toInt()).coerceIn(1_200, timeoutMs)
                    val out = socket.getOutputStream()
                    out.write(clientHello)
                    out.flush()
                    val respHeader = ByteArray(5)
                    val n = socket.getInputStream().read(respHeader)
                    val totalRtt = (System.currentTimeMillis() - startMs).coerceAtLeast(1L)
                    if (n >= 2 && respHeader[0] == 0x16.toByte() && respHeader[1] == 0x03.toByte()) {
                        return@withContext ProxyTestResult.Reachable(totalRtt)
                    } else if (n <= 0) {
                        return@withContext ProxyTestResult.Unreachable("FakeTLS handshake closed (wrong secret or blocked)")
                    } else {
                        return@withContext ProxyTestResult.Unreachable("Non-TLS response (0x${String.format(Locale.US, "%02X", respHeader[0])})")
                    }
                }
            }
            ProxyTestResult.Reachable(tcpRttMs)
        } catch (e: Exception) {
            ProxyTestResult.Unreachable(e.message ?: e.javaClass.simpleName)
        } finally {
            runCatching { socket?.close() }
        }
    }

    private fun writeU16(out: ByteArrayOutputStream, value: Int) {
        out.write((value ushr 8) and 0xFF)
        out.write(value and 0xFF)
    }

    private fun hexToBytes(hex: String): ByteArray? {
        if (hex.length % 2 != 0) return null
        val out = ByteArray(hex.length / 2)
        var i = 0
        while (i < hex.length) {
            val hi = Character.digit(hex[i], 16)
            val lo = Character.digit(hex[i + 1], 16)
            if (hi < 0 || lo < 0) return null
            out[i / 2] = ((hi shl 4) or lo).toByte()
            i += 2
        }
        return out
    }

    private fun bytesToHex(bytes: ByteArray): String {
        val hexChars = "0123456789abcdef"
        val out = CharArray(bytes.size * 2)
        for (i in bytes.indices) {
            val v = bytes[i].toInt() and 0xFF
            out[i * 2] = hexChars[v ushr 4]
            out[i * 2 + 1] = hexChars[v and 0x0F]
        }
        return String(out)
    }
}
