# Spec Delta

## ADDED Requirements

### Requirement: 连接就绪语义

池化连接只有在 WebSocket 握手完成，并且在服务端要求授权时完成授权流程后，才 SHALL 被视为 ready。客户端未配置 `proxyUid`，或服务端下发的 `hello` 不要求授权时，握手完成即 ready。ready 之前 `acquire` SHALL NOT 返回该连接。授权失败或超时 SHALL 使 `acquire` 失败并关闭该连接。已 ready 的连接在复用时 SHALL NOT 重复执行 hello 或授权流程。

#### Scenario: 启用授权的新建连接

- **WHEN** 客户端配置了 `proxyUid`，且池为本次请求新建了一条 WebSocket 连接
- **THEN** 客户端等待 `hello`，发送 `authorization`，收到 `authorized` 后才把连接标记为 ready
- **AND** `acquire` 在该连接 ready 之前不返回它

#### Scenario: 未启用授权的新建连接

- **WHEN** 客户端未配置 `proxyUid`
- **THEN** WebSocket 握手完成后连接即 ready，`acquire` 可以返回
- **AND** 客户端不发送 `authorization`

#### Scenario: 启用授权但服务端未启用

- **WHEN** 客户端配置了 `proxyUid`，服务端下发的 `hello` 不带 nonce
- **THEN** 客户端视为服务端未要求授权，直接标记 ready，不发送 `authorization`

#### Scenario: 授权失败

- **WHEN** 服务端回复 `reject`，或授权响应非法
- **THEN** ready promise 失败，`acquire` 失败并关闭该连接
- **AND** 入站连接收到失败响应

#### Scenario: 授权超时

- **WHEN** 新建连接在 `handshakeTimeoutSeconds` 内没有完成 hello/授权流程
- **THEN** ready promise 失败，`acquire` 失败并关闭该连接

#### Scenario: 复用连接

- **WHEN** 一条已 ready 的连接被归还后再次 acquire
- **THEN** 直接返回该连接，不重复执行 hello 或授权
