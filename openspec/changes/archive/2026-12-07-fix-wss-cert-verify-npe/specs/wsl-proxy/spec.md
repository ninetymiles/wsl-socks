# Spec Delta

## ADDED Requirements

### Requirement: WSS 证书校验默认值

当 `proxyUri` 使用 `wss` 且未配置 `proxyCertVerify` 时，客户端 SHALL 按 `true` 校验服务端证书，且 SHALL NOT 因该配置为空而失败。只有显式配置 `proxyCertVerify=false` 时，客户端才接受任意证书。

#### Scenario: 未配置 proxyCertVerify

- **WHEN** `proxyUri` 使用 `wss`，且配置中没有 `proxyCertVerify`
- **THEN** 客户端按 `true` 校验证书
- **AND** 不因 `proxyCertVerify` 为空而 NPE 或拒绝建链

#### Scenario: 显式跳过证书校验

- **WHEN** `proxyUri` 使用 `wss`，且显式配置 `proxyCertVerify=false`
- **THEN** 客户端接受任意服务端证书，包括自签证书

#### Scenario: 显式校验证书

- **WHEN** `proxyUri` 使用 `wss`，且显式配置 `proxyCertVerify=true`
- **THEN** 客户端校验证书链与主机名，校验失败时拒绝建链

#### Scenario: 默认校验拒绝自签证书

- **WHEN** `proxyUri` 使用 `wss`，未配置 `proxyCertVerify`，且服务端使用自签证书
- **THEN** 客户端按默认 `true` 拒绝建链，而不是静默接受
