# Proposal

## Why

当前 WebSocket 测试存在三类问题：

- 关键协议路径没有覆盖：目标正常关闭/EOF、复用串流隔离、hello/authorized 超时、迟到 connect failure、握手失败、非法控制消息、归还准入、租约取消、客户端鉴权端到端。
- 部分测试依赖真实网络（`www.example.com`）、固定端口与 `Thread.sleep`，在 CI 上不稳定。
- 缺少“按消息序列断言”的协议契约测试，现有用例多为黑盒等待结果，难以证明协议不变量。

## What Changes

- 新增确定性的 fake WebSocket 客户端/服务端测试夹具：可控事件循环、可控消息序列、无外部网络、无固定端口。
- 覆盖关闭矩阵、超时、鉴权、池准入、数据面拆分与串流隔离等协议路径。
- 将依赖 `www.example.com`、固定端口 1234/8007、`Thread.sleep` 的用例改造为本地夹具或临时端口。
- 不改变生产代码与协议行为。

## Capabilities

### New Capabilities

- 无

### Modified Capabilities

- 无（仅测试与测试基础设施）

## Impact

- 代码：`src/test/java` 下的 WebSocket 测试与测试夹具；不改生产代码。
- 测试：新增协议契约用例，改造不稳定的端到端用例。
- 兼容性：无运行时影响。
