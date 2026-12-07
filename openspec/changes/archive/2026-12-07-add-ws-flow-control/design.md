# Design

## Context

`WsProxyRawToWs` 与 `WsProxyWsToRaw` 都直接 `writeAndFlush`，不检查 `mOutput.isWritable()`，也不暂停源 `autoRead`。目的慢时 outbound buffer 无界增长。

## Goals / Non-Goals

**Goals:** 用 Netty 标准 `autoRead` 背压限制 outbound buffer；双向生效；不引入额外队列。
**Non-Goals:** 不实现有界应用层队列；不改变数据帧格式；不追求控制消息零延迟（标准背压的取舍）。

## Decisions

### D1. 目的不可写时暂停源

在两个数据 handler 中：

- 写入目的 channel 后检查 `mOutput.isWritable()`。
- 不可写时 `ctx.channel().config().setAutoRead(false)`。
- 目的 channel 恢复可写时 `source.config().setAutoRead(true)`。

### D2. 新增 `WritabilityRelayHandler`

- 挂在目的 channel 的 pipeline 上，监听 `channelWritabilityChanged`。
- 持有源 channel 引用；`isWritable()` 为 true 时打开源 `autoRead`。
- 对于 WS 目的 channel，relay 作为隧道级 handler 加在 codec 之后，`release0` 会移除。
- 对于目标/本地 channel，relay 随 channel 关闭而销毁。
- 目的关闭时，relay 只恢复源 `autoRead`，不主动关闭源；关闭仍由现有 close 路径负责，避免与池化复用语义冲突。

### D3. 水位

- 先使用 Netty 默认 `WriteBufferWaterMark`（低 32KB / 高 64KB）。
- 如吞吐/延迟不理想，再在 Bootstrap 上设置更大的水位；不在本变更强制修改。

### D4. 控制消息延迟

- 当源是 WS 且目的慢时，暂停 WS 读取会延迟 `disconnect`/`closed`/`failure`。
- 这是标准背压的已知取舍；spec 已明确记录。
- 如果未来控制延迟不可接受，再考虑有界队列方案（另立变更）。

### D5. 池归还复位

- 暂停状态记录在 channel 配置（`autoRead`）而非 handler 上，移除 handler 不会复位。
- `release0` 在归还前显式 `setAutoRead(true)`（幂等），避免暂停状态跨隧道传播，保证下一次 acquire 能读到 `success`。
- relay 不单独依赖自移除：WS 侧由隧道边界移除（`release0`），目标/本地侧随 channel 关闭销毁。

## Risks / Trade-offs

- [WS 控制消息延迟] → 接受并记录；G6 的 fire-and-forget disconnect 不依赖立即处理，恢复后按序处理。
- [源永久 paused] → 目的关闭时 relay 只恢复源；池化连接归还前由 `release0` 复位，测试覆盖。
- [暂停状态跨隧道] → 归还前 `setAutoRead(true)`，下一隧道能收到 `success`；测试覆盖。
- [双向同时拥塞] → 两个方向独立暂停/恢复，不构成环；单元测试分别覆盖，不另做组合用例。
- [水位默认值] → 先默认；后续可配。

## Migration Plan

1. 两个数据 handler 加 `isWritable` 检查与源 `autoRead` 控制。
2. 新增 relay 并挂到目的 channel。
3. `release0` 归还前复位 `autoRead`。
4. 回归慢目的端、恢复、关闭、暂停态归还与 relay 清理。
