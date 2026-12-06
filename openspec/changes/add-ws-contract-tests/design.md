# Design

## Context

现有 WebSocket 测试以 `WslLocalTest` / `WslServerTest` 的端到端黑盒为主，缺少按消息序列断言的协议契约测试；部分用例依赖 `www.example.com`、固定端口和 `Thread.sleep`。本变更只改测试与测试夹具，不改生产代码。

## Goals / Non-Goals

**Goals:**

- 用确定性的 fake WS 客户端/服务端覆盖协议不变量。
- 消除外部网络依赖、固定端口与不必要的 sleep。
- 为 G1/G6 的关闭与隔离语义提供可重复的测试基础。

**Non-Goals:**

- 不追求覆盖率数字；只覆盖协议关键路径。
- 不改变生产 API 或测试框架选型。

## Decisions

### D1. 测试夹具形态

优先使用 `EmbeddedChannel` + 手动驱动的任务队列来构造“客户端 WS ↔ 服务端 WS ↔ 目标”三段流水线；需要真实 TCP/TLS 行为时使用 `localhost` + 临时端口（`0`），不写死端口。

夹具提供：

- 消息记录器：按顺序记录控制消息与二进制帧，支持断言“在 success 之前没有 closed”“disconnect 后没有旧帧”。
- 可控目标：可主动关闭、可在关闭前写标记字节、可延迟响应。
- 可控池/事件循环：可注入目标空闲时间、握手超时等。

### D2. 覆盖矩阵

| 路径 | 用例 |
|---|---|
| 目标正常关闭 | 服务端发 `closed`；客户端本地关闭；连接可复用（G1） |
| 复用隔离 | 旧目标最后写不进入新本地/目标；旧本地最后写不进入新目标（G6） |
| 握手/授权超时 | 无 hello、无 authorized、复用连接不受影响 |
| 迟到失败 | 旧 connect 失败不关闭新隧道 |
| 握手失败 | 404/TLS/子协议缺失时本地收到失败而非挂起 |
| 控制消息异常 | 非法 JSON、`null`、未知 type/action |
| 池 | 归还准入、租约取消、acquire 超时、容量排队 |
| 鉴权 | 客户端+服务端端到端、UTF-8 主机名 |
| 数据面 | 65535/65536 边界、client→server 大帧 |
| 并发 | 多请求竞争池、释放/获取交错 |
| 兼容 | 旧客户端一条 WS 一次 connect、关闭 WS |

### D3. 去抖动

- 删除 `www.example.com` 等外部地址；使用 fake 目标或临时端口。
- 固定端口改为 `bind(0)` 后读取实际端口。
- `Thread.sleep` 改为 latch/future/事件驱动等待，设置合理超时。
- 全局 `Authenticator.setDefault` 在 `@AfterEach` 恢复。

## Risks / Trade-offs

- [EmbeddedChannel 与真实 Netty 行为差异] → 关闭/隔离类用例尽量用真实 localhost 连接；EmbeddedChannel 只用于消息序列与状态机。
- [测试夹具本身的复杂度] → 先覆盖 P0 路径，再逐步扩展；夹具放 `src/test/java`，不进入生产包。
- [已有测试改造范围] → 先新增，不删除；确认新用例可替代后再清理旧用例。

## Migration Plan

1. 引入夹具与消息记录器。
2. 新增关闭/隔离/超时/控制消息/池/鉴权/数据面用例。
3. 改造依赖外部网络、固定端口、sleep 的旧用例。
4. CI 中重复运行 3 次确认无抖动。
