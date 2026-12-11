# Spec Delta

## MODIFIED Requirements

### Requirement: 双运行模式

系统 SHALL 通过配置文件中的 `mode` 选择运行角色：`local` 启动本地代理，`server` 启动 WebSocket 隧道服务端。配置文件路径按以下优先级解析：`-c|--config` 命令行参数、`WSL_CONF` 系统属性或环境变量。

#### Scenario: 以本地模式启动

- **WHEN** 配置文件中 `mode=local`
- **THEN** 进程启动本地代理监听 `bindAddress:bindPort`，默认 `0.0.0.0:1080`
- **AND** 未配置 `proxyUri` 时退化为不经隧道的独立代理

#### Scenario: 以服务端模式启动

- **WHEN** 配置文件中 `mode=server`
- **THEN** 进程启动 WebSocket 服务端监听 `bindAddress:bindPort`，默认 `0.0.0.0:9777`

#### Scenario: 绑定 IPv6 地址

- **WHEN** `bindAddress` 配置为 IPv6 字面量（例如 `::` 或 `::1`）
- **THEN** 进程在该地址上监听，客户端可用 `ws://[<ipv6>]:<port>` 作为 `proxyUri` 连接
- **AND** 默认值 `0.0.0.0` 只监听 IPv4，IPv6-only 环境必须显式配置

#### Scenario: 配置缺失或模式未知

- **WHEN** 无法读取配置文件，或 `mode` 不是 `local`/`server`
- **THEN** 输出警告与帮助信息，不启动任何监听
