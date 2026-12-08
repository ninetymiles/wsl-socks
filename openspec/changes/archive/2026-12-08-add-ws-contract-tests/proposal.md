# Proposal

## Why

本草案生成于 2026-12-06，此后 `add-ws-flow-control`、`enforce-ws-tunnel-isolation`、`cleanup-ws-lifecycle`、`keep-ws-on-connect-failure`、`harden-ws-handshake` 等变更已落地，G1/G6、迟到 connect failure、鉴权端到端、大帧、旧客户端兼容等行为已有用例覆盖。当前问题已收窄为三类：

- 缺少按消息序列断言的协议契约测试：现有用例以 `WslLocalTest` / `WslServerTest` / `ConnectionPoolIntegrationTest` 的端到端黑盒为主，只断言最终结果，无法证明“`success` 之前没有 `closed`”“`disconnect` 之后旧帧不进入下一隧道”这类顺序不变量。
- 仍有协议路径未覆盖：握手失败（404/非 101、子协议拒绝）时的客户端表现、非法控制消息（非法 JSON、`null`、未知 action）、池归还准入与租约取消、非 ASCII 主机名鉴权、65535/65536 精确帧边界、池并发竞争。
- 仍有测试不稳定因素：`WsProxyControlHandlerAuthTest` 真实连接 `www.example.com`、固定端口 1234/8007、多处 `Thread.sleep`、`WslLocalTest.testAuth` 修改全局 `Authenticator` 不恢复。

## What Changes

- 抽取确定性的 fake WebSocket 测试夹具与消息记录器，复用现有 `EchoServer`、`EmbeddedChannel` 手动驱动模式，无外部网络、无固定端口。
- 在已有行为用例上补充消息序列断言，新增上述未覆盖路径的契约用例。
- 将依赖 `www.example.com`、固定端口 1234/8007、`Thread.sleep` 的用例改造为本地夹具或临时端口。
- 不改变生产代码与协议行为，不重复建设已由前置变更覆盖的用例。

## Capabilities

### New Capabilities

- 无

### Modified Capabilities

- 无（仅测试与测试基础设施）

## Impact

- 代码：`src/test/java` 下的 WebSocket 测试与测试夹具；不改生产代码。
- 测试：`src/test/java/com/rex/proxy/utils/` 新增共享夹具；`src/test/java/com/rex/proxy/websocket/` 新增契约用例；改造 `WsProxyControlHandlerAuthTest`、`WslLocalTest`、`WslServerTest`、`WebSocketChannelPoolManagerTest` 等现有用例。
- 兼容性：无运行时影响。
