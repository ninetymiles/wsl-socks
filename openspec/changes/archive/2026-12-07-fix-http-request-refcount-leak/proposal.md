# Proposal

## Why

`HttpServerPathInterceptor.channelRead0` 在启动异步建链前执行 `request.retain()`，但没有对应的 `release()`。`SimpleChannelInboundHandler` 只负责释放它自己持有的那一份引用；显式 retain 增加的引用会随请求对象一起泄漏。每个 HTTP CONNECT 请求泄漏一个 `FullHttpRequest` 引用，长期/高并发运行有 OOM 风险。

这是 P1 内存泄漏，和 G20（407 后未 return）是同一文件的两个独立问题；本变更只处理 refCnt 泄漏。

## What Changes

- 在进入异步建链前捕获后续需要的不可变值：`HttpVersion protocolVersion` 与 `String uri`。
- 异步回调/状态 handler 使用捕获值，不再引用 `FullHttpRequest`。
- 删除 `request.retain()`；由 `SimpleChannelInboundHandler` 的自动释放完成回收。
- 增加 refCnt/泄漏测试，断言请求在成功与失败路径都被释放。
- 不改变 HTTP 代理行为、响应码或控制协议。

## Capabilities

### New Capabilities

- 无

### Modified Capabilities

- 无（纯内存生命周期修复）

## Impact

- 代码：`HttpServerPathInterceptor`。
- 测试：HTTP CONNECT 成功路径断言请求 refCnt 归零；失败路径验证失败分支仅使用捕获值构造响应、请求已释放。
- 关系：G20（407 后继续建链）仍在 `cleanup-ws-lifecycle`，本变更不处理；但两者会修改同一段代码，建议相邻实施。
- 兼容性：无行为变化。
