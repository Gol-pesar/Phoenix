package com.example.vpn

import android.content.Context
import android.os.Build
import com.example.model.PhoenixSettings
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.util.Locale

data class BootstrapConfigStatus(
    val hasRemoteServerList: Boolean,
    val hasTargetServerEntry: Boolean,
    val hasEmbeddedEntries: Boolean,
    val hasCachedDatastore: Boolean,
) {
    val isReady: Boolean
        get() = hasRemoteServerList || hasTargetServerEntry || hasEmbeddedEntries || hasCachedDatastore
}

data class IpcPayloadPaths(
    val configFilePath: String,
    val serverEntriesFilePath: String,
)

object PsiphonConfigBuilder {
    private const val DEFAULT_PROPAGATION_CHANNEL_ID = "FFFFFFFFFFFFFFFF"
    private const val DEFAULT_SPONSOR_ID = "FFFFFFFFFFFFFFFF"
    private const val PSIPHON_DATA_DIR_NAME = "psiphon_core"
    private const val PSIPHON_FRONTED_DATA_DIR_NAME = "psiphon_fronted_cache"
    private const val FRONTING_FINGERPRINT_FILE = ".fronting_fingerprint"
    private const val IPC_DIR_NAME = "phoenix_ipc"

    private const val BUNDLED_CONFIG_ASSET_JSON = "psiphon_config.json"
    private const val BUNDLED_CONFIG_ASSET_RAW = "psiphon_config"
    private const val BUNDLED_ENTRIES_ASSET = "embedded_server_entries"
    private const val BUNDLED_ENTRIES_DAT = "server-entry.dat"

    fun loadBundledConfigJson(context: Context): String {
        val fromAssets = listOf(BUNDLED_CONFIG_ASSET_JSON, BUNDLED_CONFIG_ASSET_RAW)
            .firstNotNullOfOrNull { name ->
                runCatching {
                    context.assets.open(name).bufferedReader(Charsets.UTF_8).use { it.readText().trim() }
                }.getOrNull()?.takeIf { it.isNotBlank() }
            }
        if (fromAssets != null) return fromAssets

        val rawResId = context.resources.getIdentifier("psiphon_config", "raw", context.packageName)
        if (rawResId != 0) {
            return runCatching {
                context.resources.openRawResource(rawResId).bufferedReader(Charsets.UTF_8).use { it.readText().trim() }
            }.getOrNull().orEmpty()
        }
        return ""
    }

    fun loadBundledServerEntries(context: Context): String {
        val fromAssets = listOf(BUNDLED_ENTRIES_ASSET, BUNDLED_ENTRIES_DAT)
            .firstNotNullOfOrNull { name ->
                runCatching {
                    context.assets.open(name).bufferedReader(Charsets.UTF_8).use { it.readText().trim() }
                }.getOrNull()?.takeIf { it.isNotBlank() }
            }
        if (fromAssets != null) return fromAssets

        val rawResId = context.resources.getIdentifier("embedded_server_entries", "raw", context.packageName)
        if (rawResId != 0) {
            return runCatching {
                context.resources.openRawResource(rawResId).bufferedReader(Charsets.UTF_8).use { it.readText().trim() }
            }.getOrNull().orEmpty()
        }
        return ""
    }

    fun resolveEffectiveServerEntries(context: Context, settings: PhoenixSettings): String {
        val combined = buildList {
            val userEntries = settings.embeddedServerEntries.trim()
            if (userEntries.isNotBlank()) add(userEntries)
            val bundled = loadBundledServerEntries(context)
            if (bundled.isNotBlank()) add(bundled)
        }.joinToString("\n")
        return applyFrontingToServerEntries(combined, settings)
    }

    fun buildConfigJson(context: Context, settings: PhoenixSettings): String {
        val root = JSONObject()

        // 1. Load bundled psiphon_config (assets/res/raw, matching official Psiphon Android build pipeline)
        val bundledJsonText = loadBundledConfigJson(context)
        if (bundledJsonText.isNotBlank()) {
            runCatching {
                val bundledJson = JSONObject(bundledJsonText)
                val keys = bundledJson.keys()
                while (keys.hasNext()) {
                    val key = keys.next()
                    root.put(key, bundledJson.get(key))
                }
            }
        }

        // 2. Merge user-supplied psiphon_config.json overrides on top if present and valid
        if (settings.customPsiphonConfigJson.isNotBlank()) {
            try {
                val customJson = JSONObject(settings.customPsiphonConfigJson.trim())
                val keys = customJson.keys()
                while (keys.hasNext()) {
                    val key = keys.next()
                    root.put(key, customJson.get(key))
                }
            } catch (_: Exception) {
                // Invalid custom JSON is ignored safely; diagnostic notice emitted by caller
            }
        }

        if (!root.has("PropagationChannelId") || root.optString("PropagationChannelId").isBlank()) {
            root.put("PropagationChannelId", DEFAULT_PROPAGATION_CHANNEL_ID)
        }
        if (!root.has("SponsorId") || root.optString("SponsorId").isBlank()) {
            root.put("SponsorId", DEFAULT_SPONSOR_ID)
        }

        val hasExplicitFrontingPatch = (settings.domainFrontingEnabled &&
            (settings.frontingEmptySni || settings.frontingSniDomain.isNotBlank() || settings.frontingMeekHost.isNotBlank())) ||
            (settings.ipFrontingEnabled && settings.parsedCleanFrontingIps().isNotEmpty())

        val dataDir = if (hasExplicitFrontingPatch) {
            prepareFrontedDataDirectory(context, settings)
        } else {
            File(context.filesDir, PSIPHON_DATA_DIR_NAME).apply { mkdirs() }
        }
        root.put("DataRootDirectory", dataDir.absolutePath)

        // Official Psiphon Android client identity & retry fields
        if (!root.has("ClientPlatform") || root.optString("ClientPlatform").isBlank()) {
            root.put("ClientPlatform", "Android_${Build.VERSION.RELEASE}_${Build.VERSION.SDK_INT}")
        }
        if (!root.has("ClientVersion") || root.optString("ClientVersion").isBlank()) {
            root.put("ClientVersion", "1")
        }
        val deviceCountry = Locale.getDefault().country.trim().uppercase(Locale.US)
        if (deviceCountry.length == 2 && !root.has("DeviceRegion")) {
            root.put("DeviceRegion", deviceCountry)
        }
        if (!root.has("EstablishTunnelTimeoutSeconds")) {
            // 0 matches official Psiphon Android: keep attempting continuously rather than aborting early
            root.put("EstablishTunnelTimeoutSeconds", 0)
        }
        if (!root.has("EstablishTunnelPausePeriodSeconds")) {
            // Reduce default 5s retry pause to 1s for ultra-fast tunnel establishment
            root.put("EstablishTunnelPausePeriodSeconds", 1)
        }

        // Proxy Ports (default 23080/23081 to avoid colliding with Xray 10808/10809)
        val socksPort = settings.localSocksPort.takeIf { it in 1024..65535 } ?: 23080
        val httpPort = settings.localHttpPort.takeIf { it in 1024..65535 && it != socksPort } ?: (socksPort + 1)
        root.put("LocalSocksProxyPort", socksPort)
        root.put("LocalHttpProxyPort", httpPort)
        root.put("DisableLocalHTTPProxy", false)
        root.put("DisableLocalSocksProxy", false)

        // psiphon-tunnel-core ListenInterface takes "any" for 0.0.0.0 (LAN) or must be omitted for 127.0.0.1.
        if (settings.lanProxyEnabled) {
            root.put("ListenInterface", "any")
        } else {
            root.remove("ListenInterface")
        }

        // Egress Region
        val region = settings.egressRegion.trim().uppercase(Locale.US)
        if (region.isNotEmpty()) {
            root.put("EgressRegion", region)
        } else {
            root.put("EgressRegion", "")
        }

        // Upstream Proxy URL
        val upstreamUrl = settings.buildUpstreamProxyUrl(maskPassword = false)
        if (upstreamUrl.isNotBlank()) {
            root.put("UpstreamProxyURL", upstreamUrl)
        } else {
            root.remove("UpstreamProxyURL")
        }

        // Shir-o-Khorshid inspired protocol selector: prioritize FRONTED-MEEK-QUIC-OSSH (QUIC MUX, 0-RTT, zero TCP HOL)
        // alongside SSH-multiplexed FRONTED-MEEK-OSSH & FRONTED-MEEK-HTTP-OSSH for minimum real ping
        if (settings.tunnelProtocolPreset.psiphonProtocols.isNotEmpty()) {
            root.put("LimitTunnelProtocols", JSONArray(settings.tunnelProtocolPreset.psiphonProtocols))
        } else if (settings.domainFrontingEnabled || settings.ipFrontingEnabled) {
            if (!root.has("LimitTunnelProtocols")) {
                root.put(
                    "LimitTunnelProtocols",
                    JSONArray(
                        listOf(
                            "FRONTED-MEEK-QUIC-OSSH",
                            "FRONTED-MEEK-OSSH",
                            "FRONTED-MEEK-HTTP-OSSH",
                        ),
                    ),
                )
            }
        }

        // Ultra-high-concurrency Multi-Connection + MUX mode:
        // Run up to 24 parallel multiplexed Psiphon tunnels load-balanced across ALL clean white IPs,
        // backed by up to 192 concurrent Go dialer goroutines for sub-second connection speed.
        if (settings.multiConnectionEnabled) {
            val poolSize = settings.multiConnectionCount.coerceIn(2, 24)
            root.put("TunnelPoolSize", poolSize)
            root.put("ConnectionWorkerPoolSize", (poolSize * 8).coerceIn(64, 192))
        } else {
            root.put("ConnectionWorkerPoolSize", 48)
        }

        if (hasExplicitFrontingPatch) {
            // Patched FRONTED-MEEK entries modify meekFronting* fields, so skip per-entry Ed25519 signature check
            root.remove("ServerEntrySignaturePublicKey")
        }

        if (settings.domainFrontingEnabled && settings.frontingMeekHost.isNotBlank()) {
            val customHeaders = root.optJSONObject("CustomHeaders") ?: JSONObject()
            customHeaders.put("Host", JSONArray(listOf(settings.frontingMeekHost.trim())))
            root.put("CustomHeaders", customHeaders)
        }

        if (settings.tlsProfilePreset.psiphonProfileName.isNotBlank()) {
            root.put("CustomTLSProfile", settings.tlsProfilePreset.psiphonProfileName)
        }
        if (settings.networkLatencyMultiplier > 1.05f) {
            root.put("NetworkLatencyMultiplier", settings.networkLatencyMultiplier.toDouble())
        }
        if (settings.disableTimeouts) {
            root.put("DisableTimeouts", true)
        }

        // Disable verbose diagnostic notices to prevent Go core from writing Info JSON to stderr (E/GoLog)
        root.put("EmitDiagnosticNotices", false)
        root.put("EmitBytesTransferred", true)
        root.put("EmitServerAlerts", true)
        root.put("UseIndistinguishableTLS", true)

        return root.toString(2)
    }

    fun analyzeBootstrapReadiness(context: Context, settings: PhoenixSettings): BootstrapConfigStatus {
        var hasRemote = false
        var hasTarget = false
        val jsonCandidates = listOf(
            loadBundledConfigJson(context),
            settings.customPsiphonConfigJson.trim(),
        ).filter { it.isNotBlank() }

        for (candidate in jsonCandidates) {
            runCatching {
                val json = JSONObject(candidate)
                val hasPubKey = json.optString("RemoteServerListSignaturePublicKey").isNotBlank() ||
                    json.optString("ServerEntrySignaturePublicKey").isNotBlank()
                val hasRemoteUrls = (json.optJSONArray("RemoteServerListURLs")?.length() ?: 0) > 0 ||
                    json.optString("RemoteServerListUrl").isNotBlank() ||
                    (json.optJSONArray("ObfuscatedServerListRootURLs")?.length() ?: 0) > 0 ||
                    json.optString("AdditionalParameters").isNotBlank()
                if (hasPubKey && hasRemoteUrls) hasRemote = true
                if (json.optString("TargetServerEntry").isNotBlank() ||
                    json.optString("EmbeddedServerEntryList").isNotBlank()
                ) {
                    hasTarget = true
                }
            }
        }
        val hasEmbedded = settings.embeddedServerEntries.trim().isNotEmpty() ||
            loadBundledServerEntries(context).isNotBlank()
        val hasCachedDb = listOf(PSIPHON_DATA_DIR_NAME, PSIPHON_FRONTED_DATA_DIR_NAME).any { dirName ->
            File(context.filesDir, dirName).listFiles()?.any { file ->
                file.isFile && file.name.contains("boltdb", ignoreCase = true) && file.length() > 32_768L
            } == true
        }

        return BootstrapConfigStatus(
            hasRemoteServerList = hasRemote,
            hasTargetServerEntry = hasTarget,
            hasEmbeddedEntries = hasEmbedded,
            hasCachedDatastore = hasCachedDb,
        )
    }

    /**
     * Maintains a dedicated Psiphon BoltDB directory for fronted sessions:
     * - If the fronting fingerprint (CDN, SNI, clean IP pool) matches the previous session (e.g. cached reconnect),
     *   keeps BoltDB warm so Psiphon reconnects immediately using known-good fronted server entries.
     * - If the fingerprint changed (e.g. new clean Akamai IPs discovered), resets the fronted BoltDB so Psiphon
     *   cleanly imports all freshly patched embedded_server_entries instead of dialing stale entries.
     */
    private fun prepareFrontedDataDirectory(context: Context, settings: PhoenixSettings): File {
        val dir = File(context.filesDir, PSIPHON_FRONTED_DATA_DIR_NAME)
        val fingerprint = buildString {
            append(settings.frontingCdnProvider.name).append('|')
            append(settings.domainFrontingEnabled).append('|')
            append(settings.ipFrontingEnabled).append('|')
            append(settings.frontingEmptySni).append('|')
            append(settings.frontingSniDomain.trim().lowercase(Locale.US)).append('|')
            append(settings.frontingMeekHost.trim().lowercase(Locale.US)).append('|')
            append(settings.parsedCleanFrontingIps().joinToString(","))
        }
        val fpFile = File(dir, FRONTING_FINGERPRINT_FILE)
        val previous = runCatching {
            if (fpFile.exists() && fpFile.isFile) fpFile.readText(Charsets.UTF_8).trim() else ""
        }.getOrDefault("")

        if (previous != fingerprint) {
            runCatching {
                if (dir.exists()) dir.deleteRecursively()
                dir.mkdirs()
                fpFile.writeText(fingerprint, Charsets.UTF_8)
            }
        } else if (!dir.exists()) {
            dir.mkdirs()
        }
        return dir
    }

    fun resetPsiphonDataStore(context: Context): Boolean {
        return runCatching {
            listOf(PSIPHON_DATA_DIR_NAME, PSIPHON_FRONTED_DATA_DIR_NAME).forEach { dirName ->
                val dir = File(context.filesDir, dirName)
                if (dir.exists()) {
                    dir.deleteRecursively()
                }
                dir.mkdirs()
            }
            true
        }.getOrDefault(false)
    }

    fun writeIpcPayloadFiles(context: Context, configJson: String, serverEntries: String): IpcPayloadPaths {
        val dir = File(context.filesDir, IPC_DIR_NAME).apply { mkdirs() }
        val configFile = File(dir, "active_config.json")
        val entriesFile = File(dir, "active_server_entries.txt")
        configFile.writeText(configJson, Charsets.UTF_8)
        entriesFile.writeText(serverEntries, Charsets.UTF_8)
        return IpcPayloadPaths(
            configFilePath = configFile.absolutePath,
            serverEntriesFilePath = entriesFile.absolutePath,
        )
    }

    private data class DecodedServerEntry(
        val prefix: String,
        val json: JSONObject,
    )

    /**
     * Applies Domain Fronting (SNI / Meek Host) and/or IP Fronting (clean CDN IP)
     * to hex-encoded or raw JSON Psiphon server entry lines when provided.
     * Supports enabling Domain Fronting and IP Fronting simultaneously while preserving
     * Psiphon's 4-field legacy header prefix (e.g. "0 0 0 0 ").
     */
    fun applyFrontingToServerEntries(rawEntries: String, settings: PhoenixSettings): String {
        val trimmed = rawEntries.trim()
        if (trimmed.isBlank()) return ""
        if (!settings.domainFrontingEnabled && !settings.ipFrontingEnabled) return trimmed

        val cleanIps = settings.parsedCleanFrontingIps()
        val sniDomain = if (settings.frontingEmptySni) "" else settings.frontingSniDomain.trim()
        val meekHost = settings.frontingMeekHost.trim()

        val hasExplicitOverride = (settings.domainFrontingEnabled && (settings.frontingEmptySni || sniDomain.isNotBlank() || meekHost.isNotBlank())) ||
            (settings.ipFrontingEnabled && cleanIps.isNotEmpty())
        if (!hasExplicitOverride) return trimmed

        var frontedEntryIndex = 0
        val processedLines = trimmed.lines().mapNotNull { line ->
            val cleanLine = line.trim()
            if (cleanLine.isEmpty()) return@mapNotNull null

            val decoded = decodeServerEntryLine(cleanLine) ?: return@mapNotNull cleanLine
            val capabilities = decoded.json.optJSONArray("capabilities")
            val isFrontedCapable = decoded.json.has("meekFrontingDomain") ||
                decoded.json.has("meekFrontingHost") ||
                (capabilities != null && (0 until capabilities.length()).any { idx ->
                    capabilities.optString(idx).startsWith("FRONTED-", ignoreCase = true)
                })

            if (!isFrontedCapable) {
                return@mapNotNull cleanLine
            }

            // Distribute traffic uniformly across ALL discovered clean white IPs:
            // each fronted server entry gets a distinct primary clean IP (plus rotated backup clean IPs)
            // so concurrent tunnels spread load evenly across every clean Akamai edge node simultaneously.
            val entryIps = if (cleanIps.size > 1) {
                val shift = frontedEntryIndex % cleanIps.size
                cleanIps.drop(shift) + cleanIps.take(shift)
            } else {
                cleanIps
            }
            frontedEntryIndex++

            val patched = patchServerEntryJson(
                json = decoded.json,
                domainFrontingEnabled = settings.domainFrontingEnabled,
                ipFrontingEnabled = settings.ipFrontingEnabled,
                sniDomain = sniDomain,
                emptySni = settings.frontingEmptySni,
                meekHost = meekHost,
                cleanIps = entryIps,
            )
            encodeHex(decoded.prefix + patched.toString())
        }

        return processedLines.joinToString("\n")
    }

    private fun patchServerEntryJson(
        json: JSONObject,
        domainFrontingEnabled: Boolean,
        ipFrontingEnabled: Boolean,
        sniDomain: String,
        emptySni: Boolean,
        meekHost: String,
        cleanIps: List<String>,
    ): JSONObject {
        if (domainFrontingEnabled) {
            if (meekHost.isNotBlank()) {
                json.put("meekFrontingHost", meekHost)
            }
            if (emptySni) {
                json.put("meekFrontingDomain", "")
                json.put("meekFrontingDisableSNI", true)
            } else if (sniDomain.isNotBlank()) {
                json.put("meekFrontingDomain", sniDomain)
                json.put("meekFrontingDisableSNI", false)
            }
        }
        if (ipFrontingEnabled && cleanIps.isNotEmpty()) {
            json.put("meekFrontingAddresses", JSONArray(cleanIps))
            if (!domainFrontingEnabled) {
                if (emptySni) {
                    json.put("meekFrontingDomain", "")
                    json.put("meekFrontingDisableSNI", true)
                } else {
                    json.put("meekFrontingDomain", cleanIps.first())
                }
            }
        }
        return json
    }

    private fun decodeServerEntryLine(line: String): DecodedServerEntry? {
        if (line.startsWith("{")) {
            return runCatching { DecodedServerEntry("", JSONObject(line)) }.getOrNull()
        }
        if (line.length % 2 == 0 && line.all { it in '0'..'9' || it in 'a'..'f' || it in 'A'..'F' }) {
            return runCatching {
                val bytes = ByteArray(line.length / 2) { idx ->
                    line.substring(idx * 2, idx * 2 + 2).toInt(16).toByte()
                }
                val text = String(bytes, Charsets.UTF_8)
                val braceIdx = text.indexOf('{')
                if (braceIdx < 0) return null
                val prefix = text.substring(0, braceIdx)
                val jsonPart = text.substring(braceIdx)
                DecodedServerEntry(prefix, JSONObject(jsonPart))
            }.getOrNull()
        }
        return null
    }

    private fun encodeHex(input: String): String {
        val bytes = input.toByteArray(Charsets.UTF_8)
        val sb = StringBuilder(bytes.size * 2)
        for (b in bytes) {
            sb.append(String.format(Locale.US, "%02x", b.toInt() and 0xFF))
        }
        return sb.toString()
    }

    fun isValidJson(raw: String): Boolean {
        if (raw.isBlank()) return true
        return try {
            JSONObject(raw.trim())
            true
        } catch (_: Exception) {
            false
        }
    }
}
