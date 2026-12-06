# Tasks

## 1. 数据面背压

- [ ] 1.1 `WsProxyRawToWs` 写入后检查 `mOutput.isWritable()`；不可写时暂停源 `autoRead`
- [ ] 1.2 `WsProxyWsToRaw` 同上
- [ ] 1.3 新增 `WritabilityRelayHandler`，目的 channel 恢复可写时打开源 `autoRead`
- [ ] 1.4 目的关闭时关闭/恢复源，避免永久 paused

## 2. 测试

- [ ] 2.1 慢目的端：源停止读取，outbound 不超过水位 + 单帧
- [ ] 2.2 目的恢复读取：源恢复
- [ ] 2.3 目的关闭：源不会卡在 paused
- [ ] 2.4 双向同时拥塞：两边都能恢复
- [ ] 2.5 控制消息延迟：记录并验证不会破坏 disconnect/closed 语义

## 3. 验证

- [ ] 3.1 `./gradlew test` 与 `openspec validate --all --strict` 通过
- [ ] 3.2 更新 `openspec/specs/wsl-proxy/design.md` 的 Known gaps（G13）与数据面说明

## Workflow follow-up

- 评审通过后实现；完成后归档变更并验证归档结果。
