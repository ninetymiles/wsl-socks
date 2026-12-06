# Spec Delta

## ADDED Requirements

### Requirement: 数据面背压

系统 SHALL 在目的 TCP/WebSocket channel 不可写时暂停源 channel 的读取，并在目的 channel 恢复可写时继续读取，避免 outbound buffer 无界增长。

#### Scenario: 目的 TCP 不可写

- **WHEN** WS → 目标或 WS → 本地的目的 channel 达到写水位、`isWritable()` 为 false
- **THEN** 源 WebSocket channel 暂停读取
- **AND** 目的 channel 恢复可写后继续读取

#### Scenario: 目的 WebSocket 不可写

- **WHEN** 目标 → WS 或本地 → WS 的目的 WebSocket channel `isWritable()` 为 false
- **THEN** 源 TCP channel 暂停读取
- **AND** WebSocket channel 恢复可写后继续读取

#### Scenario: 控制消息延迟

- **WHEN** WebSocket 源因目的不可写而暂停读取
- **THEN** 该连接上的 `disconnect`、`closed`、`failure` 等控制消息可能延迟处理
- **AND** 这是标准背压的已知取舍，不视为协议错误

#### Scenario: 目的关闭

- **WHEN** 源因目的不可写而处于暂停状态，随后目的 channel 关闭
- **THEN** 源 channel 被关闭或恢复读取，不得永久停留在 paused
