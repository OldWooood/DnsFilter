# DnsFilter — 当前实现规格（精简版）

> 本文件只记录产品定位与不变量级别的规格。实现细节以 `README.md`（用户文档）与
> `AGENTS.md`（架构与开发约定）为准；三者不一致时以代码为准，并请顺手修正文档。
> 本文件早期版本曾描述 DoH、4 标签页等已废弃设计，已于文档一致性整理时按现行实现重写。

## 1. 产品定位

DnsFilter 是 Android 本地 DNS 过滤代理：通过 `VpnService` 分流隧道仅接管发往虚拟 DNS
地址（`10.10.10.10` / `fd00::10`）的流量，按可配置 blocklist 拦截广告/跟踪域名，
其余查询并发转发给多个明文 UDP 上游并取最快可用应答，其他流量不走 VPN。

## 2. 明确不支持（非目标）

- DoH / DoT 上游（仅明文 UDP + TC=1 时的 TCP 回退）
- AdBlock Plus / uBlock 语法、通配符与父域名匹配（仅精确匹配的 hosts/AdAway 格式）
- 客户端侧 TCP DNS 监听（大应答靠 TUN MTU 8000 单报文直达，上限约 7.9 KB，超出回 TC=1）
- 全流量接管（仅 DNS 分流，应用自身排除于 VPN 之外防回环）

## 3. 技术栈（与构建脚本一致）

- Kotlin 2.5.0 / Java 17，Gradle 9.9.3 + AGP 9.5.3，minSdk 29，targetSdk 37（compileSdk 37.1）
- Jetpack Compose + Material 3（BOM 2026.12.00 / Compose 1.13，要求 compileSdk 37.1），Navigation Compose，3 个标签页：
  Dashboard / DNS Servers / Filters（无 Logs/Settings 页）
- 架构：MVVM + 手动 DI（`ServiceLocator`，不用 Hilt）
- 网络：OkHttp（仅 blocklist 下载，支持 ETag/Last-Modified 条件请求与 304 快路径）+
  自研 `DatagramSocket` 池（明文 DNS 竞速）
- 存储：DataStore Preferences（DNS 服务器与过滤列表配置）；blocklist 二进制文件缓存
  （`cacheDir/blocklist_cache`，24 小时新鲜度，每日正午 AlarmManager 自动更新）
- 后台调度：AlarmManager（不用 WorkManager），开机/时区变更后重排

## 4. 核心行为不变量

1. **拦截优先于缓存**：域名命中 blocklist 直接回带 24 小时 SOA 的 NXDOMAIN。
2. **两级缓存**：Android Resolver 为 L1；应用内 L2 为 8192 条目 / 16 MiB LRU，含正缓存、
   RFC 2308 负缓存与 RFC 9520 SERVFAIL 标记，命中返回已老化的剩余 TTL；
   过期条目可在 3 天窗口内 serve-stale（RFC 8767，30 秒戳）并后台刷新，
   热点近过期条目触发预取。
3. **并发合并 + 竞速**：相同普通在途查询合并为一次逻辑查询（EDNS/CD 请求不共享），该查询同时发往所有启用的
   上游取首个可用应答。快速 SERVFAIL 先扣住 500ms 等待更健康的服务器；
   单服务器失败不影响其余服务器。TC=1 或填满 4096 字节接收缓冲的应答改走 TCP。
4. **TTL 改写**：正应答按 qtype 限制 TTL（A/AAAA 1–6 小时，其余 10 分钟–2 小时）后
   入 L2 并供 L1 复用；负应答按 SOA MINIMUM 缓存。
5. **CNAME 斗篷拦截**：正应答的 CNAME 链若命中 blocklist，回 NXDOMAIN 且不污染缓存，
   判决按 TTL（上限 2 小时）记忆以跳过上游重复查询。
6. **网络切换**：默认网络变化时丢弃在途合并、重建连接型 UDP socket 池（连接固定路由），
   L2 条目保留供 serve-stale；仅当启用的上游地址集变化时才清空 L2。
7. **blocklist 热更新**：新集合构建完成才原子替换，更新期间旧集合持续服务，
   不出现零拦截窗口。
8. **统计口径**：计数为进程内、重启清零；"总数"指 VPN 已处理的请求数（走 L2/被拦截
   的不实际上游），不是实际上游包数；Android Resolver 命中（不到 VPN）的也不计数。

## 5. 界面与可访问性

- Dashboard：VPN 开关、运行状态、规则数、统计（总数/已拦截/拦截率/平均响应时间）
- DNS Servers：增删、启停、恢复默认；地址统一由 `DnsServer.parseAddress` 解析
  （`ip`、`ip:port`、裸 IPv6、`[ipv6]:port`、主机名，端口缺省 53）
- Filters：增删、启停、手动刷新、查看各列表最后更新时间
- 主题：自定义 Material 3 配色（绿色系），跟随系统深色模式
- 可访问性：服务器删除/开关关联名称，下载与拦截率进度有语义描述，导航图标不重复朗读标签

## 6. 构建与发版

```bash
./gradlew assembleDebug     # 调试包
./gradlew assembleRelease   # 发布包（需完整 key.properties，缺失则构建失败）
./gradlew testDebugUnitTest # JVM 单测
./gradlew lintDebug         # lint（须保持通过）
./gradlew assembleDebugAndroidTest # 编译 Compose 设备测试（CI 不伪称已运行设备测试）
```

应用不含原生代码，构建只输出单个 universal APK 到 `app/build/outputs/apk/`。
版本与变更见 `CHANGELOG.md`，架构细节与约束见 `AGENTS.md`。
