# Spec Delta

## MODIFIED Requirements

### Requirement: 控制消息协议

数据面转发前，双方 SHALL 通过文本 JSON 控制消息完成握手、授权与建链。控制消息包含 `type`、`action`、`token`、`address`、`port` 字段。隧道建链成功后，客户端 SHALL 能在归还连接前通过控制消息通知服务端结束当前目标连接；服务端 SHALL 只关闭目标连接，保留 WebSocket 连接及其授权状态。`failure` 仅表示本次目标连接失败，不表示 WebSocket 不可用；只有 `reject` 或授权失败才关闭 WebSocket。

#### Scenario: 服务端下发 hello

- **WHEN** 客户端 WebSocket 握手完成并且服务端控制 handler 被加入 pipeline
- **THEN** 服务端发送 `{"type":"hello"}`；启用授权时附带 `action=hs256` 与 Base64 编码的 32 字节 nonce

#### Scenario: 建链成功

- **WHEN** 服务端成功连接目标地址
- **THEN** 服务端回复 `{"type":"response","action":"success"}`，随后双方开始二进制帧转发

#### Scenario: 建链失败

- **WHEN** 服务端连接目标地址失败
- **THEN** 服务端回复 `{"type":"response","action":"failure"}`
- **AND** 服务端保持 WebSocket 连接与授权状态，允许后续 `connect` 复用

#### Scenario: 客户端处理建链失败

- **WHEN** 客户端收到 `action=failure`
- **THEN** 客户端向入站连接上报失败
- **AND** 归还 WebSocket 连接、不发送 `disconnect`
- **AND** 旧服务端可能随后关闭 WebSocket，客户端按通道状态处理

#### Scenario: 授权失败关闭连接

- **WHEN** 服务端回复 `action=reject`
- **THEN** 客户端上报失败并关闭 WebSocket，不将其归还池中

#### Scenario: 释放已建立的目标连接

- **WHEN** 本地客户端连接关闭，且该连接对应的隧道已建链成功
- **THEN** 客户端发送 `{"type":"request","action":"disconnect"}`，收到写入完成后将 WebSocket 连接归还池中
- **AND** 服务端关闭当前目标连接、移除该隧道的转发状态，保持 WebSocket 连接与授权状态不变

#### Scenario: 建链成功前关闭本地连接

- **WHEN** 本地客户端连接在 `connect` 成功响应之前关闭
- **THEN** 客户端不发送 `disconnect`，直接关闭该 WebSocket 连接而不归还池中

#### Scenario: 重复释放或无可释放目标

- **WHEN** 服务端收到 `disconnect` 但当前没有目标连接
- **THEN** 服务端忽略该消息，不关闭 WebSocket 连接

#### Scenario: 未知控制消息

- **WHEN** 服务端收到无法识别的 `type` 或 `action`
- **THEN** 服务端记录警告并忽略该消息，保持连接可用

#### Scenario: 无法解析的控制消息

- **WHEN** 收到不是合法 JSON、或无法反序列化为控制消息的文本帧
- **THEN** 解码异常向上传播，连接被关闭
