# Design

## Context

见 `proposal.md`「Why」。除两处内部状态外，其余都是命名、注解、注释与写法层面的整理，不涉及取舍。

- 连接池当前持有 `WslLocal.Configuration` 引用，`channelCreated`、`init` 之后的通道创建都从该可变对象读值。
- `WslServer` 生成自签证书后只把 `SslContext` 交给 initializer，证书对象本身没有被保存，也没有释放临时文件。

## Goals / Non-Goals

**Goals:**

- 消除"运行期配置可变、池读到不一致值"的可能。
- 停止时释放自签证书临时文件。

**Non-Goals:**

- 不支持运行期热更新配置（现状也不支持，本变更只是把这一点落实）。
- 不调整连接池容量、租约、健康检查逻辑。

## Decisions

### D1：池在 `init` 时快照所需字段

`WebSocketChannelPoolManager.init` 只保留后续真正需要的值：`proxyUri`（建 SSL 与 WebSocket 握手需要）、`poolMaxConnections`、`poolIdleSeconds`，其余不再保存 `Configuration` 引用。`PooledWsClientInitializer` 改为接收这几个值而不是整个配置对象。

理由：读点全部在事件循环上，快照之后不再需要任何同步；同时把"配置在构造时确定"这一事实写进类型。

备选方案：

- **继续持有 `Configuration` 并把它标记为不可变**：字段是 `public`，无法从类型上约束，弃用。
- **每次读配置时加锁**：数据面不需要锁，收益为零，弃用。

### D2：`WslServer` 保存自签证书并在 `stop` 时释放

`start()` 生成 `SelfSignedCertificate` 时保留引用，`stop()` 中调用其 `delete()` 并置空。TLS 握手使用的是已构建的 `SslContext`，释放临时文件不影响运行中的连接。

备选方案：

- **不释放，依赖进程退出清理**：长期运行或多实例部署会累积临时文件，弃用。

## Risks / Trade-offs

- [快照后修改 `Configuration` 不再生效] → 与"配置在启动时生效"的既有语义一致，文档化即可。
- [自签证书删除时机早于最后一条连接建立] → `SslContext` 已加载证书内容，删除文件不影响后续握手；仅影响"从文件重新读取"的路径，本项目没有该路径。

## Open Questions

无。
