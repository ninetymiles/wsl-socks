# Design

## Context

`WslLocal.Configuration.proxyCertVerify` 是 `Boolean`。默认构造器与 `Wsl.local(Properties)` 在配置缺省时保持 null；`PooledWsClientInitializer` 在 `wss` 分支直接 `!mConfig.proxyCertVerify`，触发 NPE。README 明确“可信证书可省略 `proxyCertVerify` 或设为 true”，因此该 NPE 直接破坏文档承诺的用法。

## Goals / Non-Goals

**Goals:** 未配置时默认校验证书；消除 NPE；保留显式 false 的自签场景。
**Non-Goals:** 不处理 SSL context 初始化失败后的明文降级（仍在 `harden-ws-handshake`）；不改变子协议、授权、数据面。

## Decisions

### D1. 读取时做 null 安全

在 `PooledWsClientInitializer` 使用：

```java
boolean verify = !Boolean.FALSE.equals(mConfig.proxyCertVerify);
if (!verify) {
    builder.trustManager(InsecureTrustManagerFactory.INSTANCE);
}
```

- null → `true`（校验证书）。
- `Boolean.FALSE` → 跳过校验。
- `Boolean.TRUE` → 校验证书。

不改变 `Configuration` 字段类型，避免影响 builder/Properties 的“是否显式配置”语义。

### D2. 默认值语义

- 配置文件省略 `proxyCertVerify`：默认 `true`。
- 显式 `proxyCertVerify=false`：保留自签场景。
- 显式 `proxyCertVerify=true`：与默认一致。
- `Configuration(String addr, int port, URI uri, String uid)` 仍设置 `Boolean.FALSE`，这是代码级自签便捷构造器，属于显式配置，不受默认值影响。

### D3. 测试

- 单测：`proxyCertVerify` 为 null 时构造 `PooledWsClientInitializer` 不抛 NPE。
- 集成负例：`wss` + 省略 `proxyCertVerify`，对自签服务端按默认 `true` 校验证书而失败。
- `wss` + `proxyCertVerify=false`：复用现有 `WslLocalTest.testWssProxyIgnoreCert`，不新增重复用例。
- 不单列显式 `proxyCertVerify=true`（与省略同路径）；不构造“可信证书成功”用例：现有 `test.cert.pem` 为自签，默认信任链无法接受，为一次 null 修复引入信任链设施不划算。
- 复用现有 TLS 测试资源，避免新增真实外网依赖。

### D4. 不在本变更处理

- SSL context 初始化失败后的静默明文降级：由 `harden-ws-handshake` 的 SSL fail-fast 决策处理。
- 服务端子协议、默认监听、auth/日志：仍由 `harden-ws-handshake` 处理。

## Risks / Trade-offs

- [默认校验可能让依赖自签且未显式 false 的现有用户失败] → README 已要求自签时设置 false；发布说明标注默认值收紧。
- [代码级构造器仍默认 false] → 仅影响显式使用该构造器的调用方；配置文件路径按 true。

## Migration Plan

1. 修改 `PooledWsClientInitializer` 的 null 安全判断。
2. 增加/调整 TLS 测试：省略、false、true。
3. 更新 README/发布说明中的默认语义（如已有描述则只校正）。
4. 从 `harden-ws-handshake` 中移除 G4 的证书默认值部分，保留 SSL fail-fast。
