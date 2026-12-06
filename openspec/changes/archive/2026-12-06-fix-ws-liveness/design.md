# Design

## Context

服务端 `WsProxyControlHandler` 为每条 WebSocket 维护单调递增的 generation（`ATTR_GENERATION`）：`closeTarget` 与每次 `handleConnect` 都会递增。成功回调已校验 generation，失败回调没有，因此同一 WebSocket 上迟到的旧失败会关闭仍有活跃目标的新隧道。

握手/授权超时已由 `WsChannelAuthenticator` 以固定 10 秒实现并有单元测试覆盖；目标连接空闲仍为固定 900 秒。两者本次都不引入配置。

## Goals / Non-Goals

**Goals:** 迟到失败不影响新隧道。
**Non-Goals:** 不新增握手/目标空闲配置；不改变成功路径；不改变默认行为。

## Decisions

### D1. `connect` 失败回调校验 generation

- 在 `handleConnect` 中捕获 `final int gen`。
- 失败监听器先比较 `generation(ctx).get() == gen`；不一致直接返回，不写 `failure`、不关闭 WebSocket。
- 一致时保持现有行为：回复 `failure` 并关闭 WebSocket。
- 选择理由：与成功回调和 `onTargetClosed` 使用同一套 generation 语义，约 5 行改动，不新增状态或协议字段。
- 为可测性，把失败分支抽成 package-private 方法 `handleConnectFailure(ctx, gen, address, port)`：生产路径由 connect future 监听器调用；测试中用 `EmbeddedChannel` 直接以不同 generation 调用，避免依赖 15 秒连接超时或不可达地址。
- 备选：新增 pending-connect 令牌对象；现有 int generation 已够用，不引入额外结构。

**generation 的作用域与比对位置：**

- 比对完全在服务端完成，针对的是“服务端连接目标”的 TCP connect future 失败，不是客户端本地连接断开。
- generation 是每条 WebSocket 的私有通道属性（`ATTR_GENERATION`），不上线缆；客户端不感知，也不需要判断。失败监听器闭包持有该 WebSocket 的 `ctx`，因此天然知道失败属于哪条 WebSocket，只需判断它是否还是最新一代请求。
- 不存在“失败带上 generation、由中心 manager 路由匹配”的机制：`WsProxyControlHandler` 虽是 `@Sharable`，但状态全挂在 `ctx.channel()` 上，天然按 WebSocket 隔离。
- 客户端的“取消”只发送不带 generation 的 `disconnect`；服务端处理时递增自己的计数器，旧 connect 的迟到失败随即对不上。
- 客户端侧不参与该判断：每个本地请求有独立的 `Tunnel`，A 的失败只上报 A 的本地连接，A/B 之间的隔离由 `mFinished` / `mLocalClosed` 保证。
- 其他两类断开不在本变更范围：用户取消导致的本地 socket 关闭由 `Tunnel` 处理；WebSocket 断开由 `channelInactive` / closeFuture 处理。

## Risks / Trade-offs

- [迟到失败被忽略] → 旧请求的本地连接已关闭，不影响用户可见结果。
- [失败时 generation 恰好未变化] → 说明没有新请求接管隧道，按原行为关闭即可。
- [与 `keep-ws-on-connect-failure` 的关闭语义交叉] → 本变更只补充过滤；是否关闭 WebSocket 由该变更后续调整，过滤条件保持成立。

## Migration Plan

1. 实现失败回调 generation 校验并补充测试：迟到失败用 `EmbeddedChannel` 单元测试，当前 generation 失败用“连接关闭端口”的集成用例。
2. 回归：迟到失败、当前 generation 失败、正常建链与复用。
