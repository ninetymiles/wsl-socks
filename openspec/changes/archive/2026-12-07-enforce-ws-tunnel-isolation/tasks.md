# Tasks

## 1. 客户端停写屏障

- [x] 1.1 在 `PooledWebSocketConnector.Tunnel.onLocalClosed` 中，于本地事件循环先移除 `WsProxyRawToWs`，再发送 `disconnect`；用 EmbeddedChannel 断言可观察行为：本地关闭时已读入的字节先于 `disconnect` 被写出，之后不再产生新的本地 → WS 帧（不断言 `remove` 与 `writeAndFlush` 的内部调用顺序）
- [x] 1.2 保持“`disconnect` 写成功后 release、写失败关闭 WebSocket 而不入池”的既有顺序；该分支为现有行为，不单独构造写失败测试

## 2. 服务端清理 barrier

- [x] 2.1 `closeTarget` 返回清理 future：在旧目标事件循环移除 `WsProxyRawToWs` 并关闭目标后完成；无目标时返回已完成 future；已有在途清理时复用同一 future；目标已关闭或 handler 已不在时 future 也必须完成（幂等），避免屏障悬挂
- [x] 2.2 `handleConnect` 等“旧目标清理完成 + 新目标 connect 成功 + generation 未变化”后再挂 `WsProxyWsToRaw` 并回复 `success`；用可控清理 future 断言清理未完成时没有 `success`
- [x] 2.3 generation 前进路径：barrier 未放行时同一 WS 又收到 `connect C`，断言 B 不挂 handler、不回复 `success`；用单元测试覆盖

## 3. 端到端隔离

- [x] 3.1 测试基建：让 EchoServer / 目标夹具支持“关闭前最后一写”（可编程的最终写后关闭），不依赖 `Thread.sleep` 抢窗口
- [x] 3.2 方向 1：客户端本地关闭时塞入一条待发送数据，断言服务端在 `disconnect` 前收到它，`connect B` 后不再收到 A 的帧
- [x] 3.3 方向 2：目标 A 在关闭前写一个标记字节，客户端释放后立即建立 B，断言 B 的本地 socket 收不到该字节

## 4. 文档与验证

- [x] 4.1 更新 `openspec/specs/wsl-proxy/design.md`：关闭矩阵补充“旧目标清理完成前不 success”，G6 标记为已解决
- [x] 4.2 G1/G14 已归档；实现前以当前 live spec 与 `WsProxyControlHandler` 为基线，确认“数据面转发”delta 不覆盖 `closed`/`failure` 分支
- [x] 4.3 运行 `./gradlew test` 与 `openspec validate --all --strict` 通过

## 5. 裁剪说明：不新增的测试

以下用例评审后判定为过度测试，不纳入本变更；若实现过程中发现对应路径实际可达，再单独补充。

- 原 1.2（`disconnect` 写失败 → 关闭 WS 而非入池）：分支为现有行为，本次只调整移除 handler 的位置；稳定制造写失败需要人工坏通道，成本高、信号低。
- 原 1.3（本地 pipeline 已销毁 / remove 失败仍 release）：`closeFuture` 监听器执行时 pipeline 尚未销毁，该防御分支生产几乎不可达；测试不可达路径测的是实现健壮性而非需求。
- 原 2.1 的 future 身份断言（重复调用复用同一 future）：白盒断言，由 2.1 的幂等行为与 2.2 的顺序断言间接覆盖。
- 原 2.3（清理永不完成 → 10 秒超时关闭 WS）：测的是未改动的客户端超时逻辑，现有 `testReusedConnectionRetriedAfterConnectTimeout` 已覆盖 connect 响应超时与重试；复现需卡住 EventLoop 并等待 10 秒常量。
- 原 3.3（G1 交互断言“不引入额外等待”）：G1 路径已有 `testTargetClosedSendsClosedEventAndKeepsWebSocket` 等测试覆盖；负向计时断言不稳定且不锁定行为，改由 3.3 方向 2 覆盖目标正常关闭路径。
- 原 3.4（旧客户端 + 新服务端）：本次不改服务端对旧客户端的路径；`testTargetClosedWithWebSocket` 已覆盖“一次 connect、关 WS、目标被关闭”，兼容矩阵保留为文档承诺。

## Workflow follow-up

- 按项目评审要求审查 proposal/design/spec/tasks 后再进入实现。
- 实现完成后归档变更并验证归档结果。
