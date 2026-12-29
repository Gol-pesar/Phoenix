# Psiphon Tunnel Core & Go Mobile JNI bridge rules
-keep class ca.psiphon.** { *; }
-keep class go.** { *; }
-keep class psi.** { *; }
-dontwarn ca.psiphon.**
-dontwarn go.**
-dontwarn psi.**

# Keep Phoenix VPN service & IPC components
-keep class com.example.vpn.PhoenixVpnService { *; }
-keep class com.example.vpn.PhoenixVpnIpc { *; }

# Keep Kotlin Coroutines & DataStore internals
-keepnames class kotlinx.coroutines.internal.MainDispatcherFactory {}
-keepnames class kotlinx.coroutines.CoroutineExceptionHandler {}
-keepclassmembers class * extends java.lang.Enum {
    public static **[] values();
    public static ** valueOf(java.lang.String);
}
