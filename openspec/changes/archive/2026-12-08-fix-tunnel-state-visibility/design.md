# Design

## Context

`Tunnel` 的状态转换来源：

- 本地事件循环：`onLocalClosed`。
- WebSocket 事件循环：`assemble`、WS close listener、`onConnectTimeout`、`onConnectFailed`。
- 池 acquire 回调：读取 `mLocalClosed`/`mFinished`，再调度 `assemble`。

`mFinished` 目前是 `boolean`，多个路径先读后写，存在双赢家窗口；其余字段没有跨线程可见性保证。

## Goals / Non-Goals

**Goals:** 完成动作 exactly-once；跨事件循环字段可见；保持最小 diff 和现有行为。
**Non-Goals:** 不重写 Tunnel 状态机；不解决 G8 多实例；不新增配置或协议字段。

## Decisions

### D1. `AtomicBoolean` 作为唯一完成闸门

```java
private final AtomicBoolean mFinished = new AtomicBoolean();

private boolean tryFinish() {
    return mFinished.compareAndSet(false, true);
}
```

所有“结束本次隧道”的路径必须先赢得 CAS：

- 本地关闭：`tryFinish()` 成功后发送 `disconnect` + release/close。
- WebSocket 关闭：`tryFinish()` 成功后关闭本地。
- 连接失败/最终超时：`reportFailure()` 内部使用 `tryFinish()`。
- 失败/超时路径如果 CAS 失败，直接返回，不重复 release、不重复上报。

`onLocalClosed` 中 `tryFinish()` 必须放在 `mWsChannel == null` 判空之前：本地关闭先赢得完成权，随后判空返回；仍在 acquire 中的连接由 acquire 回调或 `assemble` 入口看到 `mFinished` 后关闭，再由池的 `closeFuture` 监听器归还许可。若先判空再 CAS，则存在“判空时通道尚未装配、返回后 acquire 回调又看到未 finish”的窗口。

### D2. 跨事件循环字段可见性

`mLocalClosed`、`mWsChannel`、`mStateHandler`、`mWsCloseListener` 加 `volatile`。这些字段只做引用/布尔可见性，不引入锁。

`removeWsCloseListener` 仍可能被多个线程同时调用，`volatile` 不提供原子性。这里依赖 `removeListener` 与置空都幂等：重复移除同一个 listener 是安全的，因此不额外加锁。

### D3. `reportFailure` 返回是否赢得完成权

```java
private boolean reportFailure() {
    if (!tryFinish()) {
        return false;
    }
    // trigger REMOTE_FAILED once
    return true;
}
```

调用方：

- `onConnectFailed`：`if (!reportFailure()) return;` 然后 remove close listener + release。
- acquire 失败 / assemble 异常：仍只在 `!mLocalClosed` 时调用。
- `onConnectTimeout`：最终失败调用 `reportFailure()`；reused 超时的重试路径不 finish。

该设计依赖一条不变量：**赢得 CAS 的路径必须自己完成 release 或 close**。现有分支满足该不变量：本地关闭赢 → `disconnect` 后 release 或直接 close；WS 关闭赢 → 通道已关闭；最终超时赢 → 通道已关闭并由池的 `closeFuture` 监听器归还；acquire 失败赢 → 没有通道需要清理。输家直接返回不会泄漏池许可。

### D4. 不改变的顺序语义

- 本地关闭赢得竞争时，仍先 `removeRawToWs` 再 `disconnect`，再 release（G6 屏障）。
- WS 关闭赢得竞争时，仍关闭本地。
- 目标失败赢得竞争时，仍保留 WS 并 release（G14）。
- 失败上报只发生一次，避免本地已收到 `REMOTE_FAILED` 后又被关闭事件覆盖。

### D5. 验证

- 专项运行 `ConnectionPoolIntegrationTest` 中真正经过 `Tunnel` 的用例：`testFailureReturnsConnectionToPool`、`testDuplicateFailureFinishesOnce`、`testReusedConnectionRetriedAfterConnectTimeout`、`testLocalCloseStopsForwardingBeforeDisconnect`、`testReuseAcrossClientConnections`、`testTargetClosedPropagatesEofAndKeepsPooledConnection`。
- 不新增并发定向用例。竞态的“恰好一次完成”没有外部可观察事件，构造需要线程编排或读取内部状态，属于不可稳定判定的白盒测试；`testDuplicateFailureFinishesOnce` 已用黑盒方式覆盖“只上报一次、只归还一次”。
- `WsClientHandlerPooledTest` 直接构造 `WsClientHandler`，`WsProxyControlHandlerBarrierTest` 是纯服务端 barrier，二者都不经过 `Tunnel`，只作为全量回归的一部分，不作为本变更的专项依据。
- 竞态修复以代码审查（CAS 唯一闸门 + 字段可见性 + 赢家清理不变量）为主验证手段。

### D6. 残留竞态（不在本变更范围）

reused 超时重试路径（`onConnectTimeout` 中 `attempt == 0 && reused`）不参与 CAS：它需要保留隧道以便重试，因此不调用 `tryFinish()`。该路径在 `wsChannel.close()` 与 `acquire(1)` 之间仍可能与本地关闭并发操作同一通道和 `mWsCloseListener`。由于两者都只做幂等清理，且最终由 CAS 赢家负责归还，不产生泄漏；本变更不扩大范围去串行化该路径，仅在此显式记录。

## Risks / Trade-offs

- [CAS 赢家决定清理路径] → 本地关闭赢时负责 disconnect/release；WS 关闭赢时只关本地；失败赢时 release。与现有分支一致。
- [volatile 的轻微开销] → 可忽略。
- [不重写状态机] → 仍可能有更复杂的并发场景未覆盖；本变更只关闭已确认的 check-then-set 与可见性缺口。
