# Design

## Context

见 `proposal.md`「Why」。三处问题共享同一个根因：**顺序与所有权没有落在唯一的地方**——目标读取的开启点有两个候选、启动失败的资源归属没人负责、`stop` 的等待策略按调用线程而异却没有判定。

- 目标通道当前在 `initChannel` 挂 `WsProxyRawToWs` 与 `WritabilityRelayHandler`，默认 `autoRead=true`；`success` 在另一条事件循环上写入。
- `WslLocal.start()` 依次创建 boss/worker group、连接池、监听 channel；任一步抛异常后由 `Wsl.local()` 捕获并只记日志，`stop()` 因 `mRunning=false` 直接返回。
- `stop()` 在 `synchronized` 内对监听 channel 与 child group 同步等待，只有 `shutdownGroup` 判断了 `inEventLoop`。

## Goals / Non-Goals

**Goals:**

- 目标数据在 `success` 之前绝不外发，且不丢数据。
- 隧道级 handler 的挂载与卸载各自只有一个位置。
- 启动失败后实例可再次启动，进程不残留非守护线程。
- `stop()` 从任意线程调用都不自锁。

**Non-Goals:**

- 不改控制协议字节、池容量、租约与健康检查（连接池字段可见性由独立变更处理）。
- 不把 `stop()` 改成返回 `Future`，也不支持多实例并存（沿用 G8 的单实例假设）。
- 不为先说话协议引入任何缓冲。

## Decisions

### D1：隧道级 handler 在 `success` 写入后成对挂载

目标通道在 `initChannel` 中只保留 `IdleStateHandler` 与 closeFuture 监听，立即 `config().setAutoRead(false)`，不挂载任何隧道级 handler。`success` 写入完成后，在目标事件循环上二次校验 generation、当前目标与存活状态，通过后把两个方向的 handler 成对挂上，并在同一处恢复目标读取。

状态只剩两种，不变量是「接收方存在 ⇔ 发送方存在 ⇔ 目标可读」：

```
时刻                     发送方   接收方   目标可读   可外发
connect 中 / 等 barrier    无       无       关         否
success 写入完成           有       有       开         是
清理后                     无       无       关（已关闭）否
```

成对挂载清单，全部在同一次 `success` 步骤内完成：

| 管线 | handler | 作用 |
|---|---|---|
| 目标 | `WsProxyRawToWs` | 目标 → WebSocket |
| 目标 | `WritabilityRelayHandler(ws)` | 目标可写时恢复 WebSocket 读取 |
| WebSocket | `WsProxyWsToRaw` | WebSocket → 目标 |
| WebSocket | `WritabilityRelayHandler(target)` | WebSocket 可写时恢复目标读取 |

理由：

- 不读即不丢，避免引入每隧道的缓冲区与容量上限。
- 挂载点唯一、成对，清理点也唯一；`closeTarget` 的 `removeIfPresent` 对从未挂载的 handler 天然是 no-op，失败分支不需要回滚逻辑。
- 失败分支（connect 失败、generation 被取代、任一侧失活）只需关闭目标：既未挂载也未开读。

二次校验（目标事件循环上的挂载任务内，复用现有判断）：`success` 的写完成回调在 WebSocket 事件循环，到目标循环执行前可能已经到达 `disconnect` 或新的 `connect`，因此必须重新确认：

```java
if (generation(ctx).get() != gen || ctx.channel().attr(ATTR_TARGET).get() != target || !target.isActive()) {
    target.close();
    return;
}
```

顺序保证：`success` 与后续二进制帧写在同一 WebSocket 通道上，TCP 写序保证帧序；开读发生在挂载之后、`success` 写完成之后，因此既不会出现"数据帧先于 success"，也不会出现"有读无 handler"。

备选方案：

- **保留提前挂载，仅加 `autoRead=false` 闸门，`success` 后开读**：功能等价，但会留下"已挂载但不读"的中间态，只能靠人工推理证明其安全，弃用。
- **保留提前挂载，先缓存目标字节**：需要缓冲区、上限与清理时释放逻辑，复杂度和内存风险更高，弃用。

### D2：`start` 失败路径与 `stop` 共用 `releaseResources()`

把 `stop()` 的关闭动作抽成私有 `releaseResources()`：摘除并复位字段 → 关闭监听 channel → 关闭连接池 → 关闭 child channel → 关闭 boss/worker。`stop()` 保留 `mRunning` 的幂等门闩，正常停止时调用它；`start()` 在 `try` 中执行创建步骤，捕获异常后调用同一个 `releaseResources()` 再把异常抛给上层。

理由：

- 资源归属只有一个实现，避免"stop 里关的"和"失败路径里关的"漂移。
- `start` 失败后字段已复位，同一实例可再次 `start`，不需要额外的"半初始化"状态位。

备选方案：

- **在 `start` 的失败分支里手写一遍关闭**：与 `stop` 重复且容易漏（池与 group 两处最易漏），弃用。
- **让 `Wsl.local()` 在捕获异常后调用 `stop()`**：`mRunning` 从未置真，`stop()` 直接返回，正是当前缺陷，弃用。

### D3：`stop` 的关闭等待按调用线程判定

新增私有助手（与现有 `shutdownGroup` 同风格）：`closeAndAwait(Channel)`、`closeAndAwait(ChannelGroup)`。发起关闭后，若当前线程位于目标 channel/group 的事件循环内则跳过等待，否则保持 `syncUninterruptibly()` / `awaitUninterruptibly()`。

理由：普通线程的调用方（测试、脚本、生命周期管理）依赖"返回即已关闭"；事件循环内的调用方只需要"不阻塞"，异步完成即可。

备选方案：

- **`stop()` 恒异步**：`WslLocalTest`/`WslServerTest` 的停止与重启用例需全量改造，外部调用方失去同步保证，弃用。
- **把 `stop()` 投递到独立线程**：多一个线程与一次任务交接，且改变幂等判定的并发语义，弃用。

## Risks / Trade-offs

- [目标读取延迟开启，若 `success` 写失败则目标一直不读] → 写失败时关闭目标，关闭触发既有 `onTargetClosed` 清理。
- [目标读取暂停期间若有其他路径误开读，会出现"有读无 handler"并丢数据] → 关闭点只有 `initChannel`，开启点只有 `success` 写完成后的成对挂载任务，其余路径不得修改目标读取状态；由不变量约束。
- [`success` 写完成到目标循环执行挂载之间，可能已被 `disconnect` 或新 `connect` 取代] → 挂载任务内做二次校验，不满足时关闭目标且不挂载。
- [失败路径关闭连接池会影响其它实例] → 沿用单实例假设（G8）；多实例不在支持范围。
- [事件循环内 `stop` 返回后资源仍未释放完，紧接着 `start` 可能与异步清理竞争] → 字段在关闭动作之前已复位，`start` 会重新创建；要求调用方不在事件循环内连续 stop/start，测试只覆盖普通线程的连续路径。
- [测试若在事件循环内 `stop` 后立刻断言端口释放会偶发失败] → 该用例只断言"不阻塞"；端口释放由普通线程用例断言。

## Migration Plan

无协议与配置变化，客户端与服务端可独立升级；回滚为还原三个文件。

## Open Questions

无。
