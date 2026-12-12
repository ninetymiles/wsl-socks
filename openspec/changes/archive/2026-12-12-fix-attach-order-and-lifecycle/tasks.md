# Tasks

## 1. 目标 handler 挂载顺序

- [x] 1.1 目标通道初始化只保留 `IdleStateHandler` 与 closeFuture 监听，不挂任何隧道级 handler，并关闭目标读取；验证：`WsProxyControlHandlerTest`、`WsProxyControlHandlerBarrierTest`、`WsProxyControlHandlerGenerationTest`、`WsProxyControlHandlerIdleTest` 全部通过
- [x] 1.2 `success` 写入完成后，在目标事件循环二次校验 generation、当前目标与存活状态，通过后成对挂载两个方向的转发 handler 与 relay 并恢复目标读取；校验失败或写失败则关闭目标且不挂载；验证：新增用例「目标建链后立即发送 banner」在收到 `success` 后能收到 banner
- [x] 1.3 核对 `closeTarget` 在“从未挂载”与“已挂载”两种情况下都能成对移除且不抛异常，并确认失败/取代/失活路径（connect 失败、generation 变化、`disconnect`、WS 关闭）只关闭目标；验证：新增用例「被 `disconnect` 取代后旧目标数据不再出现在 WebSocket 上」，`WsProxyControlHandlerBarrierTest` 与 `WsProxyControlHandlerGenerationTest` 通过

## 2. 启动失败释放资源

- [x] 2.1 从 `WslLocal.stop` 抽出 `releaseResources()`，并让 `start` 在绑定、SSL、池初始化任一步失败时调用它后抛出；验证：新增用例「端口被占用导致启动失败后，同一实例再次启动成功」
- [x] 2.2 `WslServer` 采用同一结构；验证：`WslServerTest` 通过，新增同型用例
- [x] 2.3 确认失败路径释放后字段已复位、`stop` 不抛异常、进程不残留非守护线程（以"端口可重新绑定 + 实例可停止"间接验证，不断言线程数）；验证：生命周期用例全部通过

## 3. 停止不自锁

- [x] 3.1 在 `WslLocal` 中新增 channel 与 child group 的关闭等待助手，按调用线程是否在目标事件循环内决定是否等待；验证：新增用例「在事件循环任务中调用 stop 不阻塞」
- [x] 3.2 在 `WslServer` 中复用同一套判定；验证：`WslServerTest` 通过
- [x] 3.3 确认普通线程 `stop()` 返回后端口可立即重新绑定（保持同步语义）；验证：`WslLocalTest`/`WslServerTest` 的停止后重启用例通过

## 4. 集成校验

- [x] 4.1 运行 `./gradlew build`，确认全量测试通过；验证：构建成功
- [x] 4.2 确认 `openspec validate fix-attach-order-and-lifecycle` 通过；验证：校验命令无错误
