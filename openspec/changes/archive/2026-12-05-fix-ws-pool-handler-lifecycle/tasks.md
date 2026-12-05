# Tasks

## 1. 服务端目标连接生命周期

- [x] 1.1 在 `WsProxyControlHandler` 用 channel attribute 保存当前目标 `Channel`，并增加每连接自增的 generation；`channelInactive` 时关闭当前目标。新增 `WsProxyControlHandlerTest`，验证“建链成功后关闭 WS，目标 socket 被关闭”。
- [x] 1.2 同一 WS 收到新的 `connect` 时，先关闭旧目标并移除目标侧 `WsProxyRawToWs` 与 WS 侧 `WsProxyWsToRaw`，再建链。测试验证“第二次 connect 后旧目标 socket 关闭，新目标可收发”。
- [x] 1.3 新增 `request/disconnect` 分支：关闭当前目标、清理两侧 handler、保留授权状态与 WS；无目标时幂等忽略。测试验证“disconnect 后目标 socket 关闭，同一 WS 可再次建链”。
- [x] 1.4 修复 connect future 在 WS 已关闭时仍保留目标的泄漏：future 完成时比对 generation 与 WS 活跃状态，过期则关闭刚连上的目标且不回 `success`。测试验证“连接过程中关闭 WS，不产生遗留目标连接”。
- [x] 1.5 `WsServerInitializer` 的空闲关闭改为读取 `serverIdleSeconds`（默认 3600，0 表示关闭），并在 `WslServer` 配置中解析该字段。测试用 `serverIdleSeconds=1` 验证空闲 WS 在约 1 秒后被关闭；用 0 验证不会被空闲关闭。

## 2. 客户端通道生命周期

- [x] 2.1 `PooledWsClientInitializer` 在握手完成时完成 ready promise（存 channel attribute），并保持控制 codec 只添加一次。测试验证“acquire 返回的通道已完成握手且可立即发送控制消息”。
- [x] 2.2 `PooledWebSocketConnector` 删除 `addLast("controlCodec", ...)`；隧道级 handler 只在 ready 之后装配，装配失败时上报 `REMOTE_FAILED` 并关闭通道（try/catch 处用英文注释说明为何是异步边界）。测试验证“复用连接再次建链成功，不再出现重复 handler 错误”。
- [x] 2.3 归还时以 `WsProxyControlCodec` 的 context 为边界，删除其后的全部 handler；删除后校验边界之后为空、通道 active、无未读数据，不满足则关闭而不是归还。测试验证“acquire → release → acquire 同一通道可再次建链；释放不可用通道后池会新建连接”。
- [x] 2.4 删除 `IdleWebSocketHandler` 及其测试 `IdleWebSocketHandlerTest`，空闲回收由池租约承担。验证 `./gradlew build` 通过且无残留引用。
- [x] 2.5 删除无调用方的 `WsClientInitializer`。验证 `./gradlew build` 通过且无残留引用。

## 3. 全局 FixedChannelPool

- [x] 3.1 在 `WslLocal.Configuration` 增加 `poolMaxConnections`、`poolIdleSeconds`，在 `WslServer.Configuration` 增加 `serverIdleSeconds` 并完成属性解析；启动时校验 `serverIdleSeconds=0` 或大于 `poolIdleSeconds`。测试验证“三个配置项可从 properties 读取，非法组合被拒绝或告警”。
- [x] 3.2 `WebSocketChannelPoolManager` 改为单个 `FixedChannelPool`（`AcquireTimeoutAction.FAIL`、常量 `POOL_MAX_PENDING_ACQUIRES` 与 `POOL_ACQUIRE_TIMEOUT_MILLIS`），删除按目标分池与 pool key；`acquire()`/`release()` 去掉目标参数。测试验证“不同目标复用同一条通道”。
- [x] 3.3 池的创建与关闭由 `WslLocal.start()` / `stop()` 负责，池的 event loop 来自 `WslLocal` 的 worker group，不再取第一个请求的 event loop。测试验证“start/stop 后池被关闭，重复启动不泄漏”。
- [x] 3.4 实现池租约：归还时记录时间戳并启动 `poolIdleSeconds` 计时，acquire 时取消；到期关闭通道并释放容量。测试用 `poolIdleSeconds=1` 验证“归还 1 秒后连接被关闭，下一次 acquire 得到新通道”。
- [x] 3.5 验证容量与排队：`poolMaxConnections=1` 时第二个 acquire 进入等待，release 后获得；超过 `POOL_ACQUIRE_TIMEOUT_MILLIS` 返回失败。测试覆盖等待成功与超时失败两条路径。
- [x] 3.6 调整 `HttpServerPathInterceptor`、`Socks5CommandRequestHandler` 的 acquire 调用签名。验证 `./gradlew test --tests '*HttpServerPathInterceptorTest' --tests '*Socks5CommandRequestHandlerTest'` 通过。
- [x] 3.7 重写 `WebSocketChannelPoolManagerTest`：删除 `testPoolKeyGeneration`、`testConcurrentAcquisition`、`testReleaseNullChannel`、`testPoolCreationForDifferentDestinations` 等无意义或旧契约用例，改为 3.2-3.5 的行为用例。验证 `./gradlew test --tests '*WebSocketChannelPoolManagerTest'` 通过。
- [x] 3.8 重写 `ConnectionPoolIntegrationTest`：删除反射用例 `testIdleHandlerCleanupOnRelease` 与旧契约用例 `testDifferentDestinationsUseDifferentConnections`，保留并改写复用用例。验证 `./gradlew test --tests '*ConnectionPoolIntegrationTest'` 通过。

## 4. 客户端建链与释放

- [x] 4.1 `WsClientHandler` 区分新建与复用：新建且启用 `proxyUid` 时按 hello → authorization → authorized → connect 发送；复用连接直接 connect；无认证的新建连接直接 connect，收到 hello 后不得重复发送。改写 `WsClientHandlerPooledTest` 覆盖这三条路径。
- [x] 4.2 本地 socket 关闭时，若隧道已建链成功，先写 `disconnect` 再归还；未建链成功则直接关闭整条 WS。测试验证“已建链关闭 → 服务端目标关闭且 WS 可复用；未建链关闭 → 通道不归还池”。
- [x] 4.3 增加常量 `CONNECT_RESPONSE_TIMEOUT_MILLIS`（10000）：发出 `connect` 后超时未收到 `success`/`failure` 时上报失败、关闭通道，并对复用通道重试一次。测试用一个只完成握手、不回控制消息的测试服务端验证超时与重试。
- [x] 4.4 移除 `wsChannel.closeFuture()` 上按 acquire 累积的监听，改为每次隧道只注册一个并在归还时解除（或改为通道级统一处理）。验证“连续复用多次后关闭 WS，只关闭当前隧道对应的本地连接”；同时确认 3.7 的复用用例通过。

## 5. 文档

- [x] 5.1 在 `README.md` 增加 `serverIdleSeconds`、`poolMaxConnections`、`poolIdleSeconds` 的说明，以及 `disconnect` 与 1.6 客户端的兼容行为和部署顺序。验证文档中的键名与代码读取的键名一致。
- [x] 5.2 在 `CHANGELOG.md` 的 1.7.0 条目补充连接池、`disconnect`、配置项与 1.6 兼容性说明。验证条目描述与实现行为一致。

## 6. 集成验证

- [x] 6.1 运行 `./gradlew build`，确认全部单元与集成测试通过。
- [x] 6.2 用 1.7 server + 1.6 client 做一次手工冒烟：普通网页请求成功；关闭 client 后服务端目标连接关闭；设置 `serverIdleSeconds=0` 后空闲隧道不被主动断开。

## Workflow follow-up

- 手动删除 `docs/websocket-connection-pooling.md`（由用户执行）。
- 发布顺序：服务端先行，客户端随后；有 1.7 client 后不回滚服务端，回滚时先回滚客户端。
- 评审通过后归档本变更。
