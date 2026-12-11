# Design

## Context

见 proposal.md - Why。当前事实：

- `WslServer` 的默认配置是 `new Configuration("0.0.0.0", 9777)`，`start()` 用 `new InetSocketAddress(bindAddress, bindPort)` 绑定，因此默认只监听 IPv4。
- 客户端把 `proxyUri.getHost()` 交给 Netty 解析并建立 TCP：IPv6 字面量在 URI 中带方括号，`InetAddress` 会接受该形式；WebSocket 握手的 `Host` 头由 Netty 生成，格式正确。
- `WslServerTest.testProxy6` 已经覆盖了服务端绑定 IPv6 地址、以及服务端连接 IPv6 目标，但它用 OkHttp 充当本地端，没有经过 `WslLocal` 的连接池与 `PooledWsClientInitializer`。
- `PooledWsClientInitializer` 构建 SSL context 时只处理信任链（`proxyCertVerify`），未设置 endpoint identification，因此不做证书主机名校验。

## Goals / Non-Goals

**Goals:**

- 让 IPv6-only 部署的配置方式有据可查，避免"绑了但连不上"。
- 让 local→server 的 IPv6 字面量链路有自动化回归保护。
- 把 IPv4 目标的拓扑限制和证书主机名校验的缺失显式记录，避免被误判为缺陷。

**Non-Goals:**

- 不修改 `bindAddress` 默认值。
- 不为"连 IP 但要求发送 SNI"提供能力（该组合不在需求内，且 RFC 6066 不允许 IP 出现在 SNI）。
- 不补证书主机名校验。
- 不解决 IPv4-only 目标在 IPv6-only 服务端的可达性（拓扑问题，需要 NAT64/DNS64 或双栈服务端）。

## Decisions

### 1. 不改默认监听地址，用文档 + 显式配置

保持 `0.0.0.0` 默认值。IPv6-only 部署由运维显式配置 `bindAddress=::` 或具体 IPv6 地址。

- 备选：默认改为 `::`。在双栈机器上可同时接受 IPv4 与 IPv6，但能否接受 IPv4 取决于操作系统的 `IPV6_V6ONLY`，会改变所有现有部署的监听行为，属破坏性变更。
- 备选：启动时检测"机器无 IPv4 网卡"并 WARN。需要枚举网卡且判定标准模糊，收益低于一条文档说明。

### 2. 不新增启动日志

`WslServer.start()` 已有 `Listening on {}`，打印的是实际绑定地址，IPv6 绑定会呈现为 `/[::]:9777` 之类，足以定位配置问题。新增 WARN 只会在都是正常配置的情况下制造噪音。

### 3. IPv6 回归测试放在 local 端，走真实连接池

新增测试使用真实 `WslLocal`，`proxyUri = ws://[::1]:<port>`，服务端为绑在 `::1` 的 `WslServer`，终点目标为绑在 `::1` 的回显服务，断言经过连接池建立隧道后双向数据可通。

- 不复用 `testProxy6`：它验证服务端，本地端用 OkHttp 替代，恰好漏掉这次要保护的那段代码。
- 环境无 IPv6 回环时用 `Assume` 跳过，避免在纯 IPv4 CI 上误报。

### 4. 证书主机名校验不补，记为已知缺口 G21

`proxyCertVerify=true` 时只校验证书链，未设置 `endpointIdentificationAlgorithm("HTTPS")`，因此"任意受信任证书"都能通过，包括与连接主机名不符的证书。补它只需一行 API，但会让"证书名与连接地址不符"的现存用法失败（例如用 IPv6 字面量连接、证书只含域名），属于行为变更，本次不做。

### 5. spec 只动「双运行模式」

新增"绑定 IPv6 地址"场景，并明确默认值只监听 IPv4。IPv6 作为目标地址的契约已在 `harden-http-inbound` 中写入「本地 HTTP 代理入站」，本次不重复。

### 6. 写 200 与拆除 HTTP 处理器合并到本地事件循环的同一任务

补齐 IPv6 端到端测试时发现：客户端在收到 `200 OK` 后立即发送的首批字节会被吞掉，最终连接被关闭、服务端收不到数据（IPv4 同样复现，与地址族无关）。

根因：`REMOTE_READY` 在 WebSocket 的事件循环上触发，而它发起的四件事——写 200、移除 `ReadTimeoutHandler`、移除 `HttpServerCodec`/`HttpObjectAggregator`、移除拦截器——是对**另一个**事件循环（本地 socket）的四个独立跨线程任务。本地循环在这四个任务之间仍可能处理读事件，于是客户端紧随 200 发出的字节被尚未拆除的 HTTP 链解码成第二个请求，交给正在被移除的拦截器，写 405 时编码器已不在管线，写失败后关闭连接。

修复：把"写 200 + 拆除 HTTP 处理器"整体投递为本地事件循环上的**一个**任务（已在该循环内则直接执行），使"响应送达"与"切换为纯 TCP 转发"对本地读事件原子生效。`remoteCtx.pipeline().remove(this)` 仍留在 WS 线程。

- 备选：握手期 `setAutoRead(false)`、切换后再 `true`。实测无效，且会让"数据在 200 前到达"的问题变成静默丢弃。
- 备选：在拦截器里检测"已进入隧道模式"并放行后续请求。仍然存在跨线程窗口，且会让拦截器承担转发职责。
- SOCKS 入站未受影响：其解码器在 `channelRead0` 内、本地循环上同步移除，隧道方向只剩仅出站的 `Socks5ServerEncoder`，入站字节不会再被解析。

## Risks / Trade-offs

- [文档建议 `bindAddress=::`，但双栈行为依赖 `IPV6_V6ONLY`] → 文档中说明"若还需 IPv4 客户端访问，需确认系统接受 IPv4-mapped 连接"，并给出用具体地址绑定的替代方案。
- [IPv6 测试在无 IPv6 的 CI 上被跳过，覆盖率随环境变化] → 接受；跳过原因通过 `Assume` 消息可见，避免静默失效。
- [已知缺口 G21 被长期忽略] → 在 Known Gaps 中同时记录触发条件、影响面与修复方式（一行 API）。
- [客户端在 `200 OK` 之前就发送隧道数据（请求管线化）] → 这类字节仍会被当作 HTTP 请求处理，属于协议外行为；本次未处理，测试也不覆盖。

## Migration Plan

无配置项变化、无协议变化、无生产代码改动，无需迁移；文档更新即为全部运维影响。

## Open Questions

无。
