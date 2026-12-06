# Tasks

## 1. 控制消息模型

- [x] 1.1 在 `ControlMessage` 增加 `generation` 字段，并让服务端 `success` 响应写入当前 generation；用单元测试断言序列化包含该字段
- [x] 1.2 定义 `event/closed` 消息的构造与解析；用 `WsProxyControlCodec` 单元测试验证未知字段/未知 type 不影响解析

## 2. 服务端发送 closed

- [x] 2.1 在 `WsProxyControlHandler.onTargetClosed` 的 generation 校验内发送 `closed`，且仅在 `ATTR_TARGET == target`、WebSocket active 时发送；用集成测试验证目标正常关闭后客户端收到该事件
- [x] 2.2 确认 `disconnect`、新 `connect`、WebSocket `channelInactive`、connect 失败路径不发送 `closed`；用 `WsProxyControlHandlerTest` 覆盖四种抑制场景
- [x] 2.3 确认目标空闲 900 秒关闭会发送 `closed`；用可注入的目标空闲时间或嵌入式测试验证

## 3. 客户端处理 closed

- [x] 3.1 客户端保存 `success.generation`，并在 success 后保留 `WsClientHandler` 处理 `event/closed`；用 `WsClientHandlerPooledTest` 验证 success 后 handler 仍在 pipeline
- [x] 3.2 收到 generation 匹配的 `closed` 时关闭本地 channel，并由既有本地关闭路径发送 `disconnect`、归还池；用端到端测试验证连接复用
- [x] 3.3 generation 不匹配时忽略事件，不关闭本地；用单元测试构造迟到 `closed` 覆盖
- [x] 3.4 旧服务端 `success` 缺少 `generation` 时按现有流程工作；用单元测试覆盖字段为 null

## 4. 兼容性与回归

- [x] 4.1 旧客户端收到 `event/closed` 与额外 `generation` 字段时忽略并保持连接；用 1.6 形态的 `WsClientHandler` 或原始 TextWebSocketFrame 测试验证
- [x] 4.2 覆盖目标关闭、目标空闲、`disconnect`、新 `connect`、WebSocket 关闭、迟到事件六条路径；运行 `./gradlew test` 全部通过
- [x] 4.3 更新 `openspec/specs/wsl-proxy/design.md` 的 Known gaps：将 G1 标记为已解决，并同步关闭矩阵；运行 `openspec validate --all` 通过

## Workflow follow-up

- 按项目评审要求审查 proposal/design/spec/tasks 后再进入实现。
- 实现完成后归档变更并验证归档结果。
