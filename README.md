# DnsFilter

A fast local DNS filtering proxy for Android. Intercepts DNS queries via Android's `VpnService`, blocks ads and tracking domains using customizable blocklists, and forwards to multiple upstream servers concurrently for the fastest response.

## Features

- **Local VPN-based DNS Proxy** — Routes only DNS traffic into the app via split-tunnel VPN, all other traffic goes through normally
- **Always-on VPN** — Can be set as "Always-on" in system settings (auto-restarts after reboot, optional "block connections without VPN"); revocation runs the full stop cleanup, and a restart with no UI restores cached blocklist rules from disk before serving DNS
- **Domain Blocking** — Filters against AdAway-format blocklists. Supports multiple lists, add/remove/toggle, and manual refresh
- **Concurrent Multi-Server Queries** — Sends DNS queries to all enabled upstream servers simultaneously, uses the fastest successful response; a fast SERVFAIL is held for a short grace window instead of beating a healthy server that is a few milliseconds slower, and a broken server address only fails its own attempt, never the race. Hostname upstream addresses are resolved single-flight and shared across concurrent queries, while background stale/prefetch refreshes run on an isolated bounded dispatcher so they cannot starve foreground races
- **Two-Level DNS Caching** — Android Resolver is L1; an 8,192-entry / 16 MiB L2 stores positive, RFC 2308 negative (NXDOMAIN/NODATA) and brief RFC 9520 SERVFAIL entries, returns correctly aged remaining TTLs, serves fresh and expired entries directly on the reader fast path, serves expired entries stale for up to 3 days (RFC 8767) while refreshing in the background, and prefetches hot near-expiry entries
- **In-flight Query Coalescing** — Concurrent plain requests for the same domain/type/class join one upstream lookup; EDNS/CD requests bypass sharing, and every waiter gets its own original Question back. Workers recheck the fresh L2 cache after waiting in the upstream queue, so a lookup completed by another worker is served without a duplicate upstream query
- **CNAME Cloaking Protection** — Positive answers whose CNAME chain hits the blocklist are answered NXDOMAIN instead, without polluting the cache; the verdict is remembered so repeats skip upstream
- **TCP Fallback & Oversized Answers** — Upstream TC=1 answers (or datagrams that fill the 4,096-byte receive buffer) are retried over TCP to the same server (RFC 7766); the TUN MTU of 8000 lets big answers reach the client in a single UDP datagram
- **UDP Socket Pooling** — Up to 64 reusable sockets per upstream server (16 prewarmed per server on VPN start, network changes, and upstream-address changes); pools are rebuilt on default-network changes because connected UDP sockets pin their route; sockets that lose a race are returned to the pool promptly (blocked receives poll for cancellation on adaptive 50 ms → 200 ms slices) with stale replies rejected by DNS question matching
- **Statistics** — In-memory counters for DNS requests handled by the VPN, blocked requests, block rate, and average upstream response time
- **Single-Page Dashboard** — One continuous scroll page with a status banner, stats Bento tiles, and DNS server / filter list sections; sticky section chips jump to and highlight the current section
- **DNS Server Management** — Configure multiple upstream plain DNS servers (add with validation, enable/disable, delete, reset to defaults); `ip:port`, `[ipv6]:port`, and hostname addresses are supported
- **Foreground Service** — Runs as a foreground service with notification and stop action
- **Automatic Blocklist Updates** — Refreshes enabled lists daily around local noon and reschedules after reboot or time-zone changes; downloads send conditional requests (`If-None-Match`/`If-Modified-Since`), so unchanged lists cost a 304 instead of a full re-download. On VPN startup (including always-on restarts without UI), cached rules are published from disk first, then the normal single-flight refresh runs when caches are stale, missing, unreadable, URL-mismatched, or no rules are loaded
- **Low Overhead** — Packet buffer recycling, request coalescing, reader-thread query snapshot reuse, direct TUN writes on the cache-hit fast path, and minimal allocations in the hot path

## Home Screen

- **Single-page layout** — `HomeScreen` hosts the status banner, section anchor chips (`Dashboard` / `DNS` / `Filters`), statistics Bento tiles, and the DNS server and filter list sections on one scrollable canvas
- **Dashboard section** — Protection state, start/stop action, rule count, and statistics (total queries, blocked, block rate, average upstream response)
- **DNS section** — Manage upstream plain DNS servers (add, enable/disable, delete, reset to defaults)
- **Filters section** — Manage blocklists (add, enable/disable, delete, refresh, view last update time)

## Build

```bash
./gradlew assembleRelease
```

Release builds require a complete `key.properties` at the project root (`storeFile`, `storePassword`, `keyAlias`, and `keyPassword`); a missing file or property fails the build instead of producing an unsigned APK. APKs are output to `app/build/outputs/apk/release/`. The app contains no native code, so the build emits a single universal APK (no ABI splits).

### Debug Build

```bash
./gradlew assembleDebug
```

### Verification

```bash
./gradlew testDebugUnitTest lintDebug assembleDebug assembleDebugAndroidTest
# With a connected device or emulator:
./gradlew connectedDebugAndroidTest
```

GitHub Actions runs JVM tests, lint, the debug build, and instrumentation-test compilation. The Compose smoke test itself runs only on a device/emulator.

## Tech Stack

| Layer | Technology |
|---|---|
| Language | Kotlin 2.5.0 |
| UI | Jetpack Compose (BOM 2026.12.00) + Material 3 (Material You Expressive) |
| Architecture | MVVM with manual DI (ServiceLocator) |
| Async | Kotlin Coroutines + Flow |
| Networking | OkHttp 5.5.1 (blocklist downloads), `DatagramSocket` (DNS queries) |
| Persistence | DataStore Preferences (server/filter settings), file cache (blocklists, 24h freshness window) |
| Background | Foreground `VpnService` + `AlarmManager` blocklist refresh |
| Build | Gradle 9.9.3 + AGP 9.5.3 + Kotlin DSL |

## Architecture

```
VPN Interface (split-tunnel, DNS only)
       │
       ▼
DnsVpnService — reads IP packets, parses IPv4/IPv6/UDP/DNS, single reader + worker pool + single TUN writer
       │
       ├─── DomainFilter — O(1) HashSet blocklist lookup (hosts-file lists), build-then-swap RulesSnapshot
       ├─── CnameVerdictCache — remembered CNAME-cloak verdicts partitioned by rules version
       ├─── DnsQueryExecutor — 8,192-entry L2 (positive/negative/SERVFAIL + stale-serve + prefetch)
       │         + single-flight hostname resolution + pooled UDP sockets
       │         → concurrent UDP racing with TCP fallback → per-qtype TTL rewrite
       └─── StatisticsBuffer — in-memory live counters
```

## How It Works

1. Creates a local VPN interface (MTU 8000) routing only traffic to virtual DNS addresses (`10.10.10.10`, `fd00::10`)
2. On service start, publishes cached blocklist rules from disk before serving DNS; if caches are stale, missing, corrupt, URL-mismatched, or no rules are loaded, triggers the normal single-flight blocklist refresh in the background
3. Reads raw IP/UDP packets from the VPN interface on a single reader thread
4. Parses the DNS question from each packet
5. Checks against loaded blocklists — blocked domains (and remembered CNAME-cloaking verdicts) get an immediate, 24-hour cacheable NXDOMAIN response
6. Checks an 8,192-entry LRU cache (positive + negative + SERVFAIL markers); fresh hits and expired entries (stale, RFC 8767, up to 3 days) are served directly on the reader fast path with correctly aged TTLs while a bounded background refresh runs on an isolated dispatcher, and hot near-expiry entries are prefetched
7. Coalesces matching concurrent cache misses into one in-flight lookup per domain/type/class; workers recheck the fresh L2 cache when they pick up a queued task so already-completed lookups are not sent upstream again
8. Forwards each unique miss to all enabled upstream DNS servers concurrently via plain UDP; hostname servers are resolved once via single-flight resolution, a fast SERVFAIL is kept as a fallback for a short grace window so a healthy server can still win, and TC=1 or receive-buffer-saturated answers are retried over TCP to the same server (RFC 7766)
9. Clamps positive TTLs per qtype (A/AAAA 1–6 hours, others 10 minutes–2 hours), stores them in L2, and returns the fastest successful response; answers whose CNAME chain hits the blocklist are answered NXDOMAIN instead

## Statistics Semantics

- Total and allowed counts represent DNS requests that reach the VPN, not UDP packets sent to upstream servers.
- Blocked requests are counted but never forwarded upstream.
- L2 cache hits are counted as allowed requests but do not contact an upstream server.
- Concurrent matching L2 misses are counted individually, then coalesced into one logical upstream lookup.
- Each logical cache miss sends one UDP request to every enabled upstream server and uses the first successful response.
- Android Resolver cache hits never enter the VPN and are therefore not included in app statistics.

## Protocol Support and Limits

- Upstream DNS currently uses plain UDP; the port defaults to 53, and custom `ip:port`, `[ipv6]:port`, and hostname server addresses are supported. DoH and DoT are not implemented.
- IPv4 and IPv6 DNS packets are supported; IPv6 extension headers are not currently parsed.
- Truncated upstream answers (TC=1, RFC 7766) and datagrams that fill the 4,096-byte receive buffer are retried over TCP to the same server. The TUN MTU is 8000, so oversized answers reach the client in a single UDP datagram; only answers larger than ~7.9 KB still get TC=1 (a client-facing TCP DNS listener is not implemented).
- L2 caching and in-flight request deduplication use normalized domain, query type, and query class.
- L2 stores positive, RFC 2308 negative and RFC 9520 SERVFAIL entries; expired entries serve stale for up to 3 days (RFC 8767) while a background refresh runs, and hot near-expiry entries are prefetched. Background refreshes are bounded separately from foreground racing; L2 is cleared when the enabled upstream address set changes, and on default-network changes entries are kept for stale-serve while idle UDP socket pools and cached endpoints are rebuilt for the new route.
- Blocklists support hosts-file entries and plain domains. AdBlock Plus/uBlock syntax and wildcard matching are not supported.

## License

Apache 2.0
