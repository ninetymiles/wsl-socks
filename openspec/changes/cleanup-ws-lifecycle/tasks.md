# Tasks

## 1. 生命周期

- [ ] 1.1 用 `ChannelGroup` 跟踪本地/服务端的 child channel；`stop()` 关闭监听、child、目标与 WS 连接
- [ ] 1.2 `stop()` 异步关闭 boss/worker `EventLoopGroup` 并等待完成；用 `AtomicBoolean` 保证幂等；用重复 stop 测试覆盖
- [ ] 1.3 `start()` 在 group 为空时重建，支持 stop → start；用 stop/restart 集成测试覆盖
- [ ] 1.4 本地端 stop 时关闭连接池；记录与单例池（G8）的交互限制

## 2. 清理与修正

- [ ] 2.1 移除生产 `WsProxyControlHandler` 的 `echo` 分支；为现有 echo 测试提供测试专用 handler 或假服务端
- [ ] 2.2 新增 `WsProxyProtocol` 常量并替换重复的 `WS_SUBPROTOCOL`、65535/65536；用编译与测试验证
- [ ] 2.3 删除 `WslConfig`、`Wsl.Configuration`、`Wsl.mConfig`、`WslLocal.mHttpChannelFuture`；用 `./gradlew build` 验证
- [ ] 2.4 HTTP 认证失败写 407 后立即 `return`；用“认证失败不建立目标连接”的测试覆盖

## 3. 验证

- [ ] 3.1 `./gradlew test` 与 `openspec validate --all --strict` 通过
- [ ] 3.2 更新 `openspec/specs/wsl-proxy/design.md` 的 Known gaps（G15/G16/G19/G20）

## Workflow follow-up

- 评审通过后实现；完成后归档变更并验证归档结果。
