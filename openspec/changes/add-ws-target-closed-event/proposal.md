# Proposal

## Why

池化隧道建立后，目标连接正常关闭时服务端不向客户端发送任何信号：服务端只清理自身转发状态并保留 WebSocket。客户端本地 socket 收不到 FIN，依赖 EOF 判断结束的协议（HTTP/1.0、SMTP、部分 CLI/数据库协议）会一直等待；HTTP 入站没有空闲关闭，可能永久挂起。池化后又不能简单关闭 WebSocket 来表达 EOF，否则每次目标关闭都会损失一条可复用连接。

## What Changes

- 控制协议新增服务端 → 客户端的 `closed` 事件：`{"type":"event","action":"closed","generation":<n>}`。
- 服务端在目标连接**正常关闭**且该目标仍是当前隧道时发送该事件；由 `disconnect`、新 `connect`、WebSocket 关闭或 connect 失败引起的目标关闭不发送。
- `success` 响应携带 `generation`，客户端保存本次隧道的 generation；收到 `closed` 时只在 generation 匹配时关闭本地连接，避免旧事件影响新隧道。
- 客户端 `WsClientHandler` 在 `success` 后保留在管道中，负责处理 `closed`；收到匹配事件后关闭本地连接，由既有本地关闭路径发送 `disconnect` 并归还池。
- 旧客户端不受影响：新增字段被 Gson 忽略，未知 `type=event` 被忽略；旧服务端不发送 `closed`，新客户端保持现有行为。
- 不改变 WebSocket 子协议名称、鉴权方式、数据帧格式与现有控制消息语义。

## Capabilities

### New Capabilities

- 无

### Modified Capabilities

- `wsl-proxy`: 数据面/关闭语义新增“目标正常关闭时服务端通知客户端”的控制事件，并定义 generation 关联与旧客户端兼容行为。

## Impact

- 代码：`WsProxyControlHandler`（目标关闭时发送事件、`success` 带 generation）、`WsClientHandler`（保留 handler、处理 `closed`）、`ControlMessage`（新增 `generation` 字段）、`WsProxyControlCodec`（无需改动，沿用现有编解码）。
- 规格：`openspec/specs/wsl-proxy/spec.md` 增加 `closed` 事件与目标关闭语义；`design.md` 更新关闭矩阵与 Known gaps（G1）。
- 测试：新增目标关闭 → 客户端收到 `closed` → 本地关闭 → 连接归还的端到端用例；旧客户端忽略新事件的兼容用例；迟到 `closed` 不误关新隧道的 generation 用例。
- 兼容性：协议向后兼容，不提升 `proxy2` 版本；需要服务端先行部署，客户端随后升级才能获得 EOF 通知。
