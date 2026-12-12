# Spec Delta

## MODIFIED Requirements

### Requirement: 数据面转发

隧道内的目标流量 SHALL 以 WebSocket 二进制帧承载，单帧负载上限 65535 字节，超出部分 SHALL 拆分。WebSocket 连接关闭时，服务端 SHALL 关闭当前目标连接并移除转发状态。同一 WebSocket 被复用于新目标前，服务端 SHALL 关闭上一个目标连接并停止其数据写入。目标正常关闭时，服务端 SHALL 通过 `closed` 事件通知客户端。当客户端与服务端均支持本规范时，旧隧道的残留数据 MUST NOT 进入新隧道。服务端 SHALL NOT 在 `success` 写入之前向客户端发送该目标的数据。

#### Scenario: 大块数据拆分

- **WHEN** 从 TCP 侧读取的数据超过 65535 字节
- **THEN** 数据被切分为多个二进制帧依次发送，接收端按序写回对端 TCP 连接

#### Scenario: WebSocket 关闭释放目标连接

- **WHEN** 承载隧道的 WebSocket 连接关闭
- **THEN** 服务端关闭该隧道当前对应的目标连接，不保留孤儿目标连接

#### Scenario: 目标连接关闭

- **WHEN** 服务端目标连接正常关闭
- **THEN** 服务端移除 WebSocket 侧的转发 handler，保持 WebSocket 与授权状态
- **AND** 服务端向客户端发送携带该隧道 generation 的 `closed` 事件

#### Scenario: 同一连接上再次建链

- **WHEN** 一条已被复用的 WebSocket 连接收到新的 `connect` 请求
- **THEN** 服务端先关闭并清理上一个目标连接及其转发 handler
- **AND** 在旧目标转发 handler 移除完成之前，服务端 SHALL NOT 为新连接挂载数据 handler 或回复 `success`

#### Scenario: 目标先于 success 发送数据

- **WHEN** 目标连接建立后立即发送数据（例如服务端先发 banner 的协议），此时 `success` 尚未写入 WebSocket
- **THEN** 该数据 SHALL NOT 在 `success` 之前以二进制帧发送到客户端
- **AND** 客户端在收到 `success` 后 SHALL 按序收到该数据，不得静默丢弃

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
- **AND** 服务端按目标关闭语义通知客户端

### Requirement: 运行生命周期

本地端与服务端 SHALL 支持显式启动与停止。停止时 SHALL 关闭监听 channel、已接入的 child channel 以及各自拥有的 EventLoopGroup；重复停止 SHALL 幂等；停止后 SHALL 允许重新启动。启动失败时 SHALL 释放本次已创建的资源，不遗留非 daemon 线程。`stop` SHALL 可从任意线程调用，包括从自身 EventLoop 内调用；调用线程位于该实例相关 EventLoop 内时，`stop` SHALL NOT 阻塞该 EventLoop，关闭动作 SHALL 异步完成；调用线程不在相关 EventLoop 内时，`stop` 返回时 SHALL 已完成关闭。

#### Scenario: 停止释放活动连接

- **WHEN** 调用本地端或服务端的 `stop`
- **THEN** 监听 channel、已接入连接、目标连接与 WebSocket 连接被关闭
- **AND** 对应 EventLoopGroup 被优雅关闭，不残留非 daemon 线程

#### Scenario: 重复停止

- **WHEN** 对已停止的实例再次调用 `stop`
- **THEN** 不抛异常、不重复关闭资源

#### Scenario: 停止后重新启动

- **WHEN** 停止后再次调用 `start`
- **THEN** 重新绑定监听地址并接受新连接

#### Scenario: 启动失败释放资源

- **WHEN** `start` 在绑定监听地址、初始化 SSL 或初始化连接池时失败
- **THEN** 本次已创建的监听 channel、连接池与 EventLoopGroup 被释放，不残留非 daemon 线程
- **AND** 进程不得停留在"未监听且未退出"的状态
- **AND** 对同一实例再次调用 `stop` 不抛异常

#### Scenario: 启动失败后重新启动

- **WHEN** 一次 `start` 失败后，配置或环境问题被修复，再次对同一实例调用 `start`
- **THEN** 实例成功绑定监听地址并接受新连接

#### Scenario: 从事件循环内调用 stop

- **WHEN** 在某条已接入连接的事件循环任务中调用 `stop`
- **THEN** 该调用 SHALL NOT 阻塞等待其它连接或 EventLoopGroup 关闭
- **AND** 关闭动作 SHALL 之后异步完成，不残留非 daemon 线程

#### Scenario: 从普通线程调用 stop

- **WHEN** 在非事件循环线程调用 `stop`
- **THEN** 返回时监听 channel 与已接入连接已关闭，EventLoopGroup 已优雅关闭
- **AND** 返回后同一监听地址可立即重新绑定
