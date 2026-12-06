# Proposal

## Why

三个当前可复现的存活问题：

- 新建池化连接在等待 `hello` / `authorized` 时没有超时；服务端未启用 auth、旧服务端或 hello 丢失时，本地连接永久挂起。
- 目标 `connect` 的失败回调没有校验 generation；同一 WebSocket 上迟到的旧请求失败会关闭仍有活跃目标的新隧道。
- 目标连接空闲 900 秒是硬编码；合法长连接（SSH、IMAP IDLE）被静默关闭，且没有配置入口。

## What Changes

- 新增 `handshakeTimeoutSeconds`（默认 10，0 禁用）：新建连接从装配开始等待 `hello` / `authorized` 的超时；超时按建链失败处理并关闭该 WebSocket。复用连接不适用。实现位置在 `move-ws-auth-into-acquire-ready` 引入的 `WsChannelAuthenticator`。
- `connect` 失败回调先比对 generation；只有当前 generation 的失败才回复 `failure` 并关闭 WebSocket，迟到失败忽略。
- 新增 `targetIdleSeconds`（默认 900，0 禁用）：服务端目标连接的空闲关闭时间改为可配置，接入目标 `IdleStateHandler`。
- 不改变控制消息格式、鉴权方式与数据帧格式。

## Capabilities

### New Capabilities

- 无

### Modified Capabilities

- `wsl-proxy`: 超时与失败语义增加控制握手/授权超时、迟到失败过滤、目标空闲可配置。

## Impact

- 代码：`WsClientHandler`（握手/授权超时）、`WsProxyControlHandler`（失败 generation 校验、目标 IdleStateHandler 配置）、`WslServer.Configuration`（`targetIdleSeconds`）。
- 规格：`wsl-proxy` 的“超时与失败语义”。
- 测试：hello 缺失、授权无响应、迟到失败、目标空闲 0/自定义值。
- 兼容性：新增配置项有默认值，不改变线上消息；旧配置无需修改。
