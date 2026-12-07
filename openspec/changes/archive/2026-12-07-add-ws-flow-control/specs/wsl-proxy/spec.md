# Spec Delta

## ADDED Requirements

### Requirement: 数据面背压

系统 SHALL 在目的 TCP/WebSocket channel 不可写时暂停源 channel 的读取，并在目的 channel 恢复可写或关闭时继续读取或安全终止，避免 outbound buffer 无界增长。池化 WebSocket 在暂停状态下归还连接前 SHALL 恢复读取。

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
- **AND** 恢复读取后，暂停期间排队的控制消息 SHALL 按序处理且不得丢失

#### Scenario: 目的关闭

- **WHEN** 源因目的不可写而处于暂停状态，随后目的 channel 关闭
- **THEN** relay SHALL 恢复源 channel 的读取，不主动关闭源
- **AND** 源 channel 不得永久停留在 paused

#### Scenario: 暂停状态下归还池化连接

- **WHEN** 池化 WebSocket 因目的不可写而被暂停读取，且隧道随后结束并归还连接
- **THEN** 连接归还前 SHALL 恢复该 WebSocket 的读取
- **AND** 下一次 acquire 的连接 SHALL 能正常收到控制响应（如 `success`）

#### Scenario: relay 生命周期

- **WHEN** 隧道结束、目的关闭或池化连接归还
- **THEN** 对应的 `WritabilityRelayHandler` SHALL 从 pipeline 移除
- **AND** 可复用 WebSocket 的 pipeline 中不得残留 relay
