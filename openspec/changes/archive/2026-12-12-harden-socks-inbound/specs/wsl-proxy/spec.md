# Spec Delta

## MODIFIED Requirements

### Requirement: 本地 SOCKS5 入站

本地代理 SHALL 默认以 SOCKS5 协议接入。未配置 `proxyUri` 时支持 `CONNECT`、`BIND`、`UDP ASSOCIATE` 命令；配置 `proxyUri` 时仅支持 `CONNECT`，`BIND` 与 `UDP ASSOCIATE` SHALL 返回 `COMMAND_UNSUPPORTED` 并关闭连接。认证方式支持无认证与用户名/密码认证，并按客户端提供的方法列表协商；认证仅在 `authUser` 与 `authPassword` 成对配置时启用。本地 SOCKS 连接连续 900 秒无读写 SHALL 被关闭。

#### Scenario: 无认证 SOCKS5 连接

- **WHEN** 未配置 `authUser` 且未配置 `authPassword`，客户端提供 `NO_AUTH` 方法
- **THEN** 服务端选择 `NO_AUTH` 并进入命令协商

#### Scenario: 用户名密码认证

- **WHEN** 已配置 `authUser` 与 `authPassword`，客户端提供密码认证方法
- **THEN** 服务端要求用户名/密码认证，凭据匹配才进入命令协商，不匹配则拒绝并关闭连接

#### Scenario: 只配置一项凭据

- **WHEN** 仅配置 `authUser` 或仅配置 `authPassword`
- **THEN** SOCKS5 入站不启用认证
- **AND** 本地代理启动时输出一条明确的 WARN，说明认证未启用

#### Scenario: 按客户端提供的方法选择认证方式

- **WHEN** 已配置认证且客户端同时提供 `NO_AUTH` 与密码认证方法
- **THEN** 服务端选择密码认证方法

#### Scenario: 没有可接受的认证方法

- **WHEN** 客户端提供的方法列表不包含服务端配置所要求的方法
- **THEN** 服务端回复 `0xFF`（无可接受方法）并关闭连接
- **AND** 不回复客户端未声明的认证方法

#### Scenario: CONNECT 经隧道转发

- **WHEN** 客户端发起 SOCKS5 `CONNECT` 且已配置 `proxyUri`
- **THEN** 本地端向隧道服务端请求连接目标地址，成功时回复 SOCKS5 SUCCESS 并开始双向转发，失败时回复 FAILURE 并关闭连接

#### Scenario: 建链前到达的隧道数据

- **WHEN** 客户端在收到 SOCKS5 SUCCESS 之前已经发送目标数据
- **THEN** 该数据不得被静默丢弃
- **AND** 建链完成后按原顺序经隧道转发到目标

#### Scenario: CONNECT 直连

- **WHEN** 未配置 `proxyUri`
- **THEN** 本地端直接连接目标，成功后回复 SOCKS5 SUCCESS，失败时回复 FAILURE 并关闭连接

#### Scenario: 隧道模式拒绝 BIND

- **WHEN** 已配置 `proxyUri` 且客户端发起 `BIND`
- **THEN** 本地端回复 `COMMAND_UNSUPPORTED` 并关闭连接
- **AND** 不得在本地监听任何端口

#### Scenario: 隧道模式拒绝 UDP ASSOCIATE

- **WHEN** 已配置 `proxyUri` 且客户端发起 `UDP ASSOCIATE`
- **THEN** 本地端回复 `COMMAND_UNSUPPORTED` 并关闭连接
- **AND** 不得在本地绑定任何 UDP 端口

#### Scenario: 直连模式 BIND

- **WHEN** 未配置 `proxyUri` 且客户端发起 `BIND`
- **THEN** 本地端绑定本地端口并回复 SUCCESS，接受连接后建立双向转发

#### Scenario: UDP ASSOCIATE

- **WHEN** 未配置 `proxyUri` 且客户端发起 `UDP ASSOCIATE`
- **THEN** 本地端绑定随机 UDP 端口并在响应中返回该地址
- **AND** TCP 控制连接关闭时同步释放该 UDP 绑定
- **AND** 数据报中继能力不在本规范保证范围内

### Requirement: 本地 HTTP 代理入站

本地代理 SHALL 支持 `bindProtocol=http` 的 HTTP 代理模式，仅接受 `CONNECT` 方法，并可选启用 Basic 代理认证；认证仅在 `authUser` 与 `authPassword` 成对配置时启用。同一入站连接 SHALL 只承载一个 `CONNECT` 隧道。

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

#### Scenario: 只配置一项凭据

- **WHEN** 仅配置 `authUser` 或仅配置 `authPassword`
- **THEN** HTTP 入站不要求 `Proxy-Authorization`，带与不带该头的 `CONNECT` 都按无认证处理
- **AND** 本地代理启动时输出一条明确的 WARN，说明认证未启用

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
