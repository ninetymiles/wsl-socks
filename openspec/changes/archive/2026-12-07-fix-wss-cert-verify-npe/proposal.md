# Proposal

## Why

`WslLocal.Configuration.proxyCertVerify` 是 `Boolean`，配置文件中省略该项时保持 null；`PooledWsClientInitializer` 直接执行 `!mConfig.proxyCertVerify`，在 `wss` 场景下拆箱 NPE。结果是：使用可信证书、按 README 建议省略 `proxyCertVerify` 的用户无法建链，`wss` 实际不可用。

这是 P0 可用性 bug，与 `harden-ws-handshake` 中的其他安全收紧相互独立，因此拆出单独修复。

## What Changes

- `proxyCertVerify` 为 null 时按 `true` 处理：默认校验证书，不再拆箱 NPE。
- 显式 `proxyCertVerify=false` 保持现有行为：接受任意证书（自签场景）。
- 显式 `proxyCertVerify=true` 保持校验证书。
- 不改变 `proxy2`、控制消息、授权算法或数据面；SSL context 初始化失败的 fail-fast 仍由 `harden-ws-handshake` 负责。

## Capabilities

### New Capabilities

- 无

### Modified Capabilities

- `wsl-proxy`: 明确 `wss` 场景下 `proxyCertVerify` 的默认值语义，未配置时按 `true` 校验且不得因空值失败。

## Impact

- 代码：`WslLocal.Configuration` / `PooledWsClientInitializer`。
- 测试：`wss` + 未配置（不 NPE、默认校验）、显式 false（跳过）、显式 true（校验）、自签证书默认失败。
- 文档：README 已写明“可信证书可省略或设为 true”，修复后与文档一致；发布说明标注默认校验证书。
- 关系：从 `harden-ws-handshake` 拆出；该变更后续只保留 SSL 初始化失败快速失败、子协议、默认监听、auth/日志等部分。
