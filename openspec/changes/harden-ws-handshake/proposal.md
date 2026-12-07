# Proposal

## Why

当前握手与授权存在一组相互独立、但同属“可信边界”的问题：

- SSL context 初始化失败只打 WARN，随后继续走明文 pipeline，等于静默降级。
- 服务端声明支持 `proxy2`，但不校验客户端是否提供该子协议，任何 WebSocket 客户端都可升级。
- 服务端默认绑定 `0.0.0.0` 且 `proxyUid` 可空，默认就是开放代理。
- HMAC 使用平台默认字符集、token 用 `String.equals` 比较、nonce 用 `java.util.Random`。
- TRACE 日志会输出 `proxyUid`、`sslKeyPassword`、授权 token/credential；HTTP 入站还会在 DEBUG 打印 `Proxy-Authorization`。

## What Changes

- SSL context 初始化失败时拒绝建链/启动，不再静默走明文。
- `proxyCertVerify` 未配置时的默认值与 NPE 修复已拆分到 `fix-wss-cert-verify-npe`，本变更不重复处理。
- 服务端校验 `Sec-WebSocket-Protocol` 包含 `proxy2`；缺失或不匹配时拒绝握手（400/426），不进入控制协议。
- 启动时若绑定非 loopback 地址且未配置 `proxyUid`，输出明确 WARN；不改变默认监听地址。
- 服务端未启用 `proxyUid` 时，收到客户端 `authorization` 直接回复 `authorized` 并忽略 token；认证策略完全以服务端配置为准。
- HMAC 输入显式使用 UTF-8；token 比较改为恒定时间；nonce 改用 `SecureRandom`。
- 日志脱敏：移除 `Configuration.toString()` 中的 `proxyUid`/`sslKeyPassword`，移除授权 header/token/credential 的输出；保留必要的“认证成功/失败”INFO/WARN。

## Capabilities

### New Capabilities

- 无

### Modified Capabilities

- `wsl-proxy`: 握手子协议强制、SSL 失败快速失败、默认监听安全提示、授权 token 计算与比较。
- `observability`: 敏感信息不落日志的覆盖范围扩展到配置对象、授权 header 与 token/credential。

## Impact

- 代码：`PooledWsClientInitializer`、`WsServerPathInterceptor`、`ControlAuthBuilder`、`WsProxyControlHandler`、`WslServer`、`HttpServerPathInterceptor`。
- 测试：无效证书、缺少子协议、非 loopback 无 auth、UTF-8 主机名、恒定时间比较、日志脱敏。
- 拆分：`proxyCertVerify` 默认值与 NPE 由 `fix-wss-cert-verify-npe` 覆盖。
- 兼容性：强制子协议可能拒绝现有未提供 `proxy2` 的客户端；这是有意的安全收紧，需要在发布说明中标注。
- 顺序：客户端“先授权后 connect”的时序场景保留在本变更的“隧道授权”要求中；ready/`acquire` 就绪语义由 `move-ws-auth-into-acquire-ready` 的“连接就绪语义”要求承载，两者不重复。建议 `move-ws-auth-into-acquire-ready` 先落，本变更只新增服务端兜底（D6）。
