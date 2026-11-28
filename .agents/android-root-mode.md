# Android Root 模式设计方案

状态：P1–P4 已实现，机制说明见 `architecture.md` 的 Android Traffic Takeover 一节；P5 真机验证和 P6 性能测试尚未进行。两项都完成后删除本文。

## 1. 目标与范围

在 root 设备上提供一种**不经过系统 `VpnService`** 的流量接管方式：

- 不显示 VPN 钥匙图标，不占用系统唯一的 VPN 位置，可以与其他 VPN 应用共存。
- 优先使用 mihomo / sing-tun 的原生能力，不自己维护 iptables 规则。
- 原有 `VpnService` 模式保持不变，仍是默认方式；Root 模式是用户主动选择的另一种接管策略。

第一阶段只做 **Root TUN + auto-route**。auto-redirect 和 TPROXY 只预留扩展点，是否引入由实测性能决定（见第 9 节）。

不在本期范围：热点和 USB 共享出去的设备的流量（转发流量）、开机无界面自启、Shizuku 等非 root 提权方式。

## 2. 总体架构

核心原则：**Core 生命周期不动，接管方式是可替换的策略。**

```
            Flutter (UI / providers)
                    │  VpnOptions（新增 takeover 字段）
                    ▼
   ServiceState ─▶ ServiceController ──选择──┐
                                             │
          ┌──────────────────────────────────┼──────────────────────┐
          ▼                                  ▼                      ▼
    ProxyService                     VpnService               RootTunService
   （只开端口）                  VpnServiceTakeover            RootTunTakeover
                                 Builder.establish()        root 助手提供 TUN fd
                                         │                          │
                                         └────────── fd ────────────┘
                                                     ▼
                                  Core.startTun(fd, callbacks)  ← 进程内 Core，不变
```

- **Core**：仍以 `libclash.so` 的形式在 App 进程内运行，`CoreLib`、`ServicePlugin`、通知、磁贴、`quickSetup`、事件流全部不改。
- **接管策略（`TrafficTakeover`）**：负责三件事，也只做这三件事：
  1. 提供 TUN fd；
  2. 提供回调：`protect`（让 Core 的连接绕过 TUN）、`resolveUid`（查连接属于哪个 uid）、`resolvePackage`（uid 转包名）；
  3. 在会话结束或失效时通知上层。
- **root 接管助手（`flclash-roottun`）**：一个独立的 Go 小程序，通过 `su` 以 root 身份运行。它调用 sing-tun 创建 TUN 设备、配置 auto-route 的路由和规则，再把 fd 传给 App。它**不读写数据包**，也不运行代理逻辑。

这样一来，切换接管方式只影响"fd 从哪来、回调由谁实现"，Core 和 UI 都不知道当前是哪种模式。

## 3. 组件设计

### 3.1 root 接管助手（Go，`core/roottun` + `core/cmd/roottun`）

- 构建方式：`GOOS=android CGO_ENABLED=0`，每个 ABI 编一份可执行文件，以 `libflclash_roottun.so` 的名字放进 APK 的 `jniLibs`。安装后它位于 `nativeLibraryDir`，带可执行权限，App 不需要自己解压或 chmod。
- 子命令：
  - `serve <socketName> <ownerUid>`：常驻进程，生命周期与 App 的连接绑定。
  - `cleanup`：一次性命令，删除残留的规则和路由后退出，用于异常恢复（见第 6 节）。
- 复用的 sing-tun 能力：
  - `tun.New` + `Start()`：建设备、设地址和 MTU、写路由表 `2088`、写优先级 `8800–8810` 的策略路由规则。
  - `ExcludeUID`：排除 App 自身 uid，防止回环。
  - `IncludePackage` / `ExcludePackage`：调用 `BuildAndroidRules`，读取 `/data/system/packages.list`，按包名分流；按 Android 多用户展开 uid。
  - `StrictRoute`：没有启用的地址族加 unreachable 规则。
  - `DefaultInterfaceMonitor`：其他 VPN 开启或关闭时，自动重建规则。
- 表号和规则优先级刻意避开 sing-tun 默认的 `2022/9000`，避免与 box4magisk 这类 root 模块冲突。
- 已知技术债：sing-tun 的 `NativeTun` 没有对外暴露 fd，只能用反射读取私有字段 `tunFd`。会配一个单测，sing-tun 升级后如果字段改名，测试会直接失败。

### 3.2 App 与助手的通信协议

- 通道：App 用 `LocalServerSocket` 监听一个**抽象命名空间** Unix socket（名字带随机后缀），助手作为客户端连接。用抽象命名空间不落文件，避开了文件权限和 SELinux 文件标签问题。
- 双向鉴权：
  - App 检查对端 `peerCredentials.uid == 0`；
  - 助手用 `SO_PEERCRED` 检查对端 uid 等于命令行传入的 `ownerUid`，防止别的应用冒充 App 把助手接走。
- 消息格式：一行一个 JSON，请求和响应用 `id` 对应。

| 方法    | 参数                                                                                         | 结果                                  |
|---------|----------------------------------------------------------------------------------------------|---------------------------------------|
| `start` | MTU、IPv4/IPv6 地址、路由和排除路由、`strictRoute`、包含/排除包名、`overrideAndroidVpn`        | `{name}`，TUN fd 通过 `SCM_RIGHTS` 附带 |
| `uid`   | `network`、`source`                                                                          | uid；查不到返回 -1                     |
| `stop`  | 无                                                                                           | 清理完成后退出                         |

- 生命周期：socket 断开（App 崩溃、被杀、主动关闭）时，助手清理规则、路由和设备后退出。助手的 stderr 由 App 读取，写进日志。

### 3.3 Android 侧（Kotlin）

- `service` 模块新增 `TrafficTakeover` / `TakeoverSession` 接口。
  - `VpnService` 原有逻辑原样包装为 VPN 策略，行为不变。
  - 新增 `RootTunService`：前台服务，复用 `ServiceModules`（通知等），通过 `RootTunHelperClient` 拉起助手并拿到 fd，再走同一个 `Core.startTun`。
- 两种模式下回调的实现：

| 回调             | VpnService 模式                      | Root TUN 模式                                    |
|------------------|--------------------------------------|--------------------------------------------------|
| `protect`        | `VpnService.protect`                 | 恒返回 `true`（靠 uid 排除，不需要 protect）      |
| `resolveUid`     | `getConnectionOwnerUid`              | 请助手以 root 读 `/proc/net` 查询                 |
| `resolvePackage` | `PackageManager`                     | 同左                                             |

- `ServiceController` 按 `VpnOptions.takeover` 选择 `ProxyService`、`VpnService` 或 `RootTunService`；`ServiceRuntime` 记录运行类型。
- `ServiceState` 的启动准备阶段：Root 模式跳过 `VpnService.prepare` 的授权弹窗，改为检查 root 是否可用。不可用时，本次启动失败，回到 `STOPPED`。
- 助手意外断开时，`RootTunService` 发出一个新的、受权限保护的广播 `ROOT_TUN_LOST`。它和 `VPN_REVOKED` 一样，交给 `ServiceState` 走"服务丢失"的收敛流程，不在回调里自己推断用户意图，遵守现有生命周期规则。
- Always-on VPN 和撤销授权这两条路径只对 VPN 模式生效。

### 3.4 Flutter 侧

- `VpnProps` 新增 `takeover` 字段，取值为 `vpnService`（默认）或 `rootTun`（auto-redirect、TPROXY 实现时再加枚举值，助手协议的 `mode` 已预留）；另增 Root 子选项：`strictRoute`（默认开）、`overrideAndroidVpn`（默认开）。这些字段经 `vpnOptionsProvider` 传给 Android，走 `setting-changes.md` 里的 **Restart** 路径：修改后由 `VpnManager` 提示用户重启，不会自动断网。
- VPN 设置页：
  - 新增"接管方式"选择行，选择 Root 时实时检测 root 并给出提示；
  - Root 模式下隐藏无效项（"允许绕过"、VPN 系统代理）；
  - 新增"恢复网络"操作，调用助手的 `cleanup`。
- 新增文案走 ARB 本地化。

## 4. 各项关注点的处理

### IPv4 / IPv6

- 开启 IPv6：助手同时配置 `198.18.0.1/30` 和 `fdfe:dcba:9876::1/126`（与 VpnService 模式一致），两个地址族都写路由和规则。
- 关闭 IPv6：只接管 IPv4，并由 `strictRoute` 给 IPv6 加 unreachable 规则。应用的 IPv6 连接会立即失败、退回 IPv4，**不会从物理网卡直连泄漏**。这一点比 VpnService 模式更严格。
- 路由范围：沿用 Flutter 已经算好的 `routeAddress`（含"绕过私有地址"的结果），映射到 sing-tun 的 `Inet4RouteAddress` / `Inet6RouteAddress`。

### TCP / UDP

- 协议栈（gvisor / system / mixed）由进程内 Core 处理，与 VpnService 模式完全相同，TCP、UDP、ICMP 的行为不变。
- 助手不碰数据包，所以没有额外的转发开销；性能差异只来自路由路径本身。

### DNS

- Root 模式下系统 DNS 仍发往当前网络的 DNS 服务器（例如路由器地址），不会像 VPN 模式那样发往 `198.18.0.2`。因此 Root 模式**强制劫持全部 53 端口流量**，即 dns-hijack 设为 `any:53`。这些请求经路由进入 TUN 后由 mihomo 应答，fake-ip 和分流规则照常工作。
- Core 自己的 DNS 查询属于 App 的 uid，已被排除，直接走物理网络，不会回环。
- **私人 DNS（DoT，853 端口）**会绕开 53 端口劫持：查询本身仍经 TUN 代理，但 fake-ip 映射不生效，域名规则只能靠嗅探恢复。设置页会提示用户关闭系统的私人 DNS；本期不自动拦截 853。
- `NetworkObserver` 更新系统 DNS 的逻辑不变。

### 应用分流（访问控制）

- 现有的访问控制配置（白名单或黑名单）映射到 sing-tun：
  - 白名单模式 → `IncludePackage`；
  - 黑名单模式 → `ExcludePackage`。
- 包名在**助手端**解析成 uid，并覆盖设备上所有 Android 用户，例如工作资料。
- 被排除的应用完全不进 TUN，直接走系统路由。
- 包列表在会话启动时解析。运行期间新安装的应用，要等下次重启接管才生效（sing-tun 会监听 `packages.xml` 变化，但已经写入的规则不会自动更新）。这是已知限制。

### 代理回环

- 主手段：按 uid 排除 App 自身。Core 的所有出站连接都属于 App uid，在规则层面就直接放行，**不需要 protect，也不需要 fwmark**。
- 助手进程不发起任何网络连接。
- 风险点：App 内其他组件发起的连接（例如更新检查）同样会被排除，这与 VpnService 模式下"App 自己不走 VPN"的行为一致。

### Wi-Fi 与移动数据切换

- TUN 的路由表只指向 TUN 设备，与物理网卡无关，切换网络时不需要改路由。
- Core 的出站连接属于被排除的 uid，会落到 Android 自己的策略路由（10000 之后的规则），由系统按当前默认网络选择出口，与普通应用相同。
- 现有 `NetworkObserver` 在网络切换时会更新 DNS 并重置连接，Root 模式沿用。
- 我们的规则优先级 8800 位于 Android 的 explicit-network 规则（10000 起）之前，所以显式绑定 Wi-Fi 或蜂窝网络的应用流量也会被接管。

### 异常退出后的网络恢复

| 场景                                  | 结果                                                                                                     | 措施                                                                                                       |
|---------------------------------------|----------------------------------------------------------------------------------------------------------|------------------------------------------------------------------------------------------------------------|
| App 崩溃或被杀                         | socket 断开                                                                                              | 助手立即清理规则、路由和设备，然后退出                                                                     |
| 助手被杀（SIGKILL）                    | 规则残留；TUN 设备随 App 关闭 fd 消失，路由跟着消失，残留规则查空表后落到后续规则，网络基本恢复，但 `strictRoute` 留下的 unreachable 规则会继续阻断 IPv6 | App 检测到断开，收敛到停止状态，并执行一次 `su … cleanup`                                                   |
| 两者都异常（例如系统杀死整个进程组）   | 规则残留                                                                                                 | 下次启动时，sing-tun 在 `Start()` 之前先清理整个 8800–8810 区间；设置页另提供"恢复网络"手动兜底             |
| 重启手机                              | 规则不持久化                                                                                             | 无需处理                                                                                                   |

清理只删除我们自己的表号和规则优先级区间内的条目，不影响系统和其他模块的规则。

### 与其他 VPN 软件共存

- Android 系统 VPN 的规则优先级在 12000 左右，我们的 8800 在它前面。
- **`overrideAndroidVpn` 开（默认）**：FlClash 优先。普通应用的流量先进 FlClash；FlClash 自己的出站（被排除的 uid）再按系统规则进入另一个 VPN，形成"FlClash → 其他 VPN"的链式代理。其他 VPN 应用自身的隧道流量带有系统的 protect 标记 `0x20000`，sing-tun 会自动放行，不会形成环路。
- **`overrideAndroidVpn` 关**：让位给其他 VPN。其他 VPN 开启时，普通流量跳过 FlClash。
- 其他 VPN 开关时，`DefaultInterfaceMonitor` 会触发 `routeUpdate`，自动重建规则。
- Root 模式与 FlClash 自己的 VpnService 模式互斥，由 `ServiceController` 保证同一时间只有一种在运行。

## 5. 安全边界

- 助手只接受来自 `ownerUid` 的连接，App 只接受 root 发起的连接。
- 协议里**没有**任意命令、文件读写或删除接口；`cleanup` 只针对固定的表号和规则区间。这符合 `rules.md` 的要求："不暴露直接删除文件的接口，用限定作用范围的清理接口代替"。
- 助手以 root 运行但不处理任何外部输入（不解析订阅，不处理流量），攻击面只有这条本地 socket。
- 助手路径来自 `nativeLibraryDir`（只读、随 APK 签名），不从可写目录执行。

## 6. 平台风险（需真机验证）

1. **SELinux 跨域传递 fd**：App（`untrusted_app` 域）要使用 su 域进程传来的 fd，需要 `fd use` 权限。Magisk 和 KernelSU 的策略允许这一点（libsu 的 RootService 就依赖这种机制传 fd），但仍需在 Magisk、KernelSU、APatch 上分别实测。
2. **Android 14+ 对 netlink 的限制**：限制针对普通应用，root 进程不受影响；sing-tun 在 root 下使用 netlink 是成熟路径。
3. **`/proc/net` 查 uid 的性能**：每次查询都要读一遍 `/proc/net/tcp[6]`，连接很多时有开销。只有需要按进程匹配规则时才会查。后续可以改用 netlink `sock_diag`，或在助手端加缓存。
4. **各家 ROM 的规则优先级**：部分 ROM 可能修改了系统规则的优先级，需要在主流 ROM 上抽查 `ip rule` 输出。

## 7. 扩展点

- `takeover` 枚举预留 `rootAutoRedirect` 和 `rootTproxy`，助手协议的 `start` 带模式字段。
- **auto-redirect**：sing-tun 的 `tun.NewAutoRedirect` 已原生支持 nftables（失败时退回 iptables）。它把 TCP 重定向到一个本地端口。重定向需要一个监听端口，可以复用 Core 的 redir 入站，或由助手转发。等实测证明值得再做。
- **TPROXY**：需要 Core 开 tproxy 入站，助手写 mangle 规则。这与"避免自维护 iptables"的原则冲突，优先级最低。

## 8. 实施计划

| 阶段 | 内容                                                                                       | 验证                                                               |
|------|--------------------------------------------------------------------------------------------|--------------------------------------------------------------------|
| P1   | Go 助手：协议、参数映射、`serve`、`cleanup`、反射取 fd                                      | `go test`（参数映射、协议、反射字段）；交叉编译 `android/arm64`      |
| P2   | Gradle：每个 ABI 构建助手并放进 `jniLibs`                                                   | 需要 Android SDK 和 NDK                                            |
| P3   | Kotlin：`TrafficTakeover` 抽象、`RootTunService`、助手客户端、`ServiceController` 选择、`ROOT_TUN_LOST` 广播、跳过 VPN 授权 | 用 JDK 17 编译各模块                                               |
| P4   | Flutter：`VpnProps` 字段、`vpnOptions`、设置页、root 检测、恢复网络、ARB、代码生成            | `flutter analyze`；模型序列化和 provider 测试                        |
| P5   | 真机验证：第 6 节的风险点和第 4 节的各个场景                                                 | 需要真机（root）                                                   |
| P6   | 性能测试：Root TUN 与 VpnService 对比吞吐、延迟、CPU，再决定是否做 auto-redirect             | 需要真机                                                           |

当前容器能验证 P1 和 P4。P2 和 P3 需要 Android SDK，可以尝试安装；P5 和 P6 必须在真机上完成。

### 实现中定下的细节

- 白名单模式下列表为空时，只包含 App 自己的包；而 App 的 uid 本来就被排除，所以结果是不接管任何流量，与 VpnService 模式一致。
- 非空路由列表里缺少某个地址族时，该地址族不接管，与 VpnService 模式"列出的地址族才路由"一致。
- Root 模式下 `effective` 会忽略 VpnService 专用的选项（系统代理、绕过域名、允许绕过、DNS 劫持开关），修改这些选项不会提示重启。
- 助手用 NDK clang 以 cgo 方式链接：32 位的 `android/arm` 不支持内部链接。

### P5 真机验证清单

- [ ] Magisk、KernelSU、APatch 下都能拿到 fd，Core 能正常读写（第 6 节风险 1）
- [ ] `ip rule` 和 `ip route show table 2088` 符合预期，停止后清理干净
- [ ] IPv4 和 IPv6 开关、严格路由开关：IPv6 关闭时不泄漏
- [ ] DNS：fake-ip 正常；私人 DNS 开启时的表现
- [ ] 白名单和黑名单分流、工作资料（多用户）
- [ ] Wi-Fi 与移动数据来回切换、飞行模式
- [ ] 分别强杀 App、助手（`kill -9`）以及两者同时被杀后，网络能恢复；"恢复网络"按钮可用
- [ ] 与其他 VPN 共存，`overrideAndroidVpn` 开和关两种情况
- [ ] 按进程匹配的规则在 Root 模式下能拿到 uid 和包名

## 9. 性能评估方法（P6）

- 吞吐：iperf3 走代理下载和上传，同一节点对比三种情况：VpnService、Root TUN、Root TUN + auto-redirect（原型）。
- 延迟：并发 TCP 建连耗时，以及 UDP 往返时延。
- 资源：`top` 采样 App 进程的 CPU 占用，以及整机功耗趋势。
- 判定标准：如果 auto-redirect 在 TCP 吞吐或 CPU 上没有明显收益（例如低于 15%），就不引入。
