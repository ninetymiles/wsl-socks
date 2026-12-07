# Tasks

## 1. 修复

- [x] 1.1 在 `HttpServerPathInterceptor.channelRead0` 捕获 `HttpVersion` 与 `uri`
- [x] 1.2 `handlerFactory` 与直接连接回调改用捕获值，不再引用 `FullHttpRequest`
- [x] 1.3 删除 `request.retain()`

## 2. 测试

- [x] 2.1 成功路径：CONNECT → REMOTE_READY，`writeInbound` 后同步断言请求 refCnt 为 0
- [x] 2.2 失败路径：目标不可达/REMOTE_FAILED 后，失败分支仅用捕获的 `protocolVersion` 构造 406 响应，请求已释放且不抛异常

## 3. 验证

- [x] 3.1 `./gradlew test` 与 `openspec validate --all --strict` 通过
- [x] 3.2 确认 G20 仍由 `cleanup-ws-lifecycle` 跟踪，不遗漏

## Workflow follow-up

- 评审通过后实现；完成后归档变更并验证归档结果。
