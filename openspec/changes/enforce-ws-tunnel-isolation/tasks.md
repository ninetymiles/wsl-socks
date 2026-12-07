# Tasks

## 1. 客户端停写屏障

- [ ] 1.1 在 `PooledWebSocketConnector.Tunnel.onLocalClosed` 中，于本地事件循环移除 `WsProxyRawToWs`，再发送 `disconnect`；用单元测试断言移除发生在本地的 `writeAndFlush` 之前
- [ ] 1.2 保持“`disconnect` 写成功后 release”的顺序；写失败时关闭 WebSocket 而不是入池；用单元测试覆盖
- [ ] 1.3 本地 pipeline 已销毁或移除失败时仍继续 `disconnect` 与 release；用异常路径测试覆盖

## 2. 服务端清理 barrier

- [ ] 2.1 `closeTarget` 返回清理 future，在旧目标事件循环移除 `WsProxyRawToWs` 后完成；无目标时返回已完成 future；重复调用复用同一 future
- [ ] 2.2 `handleConnect` 等“旧目标清理完成 + 新目标 connect 成功 + generation 未变化”后再挂 `WsProxyWsToRaw` 并回复 `success`；用 `WsProxyControlHandlerTest` 断言清理未完成时没有 `success`
- [ ] 2.3 清理 future 不完成时依靠客户端 10 秒 `connect` 响应超时关闭 WebSocket；用单元测试覆盖

## 3. 端到端隔离

- [ ] 3.1 方向 1：客户端本地关闭时塞入一条待发送数据，断言服务端在 `disconnect` 前收到它，`connect B` 后不再收到 A 的帧
- [ ] 3.2 方向 2：目标 A 在关闭前写一个标记字节，客户端释放后立即建立 B，断言 B 的本地 socket 收不到该字节
- [ ] 3.3 G1 交互：目标正常关闭 → `closed` → 客户端本地关闭 → `disconnect` → release；断言屏障不引入额外等待或挂起
- [ ] 3.4 旧客户端 + 新服务端：一条 WS 一次 connect、关闭 WS；断言目标被关闭且不复用

## 4. 文档与验证

- [ ] 4.1 更新 `openspec/specs/wsl-proxy/design.md`：关闭矩阵补充“旧目标清理完成前不 success”，G6 标记为已解决
- [ ] 4.2 G1/G14 已归档；实现前以当前 live spec 与 `WsProxyControlHandler` 为基线，确认“数据面转发”delta 不覆盖 `closed`/`failure` 分支
- [ ] 4.3 运行 `./gradlew test` 与 `openspec validate --all --strict` 通过

## Workflow follow-up

- 按项目评审要求审查 proposal/design/spec/tasks 后再进入实现。
- 实现完成后归档变更并验证归档结果。
