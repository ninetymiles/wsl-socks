# Tasks

## 1. 数据面背压

- [x] 1.1 `WsProxyRawToWs` 写入后检查 `mOutput.isWritable()`；不可写时暂停源 `autoRead`
- [x] 1.2 `WsProxyWsToRaw` 同上
- [x] 1.3 新增 `WritabilityRelayHandler`，目的 channel 恢复可写时打开源 `autoRead`；随隧道结束或目标清理移除，不残留
- [x] 1.4 目的关闭时 relay 只恢复源 `autoRead`，不主动关闭源；关闭由现有 close 路径负责
- [x] 1.5 `release0` 归还前显式恢复 `autoRead`，避免暂停状态跨隧道传播

## 2. 测试

- [x] 2.1 `WsProxyRawToWsTest`：目的 `isWritable=false` 时源 `autoRead=false`，且暂停后不再转发新的源读取（目的用 mock）
- [x] 2.2 `WsProxyWsToRawTest`：同上（WS 源方向）
- [x] 2.3 `WritabilityRelayHandlerTest`：`channelWritabilityChanged` 可写时恢复源 `autoRead`
- [x] 2.4 `WritabilityRelayHandlerTest`：目的 `channelInactive` 只恢复源 `autoRead`，不主动关闭源
- [x] 2.5 relay 清理：`release0` / `closeTarget` 后 pipeline 不残留 relay（并入现有池与 barrier 断言）
- [x] 2.6 `ConnectionPoolIntegrationTest`：端到端背压传播，只断言最终恢复传输，不断言时序或内存
- [x] 2.7 `WebSocketChannelPoolManagerTest`：暂停态 WebSocket 归还后再 acquire，能收到 `success`

## 3. 验证

- [x] 3.1 `./gradlew test` 与 `openspec validate --all --strict` 通过
- [x] 3.2 更新 `openspec/specs/wsl-proxy/design.md` 的 Known gaps（G13）与数据面说明

## Workflow follow-up

- 评审通过后实现；完成后归档变更并验证归档结果。
