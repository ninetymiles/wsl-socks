# Tasks

## 1. 修复

- [x] 1.1 `PooledWsClientInitializer` 使用 null 安全判断：`!Boolean.FALSE.equals(proxyCertVerify)`，未配置按 `true`
- [x] 1.2 保留显式 `proxyCertVerify=false` 的 `InsecureTrustManagerFactory`
- [x] 1.3 保留显式 `proxyCertVerify=true` 的默认信任链校验

## 2. 测试

- [x] 2.1 新增单测：`proxyCertVerify` 保持 null 时构造 `PooledWsClientInitializer` 不抛 NPE
- [x] 2.2 新增集成负例：`wss` + 省略 `proxyCertVerify`，对自签服务端按默认 `true` 校验证书而失败
- [x] 2.3 复用现有 `WslLocalTest.testWssProxyIgnoreCert` 覆盖 `proxyCertVerify=false` 自签建链成功，不新增重复用例
- [x] 2.4 复用现有 TLS 测试资源，避免新增真实外网依赖；不单列显式 `proxyCertVerify=true`（与省略同路径），不构造“可信证书成功”用例（现有自签 fixture 无法被默认信任链接受）

## 3. 文档与关系

- [x] 3.1 校正 README/发布说明中 `proxyCertVerify` 默认语义
- [x] 3.2 从 `harden-ws-handshake` 移除 G4 的证书默认值部分（保留 SSL fail-fast）
- [x] 3.3 更新 `openspec/specs/wsl-proxy/design.md` Known gaps 的 G4 状态

## 4. 验证

- [x] 4.1 `./gradlew test` 与 `openspec validate --all --strict` 通过

## Workflow follow-up

- 评审通过后实现；完成后归档变更并验证归档结果。
