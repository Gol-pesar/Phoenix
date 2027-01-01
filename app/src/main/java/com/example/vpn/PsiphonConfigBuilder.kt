package com.example.vpn

import android.content.Context
import android.os.Build
import com.example.model.DpiEvasionMode
import com.example.model.PhoenixSettings
import com.example.model.TlsProfilePreset
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.util.Locale
import java.util.concurrent.Callable
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicInteger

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
    private const val PSIPHON_HOP2_DATA_DIR_NAME = "psiphon_hop2_core"
    private const val PSIPHON_RACER_DATA_DIR_NAME = "psiphon_direct_racer"
    private const val FRONTING_FINGERPRINT_FILE = ".fronting_fingerprint"
    private const val IPC_DIR_NAME = "phoenix_ipc"

    private val tlsRotationCounter = AtomicInteger(0)
    private val autoRotateTlsProfiles = listOf(
        "Randomized",
        "Chrome120",
        "Firefox120",
        "iOS14",
    )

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

    @Volatile
    private var cachedParsedRawText: String? = null

    @Volatile
    private var cachedParsedEntries: List<ParsedServerLine>? = null

    private data class ParsedServerLine(
        val rawLine: String,
        val isFrontedCapable: Boolean,
        val isAkamaiFronted: Boolean,
        val prefix: String,
        val jsonText: String,
        val region: String = "",
        val ipAddress: String = "",
        val providerId: String = "",
        val frontingProviderId: String = "",
        val meekFrontingHost: String = "",
    )

    @Volatile
    private var cachedPrimaryAkamaiMeekHost: String? = null

    /**
     * Extracts the primary real Psiphon `meekFrontingHost` (e.g. `*.psiphon3.com`) from bundled
     * Akamai server entries so `FrontingIpScanner` can rank IPs on Psiphon's exact Akamai tenant
     * cluster (`isClusterMatch = true`) at the very top of the clean IP pool.
     */
    fun extractPrimaryAkamaiMeekHost(context: Context): String {
        cachedPrimaryAkamaiMeekHost?.let { return it }
        val raw = loadBundledServerEntries(context).trim()
        if (raw.isBlank()) return ""
        val parsed = getOrParseEntries(raw)
        val counts = LinkedHashMap<String, Int>()
        for (entry in parsed) {
            if (!entry.isAkamaiFronted) continue
            val host = entry.meekFrontingHost.trim()
            if (host.isNotEmpty() && host.contains('.')) {
                counts[host] = (counts[host] ?: 0) + 1
            }
        }
        val best = counts.entries.maxByOrNull { it.value }?.key.orEmpty()
        cachedPrimaryAkamaiMeekHost = best
        return best
    }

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

    fun resolveEffectiveServerEntries(
        context: Context,
        settings: PhoenixSettings,
        prioritizedRegions: List<String> = emptyList(),
        prioritizedServerIps: List<String> = emptyList(),
    ): String {
        val combined = resolveRawUnfrontedServerEntries(context, settings)
        val restrictedIds = RestrictedProviderRegistry.getRestrictedIds(context)
        return applyFrontingToServerEntries(
            rawEntries = combined,
            settings = settings,
            prioritizedRegions = prioritizedRegions,
            prioritizedServerIps = prioritizedServerIps,
            restrictedProviderIds = restrictedIds,
        )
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

    fun resolveRacerPorts(userSocksPort: Int, userHttpPort: Int): Pair<Int, Int> {
        val (hop1Socks, hop1Http) = resolveHop1InternalPorts(userSocksPort, userHttpPort)
        val occupied = setOf(userSocksPort, userHttpPort, hop1Socks, hop1Http)
        var socks = 26080
        var http = 26081
        while (socks in occupied || http in occupied) {
            socks += 2
            http = socks + 1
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

        // Proxy Ports: when a 2nd hop (Psiphon in Psiphon OR Psiphon + CloudFlare) is active,
        // Hop 1 binds dedicated internal local ports while Hop 2 exposes the user's primary ports.
        val isTwoHop = settings.psiphonCloudflareEnabled || settings.psiphonInPsiphonEnabled
        val userSocksPort = settings.localSocksPort.takeIf { it in 1024..65535 } ?: 23080
        val userHttpPort = settings.localHttpPort.takeIf { it in 1024..65535 && it != userSocksPort } ?: (userSocksPort + 1)
        val (socksPort, httpPort) = if (isTwoHop) {
            resolveHop1InternalPorts(userSocksPort, userHttpPort)
        } else {
            userSocksPort to userHttpPort
        }

        root.put("LocalSocksProxyPort", socksPort)
        root.put("LocalHttpProxyPort", httpPort)
        root.put("DisableLocalHTTPProxy", false)
        root.put("DisableLocalSocksProxy", false)

        if (!isTwoHop && settings.lanProxyEnabled) {
            root.put("ListenInterface", "any")
        } else {
            root.remove("ListenInterface")
        }

        // Egress Region: when a 2nd hop is enabled, let Hop 1 connect to the fastest reachable server
        // while Hop 2 (Psiphon #2 or CloudFlare Worker) locks & stabilizes the user's target country.
        val region = if (isTwoHop) {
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

        // Protocol selection (Psiphon Protocol-Aware Optimization):
        // - Explicit preset (e.g. FRONTED_MEEK) restricts Psiphon to those exact protocols.
        // - AUTO + Anti-DPI local HTTP proxy active: restrict to TCP-compatible Psiphon protocols
        //   (FRONTED-MEEK-OSSH, FRONTED-MEEK-HTTP-OSSH, TLS-OSSH, UNFRONTED-MEEK-HTTPS-OSSH, OSSH)
        //   so Psiphon NEVER wastes workers trying UDP/QUIC or WebRTC INPROXY over an HTTP proxy!
        // - AUTO + Anti-DPI OFF: leave LimitTunnelProtocols unset so Psiphon races ALL protocols
        //   (FRONTED-MEEK-OSSH, FRONTED-MEEK-QUIC-OSSH, TLS-OSSH, QUIC-OSSH, OSSH, INPROXY) natively!
        if (settings.tunnelProtocolPreset.psiphonProtocols.isNotEmpty()) {
            root.put("LimitTunnelProtocols", JSONArray(settings.tunnelProtocolPreset.psiphonProtocols))
        } else if (settings.dpiEvasionMode != DpiEvasionMode.OFF && upstreamUrl.isBlank()) {
            root.put(
                "LimitTunnelProtocols",
                JSONArray(
                    listOf(
                        "FRONTED-MEEK-OSSH",
                        "FRONTED-MEEK-HTTP-OSSH",
                        "TLS-OSSH",
                        "UNFRONTED-MEEK-HTTPS-OSSH",
                        "UNFRONTED-MEEK-OSSH",
                        "OSSH",
                        "SSH",
                    ),
                ),
            )
        }

        // Carrier-safe high-speed Go dialer concurrency: 24–32 simultaneous dials (2.4–3.2x official
        // Psiphon's default of 10) gives fast connection establishment while staying safely below
        // Iranian mobile CGNAT SYN-rate throttling thresholds (64–80 workers trips carrier rate limits).
        val effectivePoolSize = if (settings.multiConnectionEnabled) {
            settings.multiConnectionCount.coerceIn(2, 4)
        } else {
            1
        }
        root.put("TunnelPoolSize", effectivePoolSize)
        val workerPoolSize = if (effectivePoolSize > 1) {
            (effectivePoolSize * 12).coerceIn(24, 32)
        } else {
            24
        }
        root.put("ConnectionWorkerPoolSize", workerPoolSize)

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
        } else if (settings.dpiAutoTlsRotate && settings.tlsProfilePreset == TlsProfilePreset.AUTO) {
            val rotated = autoRotateTlsProfiles[tlsRotationCounter.getAndIncrement() % autoRotateTlsProfiles.size]
            root.put("CustomTLSProfile", rotated)
        }
        if (settings.dpiEvasionMode != DpiEvasionMode.OFF) {
            root.put("UseFragmentor", true)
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
     * Builds the Psiphon configuration for Hop 2 (Psiphon in Psiphon — isolated `:vpn_hop2` process).
     * Chains over Hop 1's local HTTP proxy (`127.0.0.1:<hop1HttpPort>`) and locks `EgressRegion`
     * onto the user's chosen country so Hop 2 guarantees the target country even when Hop 1 cannot!
     */
    fun buildHop2ConfigJson(
        context: Context,
        settings: PhoenixSettings,
        hop1HttpPort: Int,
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
        if (settings.customPsiphonConfigJson.isNotBlank()) {
            runCatching {
                val customJson = JSONObject(settings.customPsiphonConfigJson.trim())
                val keys = customJson.keys()
                while (keys.hasNext()) {
                    val key = keys.next()
                    root.put(key, customJson.get(key))
                }
            }
        }

        if (!root.has("PropagationChannelId") || root.optString("PropagationChannelId").isBlank()) {
            root.put("PropagationChannelId", DEFAULT_PROPAGATION_CHANNEL_ID)
        }
        if (!root.has("SponsorId") || root.optString("SponsorId").isBlank()) {
            root.put("SponsorId", DEFAULT_SPONSOR_ID)
        }

        val targetRegion = settings.egressRegion.trim().uppercase(Locale.US)
        val hop2DataDir = prepareHop2DataDirectory(context, targetRegion)
        root.put("DataRootDirectory", hop2DataDir.absolutePath)
        root.put("ClientPlatform", "Android_${Build.VERSION.RELEASE}_${Build.VERSION.SDK_INT}")
        root.put("ClientVersion", "1")
        root.put("EstablishTunnelTimeoutSeconds", 0)
        root.put("EstablishTunnelPausePeriodSeconds", 1)

        // Expose user's primary SOCKS5 & HTTP ports (with optional LAN sharing)
        val userSocksPort = settings.localSocksPort.takeIf { it in 1024..65535 } ?: 23080
        val userHttpPort = settings.localHttpPort.takeIf { it in 1024..65535 && it != userSocksPort } ?: (userSocksPort + 1)
        root.put("LocalSocksProxyPort", userSocksPort)
        root.put("LocalHttpProxyPort", userHttpPort)
        root.put("DisableLocalHTTPProxy", false)
        root.put("DisableLocalSocksProxy", false)
        if (settings.lanProxyEnabled) {
            root.put("ListenInterface", "any")
        } else {
            root.remove("ListenInterface")
        }

        // Lock Hop 2 strictly onto the user's chosen Egress Region (or AUTO if blank)
        root.put("EgressRegion", targetRegion)

        // Chain Hop 2 through Hop 1's live Psiphon tunnel
        root.put("UpstreamProxyURL", "http://127.0.0.1:$hop1HttpPort")

        // Since Hop 2 runs inside Hop 1's encrypted tunnel, use fast unfronted protocols with full region coverage
        root.put(
            "LimitTunnelProtocols",
            JSONArray(listOf("OSSH", "SSH", "TLS-OSSH", "UNFRONTED-MEEK-HTTPS-OSSH", "UNFRONTED-MEEK-OSSH")),
        )
        if (settings.networkLatencyMultiplier > 1.05f) {
            root.put("NetworkLatencyMultiplier", settings.networkLatencyMultiplier.toDouble())
        }
        root.put("TunnelPoolSize", 1)
        root.put("ConnectionWorkerPoolSize", 24)
        root.put("EmitDiagnosticNotices", false)
        root.put("EmitBytesTransferred", true)
        root.put("EmitServerAlerts", true)
        root.put("UseIndistinguishableTLS", true)

        return root.toString()
    }

    /**
     * Builds the dedicated Psiphon configuration for the isolated Non-Auto / Direct Racer (`:vpn_racer`).
     * Runs with the user's exact Manual/Direct settings (ALL Psiphon protocols natively including
     * QUIC/UDP, Inproxy WebRTC, OSSH, TLS, MEEK) in its own isolated BoltDB datastore and ports
     * so it can race live side-by-side against Auto Mode with zero lock or port collisions!
     */
    fun buildDirectRacerConfigJson(context: Context, settings: PhoenixSettings): String {
        val base = buildConfigJson(context, settings)
        val root = runCatching { JSONObject(base) }.getOrElse { JSONObject() }
        val racerDir = File(context.filesDir, PSIPHON_RACER_DATA_DIR_NAME).apply { mkdirs() }
        root.put("DataRootDirectory", racerDir.absolutePath)

        val userSocksPort = settings.localSocksPort.takeIf { it in 1024..65535 } ?: 23080
        val userHttpPort = settings.localHttpPort.takeIf { it in 1024..65535 && it != userSocksPort } ?: (userSocksPort + 1)
        val (racerSocks, racerHttp) = resolveRacerPorts(userSocksPort, userHttpPort)
        root.put("LocalSocksProxyPort", racerSocks)
        root.put("LocalHttpProxyPort", racerHttp)
        root.put("EstablishTunnelPausePeriodSeconds", 1)
        root.put("TunnelPoolSize", 1)
        root.put("ConnectionWorkerPoolSize", 24)
        root.put("NetworkLatencyMultiplier", 3.0)
        root.put("UseIndistinguishableTLS", true)
        return root.toString()
    }

    private fun prepareHop2DataDirectory(context: Context, targetRegion: String): File {
        val dir = File(context.filesDir, PSIPHON_HOP2_DATA_DIR_NAME)
        val marker = File(dir, ".hop2_region")
        val prevRegion = runCatching {
            if (marker.exists() && marker.isFile) marker.readText(Charsets.UTF_8).trim().uppercase(Locale.US) else ""
        }.getOrDefault("")
        // When switching to a different locked country, clear stale Hop 2 BoltDB cache so Psiphon #2
        // does not stick to cached endpoints from the previous country.
        if (prevRegion.isNotEmpty() && prevRegion != targetRegion) {
            runCatching {
                if (dir.exists()) dir.deleteRecursively()
            }
        }
        if (!dir.exists()) dir.mkdirs()
        runCatching { marker.writeText(targetRegion, Charsets.UTF_8) }
        return dir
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

        // Keep BoltDB warm when CDN provider, fronting flags, AND top clean IPs match; if a fresh
        // scan discovers a brand-new set of clean IPs, refresh psiphon_fronted_cache cleanly so stale
        // dead fronting IPs from prior sessions are never re-dialed before the fresh clean IPs.
        val prevParts = previous.split('|')
        val curParts = fingerprint.split('|')
        val prevTop2 = prevParts.getOrNull(6).orEmpty().split(',').take(2)
        val curTop2 = curParts.getOrNull(6).orEmpty().split(',').take(2)
        val sameTopIps = !settings.ipFrontingEnabled || prevTop2 == curTop2
        val hasWarmOverlap = prevParts.size >= 3 && curParts.size >= 3 &&
            prevParts[0] == curParts[0] &&
            prevParts[1] == curParts[1] &&
            prevParts[2] == curParts[2] &&
            sameTopIps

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
        RestrictedProviderRegistry.clear(context)
        return runCatching {
            listOf(
                PSIPHON_DATA_DIR_NAME,
                PSIPHON_FRONTED_DATA_DIR_NAME,
                PSIPHON_HOP2_DATA_DIR_NAME,
                PSIPHON_RACER_DATA_DIR_NAME,
            ).forEach { dirName ->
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
    ): IpcPayloadPaths {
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

    fun writeHop2IpcPayloadFiles(
        context: Context,
        configJson: String,
        serverEntries: String,
    ): IpcPayloadPaths {
        val dir = File(context.filesDir, IPC_DIR_NAME).apply { mkdirs() }
        val configFile = File(dir, "hop2_config.json")
        val entriesFile = File(dir, "hop2_server_entries.txt")
        configFile.writeText(configJson, Charsets.UTF_8)
        entriesFile.writeText(serverEntries, Charsets.UTF_8)
        return IpcPayloadPaths(
            configFilePath = configFile.absolutePath,
            serverEntriesFilePath = entriesFile.absolutePath,
        )
    }

    fun writeRacerIpcPayloadFiles(
        context: Context,
        configJson: String,
        serverEntries: String,
    ): IpcPayloadPaths {
        val dir = File(context.filesDir, IPC_DIR_NAME).apply { mkdirs() }
        val configFile = File(dir, "racer_config.json")
        val entriesFile = File(dir, "racer_server_entries.txt")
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
     * Ultra-fast RAM-cached fronting patcher: parses & classifies bundled server entries ONCE
     * so subsequent step transitions patch ONLY the few fronted entries in < 10 ms!
     */
    fun applyFrontingToServerEntries(
        rawEntries: String,
        settings: PhoenixSettings,
        prioritizedRegions: List<String> = emptyList(),
        prioritizedServerIps: List<String> = emptyList(),
        restrictedProviderIds: Set<String> = emptySet(),
    ): String {
        val trimmed = rawEntries.trim()
        if (trimmed.isBlank()) return ""

        val explicitRegion = if (settings.isDoubleHopActive) "" else settings.egressRegion.trim().uppercase(Locale.US)
        val regionRankMap = LinkedHashMap<String, Int>(prioritizedRegions.size + 1)
        if (explicitRegion.length == 2) {
            regionRankMap[explicitRegion] = 0
        }
        prioritizedRegions.forEach { code ->
            val clean = code.trim().uppercase(Locale.US)
            if (clean.length == 2 && clean !in regionRankMap) {
                regionRankMap[clean] = regionRankMap.size
            }
        }
        val ipRankMap = LinkedHashMap<String, Int>(prioritizedServerIps.size)
        prioritizedServerIps.forEach { rawIp ->
            val cleanIp = rawIp.trim()
            if (cleanIp.isNotEmpty() && cleanIp !in ipRankMap) {
                ipRankMap[cleanIp] = ipRankMap.size
            }
        }
        val hasPriorityOrder = regionRankMap.isNotEmpty() || ipRankMap.isNotEmpty() || restrictedProviderIds.isNotEmpty()

        fun isRestricted(entry: ParsedServerLine, isPatchedFronted: Boolean): Boolean {
            if (isPatchedFronted || restrictedProviderIds.isEmpty()) return false
            return (entry.providerId.isNotEmpty() && entry.providerId in restrictedProviderIds) ||
                (entry.frontingProviderId.isNotEmpty() && entry.frontingProviderId in restrictedProviderIds)
        }

        fun priorityScore(entry: ParsedServerLine, isPatchedFronted: Boolean): Int {
            // Demote dynamically detected carrier-restricted provider IDs to the very bottom so
            // Psiphon dials unrestricted, live servers on attempt #1 instead of hitting SkipServerEntry!
            if (isRestricted(entry, isPatchedFronted)) {
                return 100_000 + (regionRankMap[entry.region] ?: 500)
            }
            val ipRank = ipRankMap[entry.ipAddress]
            val regRank = regionRankMap[entry.region]
            return when {
                explicitRegion.length == 2 && entry.region == explicitRegion && ipRank != null -> ipRank
                explicitRegion.length == 2 && entry.region == explicitRegion && isPatchedFronted -> 900
                explicitRegion.length == 2 && entry.region == explicitRegion -> 1_000
                isPatchedFronted && explicitRegion.isBlank() -> 1_500
                ipRank != null -> 2_000 + ipRank
                isPatchedFronted -> 8_000
                regRank != null -> 10_000 + regRank
                else -> 50_000
            }
        }

        val cleanIps = settings.parsedCleanFrontingIps()
        val sniList = if (settings.frontingEmptySni) {
            emptyList()
        } else {
            settings.frontingSniDomain
                .split(',', ';', '\n')
                .map { it.trim() }
                .filter { it.isNotEmpty() }
                .flatMap { token ->
                    if (token.equals("ALL", ignoreCase = true)) {
                        com.example.model.FrontingCdnProvider.AKAMAI.allScanSnis + "EMPTY"
                    } else {
                        listOf(token)
                    }
                }
                .distinct()
        }
        val meekHost = settings.frontingMeekHost.trim()

        val hasExplicitOverride = (settings.domainFrontingEnabled && (settings.frontingEmptySni || sniList.isNotEmpty() || meekHost.isNotBlank())) ||
            (settings.ipFrontingEnabled && cleanIps.isNotEmpty())

        if ((!settings.domainFrontingEnabled && !settings.ipFrontingEnabled) || !hasExplicitOverride) {
            if (!hasPriorityOrder) return trimmed
            val parsedDirect = getOrParseEntries(trimmed)
            if (parsedDirect.isEmpty()) return trimmed
            return parsedDirect
                .sortedBy { priorityScore(it, isPatchedFronted = false) }
                .joinToString("\n") { it.rawLine }
        }

        val rawParsed = getOrParseEntries(trimmed)
        if (rawParsed.isEmpty()) return ""

        val onlyFrontedNeeded = settings.tunnelProtocolPreset == com.example.model.TunnelProtocolPreset.FRONTED_MEEK &&
            rawParsed.any { it.isAkamaiFronted }

        val rankedOutput = ArrayList<Pair<Int, String>>(rawParsed.size)
        var frontedEntryIndex = 0

        for (entry in rawParsed) {
            if (!entry.isAkamaiFronted) {
                if (!onlyFrontedNeeded) {
                    rankedOutput.add(priorityScore(entry, isPatchedFronted = false) to entry.rawLine)
                }
                continue
            }
            // Activate 100% of ALL scanned clean IPs (whether 1 IP or 100+ IPs!) in meekFrontingAddresses:
            // Rotate the lead IP across the fastest top window so parallel fronted entries spread cleanly
            // across top low-ping edges while every single discovered clean IP remains active in the list!
            val entryIps = if (cleanIps.size > 1) {
                val leadWindow = cleanIps.size.coerceAtMost(12)
                val shift = frontedEntryIndex % leadWindow
                cleanIps.drop(shift) + cleanIps.take(shift)
            } else {
                cleanIps
            }
            val chosenSniToken = when {
                settings.frontingEmptySni -> "EMPTY"
                sniList.isNotEmpty() -> sniList[frontedEntryIndex % sniList.size]
                else -> ""
            }
            val entryEmptySni = settings.frontingEmptySni || chosenSniToken.equals("EMPTY", ignoreCase = true)
            val entrySniDomain = if (entryEmptySni) "" else chosenSniToken
            frontedEntryIndex++

            val jsonCopy = runCatching { JSONObject(entry.jsonText) }.getOrNull()
            if (jsonCopy == null) {
                if (!onlyFrontedNeeded) {
                    rankedOutput.add(priorityScore(entry, isPatchedFronted = false) to entry.rawLine)
                }
                continue
            }
            val patched = patchServerEntryJson(
                json = jsonCopy,
                domainFrontingEnabled = settings.domainFrontingEnabled,
                ipFrontingEnabled = settings.ipFrontingEnabled,
                sniDomain = entrySniDomain,
                emptySni = entryEmptySni,
                meekHost = meekHost,
                cleanIps = entryIps,
            )
            rankedOutput.add(
                priorityScore(entry, isPatchedFronted = true) to encodeHexFast(entry.prefix + patched.toString()),
            )
        }

        rankedOutput.sortBy { it.first }
        val sb = StringBuilder(rankedOutput.sumOf { it.second.length + 1 }.coerceAtLeast(4096))
        for ((idx, pair) in rankedOutput.withIndex()) {
            if (idx > 0) sb.append('\n')
            sb.append(pair.second)
        }
        return sb.toString()
    }

    private fun getOrParseEntries(trimmed: String): List<ParsedServerLine> {
        if (cachedParsedRawText == trimmed) {
            cachedParsedEntries?.let { return it }
        }
        val lines = trimmed.lines().mapNotNull { it.trim().takeIf { s -> s.isNotEmpty() } }
        if (lines.isEmpty()) return emptyList()

        val cores = Runtime.getRuntime().availableProcessors().coerceIn(2, 16)
        val parsed = if (lines.size < 64) {
            parseEntryChunk(lines)
        } else {
            val chunkSize = ((lines.size + cores - 1) / cores).coerceAtLeast(16)
            val executor = Executors.newFixedThreadPool(cores) { r ->
                Thread(r, "phoenix-entry-parse").apply {
                    isDaemon = true
                    priority = Thread.NORM_PRIORITY
                }
            }
            try {
                val tasks = mutableListOf<Callable<List<ParsedServerLine>>>()
                var idx = 0
                while (idx < lines.size) {
                    val sub = lines.subList(idx, (idx + chunkSize).coerceAtMost(lines.size))
                    tasks.add(Callable { parseEntryChunk(sub) })
                    idx += chunkSize
                }
                val out = ArrayList<ParsedServerLine>(lines.size)
                for (f in executor.invokeAll(tasks)) {
                    out.addAll(f.get())
                }
                out
            } finally {
                runCatching { executor.shutdownNow() }
            }
        }
        cachedParsedRawText = trimmed
        cachedParsedEntries = parsed
        return parsed
    }

    private fun parseEntryChunk(lines: List<String>): List<ParsedServerLine> {
        val out = ArrayList<ParsedServerLine>(lines.size)
        for (cleanLine in lines) {
            val decoded = decodeServerEntryLine(cleanLine)
            if (decoded == null) {
                out.add(ParsedServerLine(cleanLine, false, false, "", ""))
                continue
            }
            val capabilities = decoded.json.optJSONArray("capabilities")
            val isFrontedCapable = decoded.json.has("meekFrontingDomain") ||
                decoded.json.has("meekFrontingHost") ||
                (capabilities != null && (0 until capabilities.length()).any { idx ->
                    capabilities.optString(idx).startsWith("FRONTED-", ignoreCase = true)
                })
            val domLower = decoded.json.optString("meekFrontingDomain").trim().lowercase(Locale.US)
            val hostLower = decoded.json.optString("meekFrontingHost").trim().lowercase(Locale.US)
            val isOtherCdn = domLower.contains("b-cdn.net") || hostLower.contains("b-cdn.net") ||
                domLower.contains("cloudfront") || domLower.contains("fastly")
            val isAkamaiFronted = isFrontedCapable && !isOtherCdn &&
                (domLower.contains("akamai") || hostLower.endsWith(".psiphon3.com") || domLower.isEmpty())
            val rawMeekHost = decoded.json.optString("meekFrontingHost").trim()
            val region = decoded.json.optString("region").trim().uppercase(Locale.US)
            val ipAddress = decoded.json.optString("ipAddress").trim()
            val providerId = decoded.json.optString("providerID").trim().uppercase(Locale.US)
            val frontingProviderId = decoded.json.optString("frontingProviderID").trim().uppercase(Locale.US)
            out.add(
                ParsedServerLine(
                    rawLine = cleanLine,
                    isFrontedCapable = isFrontedCapable,
                    isAkamaiFronted = isAkamaiFronted,
                    prefix = if (isAkamaiFronted) decoded.prefix else "",
                    jsonText = if (isAkamaiFronted) decoded.json.toString() else "",
                    region = region,
                    ipAddress = ipAddress,
                    providerId = providerId,
                    frontingProviderId = frontingProviderId,
                    meekFrontingHost = rawMeekHost,
                ),
            )
        }
        return out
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
        // Strip provider restriction IDs from custom-patched fronted entries so Psiphon's bundled
        // tactics do not reject our verified clean-IP entries with "SkipServerEntry: restricted fronting provider ID".
        json.remove("frontingProviderID")
        json.remove("providerID")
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
