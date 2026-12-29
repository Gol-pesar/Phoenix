package com.example.data

import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.os.Build
import com.example.model.InstalledAppInfo
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

class InstalledAppsRepository(private val context: Context) {

    suspend fun loadLaunchableApps(manualPackages: Set<String>): List<InstalledAppInfo> =
        withContext(Dispatchers.IO) {
            val pm = context.packageManager
            val selfPkg = context.packageName
            val launcherIntent = Intent(Intent.ACTION_MAIN).apply {
                addCategory(Intent.CATEGORY_LAUNCHER)
            }

            val resolved = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                pm.queryIntentActivities(launcherIntent, PackageManager.ResolveInfoFlags.of(0L))
            } else {
                @Suppress("DEPRECATION")
                pm.queryIntentActivities(launcherIntent, 0)
            }

            val byPackage = LinkedHashMap<String, InstalledAppInfo>()
            for (info in resolved) {
                val pkg = info.activityInfo?.packageName ?: continue
                if (pkg == selfPkg || byPackage.containsKey(pkg)) continue
                val label = info.loadLabel(pm)?.toString()?.takeIf { it.isNotBlank() } ?: pkg
                byPackage[pkg] = InstalledAppInfo(
                    packageName = pkg,
                    label = label,
                    isManualEntry = false,
                )
            }

            for (manualPkg in manualPackages) {
                if (manualPkg == selfPkg || byPackage.containsKey(manualPkg)) continue
                val resolvedLabel = runCatching {
                    val appInfo = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                        pm.getApplicationInfo(manualPkg, PackageManager.ApplicationInfoFlags.of(0L))
                    } else {
                        @Suppress("DEPRECATION")
                        pm.getApplicationInfo(manualPkg, 0)
                    }
                    pm.getApplicationLabel(appInfo).toString()
                }.getOrDefault(manualPkg)
                byPackage[manualPkg] = InstalledAppInfo(
                    packageName = manualPkg,
                    label = resolvedLabel,
                    isManualEntry = true,
                )
            }

            byPackage.values.sortedBy { it.label.lowercase() }
        }
}
