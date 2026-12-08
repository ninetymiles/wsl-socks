# observability Specification

## Purpose

约定本地端与服务端在生产、开发两种环境下的日志级别语义，使生产日志只反映"何时发生了什么"、错误只给出判断问题性质与模块的证据，开发环境则可获得足够细节。

## Requirements

### Requirement: 日志级别语义

系统 SHALL 按统一语义使用日志级别：`INFO` 记录关键生命周期事件，`WARN`/`ERROR` 仅记录需要关注的异常，`DEBUG` 记录排障明细，`TRACE` 仅记录协议与数据级细节。生产运行时基线为 `INFO`。

#### Scenario: 生产基线只输出关键事件
- **WHEN** 生产环境以默认日志配置运行
- **THEN** 仅 `INFO` 及更高级别的日志被输出，`DEBUG`/`TRACE` 明细不可见

#### Scenario: 开发环境获得细节
- **WHEN** 开发者将日志级别提升到 `DEBUG` 或 `TRACE`
- **THEN** 排障明细与协议级细节可见，且不影响生产默认输出

### Requirement: 生产关键事件覆盖

系统 SHALL 在 `INFO` 级别记录能够说明"何时发生了什么"的关键事件，至少包含：进程启动时的运行模式、服务端实际监听地址、客户端入站请求接收、隧道或直连建链成功、认证结果。

#### Scenario: 服务端启动可见
- **WHEN** 服务端成功绑定监听地址
- **THEN** 输出一条包含实际监听地址的 `INFO` 日志

#### Scenario: 客户端建链可见
- **WHEN** 客户端（SOCKS 或 HTTP 模式）成功建立到目标的隧道或直连
- **THEN** 输出一条包含目标地址的 `INFO` 日志

#### Scenario: 认证结果可见
- **WHEN** 入站认证通过或被拒绝
- **THEN** 输出对应的 `INFO` 或 `WARN` 日志以说明结果

### Requirement: 错误日志形态

系统 SHALL 使 `WARN`/`ERROR` 日志保持单行，包含消息、来源模块与异常类名，用于判断问题性质；异常堆栈 SHALL 仅在 `DEBUG` 级别输出。

#### Scenario: 生产错误为单行
- **WHEN** 生产环境发生异常并被记录到 `WARN` 或 `ERROR`
- **THEN** 该条日志为单行，包含异常类名且不含堆栈

#### Scenario: 开发可展开堆栈
- **WHEN** 日志级别为 `DEBUG` 时发生同一异常
- **THEN** 额外的 `DEBUG` 日志输出完整堆栈用于定位

### Requirement: 正常事件不产生告警

系统 SHALL 不将正常连接关闭与常见的网络常态异常（如连接重置）记录为 `WARN` 或更高等级。

#### Scenario: 正常关闭不告警
- **WHEN** 隧道或本地连接正常关闭
- **THEN** 记录为 `DEBUG` 或 `INFO`，不产生 `WARN`

#### Scenario: 连接重置不告警
- **WHEN** 连接因对端重置而结束
- **THEN** 记录为 `DEBUG` 或 `INFO`，不产生 `WARN`

### Requirement: 敏感信息不落日志

系统 SHALL 避免在任意级别日志中输出可直接使用的凭据，包括代理 `Authorization`/credential、SOCKS 用户名与密码、WebSocket 授权 token 与 nonce、配置对象中的 `proxyUid` 与 `sslKeyPassword`。

#### Scenario: 认证字段脱敏
- **WHEN** 记录认证相关信息
- **THEN** 凭据、密码、token、nonce 以脱敏形式呈现或不输出

#### Scenario: 配置对象脱敏
- **WHEN** 日志打印服务端或本地端配置对象
- **THEN** `proxyUid`、`sslKeyPassword` 等敏感字段被移除或脱敏
