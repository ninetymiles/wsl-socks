# Proposal

## Why

代码里有若干命名、注解与注释已经和实现现状脱节，另外两处内部状态管理不是最简做法。它们都不改变对外行为，但会让后续维护误判：

- 入站 channel 在 `WsClientHandler` 中名为 `mSocksChannel`，实际同时承载 SOCKS 与 HTTP；`BridgeChannelInitializer` 的注释与日志仍写 "socks"。
- `ControlAuthBuilder` 的字段是 `public` 且带 `m` 前缀，把 builder 内部状态暴露成 API；`setNonce(String)` 仅被测试调用，生产路径全部走 `setNonce(byte[])`，是同义重载。
- 三个每连接新建的 handler 标了 `@Sharable`，暗示存在共享实例，实际并不共享。
- HTTP 入站用引用比较判断方法；连接池 release 的注释与 Netty 实际行为相反。
- 连接池长期持有可变的 `WslLocal.Configuration` 引用；自签证书在停止时未释放。

## What Changes

- 入站 channel 的字段与注释、日志改为与协议无关的命名。
- `ControlAuthBuilder` 字段收为私有，删除未使用的 `setNonce(String)` 重载。
- 移除 `WsProxyControlHandler`、`Socks5InitialRequestHandler`、`Socks5PasswordAuthRequestHandler` 上多余的 `@Sharable`。
- HTTP 方法比较改为 `equals`。
- 修正连接池 release 的注释，明确二次 release 会关闭通道。
- 连接池在 `init` 时快照 `proxyUri`、`poolMaxConnections`、`poolIdleSeconds`，不再在通道创建时读取可变配置。
- 自签证书在 `WslServer.stop()` 时释放。

## Capabilities

无新增或修改。全部为内部整理，不改变对外行为，`skip_specs: true`。

## Impact

- 代码：`WsClientHandler.java`、`BridgeChannelInitializer.java`、`ControlAuthBuilder.java`、`WsProxyControlHandler.java`、`Socks5InitialRequestHandler.java`、`Socks5PasswordAuthRequestHandler.java`、`HttpServerPathInterceptor.java`、`WebSocketChannelPoolManager.java`、`PooledWsClientInitializer.java`、`WslServer.java`。
- 测试：不新增行为用例，现有全量测试须通过；改名涉及的测试引用同步调整。
- 不影响：协议、配置项、超时值、数据面。
