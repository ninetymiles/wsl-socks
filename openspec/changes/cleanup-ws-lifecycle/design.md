# Design

## Context

`WslLocal` / `WslServer` 在构造时创建 boss/worker 两个 `NioEventLoopGroup`，`stop()` 只关闭监听 channel。已接入的 child channel 与 group 线程不释放；测试中反复 start/stop 会累积线程。`echo` 仍保留在生产控制 handler；常量与死代码散落。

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

`HttpServerPathInterceptor` 在写 407 后 `return`，不再执行后续的目标解析与 Bootstrap；确保不产生目标连接与未释放的 retained request。

## Risks / Trade-offs

- [stop 关闭连接池影响同 JVM 其他本地实例] → 当前池是单例（G8）；本变更不改变该限制，文档标注。
- [在 event loop 内调用 stop] → 使用异步关闭，避免阻塞 event loop。
- [移除 echo 导致测试改动] → 提供测试专用 handler；不影响生产。
- [stop/start 重建 group] → 需要确保配置、池、监听地址在重启时重新初始化；用集成测试覆盖。

## Migration Plan

1. 先实现 ChannelGroup + 幂等 stop/restart，保持现有行为不变。
2. 再移除 echo、统一常量、删除死代码、修正 HTTP return。
3. 回归：重复 stop、stop 后 start、活动隧道关闭、HTTP 407 不建目标、测试套件适配。
