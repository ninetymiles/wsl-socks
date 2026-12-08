# Tasks

## 1. 最小修复

- [x] 1.1 `mFinished` 改为 `AtomicBoolean`，新增 `tryFinish()` CAS
- [x] 1.2 `mLocalClosed`/`mWsChannel`/`mStateHandler`/`mWsCloseListener` 加 `volatile`
- [x] 1.3 `reportFailure()` 返回 boolean；`onConnectFailed` 只有赢得 CAS 才 remove listener + release
- [x] 1.4 `onLocalClosed` 与 WS close listener 使用 `tryFinish()`；本地关闭的 CAS 先于 `mWsChannel == null` 判空，保证只执行一次完成动作
- [x] 1.5 `acquire` 回调与 `assemble` 入口检查 `mFinished`，`onConnectTimeout` 的读取改为新字段/方法

## 2. 测试

- [x] 2.1 专项运行 `ConnectionPoolIntegrationTest` 中经过 `Tunnel` 的 6 条用例（失败回池、重复失败、超时重试、本地关闭顺序、复用隔离、目标关闭）
- [x] 2.2 不新增并发定向用例；在 design D5/D6 记录原因与残留竞态，验证以代码审查 + 现有确定性黑盒用例为主
- [x] 2.3 运行全量 `./gradlew test` 作为回归兜底（`WsClientHandlerPooledTest`、`WsProxyControlHandlerBarrierTest` 仅属回归，不作为专项依据）

## 3. 验证

- [x] 3.1 `./gradlew test` 通过
- [x] 3.2 `openspec validate --all --strict` 通过
- [x] 3.3 更新 `openspec/specs/wsl-proxy/design.md` Known gaps G9 状态

## Workflow follow-up

- 评审通过后实现；完成后归档变更并验证归档结果。
