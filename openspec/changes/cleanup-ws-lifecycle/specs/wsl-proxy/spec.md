# Spec Delta

## MODIFIED Requirements

### Requirement: 本地 HTTP 代理入站

本地代理 SHALL 支持 `bindProtocol=http` 的 HTTP 代理模式，仅接受 `CONNECT` 方法，并可选启用 Basic 代理认证。

#### Scenario: CONNECT 建链

- **WHEN** 客户端发送 `CONNECT host:port`
- **AND** 未启用认证或 `Proxy-Authorization` 校验通过
- **THEN** 本地端建立隧道，成功后返回 `200 OK` 并切换为纯 TCP 转发

#### Scenario: 非 CONNECT 请求

- **WHEN** 客户端使用 `CONNECT` 以外的方法
- **THEN** 返回 `405 Method Not Allowed` 并关闭连接

#### Scenario: 认证失败或缺失

- **WHEN** 已配置认证但请求缺少或携带错误的 `Proxy-Authorization`
- **THEN** 返回 `407` 并关闭连接
- **AND** 不得继续建立目标连接或消费目标侧资源

#### Scenario: 目标不可达

- **WHEN** 隧道建链失败
- **THEN** 返回 `406 Not Acceptable` 并关闭连接

## ADDED Requirements

### Requirement: 运行生命周期

本地端与服务端 SHALL 支持显式启动与停止。停止时 SHALL 关闭监听 channel、已接入的 child channel 以及各自拥有的 EventLoopGroup；重复停止 SHALL 幂等；停止后 SHALL 允许重新启动。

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
