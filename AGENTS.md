# DnsFilter - Agent Guide

## Project Overview

DnsFilter is an Android application that acts as a local DNS filtering proxy. It intercepts device DNS queries via an Android `VpnService`, blocks ads and tracking domains against customizable blocklists, and forwards allowed queries concurrently to multiple plain UDP DNS servers.

- **Package**: `com.deatrg.dnsfilter`
- **Language**: Kotlin 2.5.0
- **UI Framework**: Jetpack Compose with Material 3
- **Build System**: Gradle 9.9.3 with Kotlin DSL
- **minSdk**: 29, **targetSdk**: 37, **compileSdk**: 37.1 (required by Compose 1.13 AAR metadata)
- **Java/Kotlin toolchain**: 17

## Technology Stack

| Layer | Technology |
|-------|-----------|
| UI | Jetpack Compose (BOM 2026.12.00), Material 3, Navigation Compose |
| Architecture | MVVM with manual DI (ServiceLocator pattern) |
| Async | Kotlin Coroutines + Flow |
| Networking | OkHttp 5.5.1 (blocklist downloads), custom `DatagramSocket` (plain DNS) |
| Persistence | DataStore Preferences (settings), file cache (blocklists: binary only; a corrupt or missing cache falls back to re-download) |
| Background updates | `AlarmManager` + `BroadcastReceiver` (WorkManager is deprecated in this project) |

**Important**: The project **does not use Hilt**. Dependency injection is done manually via `ServiceLocator` in `app/src/main/java/com/deatrg/dnsfilter/ServiceLocator.kt`.

## Project Structure

```
app/src/main/java/com/deatrg/dnsfilter/
├── DnsFilterApplication.kt       # Application class, initializes ServiceLocator and default data
├── ServiceLocator.kt             # Manual DI container (init is idempotent)
├── AppLog.kt                     # Debug-only logging wrapper (no direct android.util.Log elsewhere)
├── data/
│   ├── local/
│   │   ├── PreferencesManager.kt       # DataStore wrapper for settings, DNS servers, filter lists, stats
│   │   ├── BlocklistCacheManager.kt    # File-based cache for downloaded blocklists
│   │   └── StatisticsBuffer.kt         # In-memory stats buffer to reduce disk I/O
│   ├── remote/
│   │   ├── DnsQueryExecutor.kt         # L2 cache, UDP racing + TCP fallback, TTL rewriting
│   │   ├── DnsResponseCache.kt         # 8,192-entry/16 MiB LRU: positive + negative + SERVFAIL + stale + prefetch
│   │   ├── DnsProtocol.kt              # DNS wire format: parsing, TTL clamp/age/stamp, negative TTL, CNAME scan
│   │   └── DomainFilter.kt             # Loads blocklists, checks domains, supports AdAway format
│   ├── repository/
│   │   ├── DnsServerRepositoryImpl.kt
│   │   └── FilterListRepositoryImpl.kt
│   └── worker/
│       ├── BlocklistUpdateAlarmScheduler.kt   # AlarmManager scheduling
│       ├── BlocklistUpdateAlarmReceiver.kt    # Handles BOOT_COMPLETED and update alarms
├── domain/
│   ├── model/
│   │   ├── DnsServer.kt          # id, name, address, isEnabled, isBuiltIn
│   │   ├── FilterList.kt         # id, name, url, isEnabled, isBuiltIn
│   │   └── DnsStatistics.kt      # totalQueries, blockedQueries, allowedQueries, avgResponseTime
│   └── repository/
│       └── Repositories.kt       # DnsServerRepository and FilterListRepository interfaces
├── service/
│   ├── DnsVpnService.kt          # Core VpnService: intercepts packets, parses DNS, filters, responds
│   ├── PacketRewriter.kt         # Rewrites intercepted query packets into responses (IP/UDP headers + checksums)
│   ├── VpnNotifications.kt       # Foreground notification channel and builder
│   └── VpnStateHolder.kt         # Single source of truth for VPN running state; UI subscribes instead of polling
└── ui/
    ├── MainActivity.kt           # Entry activity; hosts the NavHost and bottom navigation
    ├── components/
    │   └── AppComponents.kt       # Shared UI composables
    ├── navigation/
    │   └── Screen.kt              # Sealed class for bottom nav screens
    ├── screens/
    │   ├── dashboard/            # DashboardScreen + DashboardViewModel
    │   ├── dnsserver/            # DnsServersScreen + DnsServersViewModel
    │   └── filterlist/           # FilterListsScreen + FilterListsViewModel
    └── theme/
        ├── Color.kt
        └── Theme.kt
```

## Build Commands

```bash
# Debug build
./gradlew assembleDebug

# Release build (requires key.properties for signing)
./gradlew assembleRelease

# Run tests
./gradlew test
./gradlew connectedAndroidTest

# Clean
./gradlew clean
```

APKs are output to `app/build/outputs/apk/`. The app has no native code, so the build emits a single universal APK (no ABI splits).

## Key Architecture Details

### DNS Interception Flow
1. `DnsVpnService` establishes a local VPN interface (`10.10.10.1/24`, `fd00::1/48`, MTU 8000).
2. Virtual DNS servers advertised: `10.10.10.10` (IPv4) and `fd00::10` (IPv6).
3. **Split-tunneling**: Only DNS traffic to the virtual DNS addresses is routed into the VPN. Other traffic bypasses it.
4. The app excludes itself from the VPN (`addDisallowedApplication`) to avoid routing loops.
5. Packets are read from the VPN `ParcelFileDescriptor`, parsed (IPv4/IPv6 → UDP → DNS payload), and processed.
6. If the domain is blocked, an `NXDOMAIN` response with a 24-hour SOA negative TTL is returned immediately.
7. Allowed queries check an 8,192-entry LRU cache (positive + RFC 2308 negative + RFC 9520 SERVFAIL markers); fresh hits return correctly aged remaining TTLs.
8. Matching concurrent cache misses are coalesced while they are in flight.
9. Misses are forwarded concurrently to all enabled upstream DNS servers; the first successful response is used. A fast SERVFAIL is held as a fallback for a 500 ms grace window so a healthy server that is only slightly slower can still win; if nothing better arrives, the real SERVFAIL is returned and marker-cached (RFC 9520). Truncated (TC=1) UDP answers — and datagrams that fill the entire 4,096-byte receive buffer — are retried over TCP to the same server (RFC 7766).
10. Fresh AND expired (within 3 days) entries are served directly on the reader thread by `DnsQueryExecutor.serveCachedResponseForClient` (one copy into the client packet buffer). Expired answers are RFC 8767 stale-stamped with a 30s TTL — negative answers also stamp the SOA MINIMUM so RFC 2308 downstream caching honors that window — while a background refresh repopulates the cache; hot near-expiry entries trigger Unbound-style prefetch. The worker path always uses `skipCacheLookup`. Stale serving also covers default-network transitions, which no longer clear the cache.
11. Positive response TTLs are clamped per qtype (A/AAAA: 1–6 hours; others: 10min–2h) and cached by both the app L2 and Android Resolver L1.
12. Positive answers whose CNAME chain hits the blocklist are answered `NXDOMAIN` instead, and the QNAME verdict is remembered (TTL-capped, max 2h) so repeats skip upstream.
13. L2 is cleared only when the enabled upstream address set changes (renaming/reordering servers keeps it); on default-network changes in-flight joins are dropped, entries are kept for stale-serve, and the idle UDP socket pools plus cached server endpoints are rebuilt because connected UDP sockets pin the old route.

### Domain Filtering
- Blocklists use the **AdAway/hosts file format**: lines like `0.0.0.0 domain.com` or `127.0.0.1 domain.com`.
- Matching is exact after lowercase normalization and trimming a trailing dot.
- Wildcard entries are ignored by the current in-memory matcher.
- Subdomains are not blocked by parent-domain entries unless the exact subdomain also appears in the blocklist.
- Default built-in list: `Anti-Ad` (`https://anti-ad.net/domains.txt`).

### Blocklist Updates
- **Daily auto-update** at local time 12:00 using `AlarmManager` + `BlocklistUpdateAlarmReceiver` (`setAndAllowWhileIdle`, no exact-alarm permission needed).
- WorkManager is intentionally not used because it is unreliable on some OEM devices.
- On `BOOT_COMPLETED`, the alarm is rescheduled.
- Blocklist cache expires after 24 hours (`UPDATE_INTERVAL_HOURS = 24`).
- Blocklist (re)loads are **build-then-swap**: the previous in-memory set keeps serving until the new merge is complete, so updates never open a zero-filtering window. Do not clear `blockedDomains` before a reload finishes.
- On VPN start (including the null-intent always-on/START_STICKY path where no UI/ViewModel ever ran), `DnsVpnService.startFilterListBootstrap` first publishes cached on-disk rules via `DomainFilter.publishCachedRulesIfUnpublished` (cache-only, URL-validated, never overwrites rules already published for the current generation), then triggers the normal single-flight `loadFilterLists` whenever any cache was stale, missing, unreadable or URL-mismatched (the method's return value), rules are not loaded, or `hasStaleLists()` is true. Never gate that trigger on `isLoading`; `loadFilterLists()` already joins the active operation and loops to the current generation.
- Downloads send **conditional requests**: `CacheMeta` stores the ETag/Last-Modified validator and `DomainFilter.fetchAndApply` sends `If-None-Match`/`If-Modified-Since`. A 304 only refreshes the freshness timestamp (`markCacheFresh`) without re-parsing or rewriting the data file. A 304 with a missing/corrupt cache file falls back to exactly one unconditional GET.

### Statistics
- `StatisticsBuffer` keeps process-local counters in memory and updates the UI at most once per second.
- Total and allowed counts represent requests handled by the VPN, not actual UDP packets sent upstream.
- Blocked and L2-hit requests are counted without an upstream request; matching concurrent L2 misses are counted individually before one coalesced lookup is sent to every enabled server.
- Android Resolver cache hits do not reach the VPN and are not counted.

### Concurrency Control
- `DnsVpnService` uses a bounded 1024-entry upstream queue and a fixed worker pool. Worker responses funnel through a single writer coroutine fed by a response queue; reader-generated fast-path responses (L2 hits, blocked NXDOMAIN, TC=1, SERVFAIL) are written on the reader thread. Every TUN write shares one short monitor wrapping only the `write` call, so packets never interleave while the hot path skips a coroutine hand-off.
- Query coalescing lives in exactly one place: `DnsQueryExecutor.inFlightQueries`. Do not add a second coalescing layer in `DnsVpnService`.
- `DnsVpnService` serializes start/stop through `lifecycleMutex`; each run has its own job, executor and TUN state. Stop cancels queued work instead of draining it upstream, waits for the old reader/workers/writer, and closes TUN resources exactly once. The service scope is cancelled only by `onDestroy()`.
- Matching in-flight L2 misses share one logical lookup; `DnsQueryExecutor` still sends that lookup concurrently to every enabled server.
- Race legs run on an executor-owned `raceScope`, NOT the caller's structured scope. The first successful answer must return immediately, and a loser blocked in `socket.receive()` would otherwise gate delivery (`coroutineScope`/structured concurrency awaits all children, including cancelled ones — `queryUpstream` no longer wraps the race in it). The race cancels its remaining legs on the way out; they exit at the next cancel-poll slice. `shutdown()` permanently cancels this executor's `raceScope`, refreshes and in-flight callers because VPN stop no longer drains queued queries; each new VPN run creates a fresh executor.
- UDP sockets that lose a race are NOT destroyed: the blocked receive exits at the next cancel-poll slice (50 ms during the first 500 ms, then 200 ms) after the race is lost (or when its own response/deadline arrives) and returns the socket to the pool. Stale datagrams are rejected by DNS question-section matching (`dnsQuestionSectionMatches`); sockets are only closed on send/IO errors, network-generation changes, or shutdown. Do not close pooled sockets on cancellation.
- Connected UDP sockets pin the route of the network they were connected on. `onDefaultNetworkChanged()` advances `socketGeneration`, drains/clears the idle pools and cached endpoints, and drops wrappers still held by in-flight legs when they are released; prewarm then refills the pools (16 sockets per server).
- Blocking upstream receives (UDP/TCP + background refreshes) run on `Dispatchers.IO.limitedParallelism` views: foreground race legs use a per-executor view sized by `DnsVpnService` to at least `max(128, slowWorkerCount × max(8, initial enabled servers))`, while background refresh legs use a separate 16-permit view plus a 32-job `Semaphore` cap (`refreshScope`/`refreshSlots`), so stale-refresh storms cannot starve foreground queries. Keep both bounds above their respective worst case; do not move refresh legs back onto the foreground view. Blocked receives poll for cancellation on adaptive slices (50 ms for the first 500 ms, then 200 ms) so losing race legs release threads promptly without waking healthy slow queries 20 times per second.
- Hostname endpoint resolution is single-flight per server address (`DnsQueryExecutor.resolutions`) on a bounded per-executor pool that is shut down with the executor; concurrent queries/network-change prewarm share one blocking `InetAddress.getByName` lookup and failures are removed on completion so the next query retries.
- The worker calls `DnsQueryExecutor.query` **without** `skipCacheLookup`, so a task that waited in the upstream queue rechecks the fresh L2 cache once another worker has populated it instead of issuing a duplicate upstream query; fresh+stale lookup is a single `getOrStale`.
- Per-server failures (invalid address, unresolvable hostname, connect/send errors) are caught inside the race in `queryUpstream` and become that server's failed attempt; one broken server never fails the whole race. `CancellationException` must be rethrown, not swallowed, by this catch.

### Upstream Server Addresses
- Server addresses are parsed by `DnsServer.parseAddress`: `ip`, `ip:port`, bare IPv6, `[ipv6]:port`, or hostname (`:port` optional, default 53). UI validation and the executor use the same parser.
- `DnsQueryExecutor` caches resolved `ServerEndpoint`s; connect/send errors invalidate both the endpoint and its old socket pool, so hostname-based servers cannot accidentally reuse a previous address. `updateServers()` prunes removed servers.

### VPN State
- `VpnStateHolder` (provided by `ServiceLocator`) is the single source of truth for whether the VPN is running. `DnsVpnService` writes it; UI and waiters subscribe to its `StateFlow`. Never poll static flags or reintroduce `runBlocking` on the main thread.
- The manifest opts into always-on VPN support (`SUPPORTS_ALWAYS_ON = true`); a system restart with always-on re-enters via the null-intent START_STICKY path. `onRevoke()` routes through the same serialized `stopVpn()` as ACTION_STOP for full cleanup.

## Code Style Guidelines

- Kotlin code style is set to `official` in `gradle.properties`.
- The codebase mixes English and Chinese comments. New code should follow the existing style of the surrounding file.
- Use `viewModelScope.launch` for ViewModel-bound coroutines.
- Use `Dispatchers.IO` for file/network operations.
- StateFlow values are exposed via `collectAsStateWithLifecycle` in Compose screens.

## Testing

Current unit tests cover DNS TTL/NXDOMAIN wire-format behavior and blocklist alarm scheduling, plus blocklist binary-cache decoding, hosts-line parsing, the response cache (incl. serve-stale/prefetch/SERVFAIL markers), packet rewriting/checksums, `StatisticsBuffer` publish throttling, `DashboardViewModel` VPN transition orchestration, `DnsServersViewModel`/`FilterListsViewModel` delegation (fake repositories), and `DnsQueryExecutor` loopback UDP/TCP tests (racing, coalescing, EDNS/Question semantics, validation, pooling, deadlines and shutdown), plus DomainFilter/cache pipeline tests. `app/src/androidTest/` contains a Compose smoke test covering all three tabs and the add-DNS-server dialog. CI compiles the instrumentation APK with `assembleDebugAndroidTest`; running it still requires a device/emulator via `connectedDebugAndroidTest`. If adding tests:
- Unit tests go under `app/src/test/`
- Instrumented tests go under `app/src/androidTest/`
- The project uses JUnit 4, Espresso, and Compose UI Test JUnit4.

## Security Considerations

### Permissions
The app requires these Android permissions:
- `INTERNET`, `ACCESS_NETWORK_STATE` — upstream queries, blocklist downloads, and L2 invalidation on network changes
- `FOREGROUND_SERVICE`, `FOREGROUND_SERVICE_SPECIAL_USE` — foreground VPN service
- `POST_NOTIFICATIONS` — service notification
- `RECEIVE_BOOT_COMPLETED` — reschedule alarms after reboot
- `WAKE_LOCK` — keep CPU awake during background blocklist updates

(The alarm uses `setAndAllowWhileIdle`; no `SCHEDULE_EXACT_ALARM` permission is declared.)

### ProGuard / R8
- Release builds are minified and shrink resources (`isMinifyEnabled = true`, `isShrinkResources = true`).
- `Log.d` and `Log.v` calls are stripped in release builds via ProGuard rules.
- `DnsFilterApplication`, `DnsVpnService`, and `ServiceLocator` are kept; domain models may be shrunk/renamed.

### Signing
Release builds are signed using credentials from `key.properties` (not in repo). A missing file or any missing required property (`storeFile`, `storePassword`, `keyAlias`, `keyPassword`) fails release task execution with a clear error; unsigned release output is not produced.

## Important Caveats for Agents

1. **Upstream transport is UDP-first**: plain UDP racing is the hot path; UDP responses with TC=1 — or datagrams that fill the entire receive buffer (the kernel truncates oversized datagrams silently) — are retried over TCP to the same server (RFC 7766). DoH and DoT are not available. Ports default to 53; `ip:port` / `[ipv6]:port` / hostname addresses are supported via `DnsServer.parseAddress`.
2. **Do not introduce Hilt**: The project intentionally uses manual DI. Do not add Hilt annotations or modify build files to enable it unless explicitly requested.
3. **Prefer AlarmManager over WorkManager** for new background scheduling tasks.
4. **VPN is split-tunnel only**: The VPN routes only DNS traffic. Do not change routing to capture all traffic unless explicitly required.
5. **Default DNS servers** are Chinese providers (Tencent DNS, AliDNS, DNSPod) and are initialized on first launch in `DnsFilterApplication`.
6. **Blocklist parsing** only understands hosts-file format and plain domain lists. It does not support AdBlock Plus syntax, uBlock Origin filters, wildcard matching, or parent-domain traversal.
7. **TUN MTU is 8000, not 1500**: oversized upstream answers (fetched over TCP fallback) are delivered to the client in a single UDP datagram. There is no client-facing TCP DNS listener, so answers larger than ~7.9 KB still get TC=1. Do not lower the MTU without implementing a TCP listener.
