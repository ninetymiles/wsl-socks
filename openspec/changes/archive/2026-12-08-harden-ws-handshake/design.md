# Design

## Context

SSL context 初始化失败只打 WARN，随后 pipeline 不含 TLS handler，形成静默明文降级。服务端把 `proxy2` 作为“支持列表”传给 Netty，但 Netty 在客户端未提供时仍完成握手。auth 与日志存在一组独立的安全问题。`proxyCertVerify` 未配置导致的 NPE 与默认值语义已由已归档的 `fix-wss-cert-verify-npe` 落地。

## Goals / Non-Goals

**Goals:** SSL 初始化失败可见且不降级；子协议成为强制契约；默认监听风险可见；auth 计算跨平台一致且抗时序；凭据不落日志。
**Non-Goals:** 不改变默认监听地址；不强制启用 auth（只告警）；不改变 token 的线上格式。

## Decisions

### D1. SSL 初始化失败快速失败

- `SslContextBuilder.build()` 抛异常时抛出初始化错误：客户端建链失败、服务端启动失败；不再继续无 TLS 的 pipeline。
- 客户端在 `WslLocal.start()` / `WebSocketChannelPoolManager.init()` 阶段一次性校验并失败，避免 `PooledWsClientInitializer` 在每个 channel 创建时重复失败、重复打日志；服务端 `start()` 直接抛出，由 `Wsl.server()` 记录错误并终止启动流程。
- `proxyCertVerify` 的默认值与 NPE 修复已由已归档的 `fix-wss-cert-verify-npe` 处理，本变更不重复。

### D2. 服务端强制 `proxy2`

在 `WsServerPathInterceptor` 中读取 `Sec-WebSocket-Protocol` 的全部头值（可能有多行），逐个按逗号拆分并 trim，要求包含 `proxy2`；缺失或不匹配时返回 400 Bad Request 并关闭，不添加握手 handler。选择 400 而非 426：这里不是协议版本或加密要求不满足，而是请求缺少必需的头字段。

定位：这是协议契约/版本校验，用于快速失败与清晰日志，不承担访问控制——子协议头可被任意客户端伪造，限制客户端连接应由 `proxyUid` 认证或监听地址策略负责（D3 仅告警，未改变默认开放代理）。兼容性上未提供子协议的客户端将被拒绝，需要在发布说明中标注。

### D3. 非 loopback 且无 auth 时启动 WARN

在 `WslServer.start()` 解析实际 bind 地址：若不在 loopback 范围且 `proxyUid` 为空，输出一条 WARN，包含监听地址与“无认证代理”提示。不改变默认行为，避免破坏现有部署。

### D4. HMAC 规范化与强度

- `ControlAuthBuilder` 对 secret、address、nonce 的字节化显式使用 `StandardCharsets.UTF_8`。
- token 比较改为 `MessageDigest.isEqual`（对 Base64 解码后的字节）或等价的恒定时间比较；`token` 为 null、非 Base64 或长度不一致时一律按失败处理，不得抛出异常或触发 NPE（同时处理 `ControlAuthBuilder.build()` 失败返回 null 的情况）。
- nonce 改用 `SecureRandom` 生成 32 字节；复用同一个 `SecureRandom` 实例，不再为每条连接新建 `java.util.Random`。
- 线上格式不变；旧客户端仍可互操作（ASCII 场景完全一致）；新客户端要求新服务端，旧服务端不在支持范围。

### D5. 日志脱敏

- 脱敏是无条件行为，不依赖日志级别：即使 TRACE 也不输出 `proxyUid`/`sslKeyPassword`/token/credential，符合 observability 的“任意级别不落凭据”。
- 从 `WslServer.Configuration.toString()` 移除 `proxyUid` 与 `sslKeyPassword`，或替换为固定占位符。
- 移除或改写 `WsProxyControlHandler` 构造函数的 `config` TRACE（它会调用上述 `toString()`）。
- HTTP 入站的 `Proxy-Authorization` DEBUG 与授权 token/credential 的 TRACE 已在历史提交中移除；本变更通过日志断言测试锁定“不得再次输出”，而不是修改现有输出。
- 保留 `INFO` 的认证结果，符合 observability 的“认证结果可见”。

### D6. 未启用 auth 时 `authorization` 直接放行

- `proxyUid` 为空时，`handleAuthorization` 不校验 token，直接回复 `authorized`。
- 语义以服务端配置为准：服务端不要求 auth 就是开放放行；客户端不需要知道服务端是否真的校验。
- 这条兜底旧客户端或第三方客户端主动发送 `authorization` 并等待 `authorized` 的情况。注意：当前 pooled 客户端不会因“客户端配置了 `proxyUid`、服务端没配置”而挂起——无 auth 时服务端的 `hello` 不带 nonce，`WsChannelAuthenticator` 收到后直接 ready。
- 旧客户端仍按逐请求 token 工作；新客户端要求新服务端。

## Risks / Trade-offs

- [强制子协议拒绝现有客户端] → 发布说明标注；如无法接受，可先 WARN 一个版本再强制。
- [子协议不承担访问控制] → 任意客户端都能伪造 `proxy2`；要限制客户端必须启用 `proxyUid`，默认 `0.0.0.0` + 无 auth 仍是开放代理（D3 只告警）。
- [强制子协议波及现有用例] → `WslServerTest` 现有 WebSocket 握手普遍未携带 `Sec-WebSocket-Protocol`，需同步改造，否则握手全部失败。
- [日志脱敏] → 排障时凭据不可见；通过“结果 + 失败原因”日志弥补。
- [恒定时间比较] → 对 Base64 解码后再比较，避免字符串比较的短路差异；非法 Base64/null 按失败处理。

## Migration Plan

1. 服务端先行：子协议强制 + 启动 WARN + 日志脱敏。
2. 客户端随后：SSL fail-fast、UTF-8/恒定时间/SecureRandom。
3. 回归：wss 自签 + 默认 verify（应失败）、显式 false（应成功）、缺子协议（应拒绝）、非 ASCII 主机名、日志扫描无凭据。
