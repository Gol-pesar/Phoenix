# Psiphon Tunnel Core & Go Mobile JNI bridge rules
-keep class ca.psiphon.** { *; }
-keep class go.** { *; }
-keep class psi.** { *; }
-dontwarn ca.psiphon.**
-dontwarn go.**
-dontwarn psi.**

# Keep Phoenix VPN service, IPC, and HostService JNI callbacks
-keep class com.example.vpn.PhoenixVpnService { *; }
-keep class com.example.vpn.PhoenixVpnIpc { *; }
-keep class com.example.vpn.PsiphonConfigBuilder { *; }
-keepclassmembers class * implements ca.psiphon.PsiphonTunnel$HostService { *; }

# Keep Kotlin Coroutines, Compose & DataStore internals
-keepnames class kotlinx.coroutines.internal.MainDispatcherFactory {}
-keepnames class kotlinx.coroutines.CoroutineExceptionHandler {}
-keep class androidx.datastore.** { *; }
-keepclassmembers class * extends java.lang.Enum {
    public static **[] values();
    public static ** valueOf(java.lang.String);
}
