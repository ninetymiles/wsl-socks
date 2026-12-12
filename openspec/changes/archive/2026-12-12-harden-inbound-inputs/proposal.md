# Proposal

## Why

三处入站/启动边界把校验交给了异常：

1. **控制消息字段未校验。** `connect` 缺少 `port` 时 `setPort(Integer)` 拆箱 NPE，缺少 `address` 时直接进入目标建链；两者都会走到 `exceptionCaught`，用"关闭整条 WebSocket"兜底一条坏消息，池化连接上的其它请求一并受牵连。
2. **错误响应不可界定。** 本地 HTTP 入站的 405/400/407 与 WebSocket 入站的 400/404 都不带 `Content-Length`，靠"写完就关"表示结束；严格客户端或中间代理会等待 body。
3. **命令行参数缺边界校验。** `-c` 作为最后一个参数时 `args[idx++]` 抛 `ArrayIndexOutOfBoundsException`，且解析在 `try` 之外，用户看到堆栈而不是帮助。

## What Changes

- 服务端在控制消息入口校验必需字段：`connect` 的 `address` 非空、`port` 在 `1..65535`；不合法时回复 `{"type":"response","action":"failure"}` 并保持 WebSocket 与授权状态可用，不再以异常关闭连接。
- 本地 HTTP 入站与 WebSocket 入站的错误响应统一设置 `Content-Length: 0`，使响应无需依赖连接关闭即可界定。
- 命令行参数解析改为显式边界检查：`-c|--config` 缺值时输出警告与帮助，不启动监听；`-h|--help` 立即输出帮助后返回；未知选项同样输出帮助，且不抛未捕获异常。
- 参数解析从 `main` 中提取为可测试的静态方法。

## Capabilities

### New Capabilities

无。

### Modified Capabilities

- `wsl-proxy`: 新增「控制消息字段校验」「入站错误响应可界定」「命令行参数解析」三个需求。

## Impact

- 代码：`src/main/java/com/rex/proxy/websocket/WsProxyControlHandler.java`、`src/main/java/com/rex/proxy/http/HttpServerPathInterceptor.java`、`src/main/java/com/rex/proxy/websocket/WsServerPathInterceptor.java`、`src/main/java/com/rex/proxy/Wsl.java`。
- 契约：`wsl-proxy` 新增三个需求；非法 `connect` 的失败方式由"关闭连接"改为"回 `failure` 并保留连接"。
- 测试：`WsProxyControlHandlerTest`/`WsControlMessageContractTest` 增加缺字段用例；HTTP/WS 入站测试断言 `Content-Length`；新增参数解析用例。
- 不影响：合法控制消息的处理路径、数据面、池化语义。
