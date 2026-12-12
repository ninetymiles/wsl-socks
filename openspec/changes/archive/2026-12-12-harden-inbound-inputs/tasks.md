# Tasks

## 1. 控制消息字段校验

- [x] 1.1 在 `WsProxyControlHandler` 的 `connect` 入口校验 `address` 与 `port`，不合法时回 `failure` 并保持连接；验证：新增用例「缺 port」「空 address」「port 越界」各自收到 `failure`，且随后一次合法 `connect` 仍能建链
- [x] 1.2 确认校验不改变合法路径与旧客户端逐请求 token 流程；验证：`WsProxyControlHandlerAuthTest`、`WsControlMessageContractTest` 通过

## 2. 错误响应可界定

- [x] 2.1 本地 HTTP 入站的 405/400/407 响应设置 `Content-Length: 0`；验证：`HttpServerPathInterceptorTest` 中断言响应头包含该头
- [x] 2.2 WebSocket 入站的 400/404 响应设置 `Content-Length: 0`；验证：`WsServerPathInterceptorTest` 中断言响应头包含该头

## 3. 命令行参数解析

- [x] 3.1 把参数解析提取为可测的静态方法，补齐缺值与未知选项分支；验证：新增用例覆盖 `-c` 缺值、未知选项、`-h`，均不抛异常且返回"打印帮助"结果

## 4. 集成校验

- [x] 4.1 运行 `./gradlew build`，确认全量测试通过；验证：构建成功
- [x] 4.2 确认 `openspec validate harden-inbound-inputs` 通过；验证：校验命令无错误
