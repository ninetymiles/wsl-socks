# Proposal

## Why

当前目标连接失败会关闭整条 WebSocket：服务端 `handleConnect` 失败后写 `failure` 并 `CLOSE`，客户端收到非 success 响应也关闭 WS。一次 DNS 失败、连接被拒或目标超时，就会丢掉一条已完成握手（以及授权）的健康连接；下一次请求需要重新握手、TLS 与授权。

目标连接失败与隧道本身是否健康是两件事。保留 WS 可以显著降低失败请求的池化成本，并让“目标不可达”不再影响后续请求。

## What Changes

- 服务端 `handleConnect` 失败时只回复 `failure`，不关闭 WebSocket；保留 `ATTR_AUTHORIZED`，下一条 `connect` 继续复用。
- 客户端区分 `failure` 与 `reject`：
  - `failure`：上报本地失败，然后归还 WS（不关闭、不发送 `disconnect`，因为服务端没有目标可释放）。
  - `reject`：上报本地失败并关闭 WS（授权已不可信）。
- 客户端 `Tunnel` 增加 `onConnectFailed()`：先置 `mFinished`，再触发 `REMOTE_FAILED`，最后在 WS 事件循环上调度 `pool.release`。
- 依赖 `fix-ws-liveness` 的 generation 修复：服务端只对当前 generation 的失败回复 `failure`，避免迟到失败误伤新隧道。
- 不新增消息字段，不改变数据帧格式；旧客户端/旧服务端行为保持兼容（它们仍会自行关闭 WS）。

## Capabilities

### New Capabilities

- 无

### Modified Capabilities

- `wsl-proxy`: 建链失败语义从“失败即关闭 WS”改为“失败只结束本次隧道，WS 与授权保留”；`reject` 仍关闭。

## Impact

- 代码：`WsProxyControlHandler`（移除 failure 后的 CLOSE）、`WsClientHandler`（区分 failure/reject、通知 Tunnel）、`PooledWebSocketConnector`（`onConnectFailed` 释放路径）。
- 规格：`wsl-proxy` 的“控制消息协议 / 建链失败”。
- 测试：失败后 WS 仍可用、下一次 connect 复用、reject 仍关闭、旧客户端/旧服务端兼容、迟到失败（依赖 G3）。
- 关联：本变更与 `add-ws-target-closed-event` 都修改“控制消息协议”，与 `fix-ws-liveness` 的 G3 有实现依赖；建议先归档 G1/G3，或在实现时合并关闭语义相关改动。
