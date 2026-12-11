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

# DataStore Preferences and OkHttp/Okio ship their own consumer R8 rules.
# No protobuf GeneratedMessageLite keep or whole-library dontwarn is needed.

# Kotlinx Coroutines
-keepnames class kotlinx.coroutines.internal.MainDispatcherFactory {}
-keepnames class kotlinx.coroutines.CoroutineExceptionHandler {}
-keepclassmembernames class kotlinx.** {
    volatile <fields>;
}
