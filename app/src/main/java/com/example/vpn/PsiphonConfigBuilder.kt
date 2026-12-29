package com.example.vpn

import android.content.Context
import com.example.model.PhoenixSettings
import org.json.JSONObject
import java.io.File

object PsiphonConfigBuilder {
    private const val DEFAULT_PROPAGATION_CHANNEL_ID = "FFFFFFFFFFFFFFFF"
    private const val DEFAULT_SPONSOR_ID = "FFFFFFFFFFFFFFFF"

    fun buildConfigJson(context: Context, settings: PhoenixSettings): String {
        val root = JSONObject()

        // Merge user-supplied custom Psiphon config JSON first if present and valid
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

        val dataDir = File(context.filesDir, "psiphon_core").apply { mkdirs() }
        root.put("DataRootDirectory", dataDir.absolutePath)

        // Proxy Ports
        val socksPort = settings.localSocksPort.takeIf { it in 1024..65535 } ?: 10808
        val httpPort = settings.localHttpPort.takeIf { it in 1024..65535 && it != socksPort } ?: (socksPort + 1)
        root.put("LocalSocksProxyPort", socksPort)
        root.put("LocalHttpProxyPort", httpPort)
        root.put("DisableLocalHTTPProxy", false)
        root.put("DisableLocalSocksProxy", false)

        // LAN Proxy Binding ("0.0.0.0" exposes proxy on LAN, "127.0.0.1" restricts to loopback)
        root.put("ListenInterface", if (settings.lanProxyEnabled) "0.0.0.0" else "127.0.0.1")

        // Egress Region
        root.put("EgressRegion", settings.egressRegion.trim().uppercase())

        // Upstream Proxy URL
        val upstreamUrl = settings.buildUpstreamProxyUrl(maskPassword = false)
        if (upstreamUrl.isNotBlank()) {
            root.put("UpstreamProxyURL", upstreamUrl)
        } else {
            root.remove("UpstreamProxyURL")
        }

        // Core telemetry & compatibility flags
        root.put("EmitDiagnosticNotices", true)
        root.put("EmitBytesTransferred", true)
        root.put("UseIndistinguishableTLS", true)
        root.put("ClientVersion", "1")

        return root.toString(2)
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
