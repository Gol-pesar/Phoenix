package com.example.vpn

import android.content.Context
import java.io.File
import java.util.Locale
import java.util.concurrent.ConcurrentHashMap

/**
 * Cross-process registry of Psiphon `providerID` / `frontingProviderID` values that Psiphon
 * reported via `SkipServerEntry: {"reason":"restricted ... provider ID: <HEX>"}` on the user's
 * current mobile/ISP network.
 *
 * Persisted to a tiny file inside `context.filesDir` so BOTH `:vpn` (where Psiphon runs) and the
 * main UI process (where `ParallelCountryTester` & `PsiphonConfigBuilder` run) immediately skip or
 * demote restricted-provider servers instead of wasting sockets and connection time on them.
 */
object RestrictedProviderRegistry {

    private const val FILE_NAME = "phoenix_restricted_providers.txt"
    private const val ENTRY_TTL_MS = 30L * 60L * 1000L // 30 minutes
    private val PROVIDER_ID_REGEX = Regex(
        pattern = """restricted(?:\s+fronting)?\s+provider\s+ID:\s*([0-9A-Fa-f]{6,32})""",
        option = RegexOption.IGNORE_CASE,
    )

    private val fileLock = Any()
    private val memoryCache = ConcurrentHashMap<String, Long>()

    @Volatile
    private var lastLoadedFileMtime: Long = -1L

    /**
     * Parses a Psiphon `SkipServerEntry` diagnostic line and returns the normalized uppercase hex
     * provider ID if it represents a carrier-restricted provider, or `null` otherwise.
     */
    fun extractRestrictedProviderId(diagnosticMessage: String): String? {
        if (!diagnosticMessage.contains("restricted", ignoreCase = true)) return null
        val match = PROVIDER_ID_REGEX.find(diagnosticMessage) ?: return null
        return match.groupValues.getOrNull(1)?.trim()?.uppercase(Locale.US)?.takeIf { it.length >= 6 }
    }

    /**
     * Records a newly observed restricted provider ID. Returns `true` if this ID was NOT already
     * recorded (so callers can log the first discovery cleanly without spamming duplicates).
     */
    fun recordRestrictedId(context: Context, providerId: String): Boolean {
        val clean = providerId.trim().uppercase(Locale.US)
        if (clean.length < 6) return false
        val now = System.currentTimeMillis()
        val prev = memoryCache.put(clean, now)
        val isNew = prev == null || (now - prev) > ENTRY_TTL_MS
        if (isNew) {
            persistLocked(context, now)
        }
        return isNew
    }

    /**
     * Returns the current set of non-expired restricted provider IDs (uppercase hex), refreshing
     * automatically if `:vpn` updated the backing file.
     */
    fun getRestrictedIds(context: Context): Set<String> {
        val now = System.currentTimeMillis()
        refreshFromDiskIfChanged(context, now)
        val result = HashSet<String>(memoryCache.size)
        val iter = memoryCache.entries.iterator()
        while (iter.hasNext()) {
            val e = iter.next()
            if (now - e.value <= ENTRY_TTL_MS) {
                result.add(e.key)
            } else {
                iter.remove()
            }
        }
        return result
    }

    fun clear(context: Context) {
        synchronized(fileLock) {
            memoryCache.clear()
            lastLoadedFileMtime = -1L
            runCatching { File(context.filesDir, FILE_NAME).delete() }
        }
    }

    private fun refreshFromDiskIfChanged(context: Context, now: Long) {
        val file = File(context.filesDir, FILE_NAME)
        val mtime = if (file.exists() && file.isFile) file.lastModified() else 0L
        if (mtime == lastLoadedFileMtime && mtime > 0L) return
        synchronized(fileLock) {
            val curMtime = if (file.exists() && file.isFile) file.lastModified() else 0L
            if (curMtime == lastLoadedFileMtime && curMtime > 0L) return
            if (curMtime == 0L) {
                lastLoadedFileMtime = 0L
                return
            }
            runCatching {
                file.readLines(Charsets.UTF_8).forEach { line ->
                    val parts = line.trim().split('|')
                    if (parts.size == 2) {
                        val id = parts[0].trim().uppercase(Locale.US)
                        val ts = parts[1].trim().toLongOrNull() ?: 0L
                        if (id.length >= 6 && now - ts <= ENTRY_TTL_MS) {
                            val existing = memoryCache[id] ?: 0L
                            if (ts > existing) {
                                memoryCache[id] = ts
                            }
                        }
                    }
                }
            }
            lastLoadedFileMtime = curMtime
        }
    }

    private fun persistLocked(context: Context, now: Long) {
        synchronized(fileLock) {
            val file = File(context.filesDir, FILE_NAME)
            // Merge any entries written by another process before writing back
            if (file.exists() && file.isFile) {
                runCatching {
                    file.readLines(Charsets.UTF_8).forEach { line ->
                        val parts = line.trim().split('|')
                        if (parts.size == 2) {
                            val id = parts[0].trim().uppercase(Locale.US)
                            val ts = parts[1].trim().toLongOrNull() ?: 0L
                            if (id.length >= 6 && now - ts <= ENTRY_TTL_MS) {
                                val existing = memoryCache[id] ?: 0L
                                if (ts > existing) memoryCache[id] = ts
                            }
                        }
                    }
                }
            }
            val activeLines = memoryCache.entries
                .filter { now - it.value <= ENTRY_TTL_MS }
                .take(128)
                .joinToString("\n") { "${it.key}|${it.value}" }
            runCatching {
                file.writeText(activeLines, Charsets.UTF_8)
                lastLoadedFileMtime = file.lastModified()
            }
        }
    }
}
