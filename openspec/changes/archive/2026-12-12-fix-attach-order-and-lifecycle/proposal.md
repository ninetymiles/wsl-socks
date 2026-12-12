# Proposal

## Why

三处生命周期与时序缺陷，都在"谁来保证顺序"上出了偏差：

1. **目标数据先于 `success` 外发。** 目标通道一完成初始化就挂上 `WsProxyRawToWs` 且默认可读。对先说话的协议（banner、SMTP/IMAP/MySQL 类），首批数据会以二进制帧发往客户端，而客户端此时还没收到 `success`、也没挂接收 handler，帧在 tail 被静默丢弃；同时这个 handler 绕过了复用的清理 barrier——barrier 只守住了 `WsProxyWsToRaw + success`。
2. **启动失败泄漏资源。** `bind`、SSL 初始化或池初始化抛异常时，`Wsl.local()/server()` 只记日志返回 null，`mRunning` 仍为 false，随后 `stop()` 因 `mRunning` 为假直接返回。非守护的 EventLoopGroup 线程常驻，进程变成"未监听也未退出"的僵尸；端口被占用时最典型。
3. **`stop()` 可能自锁。** `WslLocal.stop()` / `WslServer.stop()` 在 `synchronized` 方法里对监听 channel 与 child group 做 `syncUninterruptibly()` / `awaitUninterruptibly()`，只有 `shutdownGroup` 做了 `inEventLoop` 规避。若 `stop()` 从某个 child channel 的事件循环内调用，会在等待其它 child 关闭时自锁。

## What Changes

- **目标通道初始化零隧道级 handler**，并立即关闭读取；`success` 写入完成后，在目标事件循环二次校验 generation / 当前目标 / 存活状态，通过后成对挂载两个方向的转发 handler 与 relay，并在同一处恢复目标读取。
- **`start` 失败路径与 `stop` 共用资源释放**：`start` 在绑定、SSL、池初始化任一步失败时，关闭本次已创建的监听 channel、池与 EventLoopGroup 并复位字段，使同一实例可再次 `start`。
- **`stop` 的关闭等待收敛为统一判定**：调用线程位于相关事件循环内时不阻塞等待（异步完成），其他线程保持"返回即已关闭"的现有同步语义。

## Capabilities

### New Capabilities

无。

### Modified Capabilities

- `wsl-proxy`：
  - 「数据面转发」新增"`success` 之前不得外发该目标数据"的约束与场景。
  - 「运行生命周期」新增"启动失败释放资源"与"`stop` 可从任意线程调用、事件循环内不阻塞"的约束与场景。

## Impact

- 代码：`src/main/java/com/rex/proxy/websocket/WsProxyControlHandler.java`、`src/main/java/com/rex/proxy/WslLocal.java`、`src/main/java/com/rex/proxy/WslServer.java`。
- 契约：`success` 之前不再出现目标数据帧；启动失败可重试；`stop` 新增线程语义（事件循环内调用为异步完成）。
- 测试：新增"目标先发 banner"、"启动失败后同实例重启"、"事件循环内 stop 不阻塞"三类用例；`WsProxyControlHandler*` 与 `WslLocalTest`/`WslServerTest`、`ConnectionPoolIntegrationTest` 保持通过。
- 不影响：控制协议字节、池容量与租约、配置项。
