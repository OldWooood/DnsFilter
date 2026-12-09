# Remove Log.d/v in release (no side effects, R8 removes as dead code)
-assumenosideeffects class android.util.Log {
    public static int d(...);
    public static int v(...);
}

# AppLog wraps android.util.Log; its debug methods return void (not int).
-assumenosideeffects class com.deatrg.dnsfilter.AppLog {
    public static void d(...);
}

# Add project specific ProGuard rules here.

# Keep Application class (referenced in manifest)
-keep class com.deatrg.dnsfilter.DnsFilterApplication { *; }

# Keep ServiceLocator
-keep class com.deatrg.dnsfilter.ServiceLocator { *; }

# Keep VPN Service (referenced in manifest)
-keep class com.deatrg.dnsfilter.service.DnsVpnService { *; }

# Domain models are plain data classes constructed directly (manual JSON
# encode/decode, no reflection/serialization), so R8 may shrink/rename them.
# No broad keep needed.

# Keep DataStore
-keepclassmembers class * extends com.google.protobuf.GeneratedMessageLite { *; }

# OkHttp: rely on its bundled consumer ProGuard rules instead of keeping
# the whole okhttp3.** tree (which defeats shrinking).
-dontwarn okhttp3.**
-dontwarn okio.**

# Kotlinx Coroutines
-keepnames class kotlinx.coroutines.internal.MainDispatcherFactory {}
-keepnames class kotlinx.coroutines.CoroutineExceptionHandler {}
-keepclassmembernames class kotlinx.** {
    volatile <fields>;
}
