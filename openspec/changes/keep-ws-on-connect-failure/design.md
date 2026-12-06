# Design

## Context

`WsProxyControlHandler` 在目标 connect 失败时写 `failure` 并 `CLOSE`；`WsClientHandler` 收到非 success 响应也关闭 WS。目标失败因此被视为隧道失败，池化连接被丢弃。`reject`（授权失败）与 `failure`（目标失败）在客户端走同一分支，也需要区分。

## Goals / Non-Goals

**Goals:** 目标失败只结束本次隧道；保留 WS 与授权；客户端正确上报本地失败并归还连接；`reject` 仍关闭；旧客户端/旧服务端兼容。
**Non-Goals:** 不增加 `reason` 字段；不对目标失败做自动重试；不改变 `connect` 超时与重试策略。

## Decisions

### D1. 服务端 failure 不再关闭 WS

- `handleConnect` 失败监听器只写 `failure`，移除 `CLOSE`。
- 目标失败时 `ATTR_TARGET` 为 null，WS 侧没有数据 handler；目标 channel 关闭即可。
- 保留 `ATTR_AUTHORIZED`；下一条 `connect` 直接复用。
- `reject` 路径保持关闭。

### D2. 客户端区分 failure 与 reject

- `WsClientHandler` 在 `response` 分支读取 `action`：
  - `failure`：通知 `Tunnel.onConnectFailed()`，不发 `CLOSE`、不发 `disconnect`。
  - `reject`：fire `REMOTE_FAILED` 后关闭 WS。
- `Tunnel.onConnectFailed()`：
  1. 若已 `mFinished`，直接返回。
  2. 先置 `mFinished=true`，防止随后本地关闭的 `onLocalClosed` 关闭 WS。
  3. fire `REMOTE_FAILED`，让 SOCKS/HTTP 写失败响应并关闭本地。
  4. 在 WS 事件循环上调度 `pool.release`；`release0` 移除本次隧道 handler 后入池。
- 若 WS 已 inactive（旧服务端已关闭），`release` 按现有逻辑关闭/丢弃；本地失败响应不受影响。

### D3. 顺序与竞态

- `mFinished` 必须先于 `REMOTE_FAILED` 设置，避免本地 close 监听先关闭 WS。
- `pool.release` 延迟到当前 read 回调之后调度，避免在 `channelRead0` 执行中移除自身。
- 若本地已关闭（`onLocalClosed` 先执行），它会关闭 WS；随后到达的 failure 只影响已关闭的本地，`onConnectFailed` 检查 `mFinished` 后直接返回。

### D4. 依赖 G3

服务端必须只对当前 generation 的失败回复 `failure`；否则迟到的旧 failure 会触发客户端归还/误判新隧道。G14 应在 `fix-ws-liveness` 的 generation 修复之后实现，或把该修复合并进本变更。

### D5. 兼容性

- 旧客户端：收到 `failure` 仍自行关闭 WS；服务端保留 WS 后由 `channelInactive` 清理，无副作用。
- 旧服务端：收到 `failure` 后关闭 WS；新客户端 `release` 时发现 inactive，按关闭处理，本地失败响应不受影响。
- `reject`：所有版本都关闭，行为不变。

## Risks / Trade-offs

- [失败请求仍占用池容量] → 连接被归还并可复用，容量不被浪费；失败的本地请求已结束。
- [同一条 WS 连续失败目标] → 已授权客户端可反复尝试；与多开 WS 属同一权限面，可后续按连接失败次数限流。
- [failure 与本地关闭竞态] → `mFinished` 先置 + 延迟 release；用单元测试覆盖。
- [旧服务端关闭 WS] → release 处理 inactive；本地失败响应不受影响。

## Migration Plan

1. 先落 G3 generation 修复。
2. 服务端移除 failure 的 CLOSE；客户端区分 failure/reject 并增加 `onConnectFailed`。
3. 回归：失败后同 WS 复用、reject 关闭、旧客户端/旧服务端、迟到 failure、失败后本地立即关闭。
