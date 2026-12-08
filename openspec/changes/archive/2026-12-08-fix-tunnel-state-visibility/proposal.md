# Proposal

## Why

`PooledWebSocketConnector.Tunnel` 的完成状态由 `mFinished` 的 check-then-set 维护，且 `mLocalClosed`/`mWsChannel`/`mStateHandler`/`mWsCloseListener` 都不是 `volatile`。这些字段会被本地事件循环、WebSocket 事件循环和池 acquire 回调同时访问：

- `onLocalClosed` 与 WS close listener 可能同时判定 `mFinished == false`，各自执行关闭/归还。
- `onConnectFailed` 与本地关闭可能同时上报 `REMOTE_FAILED` 或重复 release。
- 可见性不足时，一个线程可能看不到另一个线程已设置的 `mWsChannel`/`mLocalClosed`。

结果是偶发的重复关闭、重复 release 或重复失败上报；现有测试很难稳定复现。

## What Changes

- 把 `mFinished` 改为 `AtomicBoolean`，所有完成路径通过 `tryFinish()` 的 CAS 竞争唯一赢家。
- 给 `mLocalClosed`、`mWsChannel`、`mStateHandler`、`mWsCloseListener` 加 `volatile`。
- `reportFailure()` 返回是否赢得完成权；`onConnectFailed` 只有赢得竞争才 release。
- 不改变协议、池容量、关闭语义或公开 API；不做状态机重写。

## Capabilities

### New Capabilities

- 无

### Modified Capabilities

- 无（并发正确性修复，不改变可观察行为）

## Impact

- 代码：`PooledWebSocketConnector.Tunnel`。
- 测试：专项运行 `ConnectionPoolIntegrationTest` 中经过 `Tunnel` 的 6 条关闭/失败/超时/复用用例；不新增并发定向用例（无法黑盒稳定判定，属于过度测试），以代码审查 + 现有确定性用例验证，并跑全量 `./gradlew test` 兜底。
- 关系：G9 最小修复；G8 单实例假设与 G5 HTTP-only 范围已接受，不在本变更内。
