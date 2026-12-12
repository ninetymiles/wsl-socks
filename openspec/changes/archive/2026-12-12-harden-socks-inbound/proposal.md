# Proposal

## Why

本地 SOCKS5 入站在隧道模式（配置了 `proxyUri`）下存在两类问题：一是 `BIND` 与 `UDP_ASSOCIATE` 分支完全忽略 `proxyUri`，在本地直接开 socket，受限网络中静默绕过 WebSocket 隧道；二是握手层不读客户端提供的方法列表，可能回复客户端从未声明过的认证方法，且认证开关语义与 HTTP 入站相反。此外，直连转发存在 ByteBuf 泄漏，UDP 中继实现与相关测试共同掩盖了"实际不可用"的事实。

## What Changes

- **BREAKING** 隧道模式下 `BIND` 与 `UDP_ASSOCIATE` 返回 `COMMAND_UNSUPPORTED` 并关闭连接，不再本地直连。当前行为是"成功绑定但流量绕过隧道"，属于策略泄漏。
- SOCKS5 握手按客户端提供的方法列表选择认证方式；无交集时回 `0xFF` 并关闭，不再回复客户端未声明的方法。
- **BREAKING** HTTP 入站认证开关与 SOCKS 对齐：`authUser` 与 `authPassword` 成对配置才启用认证；只配置一项时不启用认证，并在本地代理启动时输出 WARN。
- 修复直连转发每条消息多一次 `retain` 导致的 ByteBuf 泄漏（`ChannelInboundHandlerAdapter` 不会自动释放入站消息）。
- SOCKS5 与 HTTP 入站的凭据比较改用恒定时间比较。
- 隧道 `CONNECT` 在等待建链期间暂停本地读取，建链成功后先在本地事件循环装配转发 handler、再回复 SUCCESS、最后恢复读取；客户端在收到 SUCCESS 之前发送的字节不再被丢弃。
- HTTP 直连建链改用 connect promise：connect 成功后直接在本地事件循环回复 200 并拆除 HTTP 解码器，与 SOCKS 直连的写法对齐，不再绕道 `REMOTE_READY` 事件；同时删除 `BridgeChannelInitializer` 中随之失去消费者的 `REMOTE_READY` 派发，`REMOTE_READY`/`REMOTE_FAILED` 语义收窄为仅隧道模式使用。
- 清理两个 `FIXME` 空测试，补齐 SOCKS 协议面测试（方法协商、隧道模式下 BIND/UDP 拒绝、建链前数据转发）。
- 修正 `design.md` 与 `ControlMessage` javadoc 中"failure 后服务端关闭 WebSocket"的陈旧描述。

不在本次范围（记录为 design 的已知缺口）：直连模式 UDP 中继的可用性修复、BIND 多次 accept 响应与通配地址、直连模式背压、半关闭语义、隧道化 BIND/UDP 协议扩展。

## Capabilities

### New Capabilities

无。

### Modified Capabilities

- `wsl-proxy`: 本地 SOCKS5 入站的命令支持范围（隧道模式下 BIND/UDP 明确不支持）、认证方法协商规则、认证开关语义。

## Impact

- 代码：`Socks5InitialRequestHandler`、`Socks5PasswordAuthRequestHandler`、`Socks5CommandRequestHandler`、`HttpServerPathInterceptor`（认证开关、凭据比较与直连建链信号）、`WslLocal`（启动 WARN）、`BridgeChannelHandler`、`BridgeChannelInitializer`、`WsClientHandler`。
- 测试：`Socks5InitialRequestHandlerTest`、`Socks5PasswordAuthRequestHandlerTest`、`Socks5CommandRequestHandlerTest`、`HttpServerPathInterceptorTest`、`BridgeChannelHandlerTest`、`ConnectionPoolIntegrationTest`，以及新增隧道模式下 BIND/UDP 的拒绝用例与建链前数据用例。
- 文档：`openspec/specs/wsl-proxy/spec.md`、`design.md`、`ControlMessage.java` javadoc。
- 配置：只设置 `authUser` 或只设置 `authPassword` 的现有配置在 HTTP 入站上会从"要求认证（实际必然 407）"变为"不启用认证"，并在启动时输出 WARN；SOCKS 入站行为不变。
