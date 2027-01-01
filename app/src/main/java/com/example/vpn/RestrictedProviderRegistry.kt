package com.example.vpn

import android.content.Context
import java.io.File
import java.util.Locale
import java.util.concurrent.ConcurrentHashMap

/**
 * Lightweight disk-backed cache of Psiphon provider IDs that the active ISP/carrier
 * is rejecting via `SkipServerEntry: {"reason":"restricted provider ID: ..."}`.
 *
 * Persisting observed restricted IDs lets [PsiphonConfigBuilder] push those dead
 * entries to the back (or omit them when plenty of unrestricted entries exist) so
 * Psiphon establishes tunnels much faster without wasting dials.
 */
object RestrictedProviderRegistry {
    private const val FILE_NAME = "phoenix_restricted_providers.txt"
    private const val TTL_MS = 12L * 60L * 60L * 1000L // 12 hours

    private val RESTRICTED_ID_REGEX = Regex(
        pattern = """restricted(?:\s+fronting)?\s+provider\s+ID[:\s"]+([0-9A-Fa-f]{6,32})""",
        option = RegexOption.IGNORE_CASE,
    )

    private val memoryCache = ConcurrentHashMap<String, Long>()

    @Volatile
    private var loadedFromDisk = false

    private val diskLock = Any()

    fun getRestrictedIds(context: Context): Set<String> {
        ensureLoaded(context)
        val now = System.currentTimeMillis()
        val expired = mutableListOf<String>()
        val active = HashSet<String>()
        for ((id, expiry) in memoryCache) {
            if (expiry > now) {
                active.add(id)
            } else {
                expired.add(id)
            }
        }
        if (expired.isNotEmpty()) {
            expired.forEach { memoryCache.remove(it) }
            persistAsync(context)
        }
        return active
    }

    /**
     * Parses a Psiphon diagnostic message for restricted provider IDs.
     * Returns the newly discovered provider ID if it wasn't already recorded, or null.
     */
    fun recordFromDiagnostic(context: Context, message: String): String? {
        if (!message.contains("SkipServerEntry", ignoreCase = true) ||
            !message.contains("restricted", ignoreCase = true)
        ) {
            return null
        }
        val match = RESTRICTED_ID_REGEX.find(message) ?: return null
        val id = match.groupValues.getOrNull(1)?.trim()?.uppercase(Locale.US)
            ?.takeIf { it.isNotEmpty() } ?: return null
        ensureLoaded(context)
        val now = System.currentTimeMillis()
        val prevExpiry = memoryCache[id] ?: 0L
        memoryCache[id] = now + TTL_MS
        val isNew = prevExpiry <= now
        if (isNew) {
            persistAsync(context)
        }
        return if (isNew) id else null
    }

    fun clear(context: Context) {
        memoryCache.clear()
        loadedFromDisk = true
        synchronized(diskLock) {
            runCatching { File(context.filesDir, FILE_NAME).delete() }
        }
    }

    private fun ensureLoaded(context: Context) {
        if (loadedFromDisk) return
        synchronized(diskLock) {
            if (loadedFromDisk) return
            val now = System.currentTimeMillis()
            runCatching {
                val file = File(context.filesDir, FILE_NAME)
                if (file.exists() && file.isFile) {
                    file.forEachLine(Charsets.UTF_8) { line ->
                        val parts = line.trim().split('|')
                        if (parts.size == 2) {
                            val id = parts[0].trim().uppercase(Locale.US)
                            val exp = parts[1].trim().toLongOrNull() ?: 0L
                            if (id.isNotEmpty() && exp > now) {
                                memoryCache[id] = exp
                            }
                        }
                    }
                }
            }
            loadedFromDisk = true
        }
    }

    private fun persistAsync(context: Context) {
        val appCtx = context.applicationContext
        synchronized(diskLock) {
            runCatching {
                val file = File(appCtx.filesDir, FILE_NAME)
                val now = System.currentTimeMillis()
                val text = memoryCache.entries
                    .filter { it.value > now }
                    .joinToString("\n") { "${it.key}|${it.value}" }
                file.writeText(text, Charsets.UTF_8)
            }
        }
    }
}
