# Proposal

## Why

一组不改变协议、但影响可维护性与资源安全的问题：

- `WslLocal.stop()` / `WslServer.stop()` 只关闭监听 channel，不关闭已接入的连接，也不关闭 EventLoopGroup；测试与内嵌使用时线程和连接泄漏。
- `echo` 是测试专用控制动作，却保留在生产控制 handler 中，且不校验授权。
- `WS_SUBPROTOCOL`、65535/65536 等常量重复；`WslConfig`、`Wsl.Configuration`、`WslLocal.mHttpChannelFuture` 是死代码。
- HTTP 入站认证失败写了 407，但没有 `return`，仍继续建立目标连接。

## What Changes

- `WslLocal.stop()` / `WslServer.stop()` 关闭监听与已接入 child channel，并优雅关闭各自的 EventLoopGroup；重复 stop 幂等，stop 后可重新 start。
- 从生产 `WsProxyControlHandler` 移除 `echo`；测试改用测试专用 fake server 或测试 handler。
- 抽取 `WsProxyProtocol` 常量（子协议、帧上限、控制超时等），替换重复魔法数；删除死代码 `WslConfig`、`Wsl.Configuration`、`Wsl.mConfig`、`WslLocal.mHttpChannelFuture`。
- HTTP 认证失败在发送 407 后立即 `return`，不再建立目标连接。

## Capabilities

### New Capabilities

- 无

### Modified Capabilities

- `wsl-proxy`: 增加运行生命周期（stop 关闭资源、可重启）；HTTP 认证失败不得继续建链。

## Impact

- 代码：`WslLocal`、`WslServer`、`WsProxyControlHandler`、`HttpServerPathInterceptor`、`WslConfig`、常量引用处。
- 测试：stop/restart、认证失败不建目标、移除 echo 后的测试适配。
- 兼容性：`echo` 不是文档化能力，移除不影响用户；stop 行为更彻底，属于资源修复。
