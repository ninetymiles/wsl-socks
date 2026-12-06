# Design

## Context

当前服务端在目标连接正常关闭时只执行 `onTargetClosed`：清空 `ATTR_TARGET`、移除 WS 侧转发 handler，并保留 WebSocket 与授权状态。客户端本地 socket 因此收不到 FIN；池化后又不能通过关闭 WebSocket 表达 EOF，否则每次目标关闭都会丢弃一条可复用连接。动机见 [proposal.md](./proposal.md)。

现有可复用的状态：服务端已经维护 `ATTR_GENERATION`（单调递增），并在 connect future 完成时用它丢弃迟到的结果。`WsProxyControlCodec` 基于 Gson，天然忽略未知字段。

## Goals / Non-Goals

**Goals:**

- 目标正常关闭时，客户端能收到明确的关闭信号并关闭本地连接。
- 保留 WebSocket 与授权状态，使该连接可继续被池复用。
- 与旧客户端、旧服务端双向兼容，不提升 `proxy2` 子协议版本。
- 用 generation 过滤迟到事件，避免旧事件误关新隧道。

**Non-Goals:**

- 不引入 sid、多路复用或数据帧格式变更。
- 不实现 TCP 半关闭（half-close）语义；仅表达“目标连接结束”。
- 不改变 `failure`/`reject` 的现有语义。
- 不解决数据面串流窗口（另立变更）。

## Decisions

### D1. 使用新增 `event/closed` 控制消息，而不是关闭 WebSocket

服务端在目标正常关闭时发送：

```json
{"type":"event","action":"closed","generation":123}
```

选择理由：关闭 WebSocket 会让池化连接失去复用价值；新增 sid 需要改数据帧格式。`closed` 是纯控制面消息，旧客户端会忽略未知 `type`，改动面最小。

备选方案：

- 关闭 WebSocket：实现最简单，但每次目标 EOF 都损失一条连接，否决。
- 用 WebSocket Close 帧携带自定义状态码（4000–4999 私有段）表达目标关闭：状态码确实可自定义（RFC 6455 §5.5.1，除 1005/1006/1015 外的 1000–4999 可发送），但 close 帧是连接级终止信号，不是连接内事件。按 RFC 6455 §7.1.1，完成关闭握手后整条连接即关闭，不存在“只结束当前隧道、保留连接给下一条隧道”的语义。落地时关闭握手还会被 Netty 的 `WebSocketClientProtocolHandler` / `WebSocketServerProtocolHandler` 接管，业务 handler（`BinaryWebSocketFrame`、`ControlMessage`）收不到该帧，只能观察到 channel 关闭：结果仍是每次目标 EOF 都重建 TCP/TLS/WS 并重新授权，旧客户端也会把连接当断开丢弃。该私有状态码只适合“连接级退役”（授权失效、节点下线、服务端 draining），与本变更的隧道级语义分层不同，否决。
- 数据帧带 sid：能力更强，但需要版本协商与数据面改造，超出本变更范围。

### D2. 用 generation 关联 `success` 与 `closed`

本决策不新增计数器：`generation` 完全复用 `fix-ws-pool-handler-lifecycle` 引入的每 WebSocket `ATTR_GENERATION`，递增点（`handleConnect`、`closeTarget`）保持不变。此前它只是服务端私有状态、不上线缆（见 `fix-ws-liveness` 的设计），本变更仅把它提升为协议关联 id：服务端在 `success` 回显、在 `closed` 携带，客户端保存后做相等比较。

- 服务端 `success` 响应增加 `generation`：复用 `ATTR_GENERATION` 的当前值。
- `closed` 事件携带同一 generation。
- 客户端保存本次隧道的 generation，只处理匹配的事件。

选择理由：客户端可能在本地关闭后立即归还池，并由另一个请求复用同一 WebSocket；如果没有关联 id，迟到的 `closed` 会误关新隧道的本地连接。generation 已存在于服务端，客户端只需保存一个整数。

备选方案：

- 使用 address/port 关联：同一目标可能被连续请求，无法区分新旧隧道。
- 使用独立 sid：更通用，但需要新增字段与生命周期管理；generation 已足够表达“当前隧道”。

### D3. 客户端 `WsClientHandler` 在 success 后保留，负责处理 `closed`

当前 `WsClientHandler` 在 success 后从 pipeline 移除。改为：

- success 时记录 `mGeneration`、设置 `ATTR_ESTABLISHED`、挂载数据面 handler、fire `REMOTE_READY`，但**不移除自身**。
- 新增 `event/closed` 分支：generation 匹配时关闭本地 channel。
- 本地关闭后，既有 `Tunnel.onLocalClosed` 路径发送 `disconnect` 并归还池。
- `release0` 仍以控制 codec 为边界移除隧道级 handler，因此不会残留。

选择理由：`WsClientHandler` 已持有本地 channel 与生命周期状态，不需要新增 handler；`release0` 的边界清理已经覆盖它。

备选方案：

- 新增独立 `WsTargetClosedHandler`：职责更单一，但多一个 handler 与一条装配/清理路径。

### D4. 服务端只在“当前目标正常关闭”时发送

在 `onTargetClosed` 的现有 generation 校验内发送：

- 仅当 `generation` 未变化且 `ATTR_TARGET == target` 时发送。
- `disconnect`、新的 `connect`、WebSocket `channelInactive`、connect 失败都不会满足该条件，因此不会发送。
- 目标空闲 900 秒关闭属于“当前目标关闭”，会发送。
- 发送前检查 WebSocket 仍 active；写失败时忽略，不影响连接。

### D5. 双向兼容

- 旧客户端：Gson 忽略 `generation` 字段；旧 `WsClientHandler` 只识别 `hello`/`response`，`type=event` 被忽略。旧客户端仍然没有 EOF 通知，但连接不受影响。
- 旧服务端：`success` 没有 `generation`，也不发送 `closed`；新客户端按现有流程工作。
- 不提升子协议版本；服务端可先行部署。

## Risks / Trade-offs

- [收到 `closed` 后仍发送 `disconnect`] → 服务端 `closeTarget` 是幂等的，额外一条控制消息可接受；后续可增加“目标已关闭时直接 release”的优化。
- [旧客户端没有 EOF 通知] → 兼容性代价；旧客户端本来就依赖应用超时，行为不变。
- [success 与 closed 紧邻] → 客户端可能先收到 success 再立即收到 closed；本地连接会短暂成功然后关闭，符合目标已结束的事实。
- [迟到 closed 误关新隧道] → generation 过滤；客户端在 release 前保留 generation，release 后由 `release0` 移除 handler。
- [目标关闭发生在 connect 成功之前] → `ATTR_TARGET` 尚未设置，不会发送 `closed`；走既有的 failure/清理路径。

## Migration Plan

1. 服务端先行发布：`success` 增加 `generation`，目标正常关闭时发送 `closed`；旧客户端忽略新增内容。
2. 客户端随后发布：保存 generation，保留 `WsClientHandler` 并处理 `closed`。
3. 回滚顺序：先回滚客户端（恢复 success 后移除 handler 的行为），再回滚服务端；旧客户端/旧服务端组合仍可用，只是没有 EOF 通知。
4. 回归测试：目标关闭、目标空闲、disconnect、新 connect、WebSocket 关闭、旧客户端兼容、迟到事件。
