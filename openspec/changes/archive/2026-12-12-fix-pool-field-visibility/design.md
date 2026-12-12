# Design

## Context

见 `proposal.md`「Why」。

- 写入点：`init()`、`shutdown()`，都在 `synchronized` 方法内。
- 读取点：`acquire()`（本地端事件循环）、`release0()`（WebSocket 事件循环）、`channelCreated` 的 close 监听（通道事件循环）。

## Goals / Non-Goals

**Goals:**

- `init`/`shutdown` 的结果对任意事件循环线程可见。

**Non-Goals:**

- 不改池容量、租约、健康检查。
- 不改 `stop()` 的线程语义（由 `fix-attach-order-and-lifecycle` 处理）。
- 不重构单例形态（G8 已接受）。

## Decisions

### D1：共享字段用 `volatile`，每个方法只读一次

`mPool`、`mIdleSeconds` 声明为 `volatile`；`acquire`、`release0`、close 监听里在方法开头取 `final FixedChannelPool pool = mPool` 的写法保留，避免同一次操作里读到两个不同的池。

理由：数据路径上没有新增锁，`synchronized` 只保留在生命周期方法上。

备选方案：

- **每次访问都 `synchronized`**：数据面每个请求争同一把锁，弃用。
- **`AtomicReference<FixedChannelPool>`**：可见性相同，但多一层包装且没有额外收益，弃用。

## Risks / Trade-offs

- [`volatile` 只保证可见性，不保证"取到非 null 的池在其使用期间未被关闭"] → 与现状一致：关闭后 acquire 得到 null 并立即失败，调用方已有该失败路径。
- [可见性缺陷本身难以用确定性用例复现] → 不新增测试，避免写出依赖调度时序的脆弱用例；以现有池生命周期用例作为回归。

## Open Questions

无。
