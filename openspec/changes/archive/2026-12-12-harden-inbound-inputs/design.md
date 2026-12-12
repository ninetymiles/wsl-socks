# Design

## Context

见 `proposal.md`「Why」。三处问题都在"系统边界"上，彼此独立：控制消息字段、HTTP/WS 错误响应头、命令行参数。

- 控制消息在 `WsProxyControlCodec.decode` 中仅做 JSON → POJO，无字段校验；`WsProxyControlHandler` 直接使用字段，缺字段时在 `setPort` 拆箱或 `Bootstrap.connect` 处抛异常，由 `exceptionCaught` 关闭连接。
- HTTP 错误响应构造后立即 `writeAndFlush` + `close`，未设置 `Content-Length`。
- `Wsl.main` 的解析循环对 `args[idx++]` 无边界判断，且整段在 `try` 之外。

## Goals / Non-Goals

**Goals:**

- 一条非法控制消息只影响它自己，不断链、不牵连池化连接上的其它请求。
- 错误响应在不解码 body 的情况下即可判定结束。
- 参数错误走既有的"输出帮助、不启动监听"路径。

**Non-Goals:**

- 不做控制消息的完整 schema 校验（只校验 `connect` 的建链必需字段）。
- 不改变合法消息的响应码、日志级别与数据面行为。
- 不引入命令行框架。

## Decisions

### D1：字段校验放在 `WsProxyControlHandler` 入口，失败回 `failure`

校验点在 `channelRead0` 的 `connect` 分支入口，而不是 codec：codec 拿不到消息语义，也无法回 `failure`。校验不通过时记 WARN、回复 `failure`、直接返回，保持连接与授权状态。

理由：与既有"未知消息记录 WARN 并忽略、连接保持可用"一致；客户端收到 `failure` 会立即结束本次入站请求，而不是等 10 秒超时。

备选方案：

- **在 codec 中抛异常**：等价于现状的"坏消息断链"，且池化连接上会连带其它请求，弃用。
- **静默忽略**：客户端要等 `connect` 响应超时才失败，体验更差，弃用。

### D2：错误响应统一用 `HttpUtil.setContentLength(resp, 0)`

只作用于错误响应（405/400/407/404）；`CONNECT` 的 `200 OK` 与隧道内数据保持原样，避免改变既有成功路径的字节。

### D3：参数解析提取为可测的静态方法

`Wsl` 新增一个包级可见的静态解析方法，返回"配置路径或 null"并区分"需要打印帮助"的结束原因；`main` 只负责调用、打印帮助与分派。便于测试覆盖缺值、未知选项、帮助三个分支，不需要启动进程或捕获 `System.exit`。

## Risks / Trade-offs

- [校验过严会拒绝旧客户端] → 只校验建链必需字段（`address`、`port`），其它字段维持宽松；旧客户端本就发送这两个字段。
- [回 `failure` 后客户端若继续复用连接会重复失败] → 与"目标不可达"的处理一致，客户端按既有失败路径关闭本地连接并归还池。
- [设置 `Content-Length` 改变既有字节，可能影响依赖 close 定界的客户端] → 关闭行为保持不变，`Content-Length: 0` 只是补上显式定界，对现有客户端是兼容增强。

## Migration Plan

- 服务端可先行部署；控制协议字段不变，仅非法消息的失败方式变化。
- 无配置项变化；回滚为还原四个文件。

## Open Questions

无。
