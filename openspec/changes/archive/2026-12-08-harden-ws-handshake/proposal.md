# Proposal

## Why

当前握手与授权存在一组相互独立、但同属“可信边界”的问题：

- SSL context 初始化失败只打 WARN，随后继续走明文 pipeline，等于静默降级。
- 服务端声明支持 `proxy2`，但不校验客户端是否提供该子协议，不兼容的客户端会静默进入控制协议，而不是快速失败。
- 服务端默认绑定 `0.0.0.0` 且 `proxyUid` 可空，默认就是开放代理。
- HMAC 使用平台默认字符集、token 用 `String.equals` 比较、nonce 用 `java.util.Random`。
- 服务端配置对象的 `toString()` 与构造器 TRACE 会输出 `proxyUid`、`sslKeyPassword`；HTTP 入站的 `Proxy-Authorization` DEBUG 与 token/credential TRACE 已在历史提交中移除，本变更需持久锁定，防止回归。

## What Changes

- SSL context 初始化失败时拒绝建链/启动，不再静默走明文。
- `proxyCertVerify` 未配置时的默认值与 NPE 修复已由已归档的 `fix-wss-cert-verify-npe` 落地，本变更不重复处理。
- 服务端校验 `Sec-WebSocket-Protocol` 包含 `proxy2`；缺失或不匹配时返回 400 并关闭，不进入控制协议。该检查是协议契约/版本校验，用于快速失败与清晰日志，不承担访问控制。
- 启动时若绑定非 loopback 地址且未配置 `proxyUid`，输出明确 WARN；不改变默认监听地址。
- 服务端未启用 `proxyUid` 时，收到客户端 `authorization` 直接回复 `authorized` 并忽略 token；认证策略完全以服务端配置为准。
- HMAC 输入显式使用 UTF-8；token 比较改为恒定时间；nonce 改用 `SecureRandom`。
- 日志脱敏：无论日志级别，`Configuration.toString()` 中的 `proxyUid`/`sslKeyPassword` 均不输出（移除或固定占位符），授权 header/token/credential 同样不输出；保留必要的“认证成功/失败”INFO/WARN。

## Capabilities

### New Capabilities

- 无

### Modified Capabilities

- `wsl-proxy`: 握手子协议强制、SSL 失败快速失败、默认监听安全提示、授权 token 计算与比较。
- `observability`: 敏感信息不落日志的覆盖范围扩展到配置对象、授权 header 与 token/credential。

## Impact

- 代码：`PooledWsClientInitializer`、`WsServerPathInterceptor`、`ControlAuthBuilder`、`WsProxyControlHandler`、`WslServer`、`HttpServerPathInterceptor`。
- 测试：无效证书、缺少子协议、非 loopback 无 auth、UTF-8 主机名、恒定时间比较、日志脱敏；并改造 `WslServerTest` 中未携带 `Sec-WebSocket-Protocol` 的现有握手用例。
- 拆分：`proxyCertVerify` 默认值与 NPE 已由已归档的 `fix-wss-cert-verify-npe` 覆盖。
- 兼容性：强制子协议可能拒绝现有未提供 `proxy2` 的客户端；这是有意的安全收紧，需要在发布说明中标注。
- 边界：子协议校验仅用于协议版本/契约，不承担访问控制；限制客户端连接由 `proxyUid` 认证（及监听地址策略）负责。
- 顺序：客户端“先授权后 connect”的时序场景保留在本变更的“隧道授权”要求中；ready/`acquire` 就绪语义已由已归档的 `move-ws-auth-into-acquire-ready` 落地，两者不重复，本变更只新增服务端兜底（D6）。
