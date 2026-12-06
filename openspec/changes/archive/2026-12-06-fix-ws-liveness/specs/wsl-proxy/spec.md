# Spec Delta

## MODIFIED Requirements

### Requirement: 超时与失败语义

系统 SHALL 按以下当前值处理超时与失败。超时值中只有标注为配置项的值可由配置文件覆盖。

#### Scenario: 建链相关超时

- **WHEN** 连接 proxy、获取池化连接或等待服务端建链响应
- **THEN** TCP 连接 proxy 的超时为 15000ms，池 acquire 超时为 10000ms，`connect` 响应超时为 10000ms
- **AND** 目标 TCP 连接超时为 15000ms

#### Scenario: 迟到的建链失败

- **WHEN** 某个 `connect` 的失败回调到达时，该连接已被新的 `connect` 或 `disconnect` 取代
- **THEN** 服务端忽略该失败，不关闭 WebSocket、不影响当前目标连接
- **AND** 只有 generation 与当前一致的失败才回复 `failure` 并关闭 WebSocket

#### Scenario: 空闲相关超时

- **WHEN** 连接进入空闲状态
- **THEN** 池中连接空闲 900 秒后关闭（`poolIdleSeconds`），服务端 WebSocket 全空闲 3600 秒后关闭（`serverIdleSeconds`，0 禁用），目标连接空闲 900 秒后关闭，本地 SOCKS 连接空闲 900 秒后关闭
- **AND** 本地 HTTP 入站当前没有空闲关闭

#### Scenario: 入站失败映射

- **WHEN** 隧道建链失败
- **THEN** SOCKS5 入站回复 FAILURE 并关闭连接
- **AND** HTTP 入站回复 `406 Not Acceptable` 并关闭连接
