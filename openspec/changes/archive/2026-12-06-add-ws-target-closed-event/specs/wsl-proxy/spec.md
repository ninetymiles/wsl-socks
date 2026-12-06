# Spec Delta

## MODIFIED Requirements

### Requirement: 控制消息协议

数据面转发前，双方 SHALL 通过文本 JSON 控制消息完成握手、授权与建链。控制消息包含 `type`、`action`、`token`、`address`、`port`、`generation` 字段，其中 `generation` 仅用于建链成功响应与目标关闭事件。隧道建链成功后，客户端 SHALL 能在归还连接前通过控制消息通知服务端结束当前目标连接；服务端 SHALL 只关闭目标连接，保留 WebSocket 连接及其授权状态。

#### Scenario: 服务端下发 hello

- **WHEN** 客户端 WebSocket 握手完成并且服务端控制 handler 被加入 pipeline
- **THEN** 服务端发送 `{"type":"hello"}`；启用授权时附带 `action=hs256` 与 Base64 编码的 32 字节 nonce

#### Scenario: 建链成功

- **WHEN** 服务端成功连接目标地址
- **THEN** 服务端回复 `{"type":"response","action":"success","generation":<n>}`，随后双方开始二进制帧转发

#### Scenario: 建链失败

- **WHEN** 服务端连接目标地址失败
- **THEN** 服务端回复 `{"type":"response","action":"failure"}` 并关闭 WebSocket 连接

#### Scenario: 目标关闭事件

- **WHEN** 服务端当前目标连接正常关闭
- **THEN** 服务端发送 `{"type":"event","action":"closed","generation":<n>}`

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

### Requirement: 数据面转发

隧道内的目标流量 SHALL 以 WebSocket 二进制帧承载，单帧负载上限 65535 字节，超出部分 SHALL 拆分。WebSocket 连接关闭时，服务端 SHALL 关闭当前目标连接并移除转发状态。同一 WebSocket 被复用于新目标前，服务端 SHALL 关闭上一个目标连接并停止其数据写入。目标正常关闭时，服务端 SHALL 通过 `closed` 事件通知客户端。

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
- **THEN** 服务端先关闭并清理上一个目标连接及其转发 handler，再处理新的建链请求

#### Scenario: 复用期间旧隧道串流

- **WHEN** 客户端释放隧道 A 并在同一 WebSocket 连接上建立隧道 B
- **THEN** 系统 SHALL 尽力避免隧道 A 的残留数据写入隧道 B
- **AND** 当前实现存在单帧级残余窗口，不能严格保证 MUST NOT（见 design.md 的 Known gaps）

#### Scenario: 目标连接空闲超时兜底

- **WHEN** 未收到释放消息（旧客户端或消息丢失），且目标连接连续 900 秒没有任何往来数据
- **THEN** 服务端关闭该目标连接，隧道本身保持存活可复用
- **AND** 服务端按目标关闭语义通知客户端

## ADDED Requirements

### Requirement: 目标关闭通知

服务端 SHALL 仅在当前目标正常关闭时发送 `closed` 事件；`success` 响应与 `closed` 事件 SHALL 携带同一个 generation。客户端 SHALL 保存本次隧道的 generation，并只处理 generation 匹配的 `closed` 事件。旧客户端 SHALL 能忽略新增字段与未知事件而不中断连接。

#### Scenario: 正常关闭通知

- **WHEN** 目标连接在建链成功后正常关闭，且该目标仍是当前隧道
- **THEN** 服务端发送 `{"type":"event","action":"closed","generation":<n>}`
- **AND** 服务端保持 WebSocket 连接与授权状态，允许后续复用

#### Scenario: 客户端处理匹配事件

- **WHEN** 客户端收到 generation 与当前隧道一致的 `closed` 事件
- **THEN** 客户端关闭本地连接
- **AND** 通过既有本地关闭路径发送 `disconnect` 并归还 WebSocket 连接

#### Scenario: 迟到事件被忽略

- **WHEN** 客户端收到 generation 与当前隧道不一致的 `closed` 事件
- **THEN** 客户端忽略该事件，不关闭本地连接

#### Scenario: 旧客户端兼容

- **WHEN** 旧客户端收到 `type=event` 或额外的 `generation` 字段
- **THEN** 旧客户端忽略未知 type 与未知字段，连接保持可用

#### Scenario: 不发送关闭事件的目标关闭

- **WHEN** 目标关闭由 `disconnect`、新的 `connect`、WebSocket 关闭或 connect 失败引起
- **THEN** 服务端不发送 `closed` 事件

#### Scenario: 旧服务端兼容

- **WHEN** 新客户端连接不支持 `generation` 与 `closed` 的旧服务端
- **THEN** 客户端按现有成功/失败流程工作，不依赖目标关闭通知
