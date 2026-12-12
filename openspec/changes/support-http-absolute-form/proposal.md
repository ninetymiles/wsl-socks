# Proposal

## Why

当前 HTTP 入站只识别 `CONNECT` 方法，非 `CONNECT` 请求直接返回 `405 Method Not Allowed` 并关闭连接（见 `HttpServerPathInterceptor` 的方法白名单）。这导致老式正向代理客户端无法使用：它们对明文 HTTP 不走 `CONNECT`，而是在请求行里写绝对 URI（`GET http://host/path HTTP/1.1`，RFC 7230 §5.3.2 的 absolute-form），并在日志中留下 `Method-not-allowed <GET>` 的 WARN 后被拒绝。现代浏览器访问纯 `http://` 站点时走的也是这条路径，因此 `bindProtocol=http` 目前实际上只覆盖 HTTPS 场景。

本变更仅登记该决策与范围，暂不实施，待出现明确的客户端兼容需求后再排期。

## What Changes

- HTTP 入站新增对 absolute-form 请求的转发能力：从请求行解析目标 `host:port`，连接目标后按 origin-form 转发请求。
- **BREAKING** 非 `CONNECT` 请求不再一律返回 405：absolute-form 请求会被转发；无法解析出合法目标的请求改为 400。
- 逐跳头（`Proxy-Connection`、`Connection`、`Proxy-Authorization`、`Proxy-Authenticate` 等）在转发前剥离，不泄漏给目标主机。
- 认证语义从「每连接一次」扩展为「每个明文请求校验一次」，`CONNECT` 行为保持不变。
- 明文转发模式下目标连接的建立方式与 `proxyUri` 的关系（直连或经 WS 隧道）需要在设计阶段决定。
- `CONNECT` 隧道路径的现有行为、响应码与单连接单隧道契约不变。

## Capabilities

### New Capabilities

无。该行为属于既有入站能力的一部分，不新增独立能力。

### Modified Capabilities

- `wsl-proxy`: 「本地 HTTP 代理入站」中「仅接受 CONNECT 方法」的约束需要放宽，新增 absolute-form 明文转发的需求与场景，并改写「非 CONNECT 请求」场景的期望响应。

## Impact

- 代码：`src/main/java/com/rex/proxy/http/HttpServerPathInterceptor.java`（方法分派、URI 解析、逐跳头剥离、认证时机）、`src/main/java/com/rex/proxy/http/HttpServerInitializer.java`（明文转发需要保留 HTTP 编解码器，不能在建链后整体移除）。
- 协议契约：`openspec/specs/wsl-proxy/spec.md` 的「本地 HTTP 代理入站」需求，以及 `design.md` 中对应的一句话约束。
- 测试：`HttpServerPathInterceptorTest` 需覆盖 absolute-form 转发、非法目标 400、认证逐请求校验、keep-alive 与 `Connection: close` 语义。
- 不影响：SOCKS5 入站、WebSocket 隧道协议、服务端角色。
