# Tasks

## 1. Authenticator 与 ready

- [ ] 1.1 新增 `WsChannelAuthenticator`：消费 hello、发送 authorization、等待 authorized、处理 reject/非法响应/超时；ready 后移除自身
- [ ] 1.2 `PooledWsClientInitializer` 接收 ready promise；handshake 完成时加 codec + authenticator；握手失败时 fail ready
- [ ] 1.3 未配置 `proxyUid` 时握手完成即 ready；配置时授权完成后 ready
- [ ] 1.4 服务端 hello 无 nonce 时视为未要求授权，直接 ready

## 2. 客户端简化

- [ ] 2.1 `WsClientHandler` 删除 hello/authorization/nonce/mAuthSent/握手超时；`handlerAdded` 直接发 connect
- [ ] 2.2 `PooledWebSocketConnector` 删除“新建连接等 hello/authorized”的逻辑，保留 connect 超时与 retry
- [ ] 2.3 `handshakeTimeoutSeconds` 从 `WsClientHandler` 迁移到 authenticator

## 3. 失败与竞态

- [ ] 3.1 覆盖 hello 早于/晚于 assemble 的时序，断言不再丢失
- [ ] 3.2 覆盖 reject、授权超时、握手失败，断言 acquire 失败并上报本地失败
- [ ] 3.3 覆盖复用连接不重复授权
- [ ] 3.4 覆盖无 secret + 服务端要求 auth 的 reject 路径

## 4. 验证

- [ ] 4.1 `./gradlew test` 与 `openspec validate --all --strict` 通过
- [ ] 4.2 更新 `openspec/specs/wsl-proxy/design.md` 的 Known gaps（G10）与 readiness 说明
- [ ] 4.3 与 `fix-ws-liveness` 合并 handshake 超时的实现位置

## Workflow follow-up

- 评审通过后实现；完成后归档变更并验证归档结果。
