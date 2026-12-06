# Design

## Context

`proxyCertVerify` 是 `Boolean`，未配置时为 null；`PooledWsClientInitializer` 直接 `!mConfig.proxyCertVerify` 导致 NPE。SSL context 初始化失败只打 WARN，随后 pipeline 不含 TLS handler，形成静默明文降级。服务端把 `proxy2` 作为“支持列表”传给 Netty，但 Netty 在客户端未提供时仍完成握手。auth 与日志存在一组独立的安全问题。

## Goals / Non-Goals

**Goals:** 证书校验默认安全且失败可见；子协议成为强制契约；默认监听风险可见；auth 计算跨平台一致且抗时序；凭据不落日志。
**Non-Goals:** 不改变默认监听地址；不强制启用 auth（只告警）；不改变 token 的线上格式。

## Decisions

### D1. `proxyCertVerify` 默认 true，SSL 失败快速失败

- 配置字段改为 `boolean` 或在读取时用 `Boolean.TRUE.equals`，未配置即校验证书。
- `SslContextBuilder.build()` 抛异常时抛出初始化错误：客户端建链失败、服务端启动失败；不再继续无 TLS 的 pipeline。
- 保留 `proxyCertVerify=false` 作为显式跳过校验的开关。

### D2. 服务端强制 `proxy2`

在 `WsServerPathInterceptor` 中读取 `Sec-WebSocket-Protocol`，按逗号拆分并 trim，要求包含 `proxy2`；缺失或不匹配时返回 400（或 426 Upgrade Required）并关闭，不添加握手 handler。

兼容性影响：这是有意的安全收紧；未提供子协议的客户端将被拒绝，需要在发布说明中标注。

### D3. 非 loopback 且无 auth 时启动 WARN

在 `WslServer.start()` 解析实际 bind 地址：若不在 loopback 范围且 `proxyUid` 为空，输出一条 WARN，包含监听地址与“无认证代理”提示。不改变默认行为，避免破坏现有部署。

### D4. HMAC 规范化与强度

- `ControlAuthBuilder` 对 secret、address、nonce 的字节化显式使用 `StandardCharsets.UTF_8`。
- token 比较改为 `MessageDigest.isEqual`（对 Base64 解码后的字节）或等价的恒定时间比较。
- nonce 改用 `SecureRandom` 生成 32 字节；不再为每条连接新建 `java.util.Random`。
- 线上格式不变；旧客户端仍可互操作（ASCII 场景完全一致）；新客户端要求新服务端，旧服务端不在支持范围。

### D5. 日志脱敏

- 从 `WslServer.Configuration.toString()` 移除 `proxyUid` 与 `sslKeyPassword`，或替换为固定占位符。
- 移除 `WsProxyControlHandler` 构造函数的 `config` TRACE、授权 token/credential 的 TRACE。
- 移除 `HttpServerPathInterceptor` 的 `Proxy-Authorization`/credential DEBUG；只保留“认证通过/拒绝”的结果日志。
- 保留 `INFO` 的认证结果，符合 observability 的“认证结果可见”。

### D6. 未启用 auth 时 `authorization` 直接放行

- `proxyUid` 为空时，`handleAuthorization` 不校验 token，直接回复 `authorized`。
- 语义以服务端配置为准：服务端不要求 auth 就是开放放行；客户端不需要知道服务端是否真的校验。
- 这条同时消除“客户端配置了 `proxyUid`、服务端没配置”时客户端等待 `authorized` 的挂起。
- 旧客户端仍按逐请求 token 工作；新客户端要求新服务端。

## Risks / Trade-offs

- [强制子协议拒绝现有客户端] → 发布说明标注；如无法接受，可先 WARN 一个版本再强制。
- [证书校验默认 true] → 使用自签证书的用户必须显式 `proxyCertVerify=false`；README 已说明。
- [日志脱敏] → 排障时凭据不可见；通过“结果 + 失败原因”日志弥补。
- [恒定时间比较] → 对 Base64 解码后再比较，避免字符串比较的短路差异。

## Migration Plan

1. 服务端先行：子协议强制 + 启动 WARN + 日志脱敏。
2. 客户端随后：证书默认值与 SSL fail-fast、UTF-8/恒定时间/SecureRandom。
3. 回归：wss 自签 + 默认 verify（应失败）、显式 false（应成功）、缺子协议（应拒绝）、非 ASCII 主机名、日志扫描无凭据。
