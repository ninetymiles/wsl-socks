# Spec Delta

## MODIFIED Requirements

### Requirement: 本地 HTTP 代理入站

本地代理 SHALL 支持 `bindProtocol=http` 的 HTTP 代理模式，仅接受 `CONNECT` 方法，并可选启用 Basic 代理认证。同一入站连接 SHALL 只承载一个 `CONNECT` 隧道。

#### Scenario: CONNECT 建链

- **WHEN** 客户端发送 `CONNECT host:port`
- **AND** 未启用认证或 `Proxy-Authorization` 校验通过
- **THEN** 本地端建立隧道，成功后返回 `200 OK` 并切换为纯 TCP 转发

#### Scenario: CONNECT 直连

- **WHEN** 未配置 `proxyUri`
- **THEN** 本地端直接连接目标，成功后返回 `200 OK` 并切换为纯 TCP 转发
- **AND** 连接失败时返回 `406 Not Acceptable` 并关闭连接

#### Scenario: 非 CONNECT 请求

- **WHEN** 客户端使用 `CONNECT` 以外的方法
- **THEN** 返回 `405 Method Not Allowed` 并关闭连接

#### Scenario: 非法 CONNECT 请求

- **WHEN** `CONNECT` 的目标不是完整的 `host:port` 形式，或端口不是 `1..65535` 范围内的十进制数
- **THEN** 返回 `400 Bad Request` 并关闭连接
- **AND** 不得建立任何下游连接

#### Scenario: IPv6 目标

- **WHEN** 客户端发送 `CONNECT [::1]:443`
- **THEN** 本地端以裸地址 `::1` 与端口 443 作为目标
- **AND** 隧道请求中的 `address` 字段为 `::1`，不带方括号

#### Scenario: 一个入站连接只承载一个隧道

- **WHEN** 某个入站连接已成功建立 `CONNECT` 隧道
- **THEN** 该连接的后续字节全部作为隧道数据转发，不再按 HTTP 请求解析
- **AND** 本地端不支持在同一入站连接上发起第二个 `CONNECT`

#### Scenario: 认证通过

- **WHEN** 已配置 `authUser` 与 `authPassword`，请求携带 `Proxy-Authorization`
- **THEN** scheme 与 `Basic` 按大小写不敏感比较，token 与配置生成的 Base64 凭据精确相等时通过认证
- **AND** 未配置认证时不要求该头

#### Scenario: 认证失败或缺失

- **WHEN** 已配置认证但请求缺少 `Proxy-Authorization`，或 scheme 不是 `Basic`，或 token 不匹配、无法解析
- **THEN** 返回 `407` 并关闭连接
- **AND** `407` 响应携带 `Proxy-Authenticate: Basic realm="wsl-socks"`
- **AND** 不得继续建立目标连接或消费目标侧资源

#### Scenario: 目标不可达

- **WHEN** 隧道建链失败
- **THEN** 返回 `406 Not Acceptable` 并关闭连接

### Requirement: 超时与失败语义

系统 SHALL 按以下当前值处理超时与失败。超时值中只有标注为配置项的值可由配置文件覆盖。

#### Scenario: 建链相关超时

- **WHEN** 连接 proxy、获取池化连接或等待服务端建链响应
- **THEN** TCP 连接 proxy 的超时为 15000ms，池 acquire 超时为 10000ms，`connect` 响应超时为 10000ms
- **AND** 目标 TCP 连接超时为 15000ms
- **AND** 客户端 `connect` 响应超时小于服务端目标 TCP 超时，无响应的目标由客户端先超时并关闭 WebSocket，不进入 `failure` 归还路径

#### Scenario: 迟到的建链失败

- **WHEN** 某个 `connect` 的失败回调到达时，该连接已被新的 `connect` 或 `disconnect` 取代
- **THEN** 服务端忽略该失败，不关闭 WebSocket、不影响当前目标连接
- **AND** 只有 generation 与当前一致的失败才回复 `failure`，WebSocket 与授权状态保持

#### Scenario: 空闲相关超时

- **WHEN** 连接进入空闲状态
- **THEN** 池中连接空闲 900 秒后关闭（`poolIdleSeconds`），服务端 WebSocket 全空闲 3600 秒后关闭（`serverIdleSeconds`，0 禁用），目标连接空闲 900 秒后关闭，本地 SOCKS 连接空闲 900 秒后关闭
- **AND** 本地 HTTP 入站在握手期连续 30 秒未读到数据时关闭该连接
- **AND** HTTP 入站建链成功后不再因空闲被本地关闭，读超时只作用于握手期

#### Scenario: 入站失败映射

- **WHEN** 隧道建链失败
- **THEN** SOCKS5 入站回复 FAILURE 并关闭连接
- **AND** HTTP 入站回复 `406 Not Acceptable` 并关闭连接
