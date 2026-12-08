# Tasks

## 1. SSL 初始化失败

- [x] 1.1 客户端在 `WslLocal.start()` / `WebSocketChannelPoolManager.init()` 阶段构建 SSL context，失败即拒绝启动；`PooledWsClientInitializer` 不再吞掉 `SSLException` 后跳过 TLS handler。用证书/密钥损坏或不可读的测试覆盖
- [x] 1.2 服务端 `WslServer.start()` 在证书/密钥加载或 SSL context 初始化失败时抛出，由 `Wsl.server()` 记录错误并终止启动；测试断言启动失败且不会以明文监听
- [x] 1.3 `proxyCertVerify` 的默认值与 NPE 修复已由已归档的 `fix-wss-cert-verify-npe` 落地，本变更不重复

## 2. 子协议与默认安全

- [x] 2.1 服务端校验 `Sec-WebSocket-Protocol`：读取全部头值（可能多行），逐个按逗号拆分并 trim，要求包含 `proxy2`；缺失或不匹配时返回 400 并关闭，不添加握手 handler。按“缺少子协议 / 错误子协议 / 正确子协议”三条测试覆盖
- [x] 2.2 改造 `WslServerTest` 中未携带 `Sec-WebSocket-Protocol` 的现有 WebSocket 握手用例，使其显式发送 `proxy2`
- [x] 2.3 非 loopback 监听且 `proxyUid` 为空时输出启动 WARN；用配置测试捕获日志

## 3. 授权与日志

- [x] 3.1 `ControlAuthBuilder` 对 secret/address/nonce 显式使用 UTF-8；token 比较改为对 Base64 解码字节的 `MessageDigest.isEqual`；nonce 改用共享 `SecureRandom` 生成 32 字节。用非 ASCII 主机名测试覆盖
- [x] 3.2 token 为 null、非 Base64 或长度不一致时按认证失败处理，不抛异常；同时处理 `ControlAuthBuilder.build()` 返回 null 的情况。用边界测试覆盖
- [x] 3.3 无条件脱敏：`WslServer.Configuration.toString()` 移除 `proxyUid`/`sslKeyPassword`（或固定占位符），移除或改写 `WsProxyControlHandler` 构造器的 `config` TRACE；用 TRACE 级别日志断言凭据不出现
- [x] 3.4 保留认证成功/失败的 INFO/WARN 结果日志，并断言其可见
- [x] 3.5 服务端未启用 auth 时，收到 `authorization` 直接回 `authorized` 并忽略 token；用主动发送 `authorization` 并等待 `authorized` 的客户端测试覆盖（当前 pooled 客户端因 `hello` 无 nonce 已直接 ready，测试需显式发送该消息）

## 4. 验证

- [x] 4.1 `./gradlew test` 与 `openspec validate --all --strict` 通过
- [x] 4.2 更新 README：说明服务端要求 `Sec-WebSocket-Protocol: proxy2`、缺失时返回 400；`proxyCertVerify` 默认语义已由既有文档覆盖，不重复修改
- [x] 4.3 更新 `openspec/specs/wsl-proxy/design.md` 的 Known gaps（G11/G12/G17/G18）；G4/G10 已由已归档变更解决，不重复处理

## Workflow follow-up

- 评审通过后实现；完成后归档变更并验证归档结果。
