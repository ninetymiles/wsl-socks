# wsl-proxy Specification

## Purpose

WSL Socks 是一个基于 Netty 的隧道代理：本地端（`wsl-local`）以 SOCKS5 或 HTTP 代理接收客户端流量，经 WebSocket（可选 TLS）隧道转发到服务端（`wsl-server`），再由服务端访问目标主机。用于在仅放行 HTTP/HTTPS 的网络环境中穿越防火墙。

本规范描述当前代码实际实现的行为（as-built）。已知偏差与未实现的候选改进记录在 `design.md` 的 Known gaps 中，不在本规范里声明为已保证的能力。

## Requirements

### Requirement: 双运行模式

系统 SHALL 通过配置文件中的 `mode` 选择运行角色：`local` 启动本地代理，`server` 启动 WebSocket 隧道服务端。配置文件路径按以下优先级解析：`-c|--config` 命令行参数、`WSL_CONF` 系统属性或环境变量。

#### Scenario: 以本地模式启动

- **WHEN** 配置文件中 `mode=local`
- **THEN** 进程启动本地代理监听 `bindAddress:bindPort`，默认 `0.0.0.0:1080`
- **AND** 未配置 `proxyUri` 时退化为不经隧道的独立代理

#### Scenario: 以服务端模式启动

- **WHEN** 配置文件中 `mode=server`
- **THEN** 进程启动 WebSocket 服务端监听 `bindAddress:bindPort`，默认 `0.0.0.0:9777`

#### Scenario: 绑定 IPv6 地址

- **WHEN** `bindAddress` 配置为 IPv6 字面量（例如 `::` 或 `::1`）
- **THEN** 进程在该地址上监听，客户端可用 `ws://[<ipv6>]:<port>` 作为 `proxyUri` 连接
- **AND** 默认值 `0.0.0.0` 只监听 IPv4，IPv6-only 环境必须显式配置

#### Scenario: 配置缺失或模式未知

- **WHEN** 无法读取配置文件，或 `mode` 不是 `local`/`server`
- **THEN** 输出警告与帮助信息，不启动任何监听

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

### Requirement: WebSocket 隧道建链

客户端 SHALL 在 WebSocket 握手时使用子协议 `com.rex.websocket.protocol.proxy2`；服务端 SHALL 声明支持该子协议，并 SHALL 校验客户端提供的子协议包含 `proxy2`，缺失或不匹配时拒绝握手。服务端 SHALL 支持按 `proxyPath` 前缀过滤升级请求，支持可选 TLS，支持指定 PEM 证书与 PKCS#8 私钥，未指定证书时自动生成自签名证书。SSL context 或证书加载失败时 SHALL 拒绝建链，不得退回明文。`proxyCertVerify` 的默认值语义见「WSS 证书校验默认值」要求。服务端在绑定非 loopback 地址且未配置 `proxyUid` 时 SHALL 输出启动 WARN。服务端 SHALL 继续接受不支持连接复用的旧客户端：每条 WebSocket 只发送一次 `connect`、逐请求携带 token、不发送 `disconnect`。

#### Scenario: 路径不匹配

- **WHEN** 已配置 `proxyPath` 且请求路径不以该值开头
- **THEN** 服务端返回 `404 Not Found` 并关闭连接

#### Scenario: 启用 TLS 但未提供证书

- **WHEN** `ssl=true` 且未配置 `sslCert`/`sslKey`
- **THEN** 服务端自动生成自签名证书完成 TLS 握手

#### Scenario: 客户端跳过证书校验

- **WHEN** `proxyUri` 使用 `wss` 且 `proxyCertVerify=false`
- **THEN** 客户端接受任意服务端证书

#### Scenario: SSL 初始化失败

- **WHEN** 证书或私钥加载失败，或 SSL context 初始化失败
- **THEN** 客户端拒绝建链，服务端拒绝启动
- **AND** 不得在不启用 TLS 的情况下继续连接或监听

#### Scenario: 缺少 proxy2 子协议

- **WHEN** 客户端握手未提供 `com.rex.websocket.protocol.proxy2` 子协议
- **THEN** 服务端拒绝握手并关闭连接，不进入控制协议

#### Scenario: 非 loopback 且未启用授权

- **WHEN** 服务端绑定非 loopback 地址且未配置 `proxyUid`
- **THEN** 启动时输出一条明确的 `WARN`，说明当前为无认证代理

#### Scenario: 旧客户端建链

- **WHEN** 旧客户端使用子协议 `proxy2`、逐请求携带 token，并且每条 WebSocket 只发送一次 `connect`
- **THEN** 服务端按既有流程完成授权与建链，不要求客户端发送 `disconnect` 或复用连接
- **AND** 客户端关闭 WebSocket 时服务端关闭对应目标连接

#### Scenario: 服务端空闲关闭

- **WHEN** `serverIdleSeconds` 使用默认值 3600，且一条 WebSocket 连接连续 3600 秒无读写
- **THEN** 服务端关闭该连接及其当前目标连接
- **AND** 将 `serverIdleSeconds` 设为 0 时，服务端不会仅因无读写而主动关闭隧道

### Requirement: WSS 证书校验默认值

当 `proxyUri` 使用 `wss` 且未配置 `proxyCertVerify` 时，客户端 SHALL 按 `true` 校验服务端证书，且 SHALL NOT 因该配置为空而失败。只有显式配置 `proxyCertVerify=false` 时，客户端才接受任意证书。

#### Scenario: 未配置 proxyCertVerify

- **WHEN** `proxyUri` 使用 `wss`，且配置中没有 `proxyCertVerify`
- **THEN** 客户端按 `true` 校验证书
- **AND** 不因 `proxyCertVerify` 为空而 NPE 或拒绝建链

#### Scenario: 显式跳过证书校验

- **WHEN** `proxyUri` 使用 `wss`，且显式配置 `proxyCertVerify=false`
- **THEN** 客户端接受任意服务端证书，包括自签证书

#### Scenario: 显式校验证书

- **WHEN** `proxyUri` 使用 `wss`，且显式配置 `proxyCertVerify=true`
- **THEN** 客户端校验证书链与主机名，校验失败时拒绝建链

#### Scenario: 默认校验拒绝自签证书

- **WHEN** `proxyUri` 使用 `wss`，未配置 `proxyCertVerify`，且服务端使用自签证书
- **THEN** 客户端按默认 `true` 拒绝建链，而不是静默接受

### Requirement: 控制消息协议

数据面转发前，双方 SHALL 通过文本 JSON 控制消息完成握手、授权与建链。控制消息包含 `type`、`action`、`token`、`address`、`port`、`generation` 字段，其中 `generation` 仅用于建链成功响应与目标关闭事件。隧道建链成功后，客户端 SHALL 能在归还连接前通过控制消息通知服务端结束当前目标连接；服务端 SHALL 只关闭目标连接，保留 WebSocket 连接及其授权状态。`failure` 仅表示本次目标连接失败，不表示 WebSocket 不可用；只有 `reject` 或授权失败才关闭 WebSocket。

#### Scenario: 服务端下发 hello

- **WHEN** 客户端 WebSocket 握手完成并且服务端控制 handler 被加入 pipeline
- **THEN** 服务端发送 `{"type":"hello"}`；启用授权时附带 `action=hs256` 与 Base64 编码的 32 字节 nonce

#### Scenario: 建链成功

- **WHEN** 服务端成功连接目标地址
- **THEN** 服务端回复 `{"type":"response","action":"success","generation":<n>}`，随后双方开始二进制帧转发

#### Scenario: 目标关闭事件

- **WHEN** 服务端当前目标连接正常关闭
- **THEN** 服务端发送 `{"type":"event","action":"closed","generation":<n>}`

#### Scenario: 建链失败

- **WHEN** 服务端连接目标地址失败
- **THEN** 服务端回复 `{"type":"response","action":"failure"}`
- **AND** 服务端保持 WebSocket 连接与授权状态，允许后续 `connect` 复用

#### Scenario: 客户端处理建链失败

- **WHEN** 客户端收到 `action=failure`
- **THEN** 客户端向入站连接上报失败
- **AND** 归还 WebSocket 连接、不发送 `disconnect`
- **AND** 旧服务端可能随后关闭 WebSocket，客户端按通道状态处理

#### Scenario: 客户端处理授权失败

- **WHEN** 客户端收到 `action=reject`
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

### Requirement: 隧道授权

启用 `proxyUid` 时，系统 SHALL 使用 HMAC-SHA256 校验客户端身份，并同时支持连接级授权与逐请求授权两种模式。HMAC 输入 SHALL 使用 UTF-8 编码；token 比较 SHALL 使用恒定时间比较；nonce SHALL 使用 `SecureRandom` 生成。

#### Scenario: 连接级授权

- **WHEN** 客户端收到含 nonce 的 `hello` 后发送 `{"type":"authorization","token":HMAC(secret, nonce)}`
- **THEN** 服务端校验通过后回复 `{"type":"authorized"}`，并在该 WebSocket 连接上保存已授权状态，后续 `connect` 请求无需携带 token

#### Scenario: 逐请求授权（兼容旧客户端）

- **WHEN** `connect` 请求携带 `token=HMAC(secret, nonce, address, port)` 且连接尚未授权
- **THEN** 服务端按旧协议校验 token，通过则建链，不通过则回复 `reject` 并关闭连接

#### Scenario: 未启用授权

- **WHEN** 未配置 `proxyUid`
- **THEN** 服务端不校验 token，直接处理建链请求

#### Scenario: 未启用授权时收到 authorization

- **WHEN** 未配置 `proxyUid` 且客户端发送 `authorization`
- **THEN** 服务端忽略 token 并直接回复 `{"type":"authorized"}`
- **AND** 后续 `connect` 不需要 token，认证策略完全以服务端配置为准

#### Scenario: 池化连接首次建链前完成授权

- **WHEN** 启用 `proxyUid`，且客户端为本次请求新建了一条 WebSocket 连接
- **THEN** 客户端先等待 `hello`、发送 `authorization` 并收到 `authorized`，之后才发送 `connect`
- **AND** 复用已授权的连接时不重复执行 hello 与授权流程

#### Scenario: 非 ASCII 主机名

- **WHEN** `connect.address` 包含非 ASCII 字符
- **THEN** 客户端与服务端都使用 UTF-8 计算逐请求 token，计算结果一致

#### Scenario: 授权失败

- **WHEN** `authorization` 的 token 不匹配
- **THEN** 服务端回复 `{"type":"response","action":"reject"}` 并关闭连接

### Requirement: WebSocket 连接池

本地端 SHALL 维护指向服务端的单一 WebSocket 隧道池，池内连接可服务任意目标，按请求繁忙程度创建与复用，并受最大容量限制。达到容量上限后，新请求 SHALL 排队等待空闲连接而不是新建连接。连接只有复位到可重新建链的协议状态后才能归还；归还后的连接再次被获取时 SHALL 直接可用。无法复位的连接 SHALL 被关闭而不是入池。

#### Scenario: 复用空闲连接

- **WHEN** 池中存在空闲连接，且新请求的目标地址与该连接上次服务的目标不同
- **THEN** 本地端直接取出该连接，向服务端请求连接新目标，跳过 hello 与授权流程

#### Scenario: 按需扩容

- **WHEN** 池中无空闲连接且当前连接数未达到上限
- **THEN** 本地端新建 WebSocket 连接，完成握手（以及启用授权时的授权）后用于本次请求

#### Scenario: 达到上限后排队

- **WHEN** 池中无空闲连接且当前连接数已达到上限
- **THEN** 本地端不新建连接，将请求放入等待队列，最多保留 100 个等待请求
- **AND** 有连接归还时，等待最久的请求获得该连接

#### Scenario: 获取连接超时或失败

- **WHEN** 请求在等待队列中超过 10 秒仍未获得连接，或获取池化连接失败
- **THEN** 本地端向入站连接上报失败并按协议回复失败响应

#### Scenario: 连接归还

- **WHEN** 本地客户端连接关闭
- **THEN** 本地端移除该连接上属于本次隧道的处理器与转发状态，保留控制消息通道
- **AND** 将连接归还池中而不是关闭，使排队请求可以获取它

#### Scenario: 归还前准入检查

- **WHEN** 一条连接在归还时仍存在属于旧隧道的处理器，或已不可用，或找不到控制 codec 边界
- **THEN** 本地端关闭该连接，不将其放回池中，并释放其占用的容量

#### Scenario: 归还后再次复用成功

- **WHEN** 一条连接完成过至少一次连接归还，且出现新的请求
- **THEN** 本地端获取该连接成功，不产生处理器重复注册错误
- **AND** 新隧道完成建链并开始双向转发

#### Scenario: 空闲回收

- **WHEN** 池中连接连续 900 秒未被任何请求使用
- **THEN** 连接被关闭并移出池，容量随之释放
- **AND** 将 `poolIdleSeconds` 设为 0 时禁用空闲回收

#### Scenario: 复用连接建链超时后重试

- **WHEN** 复用连接在发出 `connect` 后 10 秒内未收到 `success`/`failure`
- **THEN** 客户端关闭该连接，并用一条新建连接重试一次
- **AND** 新建连接仍失败时向入站连接上报失败

#### Scenario: 获取成功但装配失败

- **WHEN** 连接已从池中获取，但为其挂载本次隧道的处理器失败
- **THEN** 本地端向入站连接上报失败，并关闭该连接而不是让其保持已获取状态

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

- **WHEN** 新建连接在固定 10 秒内没有完成 hello/授权流程
- **THEN** ready promise 失败，`acquire` 失败并关闭该连接

#### Scenario: 复用连接

- **WHEN** 一条已 ready 的连接被归还后再次 acquire
- **THEN** 直接返回该连接，不重复执行 hello 或授权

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

### Requirement: 构建与分发

工程 SHALL 使用 Gradle 构建，产物支持 tar 分发包与多架构 Docker 镜像。

#### Scenario: 构建分发包

- **WHEN** 执行 `./gradlew distTar -Pversion=<ver>`
- **THEN** 在 `build/distributions/` 生成可分发的 tar 包

#### Scenario: 构建镜像

- **WHEN** 执行 Docker 构建并传入 `VER`
- **THEN** 生成以 Java 8 JRE 为运行时、可直接运行 `wsl-socks` 的镜像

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

### Requirement: 控制消息字段校验

服务端 SHALL 在控制消息进入业务处理前校验该消息的必需字段。`connect` 的 `address` 为空、缺少 `port`、或 `port` 不在 `1..65535` 时，服务端 SHALL 回复 `{"type":"response","action":"failure"}` 并保持 WebSocket 连接与授权状态可用，SHALL NOT 以异常方式关闭连接。其它控制消息的额外或缺失字段保持当前宽松处理。

#### Scenario: connect 缺少 port

- **WHEN** 服务端收到 `{"type":"request","action":"connect","address":"example.com"}`
- **THEN** 服务端回复 `failure`
- **AND** 连接保持可用，随后的合法 `connect` 可以正常建链

#### Scenario: connect 的 address 为空

- **WHEN** 服务端收到 `address` 为空字符串或空值的 `connect`
- **THEN** 服务端回复 `failure`
- **AND** 不发起任何目标连接

#### Scenario: connect 的 port 越界

- **WHEN** 服务端收到 `port` 为 `0` 或 `65536` 的 `connect`
- **THEN** 服务端回复 `failure`
- **AND** 不发起任何目标连接

### Requirement: 入站错误响应可界定

本地 HTTP 入站与 WebSocket 入站的错误响应 SHALL 携带 `Content-Length: 0`（或等价的显式无 body 语义），使对端无需依赖连接关闭即可确定响应结束。

#### Scenario: HTTP 入站错误响应

- **WHEN** 本地 HTTP 入站返回 405、400 或 407
- **THEN** 响应头包含 `Content-Length: 0`

#### Scenario: WebSocket 入站错误响应

- **WHEN** WebSocket 入站因路径不匹配或缺少子协议返回 404、400
- **THEN** 响应头包含 `Content-Length: 0`

### Requirement: 命令行参数解析

进程 SHALL 按固定规则解析命令行参数：`-c|--config` 后跟配置文件路径，`-h|--help` 输出帮助。`-c` 缺少取值、出现未知选项、或参数无法解析时，进程 SHALL 输出警告与帮助信息，不启动任何监听，且 SHALL NOT 抛出未捕获异常。

#### Scenario: -c 缺少取值

- **WHEN** 命令行以 `-c` 结尾且没有后续参数
- **THEN** 输出警告与帮助信息，进程不启动监听
- **AND** 不抛出未捕获异常

#### Scenario: 未知选项

- **WHEN** 命令行包含无法识别的选项
- **THEN** 输出帮助信息，不启动监听

#### Scenario: 帮助选项

- **WHEN** 命令行包含 `-h` 或 `--help`
- **THEN** 输出帮助信息后返回，不启动监听
