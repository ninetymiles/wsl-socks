# Tasks

## 1. 服务端

- [ ] 1.1 `handleConnect` 失败时只写 `failure`，移除 `CLOSE`；保留 `ATTR_AUTHORIZED`
- [ ] 1.2 确认目标失败后 WS 上没有残留数据 handler、`ATTR_TARGET` 为 null
- [ ] 1.3 `reject` 路径仍关闭 WS；用测试断言两类响应行为不同

## 2. 客户端

- [ ] 2.1 `WsClientHandler` 区分 `failure` 与 `reject`；`failure` 不写 `CLOSE`
- [ ] 2.2 `Tunnel.onConnectFailed()`：置 `mFinished` → fire `REMOTE_FAILED` → 调度 `pool.release`，不发 `disconnect`
- [ ] 2.3 覆盖本地先关闭、failure 后到达、WS 已 inactive（旧服务端）三种竞态
- [ ] 2.4 失败后同一条 WS 再次 `connect` 成功复用，且授权状态保留

## 3. 依赖与兼容

- [ ] 3.1 先实现/合并 `fix-ws-liveness` 的 generation 校验；用迟到 failure 测试验证不误伤新隧道
- [ ] 3.2 旧客户端 + 新服务端：旧客户端收到 failure 自行关闭，服务端正常清理
- [ ] 3.3 新客户端 + 旧服务端：旧服务端关闭 WS，客户端按 inactive 处理

## 4. 验证

- [ ] 4.1 `./gradlew test` 与 `openspec validate --all --strict` 通过
- [ ] 4.2 更新 `openspec/specs/wsl-proxy/design.md` 的 Known gaps（G14）与关闭矩阵
- [ ] 4.3 与 `add-ws-target-closed-event` 协调“控制消息协议”delta，避免同段冲突

## Workflow follow-up

- 评审通过后实现；完成后归档变更并验证归档结果。
