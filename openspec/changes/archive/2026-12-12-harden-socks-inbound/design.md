# Design

## Context

见 `proposal.md - Why`。当前实现的相关事实：

- `Socks5InitialRequestHandler` 在收到 `Socks5InitialRequest` 后直接按配置回复 `PASSWORD` 或 `NO_AUTH`，不读取 `request.methods()`。
- 认证开关的判定是 `authUser != null && authPassword != null`，HTTP 入站则是"任一非空即启用"。
- `Socks5CommandRequestHandler` 的 `BIND` 与 `UDP_ASSOCIATE` 分支不看 `proxyUri`，直接本地 `ServerBootstrap` / `Bootstrap`。
- `BridgeChannelHandler.channelRead` 对每条消息先 `retain` 再 `writeAndFlush`，而该 handler 继承自 `ChannelInboundHandlerAdapter`，不会自动释放入站消息，写路径又只释放一次引用。
- `Socks5CommandRequestHandlerTest` 中两个 `FIXME` 空测试恒为通过。
- 主 `design.md` 的控制消息表、状态机与目标生命周期仍写着"failure 后关闭 WebSocket"，与 as-built 的"保留 WS 并归还池"矛盾。
- 同一个"对端连通后回响应"动作存在两套写法：SOCKS 直连在 connect future 监听器里直接写 SUCCESS；HTTP 直连却在 connect 成功后向远端管线挂一个 state handler，等 `BridgeChannelInitializer` 在 `channelActive` fire 的 `REMOTE_READY` 才回 200。对出站 `NioSocketChannel`，Netty 先执行 connect 监听器再 fire `channelActive`，两者携带相同信息且 future 更早；`BridgeChannelInitializer` 的所有装配在 connect 完成前已就绪，等待事件没有任何新增语义。该写法能工作完全依赖上述 Netty 内部顺序，且订阅者必须恰好在 connect 监听器内挂载。生产装配中 HTTP 不设置 `mGroup`，远端与本地共用事件循环，连跨循环 dispatch 的理由都不存在。

## Goals / Non-Goals

**Goals:**

- 隧道模式下不再静默绕开隧道开本地端口。
- SOCKS5 认证协商符合 RFC 1928 §3 的选择语义，认证开关与 HTTP 入站一致。
- 修掉直连转发的引用计数错误，行为保持"字节透传"。
- 让测试能真实反映协议行为，去掉恒真的空测试。

**Non-Goals:**

- 不做 BIND/UDP 的隧道化协议扩展（需要新的控制消息与数据面帧，另立变更）。
- 不修直连模式 UDP 中继的可用性（见下方已知缺口）。
- 不改连接池与服务端；HTTP 入站的改动仅限认证开关、凭据比较与直连建链信号（见 D3/D6/D7）。

## Decisions

### D1 隧道模式下在命令分发处统一拒绝 BIND/UDP

在 `Socks5CommandRequestHandler` 处理命令前判断：`proxyUri != null` 且命令不是 `CONNECT` 时，回复 `COMMAND_UNSUPPORTED` 并关闭连接，不进入 BIND/UDP 分支。

- 替代方案 A：把 BIND/UDP 隧道化。需要新增 `bind`/`bound`/`accepted` 控制消息、服务端监听生命周期、以及 UDP 的目标地址封装，属于独立设计与独立变更。
- 替代方案 B：保留本地直连但输出 WARN。拒绝的原因不是"实现成本"，而是受限网络中本地直连要么失败、要么绕过隧道路由策略，静默成功比失败更危险。
- 选择统一拒绝的另一个原因是它把"支持范围"收敛到一个可测试的前置判断，而不是分散在两条分支里。

### D2 按客户端方法列表协商认证

读取 `request.methods()`：

1. 客户端列表包含所选方法才回复该方法；
2. 否则回复 `Socks5AuthMethod.UNACCEPTED`（`0xFF`）并关闭连接；
3. 不再回复客户端未声明的方法。

选择依据：RFC 1928 §3 要求服务端从客户端提供的方法中选择；现有实现在"服务端要求密码认证、客户端只提供 NO_AUTH"时会回复 `PASSWORD`，属于协议违规，客户端只能报一个含义模糊的认证失败。

### D3 认证开关统一为"成对配置才启用"

SOCKS 已经是 `authUser != null && authPassword != null`；HTTP 的 `authorize()` 目前是"两者都为空才放行"，只配一项就会启用认证，而 `basicCredential` 会把缺失项拼成字符串 `null`，实际等价于永远 407。本次把 HTTP 改为与 SOCKS 一致：两项都配置才启用认证，否则不启用，并在本地代理启动时输出 WARN。

- 替代方案 A：把 SOCKS 对齐到 HTTP（任一非空即启用）。会让部分配置下的 SOCKS 变成"要求认证"，并同样出现"必须发送字面量 `null` 才能通过"的荒谬凭据，不可取。
- 替代方案 B：只配一项时拒绝启动。语义最明确，但会阻断一个已经在跑的配置；折中为不启用认证 + WARN。
- 选择"不启用认证 + WARN"：与现有 SOCKS 行为一致，改动只落在 HTTP 判定与一条启动日志；WARN 避免运维误以为已开启认证。

### D4 直连转发去掉多余的 retain

`BridgeChannelHandler` 是 `ChannelInboundHandlerAdapter`，入站消息所有权在本 handler。正确写法是先判断目的通道：

- 目的 active：`writeAndFlush(msg)`，写路径接管所有权；
- 目的不 active：`ReferenceCountUtil.release(msg)`。

不引入 `retain`，也不引入新的流控逻辑。直连模式的背压仍作为已知缺口保留，避免本次变更同时改行为与资源模型。

### D5 测试替换而不是删除覆盖点

两个 `FIXME` 空测试所在的位置正好是"隧道模式建链成功/失败"的 SOCKS 协议面，但这两条路径已被 `ConnectionPoolIntegrationTest` 用真实 SOCKS 客户端覆盖。因此本次：

- 在 `Socks5CommandRequestHandlerTest` 用真实 `proxyUri` 配置 + `EmbeddedChannel` 覆盖"隧道模式 BIND/UDP 被拒绝"（拒绝发生在建链前，不需要真实连接服务端）；
- 删除两个恒真空测试，避免覆盖率与 CI 被误导；
- 补齐认证协商与"只配一项凭据"的用例。

### D6 凭据恒定时间比较

`Socks5PasswordAuthRequestHandler` 与 HTTP 的 `authorize()` 都改用 `MessageDigest.isEqual` 比较 UTF-8 字节。

- 替代方案：保留 `equals`。实现最省，但泄露长度与前缀的时序信息，且与 WebSocket 侧 `ControlAuthBuilder.matches` 的恒定时间做法不一致。
- 成对配置语义保证参与比较的两个字段都非空，因此不需要空值兜底；HTTP 侧也不再出现 `"user:null"` 这样的凭据。

### D7 HTTP 直连改用 connect promise，事件语义收窄到隧道模式

就绪信号按"一次性结果用 promise，管道级里程碑才用事件"的原则归位：

1. HTTP 直连在 connect future 成功监听器里直接执行本地装配（写 200 + 摘除 `ReadTimeoutHandler`/`HttpServerCodec`/`HttpObjectAggregator`/自身），与隧道 `REMOTE_READY` 分支共用同一个私有方法；`mGroup` 导致远端与本地不同事件循环时 dispatch 到本地事件循环，同循环时内联执行。不再向直连远端管线挂 state handler。
2. 删除 `BridgeChannelInitializer` 中 `channelActive` fire `REMOTE_READY` 的 handler。此后三条直连通路（SOCKS 直连、HTTP 直连、BIND accept）的就绪信号统一为 connect/accept future。
3. `WslLocal.RemoteStateEvent` 保留，但仅隧道模式使用：`REMOTE_READY` 只由 `WsClientHandler` 在收到服务端 `success` 控制消息时触发，`REMOTE_FAILED` 只由 `WsClientHandler`/`PooledWebSocketConnector` 在隧道失败时触发。隧道模式没有可听的 connect future（WebSocket 由池预先建立，"就绪"=服务端确认目标连通），事件在那里是真需求。

- 替代方案 A：保留 HTTP 直连的事件写法，仅把触发顺序写成文档契约。否决原因：冗余一跳加实现细节依赖本身就是缺陷源，文档化是把脆弱性固化；promise 化后对外行为与测试契约（200/406、建链后数据回显）完全不变。
- 替代方案 B：隧道模式也改成 promise（由 `WsClientHandler` 持有一个 `Promise`）。更彻底但牵动池化重试与释放路径，超出本次范围；记录为已知缺口。

### D8 建链时序与建链前数据

隧道 `CONNECT` 的时序调整为：

1. 命令解码完成后 `setAutoRead(false)`，并保留 `Socks5CommandRequestDecoder` 与 `Socks5CommandRequestHandler`，不在此时摘除。
2. Netty 的 `Socks5CommandRequestDecoder` 在 `SUCCESS` 状态会把命令之后的剩余字节**立即**作为 `ByteBuf` 抛出（`out.add(in.readRetainedSlice(readableBytes))`），不会留在解码器的 cumulation 里。因此命令处理器覆写 `channelRead`：`mConnecting` 期间把紧随命令到达的 `ByteBuf` 暂存到每条连接私有的 `mPending`。该 handler 移除 `@Sharable`（实例本就每连接一个），暂停读取把暂存上界限制为一次读取量。
3. 建链成功时，`WsClientHandler` 把本地侧 handler 装配调度到本地 channel 的事件循环，并在其后 fire `REMOTE_READY`；状态处理再把工作调度回本地事件循环，依次：摘除命令解码器、写 SOCKS SUCCESS、摘除 `Socks5ServerEncoder`、把 `mPending` 逐块 `fireChannelRead` 给已挂好的 `WsProxyRawToWs`、`setAutoRead(true)`、移除自身。装配任务与转发任务由同一线程按序提交到同一事件循环，保证装配先于转发。
4. 失败路径释放 `mPending`、写 FAILURE 并关闭连接，不恢复读取；本地先关闭时由 `closeFuture` 释放 `mPending`。

- 替代方案 A：新增“建链待转发缓冲”独立 handler 暂存字节。与把缓冲放进命令处理器等价，但多一个 handler 与一处管线装配；单连接一次读取的上界让内联暂存更简单。
- 替代方案 B：维持现状。对遵守 RFC（收到 SUCCESS 后再发数据）的客户端已经正确，但同一次写入携带命令与数据的客户端会被丢弃，且管线在 WebSocket 事件循环被修改。
- 纠正：初版 D8 认为“字节留在解码器 cumulation、摘除时流入转发 handler”，但 Netty 实现并非如此（见步骤 2）。满足“建链前数据不丢失”必须有且仅有一次读取量的缓冲，原“零新增缓冲状态”的判断不成立。

## Risks / Trade-offs

- **行为变更**：隧道模式下依赖 BIND/UDP 的客户端会从"本地可用"变为收到 `COMMAND_UNSUPPORTED`。缓解：错误响应足够明确，CHANGELOG 与 README 注明该限制。
- **配置变更**：只配一项凭据的 HTTP 配置会从"永远 407"变为"不启用认证"，属于 fail-open。缓解：启动 WARN + CHANGELOG 显式说明；不建议用配置开关保留旧行为。
- **拒绝分支的前置判断位置**：如果把判断放在命令分支内部，未来新增命令容易漏掉。缓解：在 `channelRead0` 顶部按命令类型集中判断，并保留现有 `COMMAND_UNSUPPORTED` 兜底。
- **`methods()` 为空**：Netty 的 `Socks5InitialRequestDecoder` 要求至少一个方法，因此不需要额外处理空列表；实现仍按"列表不含所选方法即 0xFF"处理。
- **建链期间本地读取暂停**：暂停窗口上界为池 acquire 超时（10s）与 connect 响应超时（10s）之和；期间客户端无法发送数据，但它本应在收到 SUCCESS 后才发送。失败路径关闭连接，不会留下永久暂停。

## Known Gaps（本变更不处理，建议归档时写入主 design.md）

| 建议编号 | 问题 | 影响 |
|---|---|---|
| G22 | 直连模式 UDP 中继不可用：解码器是 `ByteToMessageDecoder`，但 UDP 通道入站是 `DatagramPacket`，解码器不会被执行；回程消息缺少地址字段会在编码阶段 NPE；每数据报新建 UDP socket 且不回收 | UDP ASSOCIATE 只能拿到绑定地址，中继不工作 |
| G23 | 直连模式 BIND：忽略客户端声明的对端地址、BND.ADDR 返回通配地址、每次 accept 都向同一条 SOCKS 控制连接写 SUCCESS | 多对端接入会污染数据流 |
| G24 | 直连转发无背压 | 慢消费者会让 outbound buffer 无界增长 |
| G25 | 半关闭不传播 | 客户端 `shutdownOutput` 后读取响应可能被截断 |
| G26 | 隧道模式的就绪/失败仍是 fire-and-forget 事件：无重放、失败是第二个事件、无取消语义，多阶段命令不可组合 | 未来 BIND/UDP 隧道化需要 bound→accepted 等多阶段结果时，应改为 promise/session 协调器模型而非继续发明 `REMOTE_BOUND` 等新事件 |

## Migration Plan

- 无数据迁移。升级后隧道模式收到 BIND/UDP 会得到明确的 `COMMAND_UNSUPPORTED`，客户端可据此提示用户。
- 若必须保留隧道模式下的本地 BIND/UDP 行为，只能回滚本次版本；不建议以配置开关形式保留该泄漏路径。

## Open Questions

无。
