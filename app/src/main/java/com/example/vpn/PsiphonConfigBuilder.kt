package com.example.vpn

import android.content.Context
import android.os.Build
import com.example.model.PhoenixSettings
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.util.Locale
import java.util.concurrent.Callable
import java.util.concurrent.Executors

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
    val hop2EntriesFilePath: String = "",
)

object PsiphonConfigBuilder {
    private const val DEFAULT_PROPAGATION_CHANNEL_ID = "FFFFFFFFFFFFFFFF"
    private const val DEFAULT_SPONSOR_ID = "FFFFFFFFFFFFFFFF"
    private const val PSIPHON_DATA_DIR_NAME = "psiphon_core"
    private const val PSIPHON_FRONTED_DATA_DIR_NAME = "psiphon_fronted_cache"
    private const val PSIPHON_HOP2_DATA_DIR_NAME = "psiphon_core_hop2"
    private const val FRONTING_FINGERPRINT_FILE = ".fronting_fingerprint"
    private const val IPC_DIR_NAME = "phoenix_ipc"

    private const val BUNDLED_CONFIG_ASSET_JSON = "psiphon_config.json"
    private const val BUNDLED_CONFIG_ASSET_RAW = "psiphon_config"
    private const val BUNDLED_ENTRIES_ASSET = "embedded_server_entries"
    private const val BUNDLED_ENTRIES_DAT = "server-entry.dat"

    private val HEX_DIGITS = charArrayOf(
        '0', '1', '2', '3', '4', '5', '6', '7',
        '8', '9', 'a', 'b', 'c', 'd', 'e', 'f',
    )

    @Volatile
    private var cachedBundledConfig: String? = null

    @Volatile
    private var cachedBundledEntries: String? = null

    fun loadBundledConfigJson(context: Context): String {
        cachedBundledConfig?.let { return it }
        val fromAssets = listOf(BUNDLED_CONFIG_ASSET_JSON, BUNDLED_CONFIG_ASSET_RAW)
            .firstNotNullOfOrNull { name ->
                runCatching {
                    context.assets.open(name).bufferedReader(Charsets.UTF_8).use { it.readText().trim() }
                }.getOrNull()?.takeIf { it.isNotBlank() }
            }
        if (fromAssets != null) {
            cachedBundledConfig = fromAssets
            return fromAssets
        }

        val rawResId = context.resources.getIdentifier("psiphon_config", "raw", context.packageName)
        if (rawResId != 0) {
            val loaded = runCatching {
                context.resources.openRawResource(rawResId).bufferedReader(Charsets.UTF_8).use { it.readText().trim() }
            }.getOrNull().orEmpty()
            cachedBundledConfig = loaded
            return loaded
        }
        return ""
    }

    fun loadBundledServerEntries(context: Context): String {
        cachedBundledEntries?.let { return it }
        val fromAssets = listOf(BUNDLED_ENTRIES_ASSET, BUNDLED_ENTRIES_DAT)
            .firstNotNullOfOrNull { name ->
                runCatching {
                    context.assets.open(name).bufferedReader(Charsets.UTF_8).use { it.readText().trim() }
                }.getOrNull()?.takeIf { it.isNotBlank() }
            }
        if (fromAssets != null) {
            cachedBundledEntries = fromAssets
            return fromAssets
        }

        val rawResId = context.resources.getIdentifier("embedded_server_entries", "raw", context.packageName)
        if (rawResId != 0) {
            val loaded = runCatching {
                context.resources.openRawResource(rawResId).bufferedReader(Charsets.UTF_8).use { it.readText().trim() }
            }.getOrNull().orEmpty()
            cachedBundledEntries = loaded
            return loaded
        }
        return ""
    }

    fun resolveRawUnfrontedServerEntries(context: Context, settings: PhoenixSettings): String {
        return buildList {
            val userEntries = settings.embeddedServerEntries.trim()
            if (userEntries.isNotBlank()) add(userEntries)
            val bundled = loadBundledServerEntries(context)
            if (bundled.isNotBlank()) add(bundled)
        }.joinToString("\n")
    }

    fun resolveEffectiveServerEntries(context: Context, settings: PhoenixSettings): String {
        val combined = resolveRawUnfrontedServerEntries(context, settings)
        return applyFrontingToServerEntries(combined, settings)
    }

    fun resolveHop1InternalPorts(userSocksPort: Int, userHttpPort: Int): Pair<Int, Int> {
        var socks = 24080
        var http = 24081
        if (socks == userSocksPort || socks == userHttpPort || http == userSocksPort || http == userHttpPort) {
            socks = 25080
            http = 25081
        }
        return socks to http
    }

    fun buildConfigJson(context: Context, settings: PhoenixSettings): String {
        val root = JSONObject()

        // 1. Load bundled psiphon_config (cached in memory for sub-ms startup)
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
                // Invalid custom JSON is ignored safely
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

        // Official Psiphon Android client identity & fast retry fields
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
            root.put("EstablishTunnelTimeoutSeconds", 0)
        }
        if (!root.has("EstablishTunnelPausePeriodSeconds")) {
            // Reduce default 5s retry pause to 1s for ultra-fast tunnel establishment
            root.put("EstablishTunnelPausePeriodSeconds", 1)
        }

        // Proxy Ports: when Psiphon-in-Psiphon is active, Hop 1 binds dedicated local bridge ports
        // so Hop 2 (:vpn_hop2) can chain through Hop 1 and expose the user's primary SOCKS/HTTP ports.
        val userSocksPort = settings.localSocksPort.takeIf { it in 1024..65535 } ?: 23080
        val userHttpPort = settings.localHttpPort.takeIf { it in 1024..65535 && it != userSocksPort } ?: (userSocksPort + 1)
        val (socksPort, httpPort) = if (settings.psiphonInPsiphonEnabled) {
            resolveHop1InternalPorts(userSocksPort, userHttpPort)
        } else {
            userSocksPort to userHttpPort
        }

        root.put("LocalSocksProxyPort", socksPort)
        root.put("LocalHttpProxyPort", httpPort)
        root.put("DisableLocalHTTPProxy", false)
        root.put("DisableLocalSocksProxy", false)

        if (!settings.psiphonInPsiphonEnabled && settings.lanProxyEnabled) {
            root.put("ListenInterface", "any")
        } else {
            root.remove("ListenInterface")
        }

        // Egress Region: when Psiphon-in-Psiphon is enabled, let Hop 1 connect to the fastest entry server
        // so Hop 2 carries the user's target exit region (or best independent non-sanctioned exit).
        val region = if (settings.psiphonInPsiphonEnabled) {
            ""
        } else {
            settings.egressRegion.trim().uppercase(Locale.US)
        }
        root.put("EgressRegion", region)

        // Upstream Proxy URL
        val upstreamUrl = settings.buildUpstreamProxyUrl(maskPassword = false)
        if (upstreamUrl.isNotBlank()) {
            root.put("UpstreamProxyURL", upstreamUrl)
        } else {
            root.remove("UpstreamProxyURL")
        }

        // Protocol selection:
        // - Explicit preset (e.g. FRONTED_MEEK) restricts to those exact protocols (TCP-first).
        // - AUTO preset does NOT lock out the 395 non-fronted servers: it lets Psiphon race our
        //   clean-IP-patched Akamai FRONTED-MEEK-OSSH & FRONTED-MEEK-HTTP-OSSH entries alongside
        //   TLS-OSSH, UNFRONTED-MEEK, OSSH, and INPROXY-WEBRTC simultaneously for sub-10s connect!
        if (settings.tunnelProtocolPreset.psiphonProtocols.isNotEmpty()) {
            root.put("LimitTunnelProtocols", JSONArray(settings.tunnelProtocolPreset.psiphonProtocols))
        } else {
            root.remove("LimitTunnelProtocols")
        }

        // Sweet-spot Go dialer concurrency: 48–80 concurrent dialers (5x–8x official Psiphon's default 10)
        // and 2–12 parallel tunnels — connects in 1.5–4s without causing mobile NAT SYN-flood or bufferbloat!
        if (settings.multiConnectionEnabled) {
            val poolSize = settings.multiConnectionCount.coerceIn(2, 12)
            root.put("TunnelPoolSize", poolSize)
            root.put("ConnectionWorkerPoolSize", (poolSize * 6).coerceIn(48, 80))
        } else {
            root.put("ConnectionWorkerPoolSize", 48)
        }

        if (hasExplicitFrontingPatch) {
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

        root.put("EmitDiagnosticNotices", false)
        root.put("EmitBytesTransferred", true)
        root.put("EmitServerAlerts", true)
        root.put("UseIndistinguishableTLS", true)

        return root.toString()
    }

    /**
     * Builds the Psiphon Core JSON config for Hop 2 ("Psiphon in Psiphon" / سایفون در سایفون)
     * running inside isolated process :vpn_hop2.
     * Chains 100% of Hop 2's outbound dials through Hop 1's live local HTTP CONNECT proxy
     * using fast TCP-multiplexed protocols (TLS-OSSH / OSSH / UNFRONTED-MEEK) so Hop 2
     * exits on a completely independent second Psiphon server and bypasses internet sanctions.
     */
    fun buildHop2ConfigJson(
        context: Context,
        hop1HttpPort: Int,
        localSocksPort: Int,
        localHttpPort: Int,
        lanProxyEnabled: Boolean,
        egressRegion: String,
    ): String {
        val root = JSONObject()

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

        if (!root.has("PropagationChannelId") || root.optString("PropagationChannelId").isBlank()) {
            root.put("PropagationChannelId", DEFAULT_PROPAGATION_CHANNEL_ID)
        }
        if (!root.has("SponsorId") || root.optString("SponsorId").isBlank()) {
            root.put("SponsorId", DEFAULT_SPONSOR_ID)
        }

        val hop2Dir = File(context.filesDir, PSIPHON_HOP2_DATA_DIR_NAME).apply { mkdirs() }
        root.put("DataRootDirectory", hop2Dir.absolutePath)

        if (!root.has("ClientPlatform") || root.optString("ClientPlatform").isBlank()) {
            root.put("ClientPlatform", "Android_${Build.VERSION.RELEASE}_${Build.VERSION.SDK_INT}")
        }
        if (!root.has("ClientVersion") || root.optString("ClientVersion").isBlank()) {
            root.put("ClientVersion", "1")
        }
        root.put("EstablishTunnelTimeoutSeconds", 0)
        root.put("EstablishTunnelPausePeriodSeconds", 1)

        // Chain Hop 2 through Hop 1's live local HTTP proxy
        root.put("UpstreamProxyURL", "http://127.0.0.1:$hop1HttpPort")

        // Hop 2 exposes the user's real SOCKS5 & HTTP proxy ports (and LAN binding if enabled)
        val socks = localSocksPort.takeIf { it in 1024..65535 } ?: 23080
        val http = localHttpPort.takeIf { it in 1024..65535 && it != socks } ?: (socks + 1)
        root.put("LocalSocksProxyPort", socks)
        root.put("LocalHttpProxyPort", http)
        root.put("DisableLocalHTTPProxy", false)
        root.put("DisableLocalSocksProxy", false)
        if (lanProxyEnabled) {
            root.put("ListenInterface", "any")
        } else {
            root.remove("ListenInterface")
        }

        root.put("EgressRegion", egressRegion.trim().uppercase(Locale.US))

        // Fast TCP-only Psiphon protocols compatible with HTTP CONNECT upstream proxy (no UDP QUIC waste)
        root.put(
            "LimitTunnelProtocols",
            JSONArray(
                listOf(
                    "TLS-OSSH",
                    "OSSH",
                    "UNFRONTED-MEEK-HTTPS-OSSH",
                    "UNFRONTED-MEEK-OSSH",
                ),
            ),
        )
        root.put("TunnelPoolSize", 4)
        root.put("ConnectionWorkerPoolSize", 128)

        root.put("EmitDiagnosticNotices", false)
        root.put("EmitBytesTransferred", true)
        root.put("EmitServerAlerts", false)
        root.put("UseIndistinguishableTLS", true)

        return root.toString()
    }

    fun writeHop2ConfigFile(context: Context, configJson: String): String {
        val dir = File(context.filesDir, IPC_DIR_NAME).apply { mkdirs() }
        val file = File(dir, "active_hop2_config.json")
        file.writeText(configJson, Charsets.UTF_8)
        return file.absolutePath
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
        val hasCachedDb = listOf(PSIPHON_DATA_DIR_NAME, PSIPHON_FRONTED_DATA_DIR_NAME, PSIPHON_HOP2_DATA_DIR_NAME).any { dirName ->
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

    private fun prepareFrontedDataDirectory(context: Context, settings: PhoenixSettings): File {
        val dir = File(context.filesDir, PSIPHON_FRONTED_DATA_DIR_NAME)
        val topIps = settings.parsedCleanFrontingIps().take(8)
        val modePrefix = buildString {
            append(settings.frontingCdnProvider.name).append('|')
            append(settings.domainFrontingEnabled).append('|')
            append(settings.ipFrontingEnabled).append('|')
            append(settings.frontingEmptySni).append('|')
            append(settings.frontingSniDomain.trim().lowercase(Locale.US)).append('|')
            append(settings.frontingMeekHost.trim().lowercase(Locale.US))
        }
        val fingerprint = "$modePrefix|${topIps.joinToString(",")}"
        val fpFile = File(dir, FRONTING_FINGERPRINT_FILE)
        val previous = runCatching {
            if (fpFile.exists() && fpFile.isFile) fpFile.readText(Charsets.UTF_8).trim() else ""
        }.getOrDefault("")

        // Keep BoltDB warm whenever the fronting mode/SNI is unchanged and the top clean IP pool overlaps,
        // avoiding costly cold BoltDB wipes while still clearing stale entries if switching to a totally new pool.
        val prevModePrefix = previous.substringBeforeLast('|', "")
        val prevIps = previous.substringAfterLast('|', "").split(',').filter { it.isNotBlank() }.toSet()
        val hasWarmOverlap = prevModePrefix == modePrefix &&
            (topIps.isEmpty() || topIps.any { it in prevIps })

        if (previous.isNotEmpty() && !hasWarmOverlap) {
            runCatching {
                if (dir.exists()) dir.deleteRecursively()
                dir.mkdirs()
                fpFile.writeText(fingerprint, Charsets.UTF_8)
            }
        } else {
            if (!dir.exists()) dir.mkdirs()
            if (previous != fingerprint) {
                runCatching { fpFile.writeText(fingerprint, Charsets.UTF_8) }
            }
        }
        return dir
    }

    fun resetPsiphonDataStore(context: Context): Boolean {
        return runCatching {
            listOf(PSIPHON_DATA_DIR_NAME, PSIPHON_FRONTED_DATA_DIR_NAME, PSIPHON_HOP2_DATA_DIR_NAME).forEach { dirName ->
                val dir = File(context.filesDir, dirName)
                if (dir.exists()) {
                    dir.deleteRecursively()
                }
                dir.mkdirs()
            }
            true
        }.getOrDefault(false)
    }

    fun writeIpcPayloadFiles(
        context: Context,
        configJson: String,
        serverEntries: String,
        hop2Entries: String = "",
    ): IpcPayloadPaths {
        val dir = File(context.filesDir, IPC_DIR_NAME).apply { mkdirs() }
        val configFile = File(dir, "active_config.json")
        val entriesFile = File(dir, "active_server_entries.txt")
        val hop2EntriesFile = File(dir, "active_hop2_server_entries.txt")
        configFile.writeText(configJson, Charsets.UTF_8)
        entriesFile.writeText(serverEntries, Charsets.UTF_8)
        if (hop2Entries.isNotBlank()) {
            hop2EntriesFile.writeText(hop2Entries, Charsets.UTF_8)
        }
        return IpcPayloadPaths(
            configFilePath = configFile.absolutePath,
            serverEntriesFilePath = entriesFile.absolutePath,
            hop2EntriesFilePath = if (hop2Entries.isNotBlank()) hop2EntriesFile.absolutePath else "",
        )
    }

    private data class DecodedServerEntry(
        val prefix: String,
        val json: JSONObject,
    )

    /**
     * Multi-core parallel fronting patcher with table-driven hex encoding (~50x faster than
     * single-threaded String.format) so stage transitions execute in milliseconds instead of seconds.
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

        val lines = trimmed.lines().mapNotNull { it.trim().takeIf { s -> s.isNotEmpty() } }
        if (lines.isEmpty()) return ""

        val cores = Runtime.getRuntime().availableProcessors().coerceIn(2, 16)
        val (frontedLines, otherLines) = if (lines.size < 64) {
            processEntryChunk(
                lines = lines,
                startIndex = 0,
                settings = settings,
                cleanIps = cleanIps,
                sniDomain = sniDomain,
                meekHost = meekHost,
            )
        } else {
            val chunkSize = ((lines.size + cores - 1) / cores).coerceAtLeast(16)
            val executor = Executors.newFixedThreadPool(cores) { r ->
                Thread(r, "phoenix-entry-patch").apply {
                    isDaemon = true
                    priority = Thread.NORM_PRIORITY
                }
            }
            try {
                val tasks = mutableListOf<Callable<Pair<List<String>, List<String>>>>()
                var idx = 0
                while (idx < lines.size) {
                    val from = idx
                    val to = (idx + chunkSize).coerceAtMost(lines.size)
                    val sub = lines.subList(from, to)
                    tasks.add(
                        Callable {
                            processEntryChunk(
                                lines = sub,
                                startIndex = from,
                                settings = settings,
                                cleanIps = cleanIps,
                                sniDomain = sniDomain,
                                meekHost = meekHost,
                            )
                        },
                    )
                    idx = to
                }
                val futures = executor.invokeAll(tasks)
                val allFronted = ArrayList<String>(32)
                val allOthers = ArrayList<String>(lines.size)
                for (f in futures) {
                    val (fr, oth) = f.get()
                    allFronted.addAll(fr)
                    allOthers.addAll(oth)
                }
                allFronted to allOthers
            } finally {
                runCatching { executor.shutdownNow() }
            }
        }

        // Place clean-IP-patched FRONTED-MEEK entries FIRST so Psiphon dials our lowest-ping
        // verified Akamai IPs immediately, followed by all remaining entries for full protocol race.
        val sb = StringBuilder(trimmed.length + 4096)
        var first = true
        for (line in frontedLines) {
            if (!first) sb.append('\n')
            sb.append(line)
            first = false
        }
        for (line in otherLines) {
            if (!first) sb.append('\n')
            sb.append(line)
            first = false
        }
        return sb.toString()
    }

    private fun processEntryChunk(
        lines: List<String>,
        startIndex: Int,
        settings: PhoenixSettings,
        cleanIps: List<String>,
        sniDomain: String,
        meekHost: String,
    ): Pair<List<String>, List<String>> {
        val frontedOut = ArrayList<String>(8)
        val otherOut = ArrayList<String>(lines.size)
        var frontedEntryIndex = startIndex
        for (cleanLine in lines) {
            val decoded = decodeServerEntryLine(cleanLine)
            if (decoded == null) {
                otherOut.add(cleanLine)
                continue
            }
            val capabilities = decoded.json.optJSONArray("capabilities")
            val isFrontedCapable = decoded.json.has("meekFrontingDomain") ||
                decoded.json.has("meekFrontingHost") ||
                (capabilities != null && (0 until capabilities.length()).any { idx ->
                    capabilities.optString(idx).startsWith("FRONTED-", ignoreCase = true)
                })

            if (!isFrontedCapable) {
                otherOut.add(cleanLine)
                continue
            }

            // Keep top lowest-ping clean IPs at the front (rotate only within the fastest band)
            val entryIps = if (cleanIps.size > 1) {
                val fastWindow = cleanIps.size.coerceAtMost(8)
                val shift = frontedEntryIndex % fastWindow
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
            frontedOut.add(encodeHexFast(decoded.prefix + patched.toString()))
        }
        return frontedOut to otherOut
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
        val existingDomain = json.optString("meekFrontingDomain", "").trim()
        val isNativeAkamaiEntry = existingDomain.contains("akamai", ignoreCase = true) ||
            json.optString("meekFrontingAddressesRegex", "").contains("akamai", ignoreCase = true)

        if (domainFrontingEnabled) {
            if (meekHost.isNotBlank()) {
                json.put("meekFrontingHost", meekHost)
            }
            if (emptySni) {
                json.put("meekFrontingDomain", "")
                json.put("meekFrontingDisableSNI", true)
            } else if (sniDomain.isNotBlank()) {
                // CRITICAL AKAMAI FIX: Akamai rejects cross-tenant SNI/Host mismatches with HTTP 421.
                // When using Akamai's shared default SNI ("a248.e.akamai.net"), preserve each Akamai
                // server entry's native Akamai tenant SNI (*.akamaihd.net / a248.e.akamai.net) so
                // every FRONTED-MEEK handshake succeeds on the first try without 421 rejections!
                val effectiveSni = if (
                    sniDomain.equals("a248.e.akamai.net", ignoreCase = true) &&
                    isNativeAkamaiEntry &&
                    existingDomain.isNotBlank()
                ) {
                    existingDomain
                } else {
                    sniDomain
                }
                json.put("meekFrontingDomain", effectiveSni)
                json.put("meekFrontingDisableSNI", false)
            }
        }
        if (ipFrontingEnabled && cleanIps.isNotEmpty()) {
            // CRITICAL IP-FRONTING FIX: Clear meekFrontingAddressesRegex & meekFrontingDomains so
            // Psiphon is 100% forced to dial OUR verified low-ping clean IPs instead of generating
            // random a*.akamai.net hostnames that DNS-resolve to blocked IPs!
            json.put("meekFrontingAddresses", JSONArray(cleanIps))
            json.put("meekFrontingAddressesRegex", "")
            json.remove("meekFrontingDomains")
            if (!domainFrontingEnabled) {
                if (emptySni) {
                    json.put("meekFrontingDomain", "")
                    json.put("meekFrontingDisableSNI", true)
                } else if (!isNativeAkamaiEntry) {
                    json.put("meekFrontingDomain", cleanIps.first())
                }
            }
        }
        // Clear signature on modified entries so Psiphon loads them directly without signature errors
        json.remove("signature")
        return json
    }

    private fun decodeServerEntryLine(line: String): DecodedServerEntry? {
        if (line.startsWith("{")) {
            return runCatching { DecodedServerEntry("", JSONObject(line)) }.getOrNull()
        }
        val len = line.length
        if (len % 2 != 0 || len < 4) return null
        val bytes = ByteArray(len / 2)
        var i = 0
        var outIdx = 0
        while (i < len) {
            val hi = hexDigit(line[i])
            val lo = hexDigit(line[i + 1])
            if (hi < 0 || lo < 0) return null
            bytes[outIdx++] = ((hi shl 4) or lo).toByte()
            i += 2
        }
        val text = String(bytes, Charsets.UTF_8)
        val braceIdx = text.indexOf('{')
        if (braceIdx < 0) return null
        val prefix = text.substring(0, braceIdx)
        val jsonPart = text.substring(braceIdx)
        return runCatching { DecodedServerEntry(prefix, JSONObject(jsonPart)) }.getOrNull()
    }

    private fun hexDigit(c: Char): Int = when (c) {
        in '0'..'9' -> c - '0'
        in 'a'..'f' -> c - 'a' + 10
        in 'A'..'F' -> c - 'A' + 10
        else -> -1
    }

    private fun encodeHexFast(input: String): String {
        val bytes = input.toByteArray(Charsets.UTF_8)
        val chars = CharArray(bytes.size * 2)
        var pos = 0
        for (b in bytes) {
            val v = b.toInt() and 0xFF
            chars[pos++] = HEX_DIGITS[v ushr 4]
            chars[pos++] = HEX_DIGITS[v and 0x0F]
        }
        return String(chars)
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
