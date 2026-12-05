# wsl-proxy Specification

## Purpose

WSL Socks 是一个基于 Netty 的隧道代理：本地端（`wsl-local`）以 SOCKS5 或 HTTP 代理接收客户端流量，经 WebSocket（可选 TLS）隧道转发到服务端（`wsl-server`），再由服务端访问目标主机。用于在仅放行 HTTP/HTTPS 的网络环境中穿越防火墙。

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

#### Scenario: 配置缺失或模式未知

- **WHEN** 无法读取配置文件，或 `mode` 不是 `local`/`server`
- **THEN** 输出警告与帮助信息，不启动任何监听

### Requirement: 本地 SOCKS5 入站

本地代理 SHALL 默认以 SOCKS5 协议接入，支持 `CONNECT`、`BIND`、`UDP ASSOCIATE` 命令，支持无认证与用户名/密码认证两种方式。空闲超过 900 秒的连接 SHALL 被关闭。

#### Scenario: 无认证 SOCKS5 连接

- **WHEN** 未配置 `authUser`/`authPassword`，客户端发起 SOCKS5 握手
- **THEN** 服务端选择 `NO_AUTH` 并进入命令协商

#### Scenario: 用户名密码认证

- **WHEN** 已配置 `authUser` 与 `authPassword`
- **THEN** 服务端要求用户名/密码认证，凭据匹配才进入命令协商，不匹配则拒绝并关闭连接

#### Scenario: CONNECT 经隧道转发

- **WHEN** 客户端发起 SOCKS5 `CONNECT` 且已配置 `proxyUri`
- **THEN** 本地端向隧道服务端请求连接目标地址，成功时回复 SOCKS5 SUCCESS 并开始双向转发，失败时回复 FAILURE 并关闭连接

#### Scenario: UDP ASSOCIATE

- **WHEN** 客户端发起 SOCKS5 `UDP ASSOCIATE`
- **THEN** 本地端绑定随机 UDP 端口并在响应中返回该地址；TCP 控制连接关闭时同步停止 UDP 中继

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

#### Scenario: 目标不可达

- **WHEN** 隧道建链失败
- **THEN** 返回 `406 Not Acceptable` 并关闭连接

### Requirement: WebSocket 隧道建链

隧道 SHALL 使用子协议 `com.rex.websocket.protocol.proxy2`。服务端 SHALL 支持按 `proxyPath` 过滤升级请求，支持可选 TLS，支持指定 PEM 证书与 PKCS#8 私钥，未指定证书时自动生成自签名证书。

#### Scenario: 路径不匹配

- **WHEN** 已配置 `proxyPath` 且请求路径不以该值开头
- **THEN** 服务端返回 `404 Not Found` 并关闭连接

#### Scenario: 启用 TLS 但未提供证书

- **WHEN** `ssl=true` 且未配置 `sslCert`/`sslKey`
- **THEN** 服务端自动生成自签名证书完成 TLS 握手

#### Scenario: 客户端跳过证书校验

- **WHEN** `proxyUri` 使用 `wss` 且 `proxyCertVerify=false`
- **THEN** 客户端接受任意服务端证书

### Requirement: 控制消息协议

数据面转发前，双方 SHALL 通过文本 JSON 控制消息完成握手、授权与建链。控制消息包含 `type`、`action`、`token`、`address`、`port` 字段。

#### Scenario: 服务端下发 hello

- **WHEN** 客户端 WebSocket 握手完成
- **THEN** 服务端发送 `{"type":"hello"}`；启用授权时附带 `action=hs256` 与 Base64 编码的 256 位随机 nonce

#### Scenario: 建链成功

- **WHEN** 服务端成功连接目标地址
- **THEN** 服务端回复 `{"type":"response","action":"success"}`，随后双方开始二进制帧转发

#### Scenario: 建链失败

- **WHEN** 服务端连接目标地址失败
- **THEN** 服务端回复 `{"type":"response","action":"failure"}` 并关闭连接

### Requirement: 隧道授权

启用 `proxyUid` 时，系统 SHALL 使用 HMAC-SHA256 校验客户端身份，并同时支持连接级授权与逐请求授权两种模式。

#### Scenario: 连接级授权

- **WHEN** 客户端收到含 nonce 的 `hello` 后发送 `{"type":"authorization","token":HMAC(secret, nonce)}`
- **THEN** 服务端校验通过后回复 `{"type":"authorized"}`，并在该 WebSocket 连接上保存已授权状态，后续 `connect` 请求无需携带 token

#### Scenario: 逐请求授权（兼容旧客户端）

- **WHEN** `connect` 请求携带 `token=HMAC(secret, nonce, address, port)` 且连接尚未授权
- **THEN** 服务端按旧协议校验 token，通过则建链，不通过则回复 `reject` 并关闭连接

#### Scenario: 未启用授权

- **WHEN** 未配置 `proxyUid`
- **THEN** 服务端不校验 token，直接处理建链请求

### Requirement: WebSocket 连接池

本地端 SHALL 按目标地址维护 WebSocket 连接池，以 `host:port` 为键复用连接，减少 TLS 与 WebSocket 握手及授权开销。

#### Scenario: 复用空闲连接

- **WHEN** 新请求的目标地址已有池化连接处于空闲状态
- **THEN** 本地端从池中取出该连接直接使用，跳过 hello 与授权流程

#### Scenario: 连接归还

- **WHEN** 本地客户端连接关闭
- **THEN** 本地端移除该连接上的业务处理器（数据转发、状态、空闲监听），将连接归还池中而不是关闭

#### Scenario: 空闲回收

- **WHEN** 池中连接连续 900 秒无读写
- **THEN** 连接被关闭并移出池

#### Scenario: 获取连接超时或失败

- **WHEN** 获取池化连接失败
- **THEN** 本地端向入站连接上报失败并按协议回复失败响应

### Requirement: 数据面转发

隧道内的目标流量 SHALL 以 WebSocket 二进制帧承载，单帧负载上限 65535 字节，超出部分 SHALL 拆分。

#### Scenario: 大块数据拆分

- **WHEN** 从 TCP 侧读取的数据超过 65535 字节
- **THEN** 数据被切分为多个二进制帧依次发送，接收端按序写回对端 TCP 连接

#### Scenario: 单侧关闭

- **WHEN** 任一方向的连接关闭或异常
- **THEN** 对端连接被关闭，池化连接清理业务处理器后可继续被复用

### Requirement: 构建与分发

工程 SHALL 使用 Gradle 构建，产物支持 tar 分发包与多架构 Docker 镜像。

#### Scenario: 构建分发包

- **WHEN** 执行 `./gradlew distTar -Pversion=<ver>`
- **THEN** 在 `build/distributions/` 生成可分发的 tar 包

#### Scenario: 构建镜像

- **WHEN** 执行 Docker 构建并传入 `VER`
- **THEN** 生成以 Java 8 JRE 为运行时、可直接运行 `wsl-socks` 的镜像
