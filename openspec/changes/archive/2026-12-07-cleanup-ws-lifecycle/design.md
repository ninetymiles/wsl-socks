# Design

## Context

`WslLocal` / `WslServer` 在构造时创建 boss/worker 两个 `NioEventLoopGroup`，`stop()` 只关闭监听 channel。已接入的 child channel 与 group 线程不释放；测试中反复 start/stop 会累积线程。`echo` 仍保留在生产控制 handler；常量与死代码散落。HTTP 入站的 `request.retain()` 泄漏已由 `fix-http-request-refcount-leak` 归档修复，本变更只保留 G20 的 407 后 `return`。

## Goals / Non-Goals

**Goals:** stop 释放监听、child、目标/WS 连接与 EventLoopGroup；stop 幂等、可重启；移除生产 `echo`；统一常量、删除死代码；修正 HTTP 认证失败路径。
**Non-Goals:** 不把连接池改为实例级（G8 另立变更）；不改变正常运行时行为。

## Decisions

### D1. 用 ChannelGroup 跟踪 child 并优雅关闭 group

- 在 `start()` 为 listener 的 child channel 注册 `ChannelGroup`（或使用 `ChannelInitializer` 统一加入）。
- `stop()` 顺序：
  1. 关闭监听 channel，停止接受新连接。
  2. 关闭 child channel（含 WS 与目标连接）。
  3. 本地端关闭连接池（保持现有全局池行为；多实例问题见 G8）。
  4. 异步 `shutdownGracefully()` boss/worker group，并等待完成。
- `stop()` 使用 `AtomicBoolean` 保证幂等；group 关闭后置空。
- `start()` 在 group 为空时重新创建 boss/worker；保证 stop → start 可重入。
- 不在 event loop 线程内同步等待 group 关闭，避免死锁；用异步关闭 + 完成回调。

### D2. 移除生产 `echo`

- `WsProxyControlHandler` 只保留授权、`connect`、`disconnect`；删除 `echo` 分支。
- 现有依赖 echo 的测试改为：
  - 使用测试专用 `EchoControlHandler` 注入，或
  - 使用 MockWebServer/假 WS 服务端完成握手探测。
- `echo` 不作为文档化能力，移除不改变用户契约。

### D3. 统一常量与删除死代码

- 新增 `WsProxyProtocol`：`SUB_PROTOCOL`、`FRAME_LIMIT`、`MAX_FRAME_PAYLOAD`、控制超时等。
- 替换 `WsServerPathInterceptor`、`PooledWsClientInitializer`、`WsProxyRawToWs` 中的重复值。
- 删除 `WslConfig`、`Wsl.Configuration`、`Wsl.mConfig`、`WslLocal.mHttpChannelFuture`；确认无编译引用后移除。

### D4. HTTP 认证失败立即返回

`HttpServerPathInterceptor` 在写 407 后 `return`，不再执行后续的目标解析与 Bootstrap；确保不产生目标连接。请求 refCnt 泄漏已由 `fix-http-request-refcount-leak` 修复，本变更不重复处理。

### D5. 与 `enforce-ws-tunnel-isolation` 的关系

- 无逻辑依赖：本变更改 stop/restart、`echo`、常量与 G20；`enforce` 改数据面复用顺序。
- 共享 `WsProxyControlHandler`：本变更删 `echo`/替换常量，`enforce` 改 `closeTarget`/`handleConnect`；建议 `enforce` 先落，或串行提交，避免同一文件并行冲突。
- `stop()` 会关闭目标/WS 与 EventLoopGroup；stop/restart 测试需覆盖“有活动隧道/在途清理 future”的场景，避免 `handleConnect` 等待链在 shutdown 时卡住。

## Risks / Trade-offs

- [stop 关闭连接池影响同 JVM 其他本地实例] → 当前池是单例（G8）；本变更不改变该限制，文档标注。
- [在 event loop 内调用 stop] → 使用异步关闭，避免阻塞 event loop。
- [移除 echo 导致测试改动] → 提供测试专用 handler；不影响生产。
- [stop/start 重建 group] → 需要确保配置、池、监听地址在重启时重新初始化；用集成测试覆盖。

## Migration Plan

1. 先实现 ChannelGroup + 幂等 stop/restart，保持现有行为不变。
2. 再移除 echo、统一常量、删除死代码、修正 HTTP return。
3. 回归：重复 stop、stop 后 start、活动隧道关闭、HTTP 407 不建目标、测试套件适配。
