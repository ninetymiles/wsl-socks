# wsl-proxy Design

## Context

目标网络环境通常只放行 HTTP/HTTPS 出站流量。WebSocket 基于 HTTP 升级，可复用 443 端口并叠加 TLS，因此适合作为 TCP 隧道载体。工程为单一 Java 进程，通过配置文件切换本地端与服务端角色；两端共用控制协议与数据转发组件。

约束：

- 运行时为 Java 8，构建依赖 `netty-all`、`gson`、`slf4j` + `logback`。
- 本地端需要同时适配 SOCKS5 与 HTTP CONNECT 两类入站客户端。
- 服务端可能部署在 Nginx 之后，TLS 可由 Nginx 终止，因此 SSL 与路径过滤均为可选。
- 旧版客户端仍在使用 per-request 授权，协议演进必须向后兼容。

## Goals / Non-Goals

**Goals:**

- 在仅允许 HTTP/HTTPS 的网络中提供可用的 TCP 代理能力。
- 本地端支持 SOCKS5（含 UDP）与 HTTP CONNECT。
- 端到端可选的 TLS 与 HMAC 授权。
- 通过 WebSocket 连接池降低重复握手与授权开销。

**Non-Goals:**

- 不实现 SOCKS4。
- 不实现 UDP 经 WebSocket 隧道的转发（UDP 仅在本地直连模式生效）。
- 不提供用户管理、配额、流量统计等控制平面能力。
- 不支持 WebSocket 分片（FRAG）模式的自定义扩展。

## Decisions

### 单一可执行程序承载双角色

`Wsl` 读取配置后按 `mode` 分派到 `WslLocal` 或 `WslServer`，避免维护两个独立入口与两套打包流程。配置解析集中在 `Wsl`，各角色只维护自己的 `Configuration` 增量合并语义（仅覆盖非 null 字段）。

### Netty Pipeline 按协议阶段动态装配

入站连接先挂编解码与协商 handler，协商完成后移除一次性 handler 并追加转发 handler。SOCKS5 依次经历 initial → auth → command 三个阶段；HTTP 在 `CONNECT` 成功后移除 HTTP codec 切换为裸 TCP；WebSocket 在握手完成后移除路径拦截器并挂载控制编解码器。这样避免在每个阶段做类型判断，也让内存占用随连接阶段收敛。

### 控制面与数据面分离

控制消息使用文本帧承载 JSON，由 `WsProxyControlCodec` 在 `TextWebSocketFrame` 与 `ControlMessage` 间自动转换；业务数据使用二进制帧，由 `WsProxyRawToWs` / `WsProxyWsToRaw` 双向桥接。控制处理器只处理文本消息，转发处理器只处理二进制数据，职责边界清晰。

### 连接级授权为主，逐请求授权兼容

新协议用 `HMAC-SHA256(secret, nonce)` 建链授权一次，授权状态保存在 Channel 的 `AttributeKey` 上，后续 `connect` 不再需要 token。旧协议把 `address` 与 `port` 纳入 HMAC 输入，每个请求都校验。服务端先判断 `authorization` 消息，再在 `connect` 时检查连接授权标记，未标记时回退到旧协议校验，从而实现无配置切换的双协议共存。

### 按目标地址分池的 WebSocket 连接池

`WebSocketChannelPoolManager` 为单例，内部 `ConcurrentHashMap<"host:port", SimpleChannelPool>`。取连接时 `computeIfAbsent` 创建池，池内连接只保留协议栈（TLS、HTTP codec、WebSocket handshaker、控制编解码器），业务转发与空闲监听 handler 在每次取用时挂载、归还前移除，避免状态污染。健康检查仅判断 `channel.isActive()`。

### 空闲连接主动回收

服务端在 pipeline 首部挂 `IdleStateHandler(0,0,900)`，池化连接由 `IdleWebSocketHandler` 处理；本地入站连接同样有 900 秒空闲关闭。统一 900 秒可避免被中间设备（Nginx、NAT）静默断链后留下半开连接。

### 直连降级

`proxyUri` 为空时，本地端不建立 WebSocket，而是用 `BridgeChannelInitializer` 直连目标。该分支复用了 SOCKS5 与 HTTP 两套入站的建链流程，使本地端可单独当作普通代理使用。

### 失败语义显式化

服务端连接目标失败回复 `failure` 并关闭；授权失败回复 `reject` 并关闭；HTTP 侧分别映射为 405/400/406/407，SOCKS5 侧映射为对应 `REPLY` 状态码。客户端收到失败后立即关闭本地连接，避免服务端连接停留在 TIME_WAIT。

## Risks / Trade-offs

- **连接池无全局上限**：池按目标地址无界增长，长期运行后可能积累大量空闲连接；当前依赖 900 秒空闲回收兜底，后续可增加全局连接上限与池淘汰策略。
- **健康检查偏弱**：仅检查 `isActive()`，无法发现半开或已失效的对端；需要更严格的探活时应在协议层引入心跳。
- **控制消息无版本号**：协议版本靠消息形态推断（是否发送 `authorization`），新增字段的兼容性依赖 Gson 的宽松反序列化，演进时需保持默认值安全。
- **UDP 仅直连**：UDP ASSOCIATE 在配置 `proxyUri` 时不会经隧道，DNS/QUIC 类流量可能绕过代理。
- **SSL 客户端默认宽松**：`proxyCertVerify=false` 使用 `InsecureTrustManagerFactory`，便于自签名场景但削弱了中间人防护，生产环境应配置可信证书并保持校验开启。
- **单连接串行复用**：池化连接同一时刻只能服务一个本地请求，热点目标若并发很高仍会创建多条隧道连接。
