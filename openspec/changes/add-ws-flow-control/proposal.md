# Proposal

## Why

数据面当前无条件 `writeAndFlush`，不检查目的 channel 的 `isWritable()`，也不控制源 channel 的 `autoRead`。当目标或本地读得慢时，Netty outbound buffer 会无界增长，长时间大流量可能 OOM。

## What Changes

- 在 `WsProxyRawToWs` 与 `WsProxyWsToRaw` 中，写入目的 channel 后检查 `isWritable()`；不可写时暂停源 channel 的 `autoRead`。
- 新增 `WritabilityRelayHandler` 监听目的 channel 的 `channelWritabilityChanged`；恢复可写时打开源 `autoRead`。
- 两个方向都适用：本地/目标 → WS、WS → 本地/目标。
- 不引入有界队列；接受 Netty 标准做法带来的取舍：WS 读被暂停时，`disconnect`/`closed` 等控制消息可能延迟。
- 可选调整 `WRITE_BUFFER_WATER_MARK`，默认先用 Netty 默认值。

## Capabilities

### New Capabilities

- 无

### Modified Capabilities

- `wsl-proxy`: 数据面新增标准背压要求：目的不可写时暂停源读取，恢复可写时继续；不允许 outbound buffer 无界增长。

## Impact

- 代码：`WsProxyRawToWs`、`WsProxyWsToRaw`、新增 `WritabilityRelayHandler`；客户端/服务端 pipeline 各加一个 relay。
- 测试：慢目的端暂停、恢复、关闭时不会卡在 paused、双向拥塞。
- 兼容性：无协议变化；控制消息可能延迟是已知取舍。
