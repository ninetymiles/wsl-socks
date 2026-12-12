# Proposal

## Why

`WebSocketChannelPoolManager` 的共享字段缺少可见性保证：`mPool`、`mIdleSeconds` 在 `synchronized init()` / `shutdown()` 中写入，却在 acquire、release、通道关闭监听等事件循环线程上无同步读取。

正常启动路径靠线程启动的 happens-before 侥幸成立，但以下场景会读到旧值或 null：`stop()` 之后仍在途的连接归还会读取池引用；停止后重启时，池的构建结果对已存在的事件循环线程不保证可见。

## What Changes

- 将 `mPool`、`mIdleSeconds` 声明为 `volatile`。
- 每个读取点在方法开头取一次本地引用，避免同一次操作里读到两个不同的池。
- 生命周期方法上的 `synchronized` 保持不变，不在数据路径引入任何锁。

## Capabilities

无新增或修改。该变更只修正内部字段的可见性，不产生任何对外可见的行为差异，`skip_specs: true`。`stop` 的线程语义见 `fix-attach-order-and-lifecycle`。

## Impact

- 代码：`src/main/java/com/rex/proxy/websocket/WebSocketChannelPoolManager.java`。
- 测试：不新增用例（可见性无法用确定性用例覆盖），依赖现有池生命周期与集成用例回归。
- 不影响：池容量、租约、健康检查语义、控制协议。
