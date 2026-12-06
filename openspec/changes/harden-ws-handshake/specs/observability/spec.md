# Spec Delta

## MODIFIED Requirements

### Requirement: 敏感信息不落日志

系统 SHALL 避免在任意级别日志中输出可直接使用的凭据，包括代理 `Authorization`/credential、SOCKS 用户名与密码、WebSocket 授权 token 与 nonce、配置对象中的 `proxyUid` 与 `sslKeyPassword`。

#### Scenario: 认证字段脱敏

- **WHEN** 记录认证相关信息
- **THEN** 凭据、密码、token、nonce 以脱敏形式呈现或不输出

#### Scenario: 配置对象脱敏

- **WHEN** 日志打印服务端或本地端配置对象
- **THEN** `proxyUid`、`sslKeyPassword` 等敏感字段被移除或脱敏
