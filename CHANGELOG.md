# Changelog

## 3.3.1 — 2026-12-19

- DNS resolution speed: background stale/prefetch refreshes now run on an isolated 16-permit IO view with a 32-job cap, so refresh storms cannot starve foreground upstream races; foreground race parallelism scales with `slowWorkerCount × enabled servers` (minimum 128).
- Workers recheck the fresh L2 cache after waiting in the upstream queue instead of issuing duplicate upstream queries; fresh+stale lookup is a single `getOrStale`.
- Hostname upstream resolution is single-flight per server address on a bounded per-executor pool that is shut down with the executor; failures and network transitions clear the in-flight entry so the next query retries.
- Reader fast path reuses a per-thread query snapshot and no longer allocates a capturing CNAME predicate lambda per cached hit; the background-refresh guard map is a bounded O(1)-evicting LRU.
- Always-on/`START_STICKY` startup without UI now publishes cached on-disk rules before serving DNS, then triggers the normal single-flight refresh when caches are stale, missing, unreadable, URL-mismatched, or rules are not loaded; corrupt fresh caches and changed-URL caches are no longer silently accepted as ready.
- Tests: added regression coverage for concurrent/failed hostname resolution, reader snapshot reuse, and startup cache bootstrap (including corrupt fresh caches and changed list URLs).

## 3.2.7 — 2026-12-16

- VPN lifecycle: start/stop intents now carry monotonically increasing serials, so a stop racing with a newer start no longer calls `stopSelf()` and kills the queued start; `onDestroy()` and the post-establish startup setup share a run-lifecycle lock, preventing zombie `vpnState`/foreground notification/network callback state after destruction; failed startup now unregisters its network callback.
- Rules: rule version and blocked-domain set are published/read as one immutable volatile snapshot instead of separate fields; republishing identical rules no longer advances the rule version; CNAME-cloaking results detected before a rule change are re-evaluated against the current snapshot instead of being downgraded to a normal allowed response.
- Tests: added regression coverage for republishing identical rules keeping the rules snapshot/version consistent.

## 3.2.6 — 2026-12-11

- Reworked VPN runs to cancel rather than drain upstream work on stop, isolate executor/server/TUN state per run, recycle cancelled queue packets exactly once, and close TUN resources idempotently across stop/destroy; CNAME verdicts now follow blocklist generations.
- Made blocklist refresh single-flight and generation-safe, distinguished usable cached data from complete refresh success, serialized atomic cache/metadata persistence, retried partial automatic-update failures, and added per-line/500k-domain memory budgets with bounded two-source downloads.
- Hardened DNS semantics: plain-cache/in-flight responses restore the complete client Question, EDNS/CD/OPT-bearing requests bypass sharing, full RR validation precedes TTL/CNAME mutation, NXDOMAIN+CNAME is supported, and SOA-less negatives are not cached.
- Bounded L2 by 8,192 entries and 16 MiB, rejected oversized/OPT-bearing cached responses, pinned UDP pools to endpoint/network generation, pruned removed servers, unified race deadlines including hostname resolution/TCP, and rejected old-network writes after transitions.
- Filter add/toggle/refresh now validates HTTP(S) URLs and reports duplicate, partial, persistence, and download failures with localized UI events; StateFlow collection and navigation insets no longer show artificial initial/trimmed states.
- Serialized complete VPN start/stop transitions, including queued toggles, and folded service `StartFailed` into the active start wait so immediate failure and timeout each produce exactly one error; cancellation restores the processing state.
- Dashboard startup now honors `FilterRefreshResult.hasUsableData`, allowing startup with usable cached/partial blocklist data even when some lists fail.
- Improved accessibility: localized DNS operation errors, server names on delete/toggle controls, progress descriptions for downloads and block rate, and non-duplicated navigation labels. Dashboard dates refresh on resume, clock/time-zone changes, and midnight.
- Build/test maintenance: AGP is 9.5.3 with `compileSdk` 37.1 as required by Compose 1.13; UI test JUnit4 follows the production Compose BOM; removed broad protobuf/OkHttp/Okio R8 rules in favor of dependency consumer rules.
- Added GitHub Actions for JVM tests, lint, debug APK assembly, and Compose instrumentation-test compilation, plus a three-tab/add-dialog smoke test. Device execution is not claimed by CI.
- Post-review hardening: merged-domain cap now excludes only the over-limit source instead of publishing an empty blocklist (and deletion always takes effect); restored `elapsedRealtime` (BOOTTIME) cache clock so TTLs account for suspend time; negative-cache lifetime is capped by the smallest answer TTL for NXDOMAIN+CNAME chains; resolved endpoints are pinned to the network generation so a late resolution cannot resurrect an old-network IP; SERVFAIL markers obey cache generations; post-establish startup failures, destroy-during-start races, and start intents arriving while a run is dying are handled without leaving zombie runs; single-flight refresh always resets even on `Error`; HTML/empty download responses no longer overwrite good caches, overlong lines/domains are skipped per line, and per-list cache errors no longer fail the whole refresh; duplicate filter URLs keep the input dialog open.

## 3.2.5 — 2026-12-09

- Documentation & hygiene: rewrote `SPEC.md` to match current implementation, removed ABI-split APKs (the app has no native code, so splits only produced duplicate APKs — builds now emit a single universal APK), enabled Gradle configuration cache, single-sourced the AGP version, and narrowed the R8 keep rules (OkHttp now relies on its consumer rules).
- Fixed missing Chinese translations (`dashboard_snackbar_no_blocklist`, `dashboard_snackbar_vpn_start_failed`); `lintDebug` passes again.
- Fixed plain-domain blocklist lines with inline comments (e.g. `ads.example.com # note`) being dropped by the parser.
- Blocklist reload paths no longer parse the on-disk cache twice (repository `loadFilterLists`/`refreshLists` and add-list flow); 304 responses now refresh stored ETag/Last-Modified validators when the server sends new ones.
- `ServiceLocator.init` is idempotent; long-lived coroutine scopes in `ServiceLocator`, `DnsFilterApplication` and the alarm receiver log uncaught exceptions instead of failing silently.
- Tests: added coverage for `StatisticsBuffer`, `DnsServersViewModel`, `FilterListsViewModel`, `DnsQueryExecutor` basics, binary blocklist decode rejections, hosts-line inline comments, packet-parser pointer loops/QR rejection, and alarm scheduling edges.

### Robustness, lifecycle & compliance

- VPN lifecycle: an unexpected DNS-loop exit (read error/EOF/repeated zero reads) now stops the VPN instead of leaving a blackhole interface; `stopVpn` waits (bounded) for the old loop's cleanup before releasing the lifecycle lock, so a fast off→on toggle can no longer close the new interface's reused FD. Zero-length TUN reads back off instead of busy-looping.
- Blocklist downloads are capped (64 MB / 4M lines / 2M domains, okHttp `callTimeout` 120s, at most 4 parallel downloads) and aborted downloads never overwrite the previous cache; binary cache encode/decode is now streaming instead of whole-file in memory.
- Daily alarm: failures retry with 15/30/60-minute backoff (max 3 retries, independent PendingIntent so the noon alarm is untouched); on boot/package-replace/time change the receiver now refreshes immediately when any list is missing or stale instead of waiting for the next noon.
- Address parsing accepts embedded-IPv4 IPv6 (`::ffff:1.2.3.4`) and trailing-dot hostnames (normalized away); DNS servers and filter lists are deduplicated on add (endpoint key / normalized URL key).
- UI: dashboard is scrollable; notification permission is requested before starting the VPN (denial does not block startup); deleting a DNS server or resetting servers to defaults now asks for confirmation; list/server operation failures surface as snackbars (buffered `Channel` instead of droppable `SharedFlow`, cancellation is rethrown); dialogs and their inputs survive rotation (`rememberSaveable`, delete targets tracked by id); filter-list last-updated lookups run on IO (`flowOn`); switches expose on/off state descriptions; locale is read observably via `LocalConfiguration`.
- Build & compliance: `targetSdk`/`compileSdk` raised to 37/37.1; dependencies upgraded (Compose BOM 2026.12.00, OkHttp 5.5.1, Coroutines 1.11.0, Navigation 2.10.2, Lifecycle 2.11.1, DataStore 1.3.0, core-ktx 1.19.1, activity-compose 1.13.0, test libs aligned), Kotlin Compose plugin 2.5.0, Gradle Wrapper 9.9.3; release builds now fail fast with a clear error when `key.properties` or required signing properties are missing instead of silently producing an unsigned APK.

## 3.2.4 — 2026-11-14

- SERVFAIL race grace window: a fast SERVFAIL no longer beats a healthy answer that is only milliseconds behind (it is held 500 ms as fallback, then returned and marker-cached per RFC 9520).
- Default-network changes now rebuild idle UDP socket pools and cached endpoints (connected sockets pin their old route), while L2 entries are kept for serve-stale.
- L2 cache enlarged to 8,192 entries.

## 3.2.3 — 2026-10-20

- Correct stale negative caching: stale NXDOMAIN/NODATA answers also stamp the SOA MINIMUM so downstream RFC 2308 caching honors the short window.
- Adaptive cancellation polling on blocked upstream receives (50 ms slices for the first 500 ms, then 200 ms).
- Zero-allocation reader fast path, direct stale serving on the reader thread, and faster socket recycling.

## 3.2.2 — 2026-10-12

- Reader-generated fast-path responses (L2 hits, blocked NXDOMAIN, SERVFAIL) are written directly to TUN without a coroutine hand-off; upstream race completion is decoupled from losing legs.
- Increased burst capacity (bounded 1024-entry upstream queue with immediate SERVFAIL on overflow).

## 3.2.1 — 2026-10-11

- Single-copy L2 hit path and allocation-free hot reader loop (packet-buffer recycling, reusable question parsing).

## 3.2.0 — 2026-09-27

- Always-on VPN: system restarts arrive via the null-intent START_STICKY path and revocation runs the full stop cleanup.
- Custom upstream ports: `ip:port`, `[ipv6]:port` and hostname addresses via the shared `DnsServer.parseAddress`.
- Conditional blocklist downloads: `If-None-Match`/`If-Modified-Since` with a 304 fast path that only refreshes freshness metadata (one unconditional retry when the local cache is missing/corrupt).
- Tightened UDP socket pool lifecycle after drain-reuse review.

## 3.1.1 — 2026-09-25

- DNS race socket reuse with stale-datagram rejection by question-section matching.
- Unbound-style prefetch for hot near-expiry entries; blocklist (re)loads are build-then-swap so updates never open a zero-filtering window.
- Fixed oversized-answer MTU blackhole (TUN MTU 8000).

## 3.1.0 — 2026-09-11

- Faster DNS hot path and CNAME-cloak blocking (answers whose CNAME chain hits the blocklist return NXDOMAIN; the verdict is cached).
- Fixed blocklist cache temp filename breaking cache and metadata persistence.

## 3.0.3 — 2026-08-23

- Cache freshness and last-updated lookups now honor legacy URL-keyed metadata entries from older versions.

## 3.0.2 — 2026-08-22

- Internal refactor (extracted `PacketRewriter`/`VpnNotifications`, reworked `DomainFilter`, `PreferencesManager`, `StatisticsBuffer` and the repositories); no intended user-facing changes.

## 3.0.1 — 2026-07-12

- Added a 4,096-entry positive-only LRU cache behind Android Resolver.
- Cache hits return remaining TTLs without renewal; stale serving and prefetch remain disabled.
- Clear L2 entries when the default network or configured upstream servers change.

## 3.0.0 — 2026-07-12

- Removed the app-level DNS response cache, stale serving, and prefetching.
- Delegated response caching to Android Resolver with positive TTLs clamped to 1–6 hours.
- Added RFC 2308-style blocked-domain NXDOMAIN responses with a 24-hour SOA negative TTL.
- Retained in-flight request coalescing, concurrent multi-server racing, and UDP socket reuse.
- Clarified that dashboard query counts represent requests handled by the VPN rather than upstream UDP packet counts.
- Removed the unused network-state listener and `ACCESS_NETWORK_STATE` permission.
