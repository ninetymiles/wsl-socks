# wsl-proxy Design

## Context

目标网络环境通常只放行 HTTP/HTTPS 出站流量。WebSocket 基于 HTTP 升级，可复用 443 端口并叠加 TLS，因此适合作为 TCP 隧道载体。工程为单一 Java 进程，通过配置文件切换本地端与服务端角色；两端共用控制协议与数据转发组件。

约束：

- 运行时为 Java 8，构建依赖 `netty-all`、`gson`、`slf4j` + `logback`。
- 本地端需要同时适配 SOCKS5 与 HTTP CONNECT 两类入站客户端。
- 服务端可能部署在 Nginx 之后，TLS 可由 Nginx 终止，因此 SSL 与路径过滤均为可选。
- 旧版客户端仍在使用逐请求授权，协议演进必须向后兼容。
- 本地端同时存在“直连目标”和“经 WebSocket 隧道”两条路径。

本文描述当前代码实际实现的架构（as-built）。与实现不一致的候选改进集中记录在 Known gaps，不视为已交付能力。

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
- 一条池化连接同一时刻只服务一个目标，不做多路复用。

## Architecture Overview

```
本地客户端
  |  SOCKS5 / HTTP CONNECT
  v
WslLocal 入站
  |-- proxyUri == null --> BridgeChannelInitializer --> 目标（直连）
  |
  '-- proxyUri != null --> PooledWebSocketConnector.Tunnel
                            |
                            v
                  WebSocketChannelPoolManager（FixedChannelPool）
                            |
                            v
                  [客户端 WS pipeline]
                  TLS? -> HttpClientCodec -> HttpObjectAggregator
                       -> WebSocketClientProtocolHandler
                       -> WsProxyControlCodec
                       -> stateHandler -> WsClientHandler -> WsProxyWsToRaw
                       ^
                       | local pipeline: WsProxyRawToWs
                       v
                  [服务端 WS pipeline]
                  TLS? -> IdleStateHandler(serverIdleSeconds)
                       -> HttpServerCodec -> HttpObjectAggregator
                       -> WsServerPathInterceptor
                       -> WebSocketServerProtocolHandler
                       -> WsProxyControlCodec -> WsProxyControlHandler
                       -> WsProxyWsToRaw -> 目标
                       ^
                       | target pipeline: IdleStateHandler(900) + WsProxyRawToWs
```

直连模式只替换“本地 → 目标”的建链方式，不参与 WebSocket 控制协议；SOCKS/HTTP 的失败映射与隧道模式共用。

### 角色与组件

| 层 | 组件 | 职责 |
|---|---|---|
| 入口 | `Wsl` | 读取配置，按 `mode` 分派到 `WslLocal` / `WslServer` |
| 本地入站 | `Socks5*Handler`、`HttpServerPathInterceptor` | 解析 CONNECT，选择直连或隧道，映射成功/失败响应 |
| 客户端编排 | [PooledWebSocketConnector](/src/main/java/com/rex/proxy/websocket/PooledWebSocketConnector.java) | 单次请求的 acquire、装配、释放、超时重试 |
| 客户端池 | [WebSocketChannelPoolManager](/src/main/java/com/rex/proxy/websocket/WebSocketChannelPoolManager.java) | 全局 `FixedChannelPool`、容量、排队、空闲租约 |
| 客户端协议栈 | [PooledWsClientInitializer](/src/main/java/com/rex/proxy/websocket/PooledWsClientInitializer.java) | TLS、HTTP codec、WS 握手、控制 codec |
| 客户端控制 | [WsClientHandler](/src/main/java/com/rex/proxy/websocket/WsClientHandler.java) | hello/授权/connect/success/failure 状态处理 |
| 服务端接入 | [WsServerInitializer](/src/main/java/com/rex/proxy/websocket/WsServerInitializer.java)、[WsServerPathInterceptor](/src/main/java/com/rex/proxy/websocket/WsServerPathInterceptor.java) | TLS、路径过滤、WS 升级 |
| 服务端控制 | [WsProxyControlHandler](/src/main/java/com/rex/proxy/websocket/WsProxyControlHandler.java) | 授权、目标建链、目标生命周期、generation |
| 编解码 | [WsProxyControlCodec](/src/main/java/com/rex/proxy/websocket/control/WsProxyControlCodec.java) | TextWebSocketFrame ↔ ControlMessage |
| 数据面 | [WsProxyRawToWs](/src/main/java/com/rex/proxy/websocket/WsProxyRawToWs.java)、[WsProxyWsToRaw](/src/main/java/com/rex/proxy/websocket/WsProxyWsToRaw.java) | TCP ↔ BinaryWebSocketFrame |

## Control Protocol

### 消息表

| 方向 | 消息 | 字段 | 语义 |
|---|---|---|---|
| S→C | `hello` | `type`；启用授权时 `action=hs256`、`token=base64(nonce)` | 每条新 WebSocket 连接发送一次；复用连接不再发送 |
| C→S | `authorization` | `type`、`token=HMAC(secret, nonce)` | 连接级授权，成功后该连接后续 `connect` 不再需要 token |
| S→C | `authorized` | `type` | 连接级授权成功 |
| C→S | `connect` | `type=request`、`action=connect`、`address`、`port`、可选 `token` | 请求连接目标；未授权时可携带逐请求 token |
| S→C | `success` | `type=response`、`action=success`、`generation` | 目标已连接，`generation` 标识本次隧道，随后进入二进制转发 |
| S→C | `failure` | `type=response`、`action=failure` | 目标连接失败，服务端保留 WebSocket 与其授权状态，可继续复用 |
| S→C | `reject` | `type=response`、`action=reject` | token 校验失败，服务端随后关闭连接 |
| S→C | `closed` | `type=event`、`action=closed`、`generation` | 当前目标正常关闭；WebSocket 与授权状态保留，可继续复用 |
| C→S | `disconnect` | `type=request`、`action=disconnect` | 释放当前目标，保留 WebSocket 与授权状态 |
| 双向 | `echo` | `type=request` → `type=response` | 测试/探测用；不参与代理流程，不校验授权 |

### 授权模式

当前实现同时支持两种模式，服务端按连接状态选择：

1. **连接级授权**：新连接收到带 nonce 的 `hello` 后发送 `authorization`，服务端校验 `HMAC(secret, nonce)`，成功后把 `authorized` 保存在 Channel attribute；后续 `connect` 不再校验 token。池化复用连接直接复用该状态。
2. **逐请求授权（旧客户端兼容）**：连接未标记授权时，服务端按 `HMAC(secret, nonce, address, port)` 校验 `connect.token`。通过后建链，但不会把连接标记为 `authorized`，因此旧客户端每次 `connect` 仍需带 token。

未配置 `proxyUid` 时两种 token 都不校验。

### 控制消息解析

- `WsProxyControlCodec` 在入站方向把任意 `TextWebSocketFrame` 反序列化为 `ControlMessage`，不校验字段。
- `type`/`action` 无法识别时，服务端记录 WARN 并忽略，连接保持可用。
- 非法 JSON、`null` 或字段类型不匹配会抛异常，经 `exceptionCaught` 关闭连接。
- 控制消息没有版本号、请求 id 或错误码/reason；双协议共存依靠“是否发送 `authorization`”和连接状态推断。`generation` 仅用于关联 `success` 与 `closed`，标识同一条 WebSocket 上的当前隧道。

### 状态机

客户端单次隧道：

```
[IDLE] --acquire--> [ASSEMBLED] --connect--> [CONNECTING]
  |                                   |success
  |                                   v
  |                             [ESTABLISHED] --local close--> send disconnect --> release
  |                                   |
  |                                   '--closed(gen match)--> close local --> send disconnect --> release
  '--acquire fail / timeout-----------'--> report failure (close WS or local)
```

服务端单条 WebSocket：

```
[IDLE] --connect--> [CONNECTING] --success--> [ESTABLISHED]
  ^                    |  \--failure--> keep WS + authorization, reusable
  |                    |
  +---disconnect-------+  close target, keep WS + authorization
[ESTABLISHED] --target close--> send closed, keep WS + authorization
[ESTABLISHED] --WS close--> [DEAD] (close target)
```

## Client: Pool and Tunnel Lifecycle

### 池

- 进程内单例 [WebSocketChannelPoolManager](/src/main/java/com/rex/proxy/websocket/WebSocketChannelPoolManager.java)，使用 Netty `FixedChannelPool`。
- 所有连接指向 `proxyUri` 的服务端地址；目标地址只出现在 `connect` 消息里。
- 容量：`poolMaxConnections`，默认 256。
- 等待队列：最多 100 个（`POOL_MAX_PENDING_ACQUIRES`）。
- 获取超时：10 秒（`POOL_ACQUIRE_TIMEOUT_MILLIS`），超时失败。
- 空闲回收：归还时启动 `poolIdleSeconds`（默认 900，0 禁用）计时；再次 acquire 时取消。到期关闭通道，池感知关闭并释放容量。
- 健康检查：通道 active 且 ready promise 成功（握手完成，启用授权时授权完成）。
- 协议栈只创建一次：TLS、HTTP codec、`WebSocketClientProtocolHandler`、`WsProxyControlCodec`；隧道级 handler 每次 acquire 添加、release 移除。每连接的 `WsChannelAuthenticator` 在 ready 成功后自行移除。

### 单次隧道

[PooledWebSocketConnector.Tunnel](/src/main/java/com/rex/proxy/websocket/PooledWebSocketConnector.java) 负责：

1. `acquire()` 等待池返回已 ready 的通道：WS 握手完成，且在服务端要求授权时授权完成。
2. ready 之前由 `WsChannelAuthenticator` 完成授权：等待 `hello`；带 nonce 时发送 `authorization` 并等待 `authorized`；无 nonce 表示服务端未要求授权，直接 ready；`reject`、非法响应或超时使 ready 失败并关闭连接。未配置 `proxyUid` 时握手完成即 ready，不发送 `authorization`。
3. 在通道事件循环上装配 `stateHandler` 与 `WsClientHandler`；`WsClientHandler` 已不关心授权，装配后直接发送 `connect`。
4. 收到 `success` 后记录其 `generation`，挂载 `WsProxyWsToRaw`（WS → 本地）与 `WsProxyRawToWs`（本地 → WS），fire `REMOTE_READY`；`WsClientHandler` 保留在管线中处理隧道事件。
5. 收到 `generation` 与当前隧道一致的 `closed`：关闭本地连接，随后走本地关闭路径发送 `disconnect` 并归还池；`generation` 不匹配的迟到事件忽略。
6. 本地关闭时：
   - 已建链成功：先在本地事件循环移除 `WsProxyRawToWs` 停止本地 → WS 写入，再发送 `disconnect`，写成功后调用池 `release`。
   - 未建链成功：直接关闭 WebSocket，不入池。
7. 复用连接在 10 秒内没有 `connect` 响应：关闭该连接，重试一次新建连接；仍失败则上报 `REMOTE_FAILED`。
8. 装配失败或 acquire 失败：向入站上报 `REMOTE_FAILED`，关闭/回收通道。

### 复用判定

`channelAcquired` 用 `ATTR_USED` 记录“曾经被 acquire 过”，并把它写入 `ATTR_REUSED`。首次 acquire 视为新建，后续视为复用。`WsChannelAuthenticator` 在 ready 成功后已移除，复用路径不再等待 `hello` 或重新授权；服务端的授权状态由“连接未被关闭”保证。

## Server: Per-WebSocket Control and Target Lifecycle

每条 WebSocket 一个 [WsProxyControlHandler](/src/main/java/com/rex/proxy/websocket/WsProxyControlHandler.java) 实例，状态保存在 Channel attribute：

| Attribute | 含义 |
|---|---|
| `ws.nonce` | 每连接 32 字节 nonce，`handlerAdded` 时生成 |
| `ws.authorized` | 连接级授权标记，初始 false |
| `ws.target` | 当前目标 `Channel`，无目标时为 null |
| `ws.generation` | 单调递增的建链代次，用于丢弃迟到的 connect 结果，并作为 `success`/`closed` 的隧道标识 |

目标生命周期：

1. 收到 `connect`：先校验授权（已授权则跳过）；然后 `closeTarget` 关闭上一个目标、递增 generation，并取得旧目标清理 future；再发起目标 `Bootstrap`。
2. 目标连接成功：等待“旧目标清理完成 + generation 未变 + 双方 active”后，才在 WebSocket 事件循环挂载 `WsProxyWsToRaw`、保存 `ATTR_TARGET`，回复携带 generation 的 `success`。旧目标清理完成前不回复 `success`。
3. 目标连接失败：回复 `failure`，保留 WebSocket 与授权状态（可继续复用）。
4. 收到 `disconnect`：`closeTarget`，保留 WebSocket 与授权。
5. WebSocket `channelInactive`：`closeTarget`。
6. 目标通道空闲 900 秒：`IdleStateHandler` 关闭目标；WebSocket 保持。
7. 目标正常关闭：`onTargetClosed` 仅在 generation 未变且仍是当前目标时移除 WS 侧转发 handler、清空 `ATTR_TARGET`，并发送携带该 generation 的 `closed`；WebSocket 与授权状态保留。由 `disconnect`、新 `connect`、WebSocket 关闭或 connect 失败导致的目标关闭不发送 `closed`。

`closeTarget` 返回旧目标的清理 future：在 WebSocket 事件循环移除 WS 侧 `WsProxyWsToRaw`、清空 `ATTR_TARGET`、递增 generation；在目标事件循环移除目标侧 `WsProxyRawToWs` 并关闭目标后完成 future。无目标时返回已完成 future；已有在途清理时复用同一 future；目标事件循环上的清理即使移除失败也必须完成，避免屏障悬挂。

## Data Plane

- 控制消息使用文本帧；业务数据使用二进制帧，两者由 `WsProxyControlCodec` 与 `WsProxyWsToRaw` 的泛型类型自然分流。
- `WsProxyRawToWs` 按 65535 字节拆分；`WsProxyWsToRaw` 把帧内容写回 TCP。
- 数据面没有 tunnel id、消息边界或 EOF 标记；一条 WebSocket 同一时刻只有一个目标。
- 复用隔离依靠双侧顺序屏障：客户端在 `disconnect` 前停止本地 → WS 写入，服务端在旧目标清理完成前不回复 `success`；不新增线上消息，旧客户端 + 新服务端天然不复用。
- 背压：两个转发 handler 写入后检查目的 `isWritable()`；不可写时暂停源 `autoRead`，目的恢复可写或关闭时由 `WritabilityRelayHandler` 恢复源读取；池化 WebSocket 归还前由 `release0` 复位 `autoRead`。上界为高水位加一次源读取；WS 源暂停会延迟该连接上的控制消息，属标准背压取舍。
- 异常路径：`WsProxyRawToWs` 在目标异常时移除自身与 WS 侧 handler；`WsProxyWsToRaw` 在 WS 异常时关闭目标。

## Close / Ownership Matrix (as-built)

| 触发 | 本地连接 | 客户端 WS | 服务端 WS | 目标连接 |
|---|---|---|---|---|
| 本地关闭（已建链） | 关 | 先移除 `WsProxyRawToWs` 停写，再发 `disconnect`，写成功后归还池 | 保持 | 旧目标清理完成后才允许下一个 `success` |
| 本地关闭（建链前） | 关 | 关，不入池 | 关 | generation 保护，晚到目标被关闭 |
| 客户端 WS 关闭 | 关 | 关 | TCP 关 | `channelInactive` → 关闭 |
| 服务端 WS 关闭 | 客户端 listener 关闭 | 关 | 关 | `channelInactive` → 关闭 |
| 目标正常关闭 | 关（收到 `closed` 后关闭） | 保持，归还池 | 保持 | 关 |
| 目标 connect 失败 | 失败响应 | 保持，归还池 | 保持 | 失败 |
| 服务端 `disconnect` | 保持 | 保持 | 保持 | 关 |
| 目标空闲 900s | 关（收到 `closed` 后关闭） | 保持，归还池 | 保持 | 关 |

目标正常关闭的箭头由 `event/closed` 闭合：应用层事件表达隧道级 EOF，因此不必关闭 WebSocket。池化后“关闭 WS 无法复用”的限制不再阻塞该语义。

## Timeout and Configuration Budget

| 项 | 当前值 | 可配置 | 位置 |
|---|---|---|---|
| WS 子协议 | `com.rex.websocket.protocol.proxy2` | 否 | 客户端/服务端各一份常量 |
| HTTP 聚合上限 | 65536 | 否 | 两端 `HttpObjectAggregator` |
| 客户端 WS 帧上限 | 65535 | 否 | `PooledWsClientInitializer` |
| 服务端 WS 帧上限 | 65536（默认） | 否 | `WebSocketServerProtocolHandler` 默认 |
| 数据拆分上限 | 65535 | 否 | `WsProxyRawToWs.FRAME_LIMIT` |
| 连接 proxy 的 TCP 超时 | 15000ms | 否 | 池 Bootstrap |
| 池 acquire 超时 | 10000ms | 否 | `POOL_ACQUIRE_TIMEOUT_MILLIS` |
| 池等待队列 | 100 | 否 | `POOL_MAX_PENDING_ACQUIRES` |
| 池最大连接 | 256 | `poolMaxConnections` | `WslLocal.Configuration` |
| 池空闲回收 | 900s | `poolIdleSeconds` | 0 禁用 |
| connect 响应超时 | 10000ms | 否 | `CONNECT_RESPONSE_TIMEOUT_MILLIS` |
| 服务端 WS 全空闲 | 3600s | `serverIdleSeconds` | 0 禁用；建议大于 `poolIdleSeconds` |
| 目标连接空闲 | 900s | 否 | `TARGET_IDLE_SECONDS` |
| 目标 TCP 连接超时 | 15000ms | 否 | 服务端 Bootstrap |
| 本地 SOCKS 空闲 | 900s | 否 | `SocksServerInitializer` |
| 本地 HTTP 隧道空闲 | 无 | 否 | `HttpServerInitializer`，建链后无空闲关闭 |
| HTTP 握手读超时 | 30s | 否 | `HttpServerInitializer`；建链后随 HTTP 解码层移除，不作用于隧道 |
| 等待 hello/authorized | 10s | 否 | `WsChannelAuthenticator`，WebSocket 握手完成后计时 |

## Error and Logging Semantics

- 入站映射：SOCKS5 `CONNECT` 失败 → FAILURE + 关闭；HTTP `CONNECT` 失败 → 406 + 关闭；非 CONNECT → 405；HTTP 认证失败/缺失 → 407。
- 隧道失败：`failure` 只结束本次目标隧道，WebSocket 与授权保留并归还池；`reject` 关闭 WebSocket。两条路径客户端都用 `REMOTE_FAILED` 关闭本地连接。
- 日志级别：`INFO` 关键生命周期，`WARN/ERROR` 需要关注的异常，`DEBUG` 排障，`TRACE` 协议细节；生产默认 INFO。
- 当前实现中，部分正常关闭仍以 WARN 记录（客户端连接丢失、服务端连接丢失）。HTTP 入站认证失败分支只记录目标地址与来源，不打印 `Proxy-Authorization` 或凭据；`WslServer.Configuration.toString()` 也不输出 `proxyUid`/`sslKeyPassword`（见 G18）。剩余仅“正常关闭以 WARN 记录”一项。

## Compatibility

| client \ server | 当前服务端 |
|---|---|
| 旧客户端（逐请求 token） | 可用 |
| 当前客户端（无 auth） | 可用 |
| 当前客户端（启用 `proxyUid`） | 可用 |

- 当前客户端要求当前服务端；旧服务端（无连接级授权）不在支持范围，不做 fallback。
- 当前服务端保持 `proxy2`、hello 格式与逐请求 token 校验不变；不提升子协议版本。
- `generation` 与 `closed` 向后兼容：旧客户端忽略未知字段与 `type=event`；旧服务端不发送 `closed` 时，新客户端按其现有成功/失败流程工作。服务端可先行部署。

## Known Gaps (as-built)

以下问题在当前代码中可复现，按影响排序。它们不是本规范承诺的能力，记录在此供后续变更决策。

| ID | 级别 | 问题 | 证据 | 影响 |
|---|---|---|---|---|
| G1 | P0 | 已解决：目标正常关闭时通过 `closed` 事件通知客户端，保留 WebSocket 与授权 | [onTargetClosed](/src/main/java/com/rex/proxy/websocket/WsProxyControlHandler.java#L254-L291)、[closed 处理](/src/main/java/com/rex/proxy/websocket/WsClientHandler.java#L64-L76) | 由 `add-ws-target-closed-event` 落地 |
| G2 | P2 | 等待 `hello`/`authorized` 的计时为固定 10 秒常量，有意不提供配置 | [WsChannelAuthenticator.scheduleTimeout](/src/main/java/com/rex/proxy/websocket/WsChannelAuthenticator.java#L147-L161) | 超时已能快速失败；需要调整时修改常量并发布新版本 |
| G4 | P0 | 已解决：`wss` 未配置 `proxyCertVerify` 时默认按 `true` 校验证书，不再拆箱 NPE | [PooledWsClientInitializer](/src/main/java/com/rex/proxy/websocket/PooledWsClientInitializer.java#L49-L54) | 由 `fix-wss-cert-verify-npe` 落地 |
| G5 | 已接受 | 目标空闲 900 秒固定；当前产品范围只要求 HTTP，长空闲连接不在范围内 | [TARGET_IDLE_SECONDS](/src/main/java/com/rex/proxy/websocket/WsProxyControlHandler.java#L47) | 不做配置；未来若支持 SSH/IMAP 长连接，再评估可配置或关闭 idle |
| G6 | P1 | 已解决：复用隔离由客户端停写屏障与服务端清理 barrier 保证，新客户端 + 新服务端下旧隧道残留数据不进入新隧道 | [onLocalClosed](/src/main/java/com/rex/proxy/websocket/PooledWebSocketConnector.java#L136-L166)、[closeTarget](/src/main/java/com/rex/proxy/websocket/WsProxyControlHandler.java#L236-L280)、[handleConnect](/src/main/java/com/rex/proxy/websocket/WsProxyControlHandler.java#L79-L184) | 由 `enforce-ws-tunnel-isolation` 落地；旧客户端 + 新服务端天然不复用，新客户端 + 旧服务端不承诺 |
| G7 | P1 | 不实现“未读入站数据”检查：Netty 没有可靠的未读字节 API | [release0](/src/main/java/com/rex/proxy/websocket/WebSocketChannelPoolManager.java#L203-L240) | 不单独开变更；spec 不承诺该检查，隔离由 G6 屏障 + handler 边界 + active 保证 |
| G8 | 已接受 | 池为全局单例；部署假设为单 JVM 单实例，不支持多实例 | [acquire](/src/main/java/com/rex/proxy/websocket/WebSocketChannelPoolManager.java#L148-L191) | 不做池实例化；文档化单实例假设，避免一个 JVM 内启动多个 `WslLocal` |
| G9 | P1 | 已解决：`mFinished` 改为 `AtomicBoolean` + `tryFinish()` CAS，完成动作只允许一个赢家；`mLocalClosed`/`mWsChannel`/`mStateHandler`/`mWsCloseListener` 加 `volatile` | [Tunnel](/src/main/java/com/rex/proxy/websocket/PooledWebSocketConnector.java#L53-L58) | 由 `fix-tunnel-state-visibility` 落地；reused 超时重试路径不参与 CAS 的残留竞态已在 design 记录，不做状态机重写 |
| G10 | P1 | 已解决：`hello` 在 ready 之前由 `WsChannelAuthenticator` 消费，握手与授权合并为一个 ready 阶段 | [WsChannelAuthenticator](/src/main/java/com/rex/proxy/websocket/WsChannelAuthenticator.java) | 由 `move-ws-auth-into-acquire-ready` 落地 |
| G11 | P1 | 已解决：服务端强制 `Sec-WebSocket-Protocol` 包含 `proxy2`，缺失/不匹配返回 400 并关闭 | [WsServerPathInterceptor](/src/main/java/com/rex/proxy/websocket/WsServerPathInterceptor.java#L40-L48) | 由 `harden-ws-handshake` 落地；仅协议契约，不承担访问控制 |
| G12 | P1 | 已缓解：绑定非 loopback 且未配置 `proxyUid` 时输出启动 WARN | [WslServer.start](/src/main/java/com/rex/proxy/WslServer.java#L178-L181)、[默认配置](/src/main/java/com/rex/proxy/WslServer.java#L93) | 由 `harden-ws-handshake` 落地；默认 `0.0.0.0` 与 auth 可选保持不变，仍是开放代理风险 |
| G13 | P1 | 已解决：数据面使用标准 `autoRead` 背压，目的不可写时暂停源，恢复可写/关闭时恢复，归还池前复位 | [WritabilityRelayHandler](/src/main/java/com/rex/proxy/websocket/WritabilityRelayHandler.java)、[RawToWs](/src/main/java/com/rex/proxy/websocket/WsProxyRawToWs.java#L38-L47)、[WsToRaw](/src/main/java/com/rex/proxy/websocket/WsProxyWsToRaw.java#L31-L40)、[release0](/src/main/java/com/rex/proxy/websocket/WebSocketChannelPoolManager.java#L239-L241) | 由 `add-ws-flow-control` 落地；WS 控制消息可能延迟 |
| G14 | P1 | 已解决：目标失败只结束本次隧道，保留 WebSocket 与授权并归还池；`reject` 仍关闭 | [handleConnectFailure](/src/main/java/com/rex/proxy/websocket/WsProxyControlHandler.java#L183-L199)、[onConnectFailed](/src/main/java/com/rex/proxy/websocket/PooledWebSocketConnector.java#L189-L206) | 由 `keep-ws-on-connect-failure` 落地 |
| G15 | P1 | 已解决：`stop` 关闭监听、child、目标/WS 连接并优雅关闭 EventLoopGroup；重复 stop 幂等，stop 后可重启 | [WslLocal.stop](/src/main/java/com/rex/proxy/WslLocal.java#L176-L204)、[WslServer.stop](/src/main/java/com/rex/proxy/WslServer.java#L195-L223) | 由 `cleanup-ws-lifecycle` 落地 |
| G16 | P2 | 已解决：生产控制 handler 仅保留授权、`connect`、`disconnect`，`echo` 已移除 | [WsProxyControlHandler](/src/main/java/com/rex/proxy/websocket/WsProxyControlHandler.java#L60-L78) | 由 `cleanup-ws-lifecycle` 落地 |
| G17 | P2 | 已解决：HMAC 显式 UTF-8；token 恒定时间比较并处理 null/非法 Base64；nonce 使用共享 `SecureRandom` | [ControlAuthBuilder](/src/main/java/com/rex/proxy/websocket/control/ControlAuthBuilder.java#L66-L98)、[nonce](/src/main/java/com/rex/proxy/websocket/WsProxyControlHandler.java#L50) | 由 `harden-ws-handshake` 落地 |
| G18 | P2 | 已解决：`Configuration.toString()` 不再输出 `proxyUid`/`sslKeyPassword`，构造器 TRACE 不再打印 config | [toString](/src/main/java/com/rex/proxy/WslServer.java#L79-L90)、[constructor trace](/src/main/java/com/rex/proxy/websocket/WsProxyControlHandler.java#L61) | 由 `harden-ws-handshake` 落地 |
| G19 | P2 | 已解决：常量统一到 `WsProxyProtocol`，删除 `WslConfig`、`Wsl.Configuration`/`Wsl.mConfig`（`WslLocal.mHttpChannelFuture` 已不存在） | [WsProxyProtocol](/src/main/java/com/rex/proxy/websocket/WsProxyProtocol.java) | 由 `cleanup-ws-lifecycle` 落地 |
| G20 | P2 | 已解决：本地 HTTP 认证失败写 407 后立即返回，不再建立目标连接 | [HttpServerPathInterceptor](/src/main/java/com/rex/proxy/http/HttpServerPathInterceptor.java#L77-L88) | 由 `cleanup-ws-lifecycle` 落地 |
| G21 | P1 | 未修复：`proxyCertVerify=true` 时只校验证书链，未设置 `endpointIdentificationAlgorithm("HTTPS")`，因此不校验证书主机名 | [createSslContext](/src/main/java/com/rex/proxy/websocket/PooledWsClientInitializer.java#L57-L67)、[newHandler](/src/main/java/com/rex/proxy/websocket/PooledWsClientInitializer.java#L89-L92) | 任意受信任证书都能通过校验，包括与连接主机名不符的证书；修复方式为一行 `endpointIdentificationAlgorithm("HTTPS")`，但会让“证书名与连接地址不符”的现存用法失败，故暂不修复 |
| G22 | P1 | 直连模式 UDP 中继不可用：解码器是 `ByteToMessageDecoder`，但 UDP 通道入站是 `DatagramPacket`，解码器不会执行；回程消息缺少地址字段会在编码阶段 NPE；每数据报新建 UDP socket 且不回收（`mChannelMap` 永不清理，依赖 `finalize`）；不校验客户端地址、不支持 FRAG | [Socks5UdpRelayHandler](/src/main/java/com/rex/proxy/socks/v5/Socks5UdpRelayHandler.java)、[Socks5UdpRelayMessageDecoder](/src/main/java/com/rex/proxy/socks/v5/Socks5UdpRelayMessageDecoder.java) | `UDP ASSOCIATE` 只能拿到绑定地址，中继不工作；隧道模式下已改为返回 `COMMAND_UNSUPPORTED` |
| G23 | P1 | 直连模式 BIND：忽略客户端声明的对端地址、`BND.ADDR` 返回通配地址、每次 accept 都向同一条 SOCKS 控制连接写 SUCCESS | [SocksBindInitializer](/src/main/java/com/rex/proxy/socks/SocksBindInitializer.java#L46-L54) | 多对端接入会污染数据流；隧道模式下已改为返回 `COMMAND_UNSUPPORTED` |
| G24 | P2 | 直连转发无背压：`BridgeChannelHandler` 直接把源数据写入目的通道，不检查目的 `isWritable()` | [BridgeChannelHandler](/src/main/java/com/rex/proxy/common/BridgeChannelHandler.java#L26-L35) | 慢消费者会让 outbound buffer 无界增长；隧道模式由 `WritabilityRelayHandler` 覆盖 |
| G25 | P2 | 直连转发不传播半关闭：一侧 `shutdownOutput` 后直接关闭整条连接 | [BridgeChannelInitializer](/src/main/java/com/rex/proxy/common/BridgeChannelInitializer.java#L60-L86) | 客户端 `shutdownOutput` 后读取响应可能被截断 |
| G26 | P2 | 隧道模式的就绪/失败仍是 fire-and-forget 用户事件：无重放、失败是第二个事件、无取消语义，多阶段命令不可组合 | [RemoteStateEvent](/src/main/java/com/rex/proxy/WslLocal.java#L255-L257)、[WsClientHandler](/src/main/java/com/rex/proxy/websocket/WsClientHandler.java#L88-L121) | 未来 BIND/UDP 隧道化需要 bound→accepted 等多阶段结果时，应改为 promise/session 协调器模型而非继续新增事件 |

## Test Coverage

当前 WebSocket 相关测试集中在 `src/test/java/com/rex/proxy/websocket` 与端到端的 `WslLocalTest` / `WslServerTest`。

| 协议面 | 覆盖 | 缺口 |
|---|---|---|
| WS 握手 / wss | `WslServerTest.testWebsocket`、`testSecuredWebsocket`、`WsServerPathInterceptorTest`（子协议拒绝）、`WsHandshakeFailureContractTest`（404/非 101 客户端侧） | 无 |
| 路径过滤 | `WslServerTest.testConfigPath`、`HttpServerPathInterceptorTest` | 前缀误匹配（未承诺） |
| TLS | `WslServerTest.testSSL*`、`PooledWsClientInitializerTest`、`WslLocalTest.testWssProxyIgnoreCert/Verify` | 无 |
| hello / 逐请求 token | `WsProxyControlHandlerAuthTest`、`ControlAuthBuilderTest`、`WslServerTest.testProxyAuthReject/Success`、`WebSocketChannelPoolManagerTest` 鉴权端到端 | 无 |
| 连接级授权 | `WsProxyControlHandlerAuthTest`、`WsClientHandlerPooledTest`、`WebSocketChannelPoolManagerTest` | 无 |
| 建链 + 数据 | `WslServerTest.testProxy*`、`WslLocalTest.testSocksProxyLargeData/testSocksProxyLargeRequest`、`WsProxyRawToWsTest`（65535/65536 边界）、`WsProxyWsToRawTest` | 无 |
| 目标生命周期 | `WsProxyControlHandlerTest`、`WsProxyControlHandlerGenerationTest`、`WsProxyControlHandlerBarrierTest`、`WsProxyControlHandlerIdleTest`、`ConnectionPoolIntegrationTest` | WS 关闭 → 目标、本地 abort（部分） |
| 池容量 / 排队 / 租约 | `WebSocketChannelPoolManagerTest`（acquire 超时、容量排队、归还准入、租约取消、autoRead） | 无 |
| 复用端到端 | `ConnectionPoolIntegrationTest`（两向隔离、鉴权池化、超时重试、背压） | 无 |
| 超时 / 重试 | `WsChannelAuthenticatorTest`、`testReusedConnectionRetriedAfterConnectTimeout` | 无 |
| 控制消息异常 | `WsProxyControlCodecTest`、`WsControlMessageContractTest`（非法 JSON、`null`、未知 action） | 重复 hello（规范未定义） |
| 关闭传播 | 目标关闭 → 客户端、关闭后复用（`testTargetClosedSendsClosedEventAndKeepsWebSocket`、`testTargetClosedPropagatesEofAndKeepsPooledConnection`） | WS 关闭 → 目标、本地 abort（部分） |
| HTTP 入站 | `HttpServerPathInterceptorTest`（405、407 含挑战头、400 边界、IPv6、隧道 `failure`→406、双向数据、握手期读超时）、`WslLocalTest.testWsProxyOverIpv6`（建链后立即发送的首批数据经隧道到达目标） | 客户端在 `200 OK` 之前管线化发送隧道数据（协议外行为） |

测试质量问题已清理：`WsProxyControlHandlerAuthTest` 不再访问 `www.example.com`；固定端口改为临时端口；测试中不再使用 `Thread.sleep`（改为 latch/future 或带截止时间的轮询）；`WslLocalTest.testAuth` 在 `@After` 恢复全局 `Authenticator`。消息记录器已抽取为 `RecordingWebSocketClient` 共享夹具。

## Refactor Candidates

以下按主题分组，仅作为候选，不代表本轮承诺：

1. **隧道语义**：目标关闭/EOF 通知、tunnel id 或 drain 屏障、failure 是否保留 WS。
2. **超时与存活**：hello/authorized 超时、目标 idle 可配、连接池/服务端 idle 的协调。
3. **安全与握手**：`proxyCertVerify` 默认值与 fail-fast、子协议强制、默认监听/auth 策略、SecureRandom/恒定时间比较/UTF-8。
4. **池与生命周期**：池实例化、并发可见性、归还准入。
5. **数据面**：背压、帧上限统一、空 buffer。
6. **可观测与代码质量**：日志脱敏、正常关闭不告警、`ControlMessage` 校验/toString、删除测试专用 `echo` 与死代码。
7. **测试**：协议契约测试、关闭矩阵、超时与并发、去除网络依赖与固定端口。
