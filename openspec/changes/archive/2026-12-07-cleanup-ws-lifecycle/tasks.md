# Tasks

## 1. 生命周期

- [x] 1.1 用 `ChannelGroup` 跟踪本地/服务端的 child channel；`stop()` 关闭监听、child、目标与 WS 连接
- [x] 1.2 `stop()` 异步关闭 boss/worker `EventLoopGroup` 并等待完成；用 `AtomicBoolean` 保证幂等；用重复 stop 测试覆盖
- [x] 1.3 `start()` 在 group 为空时重建，支持 stop → start；用 stop/restart 集成测试覆盖
- [x] 1.4 本地端 stop 时关闭连接池；记录与单例池（G8）的交互限制

## 2. 清理与修正

- [x] 2.1 移除生产 `WsProxyControlHandler` 的 `echo` 分支；为现有 echo 测试提供测试专用 handler 或假服务端
- [x] 2.2 新增 `WsProxyProtocol` 常量并替换重复的 `WS_SUBPROTOCOL`、65535/65536；用编译与测试验证
- [x] 2.3 删除 `WslConfig`、`Wsl.Configuration`、`Wsl.mConfig`、`WslLocal.mHttpChannelFuture`；用 `./gradlew build` 验证
- [x] 2.4 HTTP 认证失败写 407 后立即 `return`；用“认证失败不建立目标连接”的测试覆盖。HTTP refCnt 泄漏已由归档变更修复，本次只处理 407 后 return

## 3. 验证

- [x] 3.1 `./gradlew test` 与 `openspec validate --all --strict` 通过
- [x] 3.2 更新 `openspec/specs/wsl-proxy/design.md` 的 Known gaps（G15/G16/G19/G20）

## 4. 测试范围（评审补充）

### 4.1 已有覆盖，勿重复新增

- [x] 4.1.1 服务端 stop → start 已由 `WslServerTest.testStartStop` 覆盖，不再新增独立的 stop/restart 集成测试（对应 1.3）
- [x] 4.1.2 本地端 stop 关池 + 重启已由 `ConnectionPoolIntegrationTest.testLocalOwnsPoolLifecycle` 覆盖，不新增池生命周期测试（对应 1.4）

### 4.2 需要新增或增强

- [x] 4.2.1 增强 `WslServerTest.testStartStop`：活动 WS 在 stop 时关闭；连续 stop 不抛异常；group 进入终态（`isTerminated` 或 ChannelGroup 为空）
- [x] 4.2.2 `WslLocalTest` 新增 1 条：已建立的 SOCKS/HTTP 会话在 stop 后客户端读到 EOF；连续 stop 不抛异常；group 进入终态
- [x] 4.2.3 `HttpServerPathInterceptorTest` 新增 1 条（G20）：错误 `Proxy-Authorization` → 出站 407，目标端 `never onOpen`（约 500ms 观察窗口），`request.refCnt()==0`

### 4.3 需要适配（echo 移除）

- [x] 4.3.1 `WslServerTest.testWebsocket`：保留 `hello` 断言，去掉 echo 往返
- [x] 4.3.2 `WslServerTest.testSecuredWebsocket`：只验证握手，不复制 echo 往返
- [x] 4.3.3 `WebSocketChannelPoolManagerTest.testAcquireReturnsHandshakenChannel`：改用测试专用 handler，或退化为 pipeline codec + `hello` 断言
- [x] 4.3.4 测试中硬编码的子协议字符串改用 `WsProxyProtocol.SUB_PROTOCOL`

### 4.4 明确不新增（过度测试）

- 常量值断言（编译即验证，对应 2.2）
- 删除死代码的验证用例（`./gradlew build` 即可，对应 2.3）
- echo 被拒绝的负向测试
- 线程数量断言（改用 group / ChannelGroup 状态判定）
- 按 channel 类型逐个断言（target / pooled 关闭是 group shutdown 的连带结果）
- `WsProxyControlHandlerTest` 不受影响，不要修改（它使用 `EchoServer` 作为目标，不是 echo 控制动作）

### 4.5 删除

- [x] 4.5.1 删除已 `@Ignore` 且依赖真实 FQDN 的 `WslServerTest.testRealWebsocket`

### 4.6 实现前提（影响测试通过）

- [x] 4.6.1 `mBossGroup` / `mWorkerGroup` 改为可变字段；每次 `start()` 用新 group 重新 `pool.init(...)`，否则连接池绑定到已 shutdown 的旧 group
- [x] 4.6.2 测试保持串行执行，不引入 `maxParallelForks`（连接池为全局单例，属于 G8 范畴）

## Workflow follow-up

- 评审通过后实现；完成后归档变更并验证归档结果。
