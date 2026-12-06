# Tasks

## 1. 证书与 TLS

- [ ] 1.1 `proxyCertVerify` 未配置时按 `true` 处理，移除 `Boolean` 拆箱；用 `wss` + 未配置的测试覆盖，断言不再 NPE
- [ ] 1.2 SSL context / 证书加载失败时客户端建链失败、服务端启动失败，不进入无 TLS pipeline；用证书缺失/损坏测试覆盖
- [ ] 1.3 保留显式 `proxyCertVerify=false` 的跳过校验行为；用自签证书测试覆盖

## 2. 子协议与默认安全

- [ ] 2.1 服务端校验 `Sec-WebSocket-Protocol` 包含 `proxy2`，缺失/不匹配时拒绝握手；用缺少子协议、错误子协议、正确子协议三条测试覆盖
- [ ] 2.2 非 loopback 监听且 `proxyUid` 为空时输出启动 WARN；用配置测试捕获日志

## 3. 授权与日志

- [ ] 3.1 `ControlAuthBuilder` 显式 UTF-8；token 改用恒定时间比较；nonce 改用 `SecureRandom`；用非 ASCII 主机名与 token 校验测试覆盖
- [ ] 3.2 移除 `Configuration.toString()` 中的 `proxyUid`/`sslKeyPassword`，移除授权 header/token/credential 日志；用日志断言测试覆盖
- [ ] 3.3 保留认证成功/失败的 INFO/WARN 结果日志
- [ ] 3.4 服务端未启用 auth 时，收到 `authorization` 直接回 `authorized` 并忽略 token；用“客户端配置 proxyUid、服务端未配置”的不对称场景测试覆盖，断言不再挂起

## 4. 验证

- [ ] 4.1 `./gradlew test` 与 `openspec validate --all --strict` 通过
- [ ] 4.2 更新 README 中 `proxyCertVerify` 的默认语义与子协议要求
- [ ] 4.3 更新 `openspec/specs/wsl-proxy/design.md` 的 Known gaps（G4/G11/G12/G17/G18）

## Workflow follow-up

- 评审通过后实现；完成后归档变更并验证归档结果。
