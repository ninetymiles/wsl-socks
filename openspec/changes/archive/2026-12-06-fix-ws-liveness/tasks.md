# Tasks

## 1. 迟到失败过滤

- [x] 1.1 把 `handleConnect` 的失败分支抽成 package-private 方法 `handleConnectFailure(ctx, gen, address, port)`：先比较 generation，不匹配直接返回；匹配时回复 `failure` 并关闭 WebSocket。用 `EmbeddedChannel` 单元测试验证：generation 不匹配时不写 `failure`、WebSocket 保持活跃；generation 匹配时写出 `failure` 并关闭
- [x] 1.2 在 `WsProxyControlHandlerTest` 新增“连接关闭端口”用例，验证真实 connect future 失败时监听器传入正确的 generation，仍回复 `failure` 并关闭 WebSocket

## 2. 验证

- [x] 2.1 `./gradlew test` 与 `openspec validate --all --strict` 通过
- [x] 2.2 实现后从 `openspec/specs/wsl-proxy/design.md` 的 Known gaps 移除 G3

## Workflow follow-up

- 评审通过后实现；完成后归档变更并验证归档结果。
