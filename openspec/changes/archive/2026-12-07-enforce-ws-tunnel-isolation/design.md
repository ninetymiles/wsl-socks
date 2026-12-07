# Design

## Context

池化连接复用时，旧隧道的残余数据有两个来源：客户端本地通道最后的读、服务端旧目标最后的读。两者的写都是异步的，当前实现没有在 `disconnect` / 新 `success` 前后建立严格的顺序屏障，因此旧帧可能进入新隧道。动机与范围见 [proposal.md](./proposal.md)。

关键现状：

- 客户端 [onLocalClosed](/src/main/java/com/rex/proxy/websocket/PooledWebSocketConnector.java#L136-L162) 直接发送 `disconnect` 并归还连接。
- 服务端 [closeTarget](/src/main/java/com/rex/proxy/websocket/WsProxyControlHandler.java#L237-L256) 把旧目标 handler 的移除调度到目标事件循环，但 [handleConnect](/src/main/java/com/rex/proxy/websocket/WsProxyControlHandler.java#L82-L181) 不等它完成。
- G1（`closed`）与 G14（`failure` 保留 WS）已归档，当前 `WsProxyControlHandler` 已含 `closed`/`failure`/generation 分支；本变更只叠加复用屏障。

### 为什么现状不满足“停止其数据写入”

现行 spec 的数据面要求写有“同一 WebSocket 被复用于新目标前，服务端 SHALL 关闭上一个目标连接并停止其数据写入”。当前实现只做到“开始关闭”，没有做到“停止写入后再切换”，两个方向各有一个残余窗口：

- 客户端方向：`onLocalClosed` 未移除本地 pipeline 中的 `WsProxyRawToWs`。该 handler 在本地事件循环中排队中的读回仍可在 `disconnect` 之后执行 `mOutput.writeAndFlush(...)`；该写入被追加到 WS 事件循环队列尾部，可能排在 `connect B` 之后。`release0` 只清理 WS 侧 codec 之后的 handler，发现不了本地侧的残留 handler，连接仍会入池并被 B 复用。
- 服务端方向：`closeTarget` 对旧目标 `WsProxyRawToWs` 的移除与目标关闭是 `target.eventLoop().execute(...)` 异步调度；`handleConnect` 只校验 generation，不等该任务完成就挂载 `WsProxyWsToRaw(B)` 并回复 `success`。旧目标移除前已执行的读回调，其写入会排在 `success B` 之后到达客户端，被已挂载的 B handler 写进 B 的本地连接。

两处都表现为“不报错、不关连接，但对端读到别人的字节”，即 G6 记录的残余窗口。本变更用 D2 的客户端停写屏障与 D3 的服务端清理 future，把上述要求落实为可验证的顺序约束。

## Goals / Non-Goals

**Goals:**

- 新客户端 + 新服务端下，旧隧道的残余数据不会写入新隧道的本地连接或目标连接。
- 不新增协议消息、不改变数据帧格式、不提升 `proxy2` 版本。
- 不增加额外 RTT；`disconnect` 保持 fire-and-forget。
- 与 G1（`closed` 事件）兼容。

**Non-Goals:**

- 不支持新客户端 + 旧服务端复用隔离（现有兼容矩阵已标注不支持复用）。
- 不实现 TCP 半关闭或多路复用。
- 不改变 `failure` / 池容量 / 授权语义。

## Decisions

### D1. 使用双侧 drain 屏障，而不是 ack 或 sid

选择理由：ack 多一个 RTT 且旧服务端无法响应；sid 需要改数据帧格式与版本协商。双侧屏障只调整本地顺序与异步等待，线上消息不变。

备选方案：

- `disconnected` 回执：语义最直观，但每个隧道释放多一个 RTT，旧服务端需要超时关闭兜底。
- 数据帧带 sid：保证最强，但改动面最大，旧服务端会把 sid 头当业务数据转发。

### D2. 客户端：先停写，再 `disconnect`

在本地通道的事件循环上执行 `onLocalClosed`：

1. 从本地 pipeline 移除 `WsProxyRawToWs`。
2. 向 WebSocket 写 `disconnect`。
3. 写成功后调用池 `release`。

顺序保证：`WsProxyRawToWs` 的读回调和移除都在本地事件循环串行执行。移除前发生的读，其 `writeAndFlush` 已经排在 `disconnect` 之前；移除后不会再有新的本地 → WS 写入。TCP 保序，服务端一定先收到 A 的数据，再收到 `disconnect`。

注意：本地通道已经关闭时，pipeline 中的 handler 可能正在被销毁；`remove` 失败也要继续发送 `disconnect`，不能阻塞释放。

### D3. 服务端：旧目标清理 future + success 前等待

`closeTarget` 改为返回 `Future<Void>`（或把 future 存在 `ATTR_TARGET_CLOSE_FUTURE`）：

- 在 WebSocket 事件循环上移除旧 `WsProxyWsToRaw`、清空 `ATTR_TARGET`、递增 generation。
- 在旧目标的事件循环上移除 `WsProxyRawToWs` 并关闭目标；handler 移除完成后完成 future。
- 如果当前没有目标，返回已完成的 future。
- 如果已经有一个清理 future 在途，返回/复用它，避免重复清理。

`handleConnect` 的顺序：

1. 调用 `closeTarget`，拿到旧目标清理 future。
2. 并发发起新目标 Bootstrap。
3. 等“旧目标清理完成 + 新目标 connect 成功 + generation 未变化”。
4. 挂载 `WsProxyWsToRaw(T_B)`、设置 `ATTR_TARGET`、回复 `success`。

如果清理 future 长时间不完成，客户端 10 秒 `connect` 响应超时会关闭 WebSocket，不会永久占用池容量。

### D4. 为什么屏障足够

- 客户端方向：A 的所有本地 → WS 写入都排在 `disconnect` 之前；服务端按序处理，A 的数据在 `disconnect` 前到达。`disconnect` 之后服务端已移除旧 `WsProxyWsToRaw`，后续 A 数据（如果有）会被丢弃。
- 服务端方向：旧目标的 `WsProxyRawToWs` 在 E_t 移除。移除前它发出的 write 已经排到 E_s 的 outbound 队列；清理 future 在移除完成后才完成，`success B` 又排在该 future 之后写入 E_s。因此旧目标的数据帧一定排在 `success B` 之前。客户端在收到 `success B` 之前没有新的 `WsProxyWsToRaw`，旧帧要么写入已关闭的本地连接，要么被丢弃。
- E_t == E_s 时，事件循环串行，顺序更直接成立。

### D5. 与 G1（`closed` 事件）的关系

- 目标正常关闭时，服务端发送 `closed`；客户端关闭本地，走同一条 `onLocalClosed` → 停写 → `disconnect` → release。
- 此时服务端旧目标已关闭，清理 future 立即完成，屏障退化为无等待。
- G1 与 G14 已归档，`closed`/`failure`/generation 已在当前代码中；本变更只需在 `onTargetClosed`/`closeTarget`/`handleConnect` 现有路径上叠加屏障，不再需要与 G1 合并。

### D6. 与 `cleanup-ws-lifecycle` 的关系

- 无逻辑依赖：本变更改数据面复用顺序；`cleanup` 改 stop/restart、`echo`、常量与 G20。
- 共享 `WsProxyControlHandler`：本变更改 `closeTarget`/`handleConnect`，`cleanup` 删 `echo`/替换常量；避免并行修改同一文件。
- `cleanup.stop()` 会关闭目标/WS 与 EventLoopGroup；其 stop/restart 测试应覆盖“有活动隧道/在途清理 future”的场景，避免等待链卡住。建议本变更先落。

### D7. 兼容性范围

| 组合 | 行为 |
|---|---|
| 新客户端 + 新服务端 | 严格不串流 |
| 旧客户端 + 新服务端 | 旧客户端一条 WS 只发一次 connect，本地关闭即关 WS，不复用，天然不串流 |
| 新客户端 + 旧服务端 | 旧服务端不认识 `disconnect`，不支持复用隔离；不承诺 |

## Risks / Trade-offs

- [服务端异步编排复杂度] → 用 `closeTarget` future + `handleConnect` 链式等待；generation 仍负责丢弃迟到结果。
- [目标清理卡住] → 客户端 `connect` 响应超时关闭 WS；池容量释放。
- [客户端移除 handler 失败] → 仍然发送 `disconnect` 并 release；由 `release0` 边界清理兜底。
- [旧服务端组合] → 明确不承诺；README / 兼容矩阵提示避免复用或关闭 WS。
- [测试确定性] → 用可控事件循环的 EmbeddedChannel 与带“关闭前最后写”的假目标验证，不依赖 `Thread.sleep`。

## Migration Plan

1. 服务端先行：`closeTarget` 返回清理 future，`handleConnect` 等待屏障；旧客户端不受影响。
2. 客户端随后：本地关闭时先移除 `WsProxyRawToWs`，再 `disconnect`；旧服务端组合仍按现有方式工作（不承诺隔离）。
3. 回归：目标最后数据、客户端最后数据、disconnect、新 connect、G1 `closed`、旧客户端、池复用。
4. 若与 G1 合并实现，先落 G1 的 `closed`/generation，再叠加本屏障，避免 `WsProxyControlHandler` 两处改动冲突。
