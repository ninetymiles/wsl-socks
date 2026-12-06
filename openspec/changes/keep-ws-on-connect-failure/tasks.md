# Tasks

## 1. 服务端（单元，EmbeddedChannel）

- [x] 1.1 `handleConnectFailure` 失败时只写 `failure`，移除 `CLOSE`；保留 `ATTR_AUTHORIZED`
- [x] 1.2 `testCurrentFailureRepliesFailureAndKeepsWebSocket`（改造 `WsProxyControlHandlerGenerationTest.testCurrentFailureRepliesAndCloses`）：写出 `action=failure`，且通道仍 active
- [x] 1.3 `testFailureKeepsAuthorization`（新增）：失败后 `ATTR_AUTHORIZED=true`、`ATTR_TARGET=null`、pipeline 无 `WsProxyWsToRaw`
- [x] 1.4 保留 `testStaleFailureIsIgnored`：迟到失败不写响应、不关闭
- [x] 1.5 `reject` 仍关闭 WS：沿用 `WsProxyControlHandlerAuthTest` 的既有断言，不新增机制

## 2. 客户端（单元，EmbeddedChannel）

- [x] 2.1 `WsClientHandler` 区分 `failure` 与 `reject`；`failure` 不写 `CLOSE`，通过构造回调通知 Tunnel；同步更新所有构造调用点
- [x] 2.2 `testFailureReportsRemoteFailedAndReleases`（新增）：WS 仍 active、无控制消息写出（不含 `disconnect`）、归还回调调用一次（`REMOTE_FAILED` 由 Tunnel 触发，见 3.2）
- [x] 2.3 `testRejectReportsRemoteFailedAndCloses`（改造 `WsClientHandlerPooledTest.testFailureReportsRemoteFailed`）：`REMOTE_FAILED` 触发、WS 关闭、不调用归还回调

## 3. Tunnel 与归还路径（MockWebServer + 真实池）

- [x] 3.1 `Tunnel.onConnectFailed()` 复用 `reportFailure()`（置 `mFinished`、触发 `REMOTE_FAILED`），随后调用 `pool.release`，不发 `disconnect`
- [x] 3.2 `testFailureReturnsConnectionToPool`：预置 reused 连接 → 连 closed port → 本地收到失败 → 再次 `acquire` 得到同一 Channel 且 active；同时断言归还后 pipeline 只剩 `WsProxyControlCodec`
- [x] 3.3 `testDuplicateFailureFinishesOnce`：服务端重复下发 `failure` 时 `REMOTE_FAILED` 只触发一次、连接只归还一次（本地先关闭会同时关闭 WS，无法确定性投递 failure，故以重复 failure 覆盖 `mFinished` 幂等）
- [x] 3.4 不复刻旧服务端关闭场景：`release0` 的 inactive 分支由 `WebSocketChannelPoolManagerTest.testClosedAcquiredChannelFreesCapacity` 覆盖

## 4. 端到端（扩展现有集成测试）

- [x] 4.1 在 `ConnectionPoolIntegrationTest.testReuseAcrossClientConnections` 中间插入一次 closed port 请求：断言 SOCKS 返回 FAILURE，随后 echo 成功，证明池连接未被失败请求拖死

## 5. 既有测试改造（语义反转，必须同批）

- [x] 5.1 `WsProxyControlHandlerTest.testConnectFailureRepliesFailureAndClosesWebSocket` 改为失败后 WS 可用：紧接着 `connect` 正常目标并收发数据，短超时内不出现客户端关闭
- [x] 5.2 另两处改造已并入 1.2（`WsProxyControlHandlerGenerationTest`）与 2.3（`WsClientHandlerPooledTest`）

## 6. 验证

- [x] 6.1 `./gradlew test` 与 `openspec validate --all --strict` 通过
- [x] 6.2 更新 `openspec/specs/wsl-proxy/design.md` 的 Known gaps（G14）、关闭矩阵、Error 语义与 Test Coverage 中“失败路径”的描述
- [x] 6.3 确认“控制消息协议”delta 与已归档 `add-ws-target-closed-event` 的基线一致

## Workflow follow-up

- 评审通过后实现；完成后归档变更并验证归档结果。
