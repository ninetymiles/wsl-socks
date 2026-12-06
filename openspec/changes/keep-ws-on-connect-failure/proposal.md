# Proposal

## Why

当前目标连接失败会关闭整条 WebSocket：服务端 `handleConnectFailure` 写 `failure` 后 `CLOSE`，客户端收到非 `success` 响应也关闭 WS。一次 DNS 失败或连接被拒，就会丢掉一条已完成握手（以及授权）的健康连接；下一次请求需要重新握手、TLS 与授权。

目标连接失败与隧道本身是否健康是两件事。保留 WS 可以显著降低失败请求的池化成本，并让“目标不可达”不再影响后续请求。

超时边界：目标 TCP 超时（服务端 15 秒）晚于客户端 `connect` 响应超时（10 秒），黑洞目标由客户端超时先关闭 WS。因此本变更只覆盖快速失败（解析失败、连接被拒、目标立即报错），不承诺改善“目标长时间无响应”。

## What Changes

- 服务端 `handleConnectFailure` 失败时只回复 `failure`，不关闭 WebSocket；保留 `ATTR_AUTHORIZED`，下一条 `connect` 继续复用。
- 客户端区分 `failure` 与 `reject`：
  - `failure`：上报本地失败，然后归还 WS（不关闭、不发送 `disconnect`，因为服务端没有目标可释放）。
  - `reject`：上报本地失败并关闭 WS（授权已不可信）。
- 客户端 `PooledWebSocketConnector.Tunnel` 增加 `onConnectFailed()`：复用既有 `reportFailure()` 完成置 `mFinished` 与触发 `REMOTE_FAILED`，随后调用 `pool.release`。
- generation 校验已在 `handleConnectFailure` 落地（`fix-ws-liveness` 已归档），本变更以其为前提，不改动该逻辑。
- 不新增消息字段，不改变数据帧格式；旧客户端仍按自身逻辑关闭 WS，旧服务端不在支持范围。

## Capabilities

### New Capabilities

- 无

### Modified Capabilities

- `wsl-proxy`: 建链失败语义从“失败即关闭 WS”改为“失败只结束本次隧道，WS 与授权保留”；`reject` 仍关闭。

## Impact

- 代码：`WsProxyControlHandler`（移除 failure 后的 CLOSE）、`WsClientHandler`（区分 failure/reject、通知 Tunnel）、`PooledWebSocketConnector.Tunnel`（`onConnectFailed` 复用 `reportFailure` 并归还）。
- 规格：`wsl-proxy` 的“控制消息协议”与“超时与失败语义”。
- 测试：`failure` 不关 WS（服务端单元）、`reject` 仍关闭（客户端单元）、失败连接归还并复用（Tunnel 单元）、SOCKS 失败映射与池存活（集成）；同批改造 3 个断言旧语义的既有测试。不写迟到 failure 端到端、旧服务端模拟等重复用例。
- 关联：`add-ws-target-closed-event` 已归档；本变更的“控制消息协议”delta 以归档后的主规格为基线。
