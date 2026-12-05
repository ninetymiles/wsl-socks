# Design

## Context

动机与现象见 [proposal.md](./proposal.md) 的 Why；行为契约见 [specs/wsl-proxy/spec.md](./specs/wsl-proxy/spec.md)。

当前实现的关键事实（Netty 4.1.124）：

- `SimpleChannelPool` 没有通道复位能力，也不提供容量上限：`release()` 只做健康检查后入队；空闲队列为空时 `acquire()` 会新建通道，且没有任何计数限制。
- acquire future 在 TCP connect 成功时完成（`fulfillConnectPromise` 先 `trySuccess` 再 `fireChannelActive`），而 WebSocket 握手在 `channelActive` 之后才发起。本地回环连接常常同步完成，掩盖了这个时序问题。
- `WsProxyControlCodec` 同时被 `PooledWsClientInitializer`（握手完成时）和 `PooledWebSocketConnector`（每次 acquire）添加，归还时都不移除。
- 服务端 `WsProxyControlHandler` 用 `WsProxyWsToRaw` 是否存在于管线来隐式表示“当前目标”，不持有目标 `Channel` 引用，也没有在 WS 关闭时关闭它。
- 数据面是裸的 `BinaryWebSocketFrame` 字节流，没有帧内边界或 EOF 标记；控制面是 `TextWebSocketFrame` 上的 JSON。

## Goals / Non-Goals

**Goals:**

- 同一池化连接可以反复 acquire/release，不再出现 handler 重复注册。
- 隧道池只有一个，按请求繁忙程度伸缩，达到容量上限后请求排队等待，空闲 900 秒回收。
- acquire 返回的通道一定处于“已握手、协议栈完整、无上一隧道残留”的可建链状态。
- 归还、释放、失败、排队超时四条路径都不会留下既未入池也未关闭的通道。
- 服务端目标连接随隧道释放或 WS 关闭而结束，旧目标数据不会进入新隧道。

**Non-Goals:**

- 不引入多路复用（一条 WS 同时承载多个目标）。一条池化连接同一时刻仍只服务一个目标。
- 不改变控制消息协议、WebSocket 子协议、认证方式、TLS 与帧拆分规则。
- 不改变 SOCKS5/HTTP 入站协议与对外失败响应码。
- 不在 hello 中引入能力协商字段。部署约束采用方案 A：单 server、少量可控节点，靠“服务端先行、升级客户端后不回滚服务端”的升级顺序保证兼容。

## Decisions

### D1. Handler 按“协议级 / 隧道级”两层归属

- 协议级（随通道创建一次，存活到通道关闭）：TLS、HTTP codec、`WebSocketClientProtocolHandler`、`WsProxyControlCodec`。
- 隧道级（每次 acquire 添加、release 移除）：`stateHandler`、`WsClientHandler`、`WsProxyWsToRaw`。

落实方式：删除 `PooledWebSocketConnector` 中的 `addLast("controlCodec", ...)`，控制 codec 只由 `PooledWsClientInitializer` 在握手完成时添加一次。`IdleWebSocketHandler` 不再挂在通道上，改由池按租约计时（见 D2）。同时删除已无调用方的 `WsClientInitializer`，避免两套握手/授权逻辑并存。

备选方案：每次归还时把所有 handler 都拆掉、acquire 时重建。否决原因：会丢掉 WS 协议状态（`WebSocketClientProtocolHandler` 内部状态与 `ws-decoder`/`ws-encoder` 位置），重建成本高且更易错。

### D2. 单一全局 `FixedChannelPool` + 租约计时

- 用 Netty `FixedChannelPool` 替换按目标 `host:port` 建立的多个 `SimpleChannelPool`：`maxConnections` 为总容量，`maxPendingAcquires` 为等待队列上限，`acquireTimeoutMillis` 为排队超时。池满时 `acquire()` 自动排队，连接归还时把连接交给等待最久的请求，正好对应“不再新建、等待旧连接空闲”。
- 池 key 概念删除：所有连接都指向 `config.proxyUri` 的服务端地址，目标地址只出现在 `connect` 控制消息里。
- 空闲回收改为池内租约：归还时记录时间戳并启动 900 秒计时；被 acquire 时取消计时。到期仍未取用则关闭通道，`FixedChannelPool` 会感知关闭并释放容量。不再依赖通道上的 `IdleWebSocketHandler`。
- 池相关配置只新增 2 个：`poolMaxConnections=32`、`poolIdleSeconds=900`；`POOL_MAX_PENDING_ACQUIRES=100`、`POOL_ACQUIRE_TIMEOUT_MILLIS=10000` 作为常量，不暴露配置。

备选方案：保留按目标分池并在外层自己做全局信号量和等待队列。否决原因：要重新实现一遍排队与超时，且容量、等待队列、关闭回收分散在两层，`FixedChannelPool` 已经覆盖。

### D3. acquire 必须等到 WebSocket 握手完成

`PooledWsClientInitializer` 在握手完成时完成一个存于通道 `Attribute` 的 promise；池的 acquire 成功后再等这个 promise，两者都成功才向调用方完成。这样：

- 消除“connect 完成早于握手”的时序依赖（本地能跑、远程可能写出裸帧）。
- 保证 acquire 回调里添加 `WsClientHandler` 并立即发送 `connect` 时，`ws-encoder` 与 `WsProxyControlCodec` 一定已在正确位置。
- 新建通道与复用通道的返回路径统一。

备选方案：把 `WsClientHandler` 的发送动作推迟到握手完成事件里。否决原因：需要把握手事件跨层传递到 connector，且复用路径不触发握手事件，分支更多。

### D4. 装配失败与排队超时都要显式收尾

- 装配 handler 的整段逻辑包在 try/catch 中；失败时对入站上报 `REMOTE_FAILED` 并关闭通道。`FixedChannelPool` 会感知关闭并释放容量，不会像 `SimpleChannelPool` 那样留下“已获取但没人用”的通道。
- 排队超时使用常量 `POOL_ACQUIRE_TIMEOUT_MILLIS`；超时对入站上报 `REMOTE_FAILED` 并按协议回复失败响应。
- 迟到的 acquire 成功（超时后连接才可用）在回调里直接关闭或归还，避免多占一条容量。
- 新增常量 `CONNECT_RESPONSE_TIMEOUT_MILLIS`（10000）：发出 `connect` 后超过该时间未收到 `success`/`failure` 时，上报失败、关闭该通道；对复用通道可重试一次新连接。这条超时不可由 acquire 超时代替——acquire 只覆盖“拿到通道”，不覆盖“服务端回复建链结果”。

### D5. 以控制 codec 为边界清理 handler

协议栈固定为：`WebSocketClientProtocolHandler`（内部含 `ws-decoder`/`ws-encoder`）→ `WsProxyControlCodec` → 隧道级 handler。控制 codec 在握手完成时添加且只存在一个，因此把它当作边界：

- 释放时取 `pipeline.context(WsProxyControlCodec.class)`，从尾部向前删除它之后的所有 handler；这样不需要知道隧道级 handler 的类名或名字。
- 删除后校验：codec 之后不再有 handler、通道 `isActive()`、没有残留的未处理入站数据；任一不满足就关闭通道，不调用 `release()`。
- 取不到 codec（握手未完成）说明这条通道不满足入池条件，直接关闭。
- 备选方案一：新增一个空的“基线 handler”作为哨兵。否决原因：多一个实体，且需要额外的插入约定，收益与“用 codec 作边界”相同。
- 备选方案二：用 `Attribute` 记录每次 acquire 添加的 handler 列表并逐个移除。否决原因：异常路径下记录会与真实管线漂移，边界清理能自愈。

### D6. 显式 `disconnect` + 隐式兜底

控制协议新增客户端到服务端的 `{"type":"request","action":"disconnect"}`，无回执、不带地址与端口。适用范围限定为**隧道建链成功之后**：

- 客户端在 `localCtx` 关闭时，先向 WS 写入 `disconnect`，写入完成后把连接归还池中；若写入失败或通道已不 active，直接关闭连接、不入池。
- 若本地连接在 `response/success` 之前关闭，客户端不发送 `disconnect`，直接关闭整条 WS。这样服务端不需要处理“取消进行中的 connect”的协议状态，代价是偶发丢失一条可复用连接。
- 顺序保证：同一条 WS 的所有写都排在该通道的事件循环上，`disconnect` 的提交早于归还，后续 acquire 发出的 `connect` 必然排在其后，服务端按序处理即可。

服务端把“目标结束”收敛为四个入口：

1. 收到 `disconnect`：关闭当前目标连接，移除目标侧 `WsProxyRawToWs` 与 WS 侧 `WsProxyWsToRaw`，保留 `authorized` 状态与 WS 本身；当前无目标时幂等忽略。
2. 收到新的 `connect`：若仍有当前目标，先按上一条清理，再建链（覆盖旧客户端未发 `disconnect` 的情况）。
3. WebSocket `channelInactive`：关闭当前目标连接。
4. 目标连接空闲超时：目标通道挂 `IdleStateHandler(allIdle=900s)`，超时关闭目标，WS 隧道保留（兜底）。

服务端用每连接自增的 generation 标记当前建链请求：`disconnect` 与 `channelInactive` 会作废当前 generation；connect future 完成时比对 generation 与 WS 活跃状态，过期则关闭刚连上的目标且不回复 `success`。这样既不需要在协议里携带 tunnel id，也避免“disconnect 后旧 connect 才完成”把目标重新挂上去。

客户端侧保留“`success` 之前的二进制帧会被丢弃”的既有特性（新隧道的 `WsProxyWsToRaw` 只在 success 后挂载），作为旧服务端或 `disconnect` 丢失时的串流兜底。

兼容性：旧服务端收到未知 `action` 只走 `WARN` 分支并继续，隐式入口 2/3/4 仍然生效；旧客户端连新服务端则依赖入口 2/3/4。因此不提升子协议版本，也不标记 BREAKING。

### D7. 服务端目标连接显式引用

用通道 `Attribute` 保存当前目标 `Channel`（而不是靠 `WsProxyWsToRaw` 是否在管线里推断）。建链、复用清理、WS 关闭、目标空闲超时都以该引用为准，清理时两侧 handler 一并移除。这样“四类通道”（本地、客户端 WS、服务端 WS、目标）的关闭关系闭合。

### D8. 日志与可观测

复用、归还、排队、超时、关闭、回收在 `INFO` 记录一次关键事件（含目标地址；池身份不再按目标区分），失败路径 `WARN` 单行并带异常类名，堆栈留在 `DEBUG`。归还成功的连接不再打印“No pool found ... closing channel”，符合 `observability` 规范中“正常关闭不产生 WARN”。

### D9. 新建池化连接必须完成 hello/授权

- 复用连接：服务端已保存 `authorized` 状态，客户端直接发送 `connect`，不重复 hello/授权。
- 新建连接：客户端等 `hello`，`proxyUid` 非空时发送 `authorization` 并等 `authorized` 后才发送 `connect`；与 1.6 客户端的流程一致，服务端无需新增分支。
- 现状缺陷：`PooledWebSocketConnector` 对新建通道同样以 `isPooled=true` 直接发 `connect` 且不带 token，`proxyUid` 非空时会被服务端 `reject` 并关闭；`WsClientHandlerPooledTest` 只断言“立即发 connect”，没有覆盖服务端校验。
- 实现方式：把“WS 握手完成 + 授权完成”合并为 D3 的同一个 ready promise；`acquire` 只有在 ready 之后才返回可建链通道。通道上用 attribute 记录“已授权”，复用路径直接命中。

### D10. 服务端 WS 空闲关闭改为 `serverIdleSeconds`，默认 3600

现状里唯一的 WS 空闲关闭在服务端：`WsServerInitializer` 对每条**入站 WS（server<->client）通道**加 `IdleStateHandler(0, 0, 900)`，allIdle（读写都没有）900 秒后 `ctx.close()`。它和“3600 兜底”是**同一个开关的两种默认值建议**，不是两个机制；最终定为：

- 配置项 `serverIdleSeconds`，默认 `3600`（1.7 的新行为）：孤儿 WS 最多 1 小时后回收；1.6 客户端空闲超过 1 小时的长连接会被断开。
- 设为 `0` 即关闭，可完全恢复 1.6 的“不主动断开空闲隧道”行为，供切换到 1.6 客户端出现问题时回退。
- 启用时必须**大于**客户端池租约 `poolIdleSeconds`（900），否则服务端会把客户端还以为可用的通道关掉，复用瞬间出现写失败/等响应超时；3600 满足该约束。
- 兜底链：客户端池租约 900 秒回收健康客户端的空闲连接；目标空闲 900 秒回收孤立目标；无 FIN 的孤儿 WS 由本项 1 小时后回收，`SO_KEEPALIVE`（[WslServer](../../../src/main/java/com/rex/proxy/WslServer.java)）作为最后一道。
- 需要修正的关联行为：客户端补 `CONNECT_RESPONSE_TIMEOUT_MILLIS`（见 D4），避免复用一条半死连接时无限等待。

## Risks / Trade-offs

- 边界清理依赖“所有隧道级 handler 都加在控制 codec 之后”这一约定；若未来有人在 codec 之前插入 handler，会漏清理 → 隧道级 handler 只在 `PooledWebSocketConnector` 的装配方法中集中添加；归还时若 codec 之后仍有残留，直接关闭通道而不是带病入池。
- 旧服务端收到 `disconnect` 会打一条未知消息 `WARN` 并继续，目标连接退回“下次 connect 或空闲超时”才结束 → 可接受；在 README/CHANGELOG 说明混跑行为，并建议服务端先行升级。
- 建链成功前本地连接关闭时，客户端选择直接关闭整条 WS 而不发 `disconnect` → 会偶发丢失一条可复用连接，换取服务端不必实现“取消进行中 connect”的复杂状态；该场景在建链超时或用户快速取消时才会出现。
- 服务端 generation 状态机是新增复杂度：`disconnect`、`channelInactive`、connect future 完成三者存在交错 → 用单连接自增 generation + 只在事件循环内读写，并在 future 完成时比对；需要针对交错顺序补测试。
- 在途帧残余窗口：`disconnect` 与旧目标最后几帧在同一通道上的顺序由服务端保证，但客户端 `success` 之前仍可能收到旧帧 → 客户端丢弃 `success` 前的二进制帧兜底；残余窗口在单帧级别。
- 全局池引入跨目标排队：一条慢速长连接会占住容量，高并发时请求可能在队列中等待 → 通过 `poolMaxConnections` 调大容量、`POOL_ACQUIRE_TIMEOUT_MILLIS` 快速失败来缓解；不再按目标隔离是有意为之。
- 默认 3600 意味着 1.6 client 的空闲长连接（如 SSH）超过 1 小时会被服务端断开，与 1.6 行为不同 → 在 README/CHANGELOG 说明；需要严格兼容时把 `serverIdleSeconds` 设为 0。
- 半死连接仍可能被复用：服务端要 1 小时后才回收，其间客户端可能拿到 → 用 `CONNECT_RESPONSE_TIMEOUT_MILLIS`（D4）超时关闭并重试一次；`serverIdleSeconds` 必须大于 `poolIdleSeconds`，由启动时的配置校验或日志提示保证。
- 闲置回收从 `IdleStateHandler` 改为池租约：被 acquire 的连接不再受 900 秒限制，长连接不会中途被误关 → 语义更符合“池中闲置才回收”，但需要池自己维护计时任务，异常路径要保证取消/触发对称。
- 测试改动会移除 `testIdleHandlerCleanupOnRelease` 的现有断言（该断言固化了错误行为）→ 改为“归还后连接可再次复用、池租约计时生效”。

## Migration Plan

1. 服务端先发布：`disconnect` 处理、generation 状态机、目标连接生命周期闭合、`serverIdleSeconds` 默认 3600；旧客户端的协议与建链行为不变，空闲超过 1 小时的长连接会被断开。
2. 客户端随后发布：全局 `FixedChannelPool`、handler 归属调整、acquire 等待握手与授权、归还前发送 `disconnect`、边界清理校验、`CONNECT_RESPONSE_TIMEOUT_MILLIS`（常量）、新增 3 个配置默认值、删除 `WsClientInitializer`。
3. 回滚顺序：客户端先回滚到 1.6，再回滚服务端。契约保持 `proxy2`，无数据格式迁移；回滚客户端后 `disconnect` 不再发送，目标连接退回空闲超时兜底。

## 兼容性矩阵

| client \ server | 1.6.x server | 1.7.x server |
|---|---|---|
| 1.6.x client | 现状 | **必须可用**（本次硬约束）：握手仍为 `proxy2`，hello 与逐请求 token 校验不变；客户端只发一次 `connect`、不发 `disconnect`；服务端 `channelInactive` 关闭目标属于修复 |
| 1.7.x client | 不支持复用：1.6 server 在同一 WS 上再次 `connect` 会叠加 `WsProxyWsToRaw`、不清理旧目标，也不认识 `disconnect` | 目标组合 |

1.7 client 连 1.6 server 时，`disconnect` 会走旧服务端的“未知消息”分支只打 `WARN`，不会中断隧道，但复用会出问题。**已采纳方案 A（不引入 hello 能力标记）**：部署约束为“server 先行，客户端升级后不回滚服务端”；若必须回滚，先回滚客户端到 1.6，再回滚服务端。备选方案 B（hello 携带 `capabilities`，客户端在旧服务端上自动降级为一请求一连接）因节点少、可完全控制升级顺序而不采纳，记录在此供以后需要多站点混跑时参考。

1.6 兼容性：1.7 server 的 WS 空闲关闭默认 3600 秒（见 D10），旧客户端空闲超过 1 小时的隧道会被断开；需要严格保持旧行为时把 `serverIdleSeconds` 设为 0。

## Open Questions

无。容量、排队、超时与 `serverIdleSeconds` 的默认值已在 D2/D4/D10 确定，可在实现阶段按压测结果调整默认值而不改变规格。
