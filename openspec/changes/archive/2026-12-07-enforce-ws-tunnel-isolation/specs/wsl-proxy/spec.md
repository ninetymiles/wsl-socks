# Spec Delta

## MODIFIED Requirements

### Requirement: 数据面转发

隧道内的目标流量 SHALL 以 WebSocket 二进制帧承载，单帧负载上限 65535 字节，超出部分 SHALL 拆分。WebSocket 连接关闭时，服务端 SHALL 关闭当前目标连接并移除转发状态。同一 WebSocket 被复用于新目标前，服务端 SHALL 关闭上一个目标连接并停止其数据写入。当客户端与服务端均支持本规范时，旧隧道的残留数据 MUST NOT 进入新隧道。

#### Scenario: 大块数据拆分

- **WHEN** 从 TCP 侧读取的数据超过 65535 字节
- **THEN** 数据被切分为多个二进制帧依次发送，接收端按序写回对端 TCP 连接

#### Scenario: WebSocket 关闭释放目标连接

- **WHEN** 承载隧道的 WebSocket 连接关闭
- **THEN** 服务端关闭该隧道当前对应的目标连接，不保留孤儿目标连接

#### Scenario: 目标连接关闭

- **WHEN** 服务端目标连接正常关闭
- **THEN** 服务端移除 WebSocket 侧的转发 handler，保持 WebSocket 与授权状态

#### Scenario: 同一连接上再次建链

- **WHEN** 一条已被复用的 WebSocket 连接收到新的 `connect` 请求
- **THEN** 服务端先关闭并清理上一个目标连接及其转发 handler
- **AND** 在旧目标转发 handler 移除完成之前，服务端 SHALL NOT 为新连接挂载数据 handler 或回复 `success`

#### Scenario: 复用期间旧隧道串流

- **WHEN** 客户端释放隧道 A 并在同一 WebSocket 连接上建立隧道 B
- **THEN** 客户端 SHALL 在发送 `disconnect` 之前停止隧道 A 的本地 → WebSocket 写入
- **AND** 服务端 SHALL 在发送隧道 B 的 `success` 之前完成隧道 A 的目标转发 handler 移除
- **AND** 隧道 A 的残留数据 MUST NOT 写入隧道 B 的本地连接或目标连接

#### Scenario: 混跑旧服务端

- **WHEN** 新客户端连接到不支持 `disconnect` 或不支持复用隔离的旧服务端
- **THEN** 本规范不承诺复用期间不串流
- **AND** 客户端 SHOULD 避免在该组合下复用连接，或在释放时关闭 WebSocket

#### Scenario: 目标连接空闲超时兜底

- **WHEN** 未收到释放消息（旧客户端或消息丢失），且目标连接连续 900 秒没有任何往来数据
- **THEN** 服务端关闭该目标连接，隧道本身保持存活可复用
