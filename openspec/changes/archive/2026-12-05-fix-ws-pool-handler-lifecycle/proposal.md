# Proposal

## Why

池化改造中，协议级 handler 与隧道级 handler 的归属没有统一，导致同一 WebSocket 连接第二次复用时抛出 `IllegalArgumentException: Duplicate handler name: controlCodec`（本地日志 2026-12-05 11:30:24、11:35:06 各一次，堆栈指向 `PooledWebSocketConnector` 的 `addLast("controlCodec", ...)`）。`WsProxyControlCodec` 在握手完成时添加一次、在 acquire 时又添加一次，归还时两者都不移除，因此池化复用实际成功率为 0：每次复用都异常退出，通道既不归还也不关闭，入站请求只能等到超时。

同一根因还带来三个连带问题：

- `IdleWebSocketHandler` 在归还时被移除，900 秒空闲回收只对首次建连后的通道生效，池中空闲连接不再受控。
- acquire 成功后的装配异常发生在 Netty 回调里，只被打日志，既不上报入站失败，也不释放通道，形成短期（最长 15 分钟，直到服务端空闲关闭）的连接泄漏。
- 服务端目标连接没有明确的生命周期：WebSocket 关闭时不关闭当前目标连接；同一 WebSocket 收到新 `connect` 时只摘除 WS 侧的 `WsProxyWsToRaw`，旧目标仍可经 `WsProxyRawToWs` 向共享隧道写数据。
- 池化路径对新建连接直接发送 `connect`，不等待 hello 与授权；启用 `proxyUid` 的部署会被服务端按逐请求校验拒绝，池化实际只在无认证时可用。

同时，现有池模型与“隧道长期存活、按繁忙程度伸缩、池满排队”的目标不一致：连接按目标 `host:port` 分池，没有容量上限，也没有等待队列。这些问题在目标分散、并发较低的浏览场景下被掩盖（新建连接始终可用），一旦池化真正生效就会被放大，因此需要先把生命周期与容量契约定清楚。

## What Changes

- 明确 handler 归属分层：协议级 handler（控制 codec）随 WebSocket 通道创建一次并存活到通道关闭；隧道级 handler（控制状态、双向桥接）在每次 acquire/release 时成对增删。
- 连接池改为**单一全局池 + 容量上限 + 等待队列**：连接指向同一个服务端，可服务任意目标；达到上限后请求排队等待空闲连接，排队超时按建链失败处理；池中连接闲置 900 秒回收；不再按目标 `host:port` 分池。
- 连接归还改为“复位 + 准入检查”：以控制 codec 为边界，归还前删除其后的全部隧道级 handler，并确认没有残留 handler 或未处理数据；不满足时关闭通道而不是放回池中。不新增基线 handler 类型。
- 修复 acquire 装配失败路径：acquire 成功后的任何装配异常都必须上报入站失败并关闭通道，不允许静默泄漏。
- 空闲回收语义修正：900 秒闲置从“在池中空闲”起算，由池按租约计时，而不是依赖通道上的空闲 handler 是否还在。
- 服务端闭合目标连接生命周期：WebSocket 关闭时关闭当前目标连接；同一 WebSocket 上收到新的 `connect` 时先关闭并清理上一个目标连接及其转发 handler；目标连接空闲超时作为兜底。
- 控制消息协议新增 `request/disconnect`：隧道建链成功后，客户端在归还连接前通知服务端结束当前目标连接；服务端只关闭目标连接，保留 WebSocket 与授权状态，供后续复用。该消息为增量语义，旧服务端会忽略未知消息，因此不提升子协议版本、不标记 BREAKING。
- 补齐新建池化连接的 hello/授权流程：只有复用连接走“已授权”快捷路径，新建连接必须先完成 hello 与 authorization 再发送 `connect`。
- 兼容旧客户端：1.7 服务端 SHALL 保持 `proxy2`、hello 格式与逐请求 token 校验不变，使 1.6.x 客户端（每条 WS 一次 connect、不发 `disconnect`）继续按旧协议工作；默认行为差异只有 WS 空闲超过 `serverIdleSeconds`（默认 3600 秒）会关闭隧道，设为 0 可消除。
- 服务端 WS 空闲关闭改为配置项 `serverIdleSeconds`，默认 `3600`（按 1.7 新行为运行）；设为 `0` 可恢复 1.6 的“不主动断开空闲隧道”行为。启用时必须大于客户端池租约。
- 新增 `CONNECT_RESPONSE_TIMEOUT_MILLIS`（常量，10 秒），覆盖“发出 connect 后等不到建链结果”的场景，避免复用半死连接时请求悬挂。
- 配置只新增 3 项：`serverIdleSeconds`、`poolMaxConnections`、`poolIdleSeconds`；`POOL_MAX_PENDING_ACQUIRES`、`POOL_ACQUIRE_TIMEOUT_MILLIS`、`CONNECT_RESPONSE_TIMEOUT_MILLIS` 以常量实现，不暴露配置。
- 删除已无调用方的 `WsClientInitializer`，避免两套握手/授权逻辑并存。
- 客户端在复用连接时丢弃新隧道 `success` 之前的二进制帧，作为旧服务端或释放消息丢失时的兜底。

## Capabilities

### New Capabilities

无（本次仅修正既有隧道与池化行为）。

### Modified Capabilities

- `wsl-proxy`: 修改「WebSocket 连接池」要求（全局池、容量上限与排队、归还复位、闲置回收、获取失败处理），修改「控制消息协议」要求（新增建链成功后的目标释放消息），并修改「数据面转发」要求（目标连接生命周期、复用时不串流）。

## Impact

- 代码：`src/main/java/com/rex/proxy/websocket/` 下的 `PooledWebSocketConnector`、`WebSocketChannelPoolManager`、`PooledWsClientInitializer`、`WsClientHandler`、`WsProxyControlHandler`；删除 `IdleWebSocketHandler` 与无调用方的 `WsClientInitializer`；入站侧 `HttpServerPathInterceptor`、`Socks5CommandRequestHandler` 的 acquire/release 调用签名需要调整；`WslLocal`、`WslServer` 的配置解析增加 `serverIdleSeconds`、`poolMaxConnections`、`poolIdleSeconds`。
- 协议：控制消息增加 `request/disconnect`（建链成功后释放目标连接），子协议仍为 `proxy2`；旧服务端会忽略该消息并依赖隐式兜底，新旧版本可独立升级。
- 配置与文档：`README.md` 需要补充 `serverIdleSeconds`、`poolMaxConnections`、`poolIdleSeconds` 三个配置项，以及 `disconnect` 的兼容行为；`dist/*.properties` 示例可能需要同步。
- 测试：`ConnectionPoolIntegrationTest`（其中 `testIdleHandlerCleanupOnRelease` 固化了当前错误行为）、`WebSocketChannelPoolManagerTest`、`WsClientHandlerPooledTest` 需要重写或补充用例。
- 观测：按 `observability` 规范，复用、归还、排队、关闭、回收等关键事件需在 `INFO` 级别可读，异常不产生误导性 `WARN`。
