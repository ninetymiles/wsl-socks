# Proposal

## Why

当前 `logback.xml` 将 root 固定为 `INFO`，但代码里的日志级别使用不一致：关键的"发生了什么"（服务端监听地址、客户端隧道建立、认证结果、HTTP CONNECT）停留在 `DEBUG/TRACE`，生产环境看不到；正常连接关闭与 `Connection reset` 等常态异常却被记为 `WARN`，淹没真正的问题；错误日志普遍携带完整堆栈，且个别位置打印了代理凭据、用户名密码与 token。结果既不满足"生产只关注何时发生了什么"，也不满足"错误只需给出判断性质或模块的证据、不依赖日志复现"的目标。

## What Changes

- 明确日志级别语义：`INFO` 记录关键生命周期事件；`WARN/ERROR` 只记录需要关注的异常，且保持单行、包含模块与异常性质；`DEBUG` 承载排障明细；`TRACE` 仅用于协议/数据级细节。
- 提升关键事件到 `INFO`：进程启动的 `mode`、服务端实际监听地址、客户端 HTTP CONNECT 接收与隧道建立、SOCKS 命令与认证结果、直连/隧道建链成功。
- 降低噪音：正常连接关闭、`Connection reset by peer` 等常态网络异常从 `WARN` 降为 `DEBUG`（必要时 `INFO`）。
- 统一错误形态：`WARN/ERROR` 只输出"消息 + 异常类名"，堆栈改为 `DEBUG` 输出，使生产单行、开发可展开。
- 敏感信息处理：代理 `Authorization`/credential、SOCKS 用户名密码、WebSocket token/nonce 在日志中脱敏或不输出。
- 非目标：不引入运行时日志级别切换配置，不做日志文案与连接标识的全面一致性改造（本次范围外）。

## Capabilities

### New Capabilities

- `observability`: 定义两端（服务端、客户端 SOCKS/HTTP 模式）在生产与开发环境下的日志级别语义、关键事件覆盖、错误日志形态与敏感信息处理约定。

### Modified Capabilities

<!-- 本次不修改 wsl-proxy 现有需求，仅新增可观测性能力 -->

## Impact

- 受影响代码：`Wsl`、`WslLocal`、`WslServer`；`http/*`；`socks/*`；`websocket/*`；`common/*`。
- 日志配置：`src/main/resources/logback.xml` 维持 root `INFO`（生产基线），开发通过提高级别获得细节。
- 不改变配置项、协议、对外接口或运行模式；不新增依赖。
