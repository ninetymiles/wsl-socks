# Tasks

## 0. 现状基线（已覆盖，不重复建设）

- 目标关闭、`closed`、generation 一致、关闭后复用：`WsProxyControlHandlerTest.testTargetClosedSendsClosedEventAndKeepsWebSocket`、`WsProxyControlHandlerIdleTest`、`ConnectionPoolIntegrationTest.testTargetClosedPropagatesEofAndKeepsPooledConnection`
- G6 复用隔离两方向：`ConnectionPoolIntegrationTest.testTargetResidualDataDoesNotReachNextTunnel` / `testLocalResidualDataDoesNotReachNextTarget`、`WsProxyControlHandlerBarrierTest`
- 迟到 connect failure、generation 丢弃：`WsProxyControlHandlerGenerationTest`
- 鉴权成功/拒绝、ready 超时（单元级）、旧客户端兼容：`WsProxyControlHandlerAuthTest`、`WsChannelAuthenticatorTest`、`WsClientHandlerPooledTest`
- 池 acquire 超时、容量排队、空闲租约关闭、autoRead 恢复：`WebSocketChannelPoolManagerTest`
- 大帧、raw/ws 转换：`WslServerTest.testProxyLargeFrame`、`WslLocalTest.testSocksProxyLargeData`、`WsProxyRawToWsTest`、`WsProxyWsToRawTest`
- 子协议拒绝、TLS 失败不降级、未知控制消息：`WsServerPathInterceptorTest`、`PooledWsClientInitializerTest`、`WsProxyControlCodecTest`

## 1. 测试夹具（只依赖公开接口）

- [x] 1.1 从 `WsProxyControlHandlerTest` 的内联 Client 抽取 `RecordingWebSocketClient`，只记录 WS 文本/二进制帧；不读取私有 `AttributeKey`、不依赖 pipeline handler 名称或顺序
- [x] 1.2 扩展 `EchoServer` 的可控目标能力（主动关闭、关闭前写标记、延迟响应）；握手失败用 `MockWebServer`，不手写完整 fake WebSocket 服务端
- [x] 1.3 新增临时端口绑定辅助；超时与池行为只通过公开配置（`poolIdleSeconds`、`poolMaxConnections` 等）注入，不新增生产字段、不放宽生产可见性

## 2. 协议契约用例（只补缺口）

- [x] 2.1 握手失败客户端侧：`MockWebServer` 返回 404/非 101，断言 SOCKS/HTTP 客户端收到失败而非挂起（不断言内部事件或 handler 状态）
- [x] 2.2 非法控制消息：非法 JSON、`null`、未知 action；不含规范未定义的重复 `hello`
- [x] 2.3 池归还准入：构造不可复用连接后 `release`，断言连接被关闭、容量释放、下次 `acquire` 得到新连接；不逐分支断言私有实现
- [x] 2.4 空闲回收与获取：`poolIdleSeconds=1`，截止前 `acquire`，越过原截止点后断言连接仍可用；不读取租约 `AttributeKey`
- [x] 2.5 非 ASCII 地址：客户端与服务端对同一地址的 UTF-8 token 计算结果一致；不做端到端 DNS 建链
- [x] 2.6 数据面：65535/65536 单帧拆分边界；client→server 大帧经本地池化隧道

## 3. 去抖动

- [x] 3.1 移除 `WsProxyControlHandlerAuthTest` 中对 `www.example.com` 的真实连接
- [x] 3.2 固定端口 1234/8007 改为临时端口（`WslLocalTest`、`WslServerTest`）
- [x] 3.3 `Thread.sleep` 改为 latch/future 或带截止时间的轮询；全局 `Authenticator` 在 `@After` 恢复（JUnit 4）
- [x] 3.4 连续执行 `./gradlew test --rerun-tasks` 3 次确认稳定

## 4. 验证

- [x] 4.1 `./gradlew test` 通过
- [x] 4.2 `openspec validate --all --strict` 通过
- [x] 4.3 复核新增用例与夹具未引用私有 `AttributeKey`、pipeline 顺序、私有方法或包私有构造器
- [x] 4.4 归档时同步 `openspec/specs/wsl-proxy/design.md` 的 Test Coverage 段

## Workflow follow-up

- 4.4 依赖归档动作，本次实现不执行；归档时同步 `openspec/specs/wsl-proxy/design.md` 的 Test Coverage 段。
- 完成后归档变更并验证归档结果。
