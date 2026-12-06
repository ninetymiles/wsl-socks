# Proposal

## Why

池的 ready promise 在 WebSocket 握手完成时就成功，但隧道级的 `WsClientHandler` 要等 `acquire` 返回后才挂载。服务端在握手后立即发送的 `hello` 可能在这两段之间被 codec 解码并走到 pipeline 尾部丢弃，导致新建的鉴权连接一直等待或超时失败。

归档设计 D9 原本要求“握手 + 授权合并为同一个 ready promise”，当前实现偏离了该设计。本变更把授权流程前移到池的 ready 阶段，消除 hello 竞态，并让 `WsClientHandler` 只负责建链与数据隧道。

## What Changes

- 新增每连接稳定的 `WsChannelAuthenticator`，在 WebSocket 握手完成时挂载：
  - 未配置 `proxyUid`：直接 resolve ready（无授权流程）。
  - 配置 `proxyUid`：等待 `hello`；有 nonce 则发送 `authorization` 并等待 `authorized`；无 nonce 表示服务端未启用 auth，直接 resolve ready。
  - `reject`、非法响应或 `handshakeTimeoutSeconds` 超时：fail ready 并关闭连接。
- 池的 ready promise 由 authenticator 决定，而不是握手完成即成功；`acquire` 只返回已 ready 的连接。
- `WsClientHandler` 简化为建链/响应处理：删除 hello、authorization、nonce、`mAuthSent` 与握手超时逻辑，`handlerAdded` 直接发送 `connect`。
- `handshakeTimeoutSeconds` 的实现位置从 `WsClientHandler` 移到 authenticator（与 `fix-ws-liveness` 的 G2 合并）。
- 不改变控制消息格式、数据帧、授权算法或 `proxy2` 版本。

## Capabilities

### New Capabilities

- 无

### Modified Capabilities

- `wsl-proxy`: 新增“连接就绪语义”：池只在握手完成且（启用授权时）授权完成后将连接视为 ready；授权失败/超时使 acquire 失败。

## Impact

- 代码：新增 `WsChannelAuthenticator`；修改 `PooledWsClientInitializer`、`WsClientHandler`、`PooledWebSocketConnector` 及其两个调用方（`HttpServerPathInterceptor`、`Socks5CommandRequestHandler`）；`WebSocketChannelPoolManager` 的 acquire 与健康检查已兼容 ready 延后，无需改动。
- 规格：`wsl-proxy` 新增“连接就绪语义”要求。
- 测试：authenticator 单元测试覆盖新建+auth、无 auth、hello 无 nonce、reject、授权超时；池测试覆盖启用 auth 的 acquire 成功/失败与复用不重复授权。
- 依赖：`fix-ws-liveness` 的 `handshakeTimeoutSeconds` 由本变更的 authenticator 实现；G1/G6/G14 与本变更都改 `WsClientHandler`，建议本变更先落，其他变更基于新结构实现。`harden-ws-handshake` 的“池化连接首次建链前完成授权”场景保留在其“隧道授权”要求中，本变更只新增 ready/`acquire` 就绪语义；建议本变更先落，`harden-ws-handshake` 在其后归档。
- 兼容性：不改变线上消息；旧客户端不受影响；新客户端要求新服务端（既有约束）。
