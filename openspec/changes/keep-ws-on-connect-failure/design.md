# Design

## Context

`WsProxyControlHandler.handleConnectFailure` 在目标 connect 失败时写 `failure` 并 `CLOSE`；`WsClientHandler` 收到非 `success` 响应也关闭 WS。目标失败因此被视为隧道失败，池化连接被丢弃。`reject`（授权不可信）与 `failure`（目标失败）在客户端走同一分支，也需要区分。

`fix-ws-liveness` 已归档，`handleConnectFailure` 已按 generation 丢弃迟到失败（`ATTR_GENERATION`）。本变更不改该逻辑，只在其上移除关闭动作。

## Goals / Non-Goals

**Goals:** 目标失败只结束本次隧道；保留 WS 与授权；客户端正确上报本地失败并归还连接；`reject` 仍关闭。

**Non-Goals:** 不增加 `reason` 字段；不对目标失败做自动重试；不改变 `connect` 响应超时（10s）与目标 TCP 超时（15s）。目标长时间无响应仍由客户端超时关闭 WS，不属于本变更的收益场景。

## Decisions

### D1. 服务端 failure 不再关闭 WS

- `handleConnectFailure` 失败监听器只写 `failure`，移除 `CLOSE`。
- 目标失败时 `ATTR_TARGET` 为 null，WS 侧没有数据 handler；目标 channel 关闭即可。
- 保留 `ATTR_AUTHORIZED`；下一条 `connect` 直接复用。
- `reject` 路径保持关闭。

### D2. 客户端区分 failure 与 reject

- `WsClientHandler.channelRead0` 在 `response` 分支读取 `action`，通过构造参数传入的回调通知 Tunnel：
  - `failure`：通知 `Tunnel.onConnectFailed()`，不写 `CLOSE`、不发 `disconnect`。
  - `reject`：触发 `REMOTE_FAILED` 后关闭 WS。
- `Tunnel.onConnectFailed()`：
  1. 若已 `mFinished`，直接返回。
  2. 调用既有 `reportFailure()`：置 `mFinished=true` 并触发 `REMOTE_FAILED`，由 SOCKS/HTTP 写失败响应并关闭本地连接。
  3. 调用 `WebSocketChannelPoolManager.release(wsChannel)`。`release` 已在 WS event loop 上延迟执行 `release0`，不再额外调度。
- `release0` 移除本次隧道的 `stateHandler` 与 `wsClientHandler` 后入池；存在残留 handler 或连接不 active 时关闭连接而不是入池。

### D3. 顺序与竞态

- `mFinished` 必须先于 `REMOTE_FAILED` 设置（由 `reportFailure()` 保证），避免本地 close 监听先关闭 WS。
- `mFinished`/`mLocalClosed` 跨事件循环无同步（G9）。本变更新增的写入点在 WS event loop，未引入新同步机制；最坏竞态是本地关闭先读到旧的 `mFinished=false`，此时 `ATTR_ESTABLISHED=false`，`onLocalClosed` 会关闭 WS，结果退化为旧行为——丢失一条可复用连接，不会误复用或串流。
- 若 WS 已 inactive（旧服务端关闭），`release` 直接关闭通道，本地失败响应不受影响。

### D4. generation 前提（已落地）

`handleConnectFailure` 已只在 generation 与当前一致时回复 `failure`（`fix-ws-liveness` 已归档），迟到失败不会触发归还或误伤新隧道。本变更保留该检查，并用测试固化。

### D5. 兼容性与超时边界

- 旧客户端：收到 `failure` 仍自行关闭 WS；服务端保留 WS 后由 `channelInactive` 清理，无副作用。
- 旧服务端（无连接级授权）不在支持范围（见主规格 Compatibility）。客户端归还时发现通道 inactive 会直接关闭，属于既有 `release0` 行为，不需要专门适配代码或测试。
- `reject`：所有版本都关闭，行为不变。
- 目标 TCP 超时（15s）晚于客户端 `connect` 响应超时（10s）；本变更不调整超时值，黑洞目标仍由客户端超时关闭 WS。

## Test Strategy

只覆盖 4 个契约，避免同一语义测多遍：

1. `failure` 不关闭 WS（服务端单元）。
2. `reject` 仍关闭 WS（客户端单元）。
3. 失败连接干净归还并可复用（Tunnel 单元 + 集成）。
4. 入站失败映射不变（SOCKS FAILURE / HTTP 406）。

明确不写：

- 迟到 failure 的端到端测试：用 generation 单元用例验证，端到端只能靠 sleep 抢先，慢且不稳定。
- 旧服务端关闭的模拟：不在支持范围，`release0` 的 inactive 分支已有池契约测试。
- 独立的“失败后授权仍有效”测试：复用断言放在“失败后再次 connect”用例中即可。
- HTTP 坏目标端到端：406 映射与本次改动无关，已有入站测试覆盖。

测试卫生：新用例统一 `127.0.0.1` + 端口 0，不访问外网；不使用 `Thread.sleep`，用 latch/poll；不把 `Tunnel` 提为 public，也不加测试专用方法，复用 `PooledWebSocketConnector.connect` 与事件工厂观察。

## Risks / Trade-offs

- [失败请求仍占用池容量] → 连接被归还并可复用，容量不被浪费；失败的本地请求已结束。
- [同一条 WS 连续失败目标] → 已授权客户端可反复尝试；与多开 WS 属同一权限面，可后续按连接失败次数限流。
- [failure 与本地关闭竞态] → 用确定性的顺序用例覆盖（本地先关闭、failure 后到），不测真实并发窗口。
- [G9 并发] → 新增 `mFinished` 写入点不改变现状；竞态后果是连接被关闭而非误复用。

## Migration Plan

1. 确认 `handleConnectFailure` 的 generation 校验在位（已落地）。
2. 服务端移除 failure 的 CLOSE；客户端区分 failure/reject 并增加 `onConnectFailed`。
3. 回归：失败后同 WS 复用、归还后 pipeline 只剩控制 codec、reject 关闭、迟到 failure、失败后本地立即关闭。
