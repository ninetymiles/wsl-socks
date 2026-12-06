# Tasks

## 1. Authenticator 与 ready

- [x] 1.1 新增 `WsChannelAuthenticator`：消费 `hello`（有 nonce 时发送 `authorization` 并等待 `authorized`；无 nonce 时直接 ready）、处理 `reject`/非法响应/超时；ready 成功或失败后从 pipeline 移除自身
- [x] 1.2 `PooledWsClientInitializer` 在握手完成时加 codec + authenticator 并传入 ready promise，不再直接 resolve ready；握手超时/失败时 fail ready
- [x] 1.3 未配置 `proxyUid` 时走同一路径，握手完成即 ready，不发送 `authorization`
- [x] 1.4 `handshakeTimeoutSeconds` 的计时放在 authenticator（与 `fix-ws-liveness` 的 G2 合并实现）

## 2. 客户端简化

- [x] 2.1 `WsClientHandler` 删除 `mSecret`/`mReused`/`mNonce`/`mAuthSent`、hello/authorized 分支与握手超时；`handlerAdded` 直接发送 `connect`；构造器移除 secret/reused 参数
- [x] 2.2 `PooledWebSocketConnector` 不再向 handler 传 secret/reused；`ATTR_REUSED` 仅保留给 connect 超时后的一次性重试
- [x] 2.3 保留 connect 响应超时、success/failure 处理与 `ATTR_ESTABLISHED` 语义不变

## 3. 测试

- [x] 3.1 新增 `WsChannelAuthenticatorTest`（EmbeddedChannel）：有 nonce 授权成功后 ready、无 nonce 直接 ready 且不发 `authorization`、`reject` 使 ready 失败并关闭、超时使 ready 失败并关闭、ready 后自身已移除
- [x] 3.2 改写 `WsClientHandlerPooledTest`：移除授权流程用例（迁至 3.1），保留立即 connect、success 安装 relay、failure/reject 上报 `REMOTE_FAILED`
- [x] 3.3 `WebSocketChannelPoolManagerTest` 增加启用 auth 的 acquire 成功用例与 secret 不匹配时 acquire 失败用例；复用场景在既有 `testReleaseAndAcquireReusesChannel` 上启用 auth，不新增用例
- [x] 3.4 回归 `ConnectionPoolIntegrationTest`，不为 hello 早晚时序、无 secret + 服务端要求 auth 另加重复测试

## 4. 验证

- [x] 4.1 `./gradlew test` 与 `openspec validate --all --strict` 通过
- [x] 4.2 更新 `openspec/specs/wsl-proxy/design.md` 的 Known gaps（G10）与 readiness 说明
- [x] 4.3 核对 `WebSocketChannelPoolManager` 是否真的需要改动；无改动时同步 proposal 的 Impact 列表

## Workflow follow-up

- 评审通过后实现；完成后归档变更并验证归档结果。
