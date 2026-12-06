# Design

## Context

新建池化连接在 `Tunnel.assemble` 后由 `WsClientHandler` 等待 `hello`（启用 auth 时再等待 `authorized`）；当前只有发出 `connect` 后才启动 10 秒超时，因此握手/授权阶段没有超时。服务端 `handleConnect` 的失败回调没有 generation 校验。目标 `IdleStateHandler` 使用硬编码 900 秒。

## Goals / Non-Goals

**Goals:** 消除握手/授权挂起；迟到失败不影响新隧道；目标空闲可配置。
**Non-Goals:** 不改变成功路径的 10 秒 `connect` 响应超时；不引入重试策略；不改变目标空闲的默认行为（默认仍为 900 秒）。

## Decisions

### D1. 新增 `handshakeTimeoutSeconds`

- 在 `WsChannelAuthenticator`（由 `move-ws-auth-into-acquire-ready` 引入）中启动计时（默认 10 秒，0 禁用）；若该变更尚未落地，临时放在 `WsClientHandler` 新建连接阶段。
- 收到 `hello`、完成授权、ready 成功或失败时取消。
- 超时：fail ready / fire `REMOTE_FAILED`，关闭 WebSocket；由 `Tunnel` 的关闭监听关闭本地连接。复用连接不启动该计时。
- 选择理由：服务端未启用 auth、旧服务端、hello 丢失是现实场景；失败应快速反馈而不是依赖本地 900 秒 idle。
- 备选：固定 10 秒不可配；配置化更利于不同网络，保留 0 禁用。

### D2. `connect` 失败回调校验 generation

在 `handleConnect` 中捕获 `final int gen`，失败监听器先比较 `generation(ctx).get() == gen`；不一致直接 `return`，不写 `failure`、不关闭 WebSocket。成功路径已有同样校验，本次补齐失败路径。

### D3. 新增 `targetIdleSeconds`

- `WslServer.Configuration` 增加 `targetIdleSeconds`，默认 900，0 表示不添加目标 `IdleStateHandler`。
- `WsProxyControlHandler` 构造目标 pipeline 时使用该值。
- 与 `serverIdleSeconds` / `poolIdleSeconds` 解耦：目标空闲只影响目标连接，不影响 WebSocket 存活。
- 文档中说明：长连接场景可将 `targetIdleSeconds` 设为 0 或更大的值。

## Risks / Trade-offs

- [握手超时值过短] → 默认 10 秒，可配置；慢网络可调大。
- [旧服务端不支持 `authorization`] → 新客户端在 10 秒后失败而不是永久挂起；属于改进。
- [目标空闲 0 禁用] → 孤儿目标可能长期存在；由 `serverIdleSeconds` 的 WS 关闭与 disconnect 兜底。
- [generation 校验] → 迟到失败被忽略，旧请求的本地连接已关闭，不影响用户可见结果。

## Migration Plan

1. 先发布配置项与 generation 修复（服务端/客户端均可独立）。
2. 再启用 `handshakeTimeoutSeconds`；旧配置不写即默认 10 秒。
3. 回归：hello 缺失、授权无响应、迟到失败、目标 idle 0/自定义值、正常复用。
