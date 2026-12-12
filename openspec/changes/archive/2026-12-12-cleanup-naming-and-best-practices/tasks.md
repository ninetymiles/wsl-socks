# Tasks

## 1. 命名与注解

- [x] 1.1 `WsClientHandler` 的 `mSocksChannel` 改为与协议无关的命名，`BridgeChannelInitializer` 的注释与日志去掉 "socks" 限定；验证：全量编译通过，`WslLocalTest`、`HttpServerPathInterceptorTest` 通过
- [x] 1.2 `ControlAuthBuilder` 字段收为私有，删除仅测试调用的 `setNonce(String)` 重载，并把 `ControlAuthBuilderTest` 中两处传 Base64 字符串的用例改为显式解码后传 `byte[]`；验证：`ControlAuthBuilderTest`、`WsProxyControlHandlerAuthTest`、`WsChannelAuthenticatorTest` 通过
- [x] 1.3 移除三个每连接 handler 上多余的 `@Sharable`；验证：`WsProxyControlHandler*`、`Socks5InitialRequestHandlerTest`、`Socks5PasswordAuthRequestHandlerTest` 通过

## 2. 注释与写法

- [x] 2.1 HTTP 方法比较改为 `equals`；验证：`HttpServerPathInterceptorTest` 全部通过
- [x] 2.2 修正连接池 release 的注释，写明二次 release 会关闭通道而不是 no-op；验证：注释与 Netty 行为一致，`WebSocketChannelPoolManagerTest` 通过

## 3. 内部状态

- [x] 3.1 连接池在 `init` 时快照所需配置，不再持有可变 `Configuration`；验证：`WebSocketChannelPoolManagerTest`、`ConnectionPoolIntegrationTest` 通过，停止后重启的用例仍通过
- [x] 3.2 `WslServer` 停止时释放自签证书临时文件；验证：`WslServerTest.testSSL*` 通过

## 4. 集成校验

- [x] 4.1 运行 `./gradlew build`，确认全量测试通过；验证：构建成功
- [x] 4.2 确认 `openspec validate cleanup-naming-and-best-practices` 通过；验证：校验命令无错误
