# Tasks

## 1. 认证契约

- [x] 1.1 在 `HttpServerPathInterceptor` 中按“scheme 忽略大小写 + token 精确比较”解析并校验 `Proxy-Authorization`，头缺失/畸形/scheme 不符/token 不符统一返回 407；凭据生成改为 interceptor 内的私有静态方法。验证：新增测试覆盖 scheme 大小写变体、token 大小写变体被拒、缺失与畸形头，全部断言 407。
- [x] 1.2 两条 407 分支的响应都携带 `Proxy-Authenticate: Basic realm="wsl-socks"`。验证：测试断言响应头存在且 scheme 为 `Basic`。
- [x] 1.3 删除 `CredentialFactory`、`CredentialFactoryBasic`、`setCredentialFactory` 与 `CredentialFactoryBasicTest`，测试改用固定 Base64 常量构造期望凭据。验证：`./gradlew compileJava compileTestJava` 通过，认证相关测试不依赖被测实现。

## 2. 握手解析与失败映射

- [x] 2.1 `CONNECT` 正则提升为静态常量并改用全串匹配；端口解析纳入保护范围，非数字、溢出与不在 `1..65535` 的取值返回 400。验证：新增用例覆盖非数字端口、溢出端口、带路径的 authority 与端口 0，均断言 400 且未建立下游连接。
- [x] 2.2 支持 IPv6 字面量：`[::1]:443` 剥离方括号后作为目标，未闭合的 `[` 视为 400。验证：用例断言隧道请求的 `address` 为 `::1`，且直连模式可连通本地 IPv6 回环监听（不可用时断言 406 而非 400）。
- [x] 2.3 修正隧道分支日志，使其打印真实目标 `addr:port` 而不是代理服务器地址。验证：代码审查确认日志参数为解析后的目标，运行一次隧道请求观察输出。
- [x] 2.4 补齐既有行为的契约测试：非 `CONNECT` 返回 405、缺失 `Proxy-Authorization` 返回 407、隧道模式收到 `failure` 返回 406、隧道建链后双向数据转发。验证：四个用例在 `HttpServerPathInterceptorTest` 与 `WslLocalTest` 中通过。

## 3. 握手期读超时

- [x] 3.1 在 `WsProxyProtocol` 增加固定常量 `HTTP_HANDSHAKE_TIMEOUT_SECONDS`（30 秒），`HttpServerInitializer` 加入 `ReadTimeoutHandler`，并提供一个包级构造重载接收超时秒数以支持短超时测试。验证：`./gradlew compileJava` 通过，生产路径使用常量值。
- [x] 3.2 在 `REMOTE_READY` 的拆除块中与 `HttpServerCodec`、`HttpObjectAggregator`、interceptor 一起移除 `ReadTimeoutHandler`。验证：使用 1 秒超时的黑盒测试，握手期无数据时连接被关闭；建链成功后静默超过 1 秒仍可转发数据。
- [x] 3.3 直连与隧道两条路径共用同一拆除块。验证：直连模式下重复 3.2 的“建链后不被关闭”断言。

## 4. 文档一致性与误标清理

- [x] 4.1 修正 `openspec/specs/wsl-proxy/design.md` 中“`HttpServerPathInterceptor` 在 DEBUG 打印 credential”与“`Configuration.toString()` 泄露 `proxyUid`/`sslKeyPassword`”两条陈述，使其与实现一致。验证：阅读该段落，确认不再与 Known Gaps 的 G18 及 `WslServer.Configuration.toString()` 实现矛盾。
- [x] 4.2 在 `design.md` 的 Test Coverage 表补充 HTTP 入站行，列出 405/407/400/406/IPv6/握手期超时/双向数据的对应用例。验证：表中每项都能在测试代码中找到对应方法名。
- [x] 4.3 移除 `HttpServerPathInterceptor` 上不成立的 `@ChannelHandler.Sharable` 标注（该 handler 每连接一个实例）。验证：全量测试通过，且全仓 `new HttpServerPathInterceptor` 只出现在每连接初始化路径与测试中。

## 5. 集成验证

- [x] 5.1 运行 `./gradlew build`，确认编译与全部测试通过，无残留对已删除类的引用。
- [x] 5.2 运行 `openspec validate "harden-http-inbound" --strict`，确认变更通过校验。

## Workflow follow-up

- 归档变更：实现与验证完成后按项目流程执行 `openspec archive`。
