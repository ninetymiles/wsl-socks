# Design

## Context

`HttpServerPathInterceptor` 是 `SimpleChannelInboundHandler<FullHttpRequest>`，`channelRead0` 返回后框架会自动释放请求。方法内启动异步目标连接，回调里还需要 `request.protocolVersion()` 和 `request.uri()`，因此代码执行了 `request.retain()` 来延长生命周期；但没有任何路径释放这份额外引用。

## Goals / Non-Goals

**Goals:** 消除每请求泄漏；保持异步回调可用的请求信息；不改变 HTTP 行为。
**Non-Goals:** 不处理 G20 的 407 后继续建链；不重构 HTTP 入站整体流程。

## Decisions

### D1. 异步回调只依赖不可变值

在 `channelRead0` 进入异步前捕获：

```java
final HttpVersion protocolVersion = request.protocolVersion();
final String uri = request.uri();
```

`handlerFactory` 与直接连接的回调只使用这两个局部变量，不再捕获 `request`。

### D2. 删除 request.retain()

没有异步引用后，`SimpleChannelInboundHandler` 的自动释放就是唯一所有权，删除 `request.retain()`。请求的 headers/content 只在同步阶段使用，不需要跨事件循环。

### D3. 测试

- 成功路径：CONNECT → REMOTE_READY，`writeInbound` 返回后同步断言 `request.refCnt() == 0`（释放发生在 `channelRead0` 返回时，无需 sleep）。
- 失败路径：目标不可达/REMOTE_FAILED，定位为验证「失败分支只使用捕获的 `protocolVersion` 构造 406 响应」，请求已释放且不抛异常；不与成功路径重复堆 refCnt 细节断言。

### D4. 与 G20 的关系

G20（认证失败写 407 后没有 return）仍由 `cleanup-ws-lifecycle` 处理；本变更只保证无论后续走哪条路径，请求都不会被泄漏。两者相邻实施，避免同一段代码重复修改。

## Risks / Trade-offs

- [捕获 `HttpVersion`/`uri` 与请求对象生命周期解耦] → 两者都是不可变/字符串，安全。
- [测试依赖异步事件] → 用现有 `HttpServerPathInterceptorTest` 的本地目标与事件等待方式，避免固定端口/外网。

## Migration Plan

1. 捕获 `protocolVersion`/`uri`，替换 lambda 中的 `request` 引用。
2. 删除 `request.retain()`。
3. 增加 refCnt 断言；跑 HTTP 代理测试。
