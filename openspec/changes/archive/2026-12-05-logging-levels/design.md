# Design

## Context

动机见 `proposal.md - Why`。影响方案的关键约束：

- `logback.xml` 当前 root 固定 `INFO`，只有 ConsoleAppender；本次不引入运行时级别切换配置（范围外）。
- 日志通过 SLF4J + Logback 输出，级别过滤发生在运行时，因此"生产单行、开发可展开"必须靠代码分别以不同级别记录。
- 代码中存在大量 `exceptionCaught` 与 `warn(..., throwable)`，形态不统一；敏感字段散落在 HTTP、SOCKS 与 WebSocket 三类入口。

## Goals / Non-Goals

**Goals:**

- 在不改变对外行为与配置的前提下，统一两端日志级别的使用语义。
- 生产 `INFO` 基线即可看到关键生命周期事件，且错误单行可判性质。
- 开发提升到 `DEBUG` 后可获得堆栈、握手/建链与数据量级等细节。

**Non-Goals:**

- 不新增日志级别切换配置项或环境变量机制。
- 不做日志文案与连接标识的全面一致性改造（如统一"Socks"措辞、去除 `+/-`、为连接引入关联 ID）。
- 不改变日志输出格式（pattern）与 appender。

## Decisions

### 决策 1：保持 root `INFO` 为生产基线，靠级别语义区分生产/开发

生产与开发共用同一套代码，差异只体现在日志级别门槛。生产用默认 `INFO`，开发将相关 logger 或 root 调到 `DEBUG`/`TRACE`。
替代方案：新增 `logLevel` 配置项动态调整——被排除（用户选择不引入运行时开关），且会增加配置面。

### 决策 2：错误日志采用"双级别"记录

错误位置统一改为：

- `WARN`/`ERROR`：`消息 + 异常类名`（如 `String.valueOf(cause)` 的类名部分），单行、无堆栈；
- `DEBUG`：单独一条带 throwable，用于开发定位。

这样生产只看到性质与模块，开发提升级别后仍能拿到堆栈。
替代方案：仅单行且彻底丢弃堆栈——开发排障能力受损；仅保留堆栈——违背生产目标。

### 决策 3：关键事件提级到 `INFO`

覆盖"何时发生了什么事"，并统一带上稳定的目标/来源地址（不引入连接 ID）：

| 模块 | 当前 | 目标 |
|---|---|---|
| `Wsl` 入口 | 无 mode 日志 | `INFO` 打印启动模式（local/server） |
| `WslServer` 监听地址 | `TRACE` | `INFO` 打印实际绑定地址 |
| `WslServer` 启动/停止 | `TRACE` | 启动与停止各一条 `INFO` |
| `HttpServerPathInterceptor` 收到 CONNECT | `TRACE/DEBUG` | `INFO` 打印目标 `addr:port` 与来源 |
| HTTP 隧道建立成功 | `DEBUG` | `INFO` |
| SOCKS `CommandRequest` | `DEBUG` | `INFO` 打印命令与目标 |
| SOCKS 认证通过 | `DEBUG` | `INFO`；拒绝保持 `WARN` |
| SOCKS/HTTP 建链成功 | `DEBUG` | `INFO` |

保持 `INFO` 的事件本身低频或按连接一次，日志量可接受。

### 决策 4：常态事件与网络异常降噪

以下降为 `DEBUG`（必要时 `INFO`），避免污染 `WARN`：

| 场景 | 位置 | 目标 |
|---|---|---|
| 正常连接关闭 | `WsProxyControlHandler` 的 close listener、`PooledWebSocketConnector`、`WsClientInitializer` 的 `Remote/Local connection lost` | `DEBUG` |
| 常态网络异常 | 各 `exceptionCaught`、`BridgeChannelHandler`、`Socks5UdpRelayHandler` 的 `reset by peer` 等 | `DEBUG` |
| 高频数据量明细 | UDP 收发、`RawToWs`/`WsToRaw` | 维持 `TRACE` |

### 决策 5：敏感信息不落日志

- HTTP：不再输出 `Authorization` 与计算出的 credential，最多输出"是否携带/校验结果"。
- SOCKS：删除用户名密码明文日志（`authUser`/`authPassword`）。
- WebSocket：token、nonce、expected credential 不输出；如需排障仅输出长度或布尔。
以上在任意级别生效，彻底移除而非降级。

## Risks / Trade-offs

- [每连接 `INFO` 增加日志量] → 仅提级低频/每连接一次的事件，数据面明细仍留在 `TRACE`。
- [生产单行可能不足以判断复杂问题] → 需要时可临时提升到 `DEBUG` 复现；符合"生产不依赖日志诊断"的定位。
- [移除敏感日志后开发排障信息减少] → 以"是否通过/长度/地址"替代明文，必要时本地临时加日志。
- [未做文案与连接标识一致性，日志仍略显零散] → 明确列为非目标，后续可单独立项。
