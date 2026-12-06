# Tasks

## 1. 握手/授权超时

- [ ] 1.1 在 `WsChannelAuthenticator`（G10 B 引入）中启动 `handshakeTimeoutSeconds`（默认 10，0 禁用），在 hello/授权/ready 成功或失败时取消；用单元测试覆盖超时与取消
- [ ] 1.2 超时后 fire `REMOTE_FAILED` 并关闭 WebSocket；用端到端测试验证 SOCKS FAILURE / HTTP 406
- [ ] 1.3 复用连接不启动该计时；用 `WsClientHandlerPooledTest` 覆盖

## 2. 迟到失败过滤

- [ ] 2.1 `handleConnect` 捕获 generation，失败监听器先校验 generation；用 `WsProxyControlHandlerTest` 构造“旧 connect 失败、新隧道已建立”场景，断言 WebSocket 不关闭
- [ ] 2.2 当前 generation 的失败仍回复 `failure` 并关闭；用既有失败路径测试覆盖

## 3. 目标空闲可配置

- [ ] 3.1 `WslServer.Configuration` 增加 `targetIdleSeconds`（默认 900，0 禁用）；更新配置解析与 README 配置表
- [ ] 3.2 `WsProxyControlHandler` 按配置添加目标 `IdleStateHandler`；用 0/自定义值测试验证目标是否关闭
- [ ] 3.3 回归 `serverIdleSeconds` / `poolIdleSeconds` 不受影响

## 4. 验证

- [ ] 4.1 `./gradlew test` 与 `openspec validate --all --strict` 通过
- [ ] 4.2 更新 `openspec/specs/wsl-proxy/design.md` 的超时表与 Known gaps（G2/G3/G5）

## Workflow follow-up

- 评审通过后实现；完成后归档变更并验证归档结果。
