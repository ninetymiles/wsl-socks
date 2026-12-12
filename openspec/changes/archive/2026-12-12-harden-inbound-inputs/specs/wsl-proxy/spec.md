# Spec Delta

## ADDED Requirements

### Requirement: 控制消息字段校验

服务端 SHALL 在控制消息进入业务处理前校验该消息的必需字段。`connect` 的 `address` 为空、缺少 `port`、或 `port` 不在 `1..65535` 时，服务端 SHALL 回复 `{"type":"response","action":"failure"}` 并保持 WebSocket 连接与授权状态可用，SHALL NOT 以异常方式关闭连接。其它控制消息的额外或缺失字段保持当前宽松处理。

#### Scenario: connect 缺少 port

- **WHEN** 服务端收到 `{"type":"request","action":"connect","address":"example.com"}`
- **THEN** 服务端回复 `failure`
- **AND** 连接保持可用，随后的合法 `connect` 可以正常建链

#### Scenario: connect 的 address 为空

- **WHEN** 服务端收到 `address` 为空字符串或空值的 `connect`
- **THEN** 服务端回复 `failure`
- **AND** 不发起任何目标连接

#### Scenario: connect 的 port 越界

- **WHEN** 服务端收到 `port` 为 `0` 或 `65536` 的 `connect`
- **THEN** 服务端回复 `failure`
- **AND** 不发起任何目标连接

### Requirement: 入站错误响应可界定

本地 HTTP 入站与 WebSocket 入站的错误响应 SHALL 携带 `Content-Length: 0`（或等价的显式无 body 语义），使对端无需依赖连接关闭即可确定响应结束。

#### Scenario: HTTP 入站错误响应

- **WHEN** 本地 HTTP 入站返回 405、400 或 407
- **THEN** 响应头包含 `Content-Length: 0`

#### Scenario: WebSocket 入站错误响应

- **WHEN** WebSocket 入站因路径不匹配或缺少子协议返回 404、400
- **THEN** 响应头包含 `Content-Length: 0`

### Requirement: 命令行参数解析

进程 SHALL 按固定规则解析命令行参数：`-c|--config` 后跟配置文件路径，`-h|--help` 输出帮助。`-c` 缺少取值、出现未知选项、或参数无法解析时，进程 SHALL 输出警告与帮助信息，不启动任何监听，且 SHALL NOT 抛出未捕获异常。

#### Scenario: -c 缺少取值

- **WHEN** 命令行以 `-c` 结尾且没有后续参数
- **THEN** 输出警告与帮助信息，进程不启动监听
- **AND** 不抛出未捕获异常

#### Scenario: 未知选项

- **WHEN** 命令行包含无法识别的选项
- **THEN** 输出帮助信息，不启动监听

#### Scenario: 帮助选项

- **WHEN** 命令行包含 `-h` 或 `--help`
- **THEN** 输出帮助信息后返回，不启动监听
