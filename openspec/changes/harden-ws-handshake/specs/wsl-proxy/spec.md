# Spec Delta

## MODIFIED Requirements

### Requirement: WebSocket 隧道建链

客户端 SHALL 在 WebSocket 握手时使用子协议 `com.rex.websocket.protocol.proxy2`；服务端 SHALL 声明支持该子协议，并 SHALL 校验客户端提供的子协议包含 `proxy2`，缺失或不匹配时拒绝握手。服务端 SHALL 支持按 `proxyPath` 前缀过滤升级请求，支持可选 TLS，支持指定 PEM 证书与 PKCS#8 私钥，未指定证书时自动生成自签名证书。客户端在 `wss` 场景下 SHALL 默认校验证书；只有显式配置 `proxyCertVerify=false` 时才接受任意证书；SSL context 或证书加载失败时 SHALL 拒绝建链，不得退回明文。服务端在绑定非 loopback 地址且未配置 `proxyUid` 时 SHALL 输出启动 WARN。服务端 SHALL 继续接受不支持连接复用的旧客户端：每条 WebSocket 只发送一次 `connect`、逐请求携带 token、不发送 `disconnect`。

#### Scenario: 路径不匹配

- **WHEN** 已配置 `proxyPath` 且请求路径不以该值开头
- **THEN** 服务端返回 `404 Not Found` 并关闭连接

#### Scenario: 启用 TLS 但未提供证书

- **WHEN** `ssl=true` 且未配置 `sslCert`/`sslKey`
- **THEN** 服务端自动生成自签名证书完成 TLS 握手

#### Scenario: 客户端跳过证书校验

- **WHEN** `proxyUri` 使用 `wss` 且显式配置 `proxyCertVerify=false`
- **THEN** 客户端接受任意服务端证书

#### Scenario: 证书校验默认生效

- **WHEN** `proxyUri` 使用 `wss` 且未配置 `proxyCertVerify`
- **THEN** 客户端按默认 `true` 校验服务端证书，不因空值失败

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


