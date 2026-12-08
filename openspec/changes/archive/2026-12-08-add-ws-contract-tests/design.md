# Design

## Context

草案生成后，`add-ws-flow-control`、`enforce-ws-tunnel-isolation`、`cleanup-ws-lifecycle`、`keep-ws-on-connect-failure`、`harden-ws-handshake` 等变更已落地，测试基线随之变化：

- G1 关闭矩阵与 G6 复用隔离已经有契约级断言：`WsProxyControlHandlerTest.testTargetClosedSendsClosedEventAndKeepsWebSocket` 校验 `success` 与 `closed` 的 generation 一致且 WS 可复用；`testDisconnectDoesNotSendClosedEvent`、`testSecondConnectDoesNotSendClosedEvent` 校验不发 `closed`；`ConnectionPoolIntegrationTest.testTargetResidualDataDoesNotReachNextTunnel` / `testLocalResidualDataDoesNotReachNextTarget` 用标记字节在两个方向做了端到端隔离断言。
- 迟到 connect failure、ready 超时（单元级）、鉴权成功/拒绝、旧客户端兼容、acquire 超时、容量排队、空闲租约关闭、大帧与 raw/ws 转换均已有用例。
- 仍然缺少的是：握手失败客户端侧、非法控制消息（非法 JSON、`null`、未知 action）、池归还准入与空闲回收的可观察断言、非 ASCII 地址的 token 一致性、65535/65536 精确帧边界、client→server 大帧经本地池化隧道。
- 测试不稳定因素仍在：`WsProxyControlHandlerAuthTest` 真实连接 `www.example.com`、固定端口 1234/8007、多处 `Thread.sleep`、`WslLocalTest.testAuth` 修改全局 `Authenticator` 不恢复。

本变更只改测试与测试夹具，不改生产代码。

## Goals / Non-Goals

**Goals:**

- 用消息记录器与可控目标，在对外可观察边界补协议契约断言。
- 只补齐当前未覆盖的负向路径与边界。
- 消除外部网络依赖、固定端口与不必要的 sleep。

**Non-Goals:**

- 不重复建设已由前置变更覆盖的 G1/G6 序列用例。
- 不写白盒测试：不读取生产私有 `AttributeKey`、不依赖 pipeline handler 名称或顺序、不调用私有方法或包私有构造器、不为测试放宽生产可见性、不新增测试专用生产配置。
- 不断言规范未定义的行为（例如重复 `hello`）。
- 不测试规范未承诺的线程竞争或释放/获取交错时序。
- 不追求覆盖率数字；不改变生产 API 或测试框架选型。

## Decisions

### D1. 测试夹具形态与约束

默认策略：`EmbeddedChannel` 负责消息序列与状态机断言；真实 `localhost` + 临时端口只用于关闭、隔离、背压、TLS 这类依赖真实 TCP 行为的用例；握手失败用 `MockWebServer` 构造 404/非 101。

夹具复用现有资产：

- `EchoServer` 已支持 `ChildListener`，在此基础上扩展“主动关闭、关闭前写标记、延迟响应”。
- `WsProxyControlHandlerBarrierTest` / `WsProxyControlHandlerGenerationTest` 的 `EmbeddedChannel` + `runPendingTasks()` 手动驱动模式，抽取为共享夹具。
- `X509TrustAllManager`、`AllowAllHostnameVerifier`、`MockWebServer` 继续复用。

夹具必须遵守以下约束：

- 只观察 WS 文本/二进制帧、SOCKS/HTTP 客户端行为、池 `acquire`/`release` 的可观察结果。
- 禁止读取或复制生产私有 `AttributeKey`（如 `ws.target`、`ws.generation`、`ws.authorized`、`ws.pool.lease`），禁止依赖 pipeline handler 名称或顺序，禁止调用私有方法或包私有构造器。
- 共享夹具放在 `src/test/java`；若需要与生产同包访问，则留在被测包内，不为此放宽生产可见性。
- 命名与风格遵循 `AGENTS.md`：类名 `UpperCamelCase`、实例成员 `m` 前缀、常量 `UPPER_SNAKE_CASE`、4 空格缩进、注释用英文。
- 不手写完整的 fake WebSocket 服务端；控制消息正向路径用真实 `WslServer`，握手失败用 `MockWebServer`。

### D2. 覆盖矩阵（只列新增）

| 契约路径 | 现有覆盖（不新增） | 本变更新增 |
|---|---|---|
| 握手失败（404/非 101） | 子协议拒绝（`WsServerPathInterceptorTest`）、TLS 失败不降级（`PooledWsClientInitializerTest`） | 客户端在 SOCKS/HTTP 边界收到失败而非挂起 |
| 非法控制消息 | 未知 type、未知字段（`WsProxyControlCodecTest`） | 非法 JSON、`null`、未知 action；不含规范未定义的重复 `hello` |
| 池归还准入 | 空闲租约关闭、autoRead 恢复（`WebSocketChannelPoolManagerTest`） | 构造不可复用连接后 `release`：连接被关闭、容量释放、下次 `acquire` 得到新连接 |
| 空闲回收与获取 | `poolIdleSeconds` 配置与空闲关闭 | 截止前 `acquire` 后，连接越过原截止点仍可用 |
| 非 ASCII 主机名 | 无 | 客户端与服务端对同一非 ASCII 地址的 UTF-8 token 计算结果一致 |
| 数据面边界 | 大帧、两个方向的大块数据（`WslServerTest.testProxyLargeFrame`、`WslLocalTest.testSocksProxyLargeData`、raw/ws 转换） | 65535/65536 单帧拆分边界；client→server 大帧经本地池化隧道 |

G1/G6 的关闭矩阵与复用隔离已由现有用例完整覆盖，本变更不新增同类用例；如后续发现断言缺口，只在原用例上补充，不新建测试类。

### D3. 去抖动

- 删除 `WsProxyControlHandlerAuthTest` 中真实连接 `www.example.com` 的用例目标，改用 `EchoServer` 或临时端口。`ControlAuthBuilderTest` 里的同名地址只是 token 字段，不产生网络访问，不需要改。
- 固定端口 1234/8007 改为 `bind(0)` 后读取实际端口；涉及 `WslLocalTest`、`WslServerTest`。
- `Thread.sleep` 改为 latch/future/事件驱动等待，设置合理超时。
- 全局 `Authenticator.setDefault` 在 `@After` 中恢复；项目使用 JUnit 4.13.1，不使用 JUnit 5 的 `@AfterEach`。

## Risks / Trade-offs

- [白盒化] → 夹具与用例只依赖公开接口；评审时检查是否引用私有 `AttributeKey`、pipeline 顺序、私有方法或包私有构造器。
- [过度测试] → 覆盖矩阵只保留规范场景；重复覆盖、未定义行为与并发时序用例不写。
- [授权超时的测试成本] → `WsChannelAuthenticator` 超时默认 10 秒且构造器包私有，单元级已有覆盖；本变更不做端到端 10 秒等待，避免慢测与白盒注入。
- [EmbeddedChannel 与真实 Netty 行为差异] → 默认用 `EmbeddedChannel` 做消息序列与状态机；关闭、隔离、背压、TLS 用真实 localhost。
- [测试夹具本身的复杂度] → 先抽取 Barrier/Generation 已有模式，再逐步扩展；夹具放 `src/test/java`，不进入生产包。
- [已有测试改造范围] → 先新增，不删除；确认新用例可替代后再清理旧用例。
- [主规格测试表滞后] → `openspec/specs/wsl-proxy/design.md` 的 Test Coverage 段仍描述草案生成前的状态，归档本变更时一并同步。

## Migration Plan

1. 按约束抽取共享夹具与消息记录器。
2. 补齐握手失败、非法控制消息、池归还准入与空闲回收、非 ASCII token 一致性、65535 边界与缺失方向。
3. 改造依赖外部网络、固定端口、sleep 的旧用例。
4. CI 中重复运行 3 次确认无抖动，并复核新增用例只依赖公开接口。
