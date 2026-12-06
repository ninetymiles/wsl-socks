# Design

## Context

`PooledWsClientInitializer` 在 `HANDSHAKE_COMPLETE` 时 resolve 池的 ready promise；`Tunnel.assemble` 在 acquire 返回后才加 `WsClientHandler`。服务端 `hello` 可能在两者之间被 codec 解码并丢弃。归档设计 D9 要求“握手 + 授权”合并为一个 ready 阶段。

## Goals / Non-Goals

**Goals:** ready 语义变为“可以安全建链”；消除 hello 竞态；集中授权与超时；简化 `WsClientHandler`。
**Non-Goals:** 不改变 hello/authorization/authorized 的线上格式；不改变授权算法；不改变池容量/排队；不实现旧服务端 fallback。

## Decisions

### D1. 新增 `WsChannelAuthenticator`

每连接一个，在 handshake 完成时由 `PooledWsClientInitializer` 挂载到 codec 之后：

- 未配置 `proxyUid`：立即 `ready.trySuccess`，不发送 `authorization`。
- 配置 `proxyUid`：
  - 等待 `hello`。
  - `hello` 带 nonce：计算 `HMAC(secret, nonce)` 并发送 `authorization`，等待 `authorized`。
  - `hello` 不带 nonce：服务端未启用 auth，直接 `ready.trySuccess`。
  - `reject` / 非法响应：`ready.tryFailure` 并关闭连接。
- 启动 `handshakeTimeoutSeconds`（来自 `fix-ws-liveness`，默认 10，0 禁用）；超时 fail ready 并关闭。
- ready 成功或失败后从 pipeline 移除自身；复用连接不需要它。

### D2. ready promise 由 authenticator 控制

- `PooledWsClientInitializer` 在 channel 创建时拿到池的 ready promise，传给 authenticator。
- 握手完成只负责“加 codec + 加 authenticator”，不再直接 resolve ready。
- 握手失败 / 连接关闭：fail ready，避免 acquire 拿到半死连接。
- `acquire` 返回时连接已 ready；健康检查仍看 `ATTR_READY`。

### D3. 简化 `WsClientHandler`

删除：

- `mSecret`、`mNonce`、`mAuthSent`、`mConnectSent` 中的授权相关状态；
- `hello` 分支、`sendAuthorization`、握手超时；
- “新建连接等 hello/authorized”的逻辑。

保留：

- `handlerAdded` 直接发送 `connect`（连接已 ready）；
- `success` / `failure` / `reject` / `closed` 处理；
- connect 响应超时与失败上报。

### D4. 无 auth 与服务端要求 auth 的组合

- 无 `proxyUid`：握手完成即 ready，直接发 `connect`。如果服务端要求 auth，服务端回复 `reject`，客户端按失败处理。
- 有 `proxyUid` + 服务端未启用 auth：hello 无 nonce，ready，不发送 authorization；`connect` 被服务端放行。
- 有 `proxyUid` + 服务端启用 auth：authorization → authorized → ready。
- 无 `proxyUid` + 服务端启用 auth：不提前探测，交给 `connect` 的 `reject`。

### D5. 与 G2 的关系

`handshakeTimeoutSeconds` 的计时从 `WsClientHandler` 移到 authenticator；`fix-ws-liveness` 的 spec 行为不变，只是实现位置变化。两个变更应一起实现或先落本变更。

## Risks / Trade-offs

- [acquire 现在包含网络授权时间] → 池 acquire 超时 10 秒覆盖；authenticator 自身超时 fail ready，避免 pending。
- [握手失败未 fail ready] → 在 handshake failure listener 中显式 fail；测试覆盖。
- [authenticator 生命周期] → ready 后移除；release0 仍以 codec 为边界清理隧道 handler。
- [无 auth 客户端 + 服务端要求 auth] → 走 `connect` 的 `reject`，多一个 RTT；可接受。
- [与 G1/G6/G14 的代码重叠] → 本变更先落，其他变更基于简化后的 `WsClientHandler`。

## Migration Plan

1. 新增 authenticator 与 ready promise 传递；保持现有 `WsClientHandler` 行为不变，先让 ready 在握手后成功。
2. 把授权逻辑从 `WsClientHandler` 移到 authenticator；ready 改为授权后成功。
3. 移除 `WsClientHandler` 的授权/hello 逻辑；回归新建/复用/auth/reject/超时。
4. 与 `fix-ws-liveness` 合并 handshake 超时实现。
