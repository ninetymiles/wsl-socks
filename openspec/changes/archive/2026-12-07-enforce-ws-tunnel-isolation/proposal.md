# Proposal

## Why

池化 WebSocket 被复用时，旧隧道可能仍有数据帧在途。当前实现只保证“尽力避免”：

- 客户端在本地关闭时直接发送 `disconnect` 并归还连接，没有先停止本地 → WS 的写入。
- 服务端 `closeTarget` 把旧目标 handler 的移除调度到目标事件循环，但新的 `connect` 成功后立即挂载新 handler 并回复 `success`，不等旧目标清理完成。

结果：旧目标最后的数据帧可能在新隧道建立后写入新的本地连接或目标连接，造成静默串流/数据污染。当前 spec 的 MUST NOT 与实现不符。

## What Changes

- 客户端在本地关闭时，先在本地事件循环移除 `WsProxyRawToWs`，再发送 `disconnect`；写成功后才归还连接。保证 `disconnect` 之后不再有旧隧道的本地 → WS 写入。
- 服务端 `closeTarget` 返回一个清理 future：在旧目标的事件循环上移除 `WsProxyRawToWs` 并关闭目标后完成。
- 服务端处理新的 `connect` 时，必须等“旧目标清理完成 + 新目标 connect 成功 + generation 未变化”三者都满足，才挂载 `WsProxyWsToRaw` 并回复 `success`。
- 不新增协议消息、不改变数据帧格式、不提升 `proxy2` 版本；新客户端 + 新服务端严格不串流，旧组合行为不变。
- `disconnect` 仍保持 fire-and-forget，不增加额外 RTT。

## Capabilities

### New Capabilities

- 无

### Modified Capabilities

- `wsl-proxy`: 数据面复用语义从“尽力避免”升级为“新客户端 + 新服务端下 MUST NOT 串流”，并明确旧组合不承诺。

## Impact

- 代码：`PooledWebSocketConnector`（本地关闭时移除 `WsProxyRawToWs`）、`WsProxyControlHandler`（`closeTarget` 清理 future、`handleConnect` 等待屏障）。
- 规格：`openspec/specs/wsl-proxy/spec.md` 的“数据面转发 / 复用期间旧隧道串流”场景；`design.md` 的关闭矩阵与 G6。
- 测试：新增旧目标最后数据不进入新隧道的端到端用例、服务端屏障顺序单元测试、客户端停写顺序测试。
- 兼容性：不改变线上消息；旧客户端 + 新服务端天然不复用；新客户端 + 旧服务端仍属于“不支持复用”的组合，本变更不承诺。
- 关联：G1（`add-ws-target-closed-event`）与 G14（`keep-ws-on-connect-failure`）已归档；本变更基于当前 live spec 与 `WsProxyControlHandler` 的 `closed`/`failure`/generation 分支实现，只叠加复用屏障。与 `cleanup-ws-lifecycle` 无逻辑依赖，但共享 `WsProxyControlHandler`，建议本变更先落。
