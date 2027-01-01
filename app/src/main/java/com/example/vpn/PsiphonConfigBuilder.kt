package com.example.vpn

import android.content.Context
import android.os.Build
import com.example.model.DpiEvasionMode
import com.example.model.PhoenixSettings
import com.example.model.TlsProfilePreset
import org.json.JSONArray
import org.json.JSONObject
import java.io.BufferedReader
import java.io.BufferedWriter
import java.io.File
import java.io.FileInputStream
import java.io.FileOutputStream
import java.io.InputStreamReader
import java.io.OutputStreamWriter
import java.util.Locale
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

    private const val STREAM_IO_BUFFER_BYTES = 16 * 1024
    private const val MAX_FRONTING_IPS_PER_ENTRY = 12
    private const val STREAM_BUCKET_DIR_NAME = "phoenix_stream_buckets"

    // Only keep the tiny (~2 KB) bundled psiphon_config.json in RAM; NEVER pin multi-MB server
    // entry lists in static heap memory — stream them line-by-line via device storage instead!
    @Volatile
    private var cachedBundledConfig: String? = null

    @Volatile
    private var cachedHasBundledEntries: Boolean? = null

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

    /**
     * Checks whether bundled embedded server entries exist by peeking at the first non-whitespace
     * line instead of loading megabytes into heap RAM.
     */
    fun hasBundledServerEntries(context: Context): Boolean {
        cachedHasBundledEntries?.let { return it }
        val found = openBundledEntriesReader(context)?.use { reader ->
            var hasLine = false
            while (true) {
                val line = reader.readLine() ?: break
                if (line.isNotBlank()) {
                    hasLine = true
                    break
                }
            }
            hasLine
        } ?: false
        cachedHasBundledEntries = found
        return found
    }

    private fun openBundledEntriesReader(context: Context): BufferedReader? {
        for (name in listOf(BUNDLED_ENTRIES_ASSET, BUNDLED_ENTRIES_DAT)) {
            val stream = runCatching { context.assets.open(name) }.getOrNull()
            if (stream != null) {
                return BufferedReader(InputStreamReader(stream, Charsets.UTF_8), STREAM_IO_BUFFER_BYTES)
            }
        }
        val rawResId = context.resources.getIdentifier("embedded_server_entries", "raw", context.packageName)
        if (rawResId != 0) {
            val stream = runCatching { context.resources.openRawResource(rawResId) }.getOrNull()
            if (stream != null) {
                return BufferedReader(InputStreamReader(stream, Charsets.UTF_8), STREAM_IO_BUFFER_BYTES)
            }
        }
        return null
    }

    /**
     * Streams raw (unfronted) server entries line-by-line directly from user settings and bundled
     * assets using a tiny 16 KB buffer — ZERO multi-MB heap allocations!
     */
    fun forEachRawServerEntryLine(
        context: Context,
        settings: PhoenixSettings,
        onLine: (String) -> Unit,
    ) {
        val userEntries = settings.embeddedServerEntries.trim()
        if (userEntries.isNotBlank()) {
            userEntries.lineSequence().forEach { line ->
                val clean = line.trim()
                if (clean.isNotEmpty()) onLine(clean)
            }
        }
        openBundledEntriesReader(context)?.use { reader ->
            while (true) {
                val line = reader.readLine() ?: break
                val clean = line.trim()
                if (clean.isNotEmpty()) onLine(clean)
            }
        }
    }

    fun loadBundledServerEntries(context: Context): String {
        val sb = StringBuilder(4096)
        openBundledEntriesReader(context)?.use { reader ->
            var first = true
            while (true) {
                val line = reader.readLine() ?: break
                val clean = line.trim()
                if (clean.isEmpty()) continue
                if (!first) sb.append('\n')
                sb.append(clean)
                first = false
            }
        }
        return sb.toString()
    }

    fun resolveRawUnfrontedServerEntries(context: Context, settings: PhoenixSettings): String {
        val sb = StringBuilder(4096)
        var first = true
        forEachRawServerEntryLine(context, settings) { line ->
            if (!first) sb.append('\n')
            sb.append(line)
            first = false
        }
        return sb.toString()
    }

    fun resolveEffectiveServerEntries(
        context: Context,
        settings: PhoenixSettings,
        prioritizedRegions: List<String> = emptyList(),
        prioritizedServerIps: List<String> = emptyList(),
    ): String {
        val tmpFile = File(context.cacheDir, "phoenix_tmp_effective_${System.nanoTime()}.txt")
        return try {
            writeEffectiveServerEntriesToFile(
                context = context,
                settings = settings,
                outFile = tmpFile,
                prioritizedRegions = prioritizedRegions,
                prioritizedServerIps = prioritizedServerIps,
            )
            if (tmpFile.exists() && tmpFile.isFile) tmpFile.readText(Charsets.UTF_8) else ""
        } finally {
            runCatching { tmpFile.delete() }
        }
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

    fun buildConfigJson(
        context: Context,
        settings: PhoenixSettings,
        isParallelRace: Boolean = false,
    ): String {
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

        // Protocol selection:
        // - Explicit preset (e.g. FRONTED_MEEK) restricts Psiphon to those exact protocols.
        // - AUTO: leave LimitTunnelProtocols unset! Psiphon 2.0.44's Go core natively filters out
        //   incompatible UDP/QUIC protocols when UpstreamProxyURL is active and races 100% of its
        //   real supported protocols (FRONTED-MEEK-TLS-OSSH, FRONTED-MEEK-OSSH, SHADOWSOCKS-OSSH,
        //   TLS-OSSH, QUIC-OSSH, OSSH, INPROXY, etc.) without accidentally dropping any protocol!
        if (settings.tunnelProtocolPreset.psiphonProtocols.isNotEmpty()) {
            root.put("LimitTunnelProtocols", JSONArray(settings.tunnelProtocolPreset.psiphonProtocols))
        }

        // Carrier-safe & phone-smooth Go dialer concurrency:
        // - Racing in parallel with Direct Racer (12 workers): 14 workers (combined 26 Go workers —
        //   fast establishment without mobile CGNAT SYN-flood drops or CPU/RAM hangs!).
        // - Running solo (Manual Mode): 20 workers (2x Psiphon default).
        val effectivePoolSize = if (settings.multiConnectionEnabled) {
            settings.multiConnectionCount.coerceIn(2, 4)
        } else {
            1
        }
        root.put("TunnelPoolSize", effectivePoolSize)
        val workerPoolSize = when {
            isParallelRace -> 14
            effectivePoolSize > 1 -> (effectivePoolSize * 10).coerceIn(20, 28)
            else -> 20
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
        root.put("ConnectionWorkerPoolSize", 16)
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
     * using a phone-smooth, carrier-safe 12-worker pool so it races live alongside Auto Mode (14 workers)
     * with ZERO CGNAT flooding or RAM/CPU hangs!
     */
    fun buildDirectRacerConfigJson(context: Context, settings: PhoenixSettings): String {
        val base = buildConfigJson(context, settings, isParallelRace = true)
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
        root.put("ConnectionWorkerPoolSize", 12)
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
            hasBundledServerEntries(context)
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

    /**
     * Disk-backed streaming IPC writer (uses device storage instead of heap RAM!):
     * Streams server entries line-by-line through small bucket files in `cacheDir` directly into
     * `filesDir/phoenix_ipc/active_server_entries.txt` with a tiny 16 KB buffer.
     */
    fun writeIpcPayloadStreaming(
        context: Context,
        configJson: String,
        settings: PhoenixSettings,
        prioritizedRegions: List<String> = emptyList(),
        prioritizedServerIps: List<String> = emptyList(),
    ): IpcPayloadPaths {
        val dir = File(context.filesDir, IPC_DIR_NAME).apply { mkdirs() }
        val configFile = File(dir, "active_config.json")
        val entriesFile = File(dir, "active_server_entries.txt")
        configFile.writeText(configJson, Charsets.UTF_8)
        writeEffectiveServerEntriesToFile(
            context = context,
            settings = settings,
            outFile = entriesFile,
            prioritizedRegions = prioritizedRegions,
            prioritizedServerIps = prioritizedServerIps,
        )
        return IpcPayloadPaths(
            configFilePath = configFile.absolutePath,
            serverEntriesFilePath = entriesFile.absolutePath,
        )
    }

    fun writeHop2IpcPayloadStreaming(
        context: Context,
        configJson: String,
        settings: PhoenixSettings,
    ): IpcPayloadPaths {
        val dir = File(context.filesDir, IPC_DIR_NAME).apply { mkdirs() }
        val configFile = File(dir, "hop2_config.json")
        val entriesFile = File(dir, "hop2_server_entries.txt")
        configFile.writeText(configJson, Charsets.UTF_8)
        writeRawServerEntriesToFile(context, settings, entriesFile)
        return IpcPayloadPaths(
            configFilePath = configFile.absolutePath,
            serverEntriesFilePath = entriesFile.absolutePath,
        )
    }

    fun writeRacerIpcPayloadStreaming(
        context: Context,
        configJson: String,
        settings: PhoenixSettings,
    ): IpcPayloadPaths {
        val dir = File(context.filesDir, IPC_DIR_NAME).apply { mkdirs() }
        val configFile = File(dir, "racer_config.json")
        val entriesFile = File(dir, "racer_server_entries.txt")
        configFile.writeText(configJson, Charsets.UTF_8)
        writeEffectiveServerEntriesToFile(
            context = context,
            settings = settings,
            outFile = entriesFile,
        )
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

    private fun writeRawServerEntriesToFile(
        context: Context,
        settings: PhoenixSettings,
        outFile: File,
    ) {
        outFile.parentFile?.mkdirs()
        BufferedWriter(OutputStreamWriter(FileOutputStream(outFile, false), Charsets.UTF_8), STREAM_IO_BUFFER_BYTES).use { writer ->
            var first = true
            forEachRawServerEntryLine(context, settings) { line ->
                if (!first) writer.write('\n'.code)
                writer.write(line)
                first = false
            }
        }
    }

    private data class DecodedServerEntry(
        val prefix: String,
        val json: JSONObject,
    )

    /**
     * Selects a compact, rotating window of up to 12 clean IPs per Akamai server entry while
     * distributing 100% of ALL discovered clean IPs (whether 1 IP or 100+ IPs!) evenly across
     * the server pool!
     *
     * Why? Writing 100 IPs into EVERY single Akamai entry bloats `active_server_entries.txt` 10x
     * in RAM/JNI/BoltDB and freezes low-RAM phones. Keeping the top 4 fastest IPs + a rotating
     * 8-IP slice from the full pool keeps ALL 1..100+ IPs live while keeping the file tiny & instant!
     */
    private fun selectEntryFrontingWindow(cleanIps: List<String>, entryIndex: Int): List<String> {
        if (cleanIps.size <= MAX_FRONTING_IPS_PER_ENTRY) {
            if (cleanIps.size <= 1) return cleanIps
            val shift = entryIndex % cleanIps.size
            return cleanIps.drop(shift) + cleanIps.take(shift)
        }
        val topAnchorCount = 4
        val sliceSize = MAX_FRONTING_IPS_PER_ENTRY - topAnchorCount // 8
        val result = ArrayList<String>(MAX_FRONTING_IPS_PER_ENTRY)
        // Rotate the lead anchor among top 4 lowest-ping IPs
        val leadShift = entryIndex % topAnchorCount
        for (i in 0 until topAnchorCount) {
            result.add(cleanIps[(leadShift + i) % topAnchorCount])
        }
        // Cycle through ALL remaining IPs (index 4..N-1) across entries so 100% of scanned IPs stay active!
        val tailCount = cleanIps.size - topAnchorCount
        val tailStart = (entryIndex * sliceSize) % tailCount
        for (i in 0 until minOf(sliceSize, tailCount)) {
            result.add(cleanIps[topAnchorCount + ((tailStart + i) % tailCount)])
        }
        return result
    }

    /**
     * Disk-backed streaming server-entry patcher & priority ranker:
     * Reads bundled/user server entries one line at a time, applies Akamai Domain/IP fronting with
     * a compact rotating 12-IP window per entry, routes lines into 6 temporary priority bucket
     * files on device storage (`cacheDir`), and concatenates them sequentially into [outFile].
     *
     * Peak JVM heap footprint: < 256 KB regardless of server list size or clean IP count!
     */
    fun writeEffectiveServerEntriesToFile(
        context: Context,
        settings: PhoenixSettings,
        outFile: File,
        prioritizedRegions: List<String> = emptyList(),
        prioritizedServerIps: List<String> = emptyList(),
    ): File {
        outFile.parentFile?.mkdirs()
        val restrictedProviderIds = RestrictedProviderRegistry.getRestrictedIds(context)
        val explicitRegion = if (settings.isDoubleHopActive) "" else settings.egressRegion.trim().uppercase(Locale.US)
        val prioritizedRegionSet = HashSet<String>(prioritizedRegions.size + 1).apply {
            if (explicitRegion.length == 2) add(explicitRegion)
            prioritizedRegions.forEach { code ->
                val clean = code.trim().uppercase(Locale.US)
                if (clean.length == 2) add(clean)
            }
        }
        val prioritizedIpSet = HashSet<String>(prioritizedServerIps.size).apply {
            prioritizedServerIps.forEach { ip ->
                val clean = ip.trim()
                if (clean.isNotEmpty()) add(clean)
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
        val applyFronting = (settings.domainFrontingEnabled || settings.ipFrontingEnabled) && hasExplicitOverride
        val hasPriorityOrder = prioritizedRegionSet.isNotEmpty() || prioritizedIpSet.isNotEmpty() || restrictedProviderIds.isNotEmpty()

        // Fast zero-parse disk copy when neither fronting nor priority re-ordering is needed
        if (!applyFronting && !hasPriorityOrder) {
            writeRawServerEntriesToFile(context, settings, outFile)
            return outFile
        }

        // 6 disk-backed priority buckets in cacheDir:
        // 0 = explicit region + verified IP (or explicit region + patched fronted)
        // 1 = explicit region (other) OR patched Akamai fronted (when region is AUTO)
        // 2 = verified reachable IP (any region)
        // 3 = patched Akamai fronted (other region) OR prioritized country
        // 4 = normal unrestricted server
        // 5 = dynamically detected carrier-restricted providerID (demoted to very bottom)
        val bucketCount = 6
        val bucketDir = File(context.cacheDir, "${STREAM_BUCKET_DIR_NAME}_${System.nanoTime()}").apply { mkdirs() }
        val bucketFiles = Array(bucketCount) { idx -> File(bucketDir, "b$idx.txt") }
        val bucketWriters = Array(bucketCount) { idx ->
            BufferedWriter(OutputStreamWriter(FileOutputStream(bucketFiles[idx], false), Charsets.UTF_8), STREAM_IO_BUFFER_BYTES)
        }
        val bucketHasData = BooleanArray(bucketCount)

        val onlyFrontedRequested = applyFronting &&
            settings.tunnelProtocolPreset == com.example.model.TunnelProtocolPreset.FRONTED_MEEK
        var frontedEntryIndex = 0

        fun writeToBucket(bucketIdx: Int, line: String) {
            val w = bucketWriters[bucketIdx]
            if (bucketHasData[bucketIdx]) w.write('\n'.code)
            w.write(line)
            bucketHasData[bucketIdx] = true
        }

        try {
            forEachRawServerEntryLine(context, settings) { cleanLine ->
                val parsed = parseSingleEntryLine(cleanLine)
                val isRestricted = restrictedProviderIds.isNotEmpty() &&
                    ((parsed.providerId.isNotEmpty() && parsed.providerId in restrictedProviderIds) ||
                        (parsed.frontingProviderId.isNotEmpty() && parsed.frontingProviderId in restrictedProviderIds))

                if (applyFronting && parsed.isAkamaiFronted && parsed.jsonText.isNotEmpty()) {
                    val entryIps = selectEntryFrontingWindow(cleanIps, frontedEntryIndex)
                    val chosenSniToken = when {
                        settings.frontingEmptySni -> "EMPTY"
                        sniList.isNotEmpty() -> sniList[frontedEntryIndex % sniList.size]
                        else -> ""
                    }
                    val entryEmptySni = settings.frontingEmptySni || chosenSniToken.equals("EMPTY", ignoreCase = true)
                    val entrySniDomain = if (entryEmptySni) "" else chosenSniToken
                    frontedEntryIndex++

                    val jsonCopy = runCatching { JSONObject(parsed.jsonText) }.getOrNull()
                    if (jsonCopy != null) {
                        val patched = patchServerEntryJson(
                            json = jsonCopy,
                            domainFrontingEnabled = settings.domainFrontingEnabled,
                            ipFrontingEnabled = settings.ipFrontingEnabled,
                            sniDomain = entrySniDomain,
                            emptySni = entryEmptySni,
                            meekHost = meekHost,
                            cleanIps = entryIps,
                        )
                        val encoded = encodeHexFast(parsed.prefix + patched.toString())
                        val bucket = when {
                            explicitRegion.length == 2 && parsed.region == explicitRegion -> 0
                            explicitRegion.isBlank() -> 1
                            else -> 3
                        }
                        writeToBucket(bucket, encoded)
                        return@forEachRawServerEntryLine
                    }
                }

                if (onlyFrontedRequested && frontedEntryIndex > 0) {
                    // Keep non-fronted entries out only when Akamai fronted entries exist & preset is strictly FRONTED_MEEK
                    return@forEachRawServerEntryLine
                }

                val bucket = when {
                    isRestricted -> 5
                    explicitRegion.length == 2 && parsed.region == explicitRegion && parsed.ipAddress in prioritizedIpSet -> 0
                    explicitRegion.length == 2 && parsed.region == explicitRegion -> 1
                    parsed.ipAddress in prioritizedIpSet -> 2
                    parsed.region in prioritizedRegionSet -> 3
                    else -> 4
                }
                writeToBucket(bucket, cleanLine)
            }

            bucketWriters.forEach { runCatching { it.flush(); it.close() } }

            // Concatenate non-empty disk buckets sequentially into outFile using a tiny 16 KB byte buffer
            val copyBuf = ByteArray(STREAM_IO_BUFFER_BYTES)
            FileOutputStream(outFile, false).use { out ->
                var wroteAny = false
                for (idx in 0 until bucketCount) {
                    if (!bucketHasData[idx] || !bucketFiles[idx].exists()) continue
                    if (wroteAny) out.write('\n'.code)
                    FileInputStream(bucketFiles[idx]).use { input ->
                        while (true) {
                            val n = input.read(copyBuf)
                            if (n <= 0) break
                            out.write(copyBuf, 0, n)
                        }
                    }
                    wroteAny = true
                }
            }
        } finally {
            bucketWriters.forEach { runCatching { it.close() } }
            runCatching { bucketDir.deleteRecursively() }
        }
        return outFile
    }

    private fun parseSingleEntryLine(cleanLine: String): ParsedServerLine {
        val decoded = decodeServerEntryLine(cleanLine)
            ?: return ParsedServerLine(cleanLine, false, false, "", "")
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
        return ParsedServerLine(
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
        )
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
