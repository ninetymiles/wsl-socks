# Proposal

## Why

本地 HTTP 入站目前是一层较薄的 `CONNECT` 握手层，行为与规范、标准之间存在多处偏差：Basic 认证把整个 `Proxy-Authorization` 头做大小写不敏感比较（Base64 大小写敏感），407 缺少 `Proxy-Authenticate` 挑战头，非法端口会绕过 400 被强制关连接，IPv6 字面量静默失败成 406；同时握手期没有读超时，慢速客户端可长期占用连接。规范侧也缺少 HTTP 直连、400、单连接单隧道与认证语义的契约，导致这些偏差既无法被判定、也没有测试兜底。

## What Changes

- **认证语义收紧**：Basic 认证按“scheme 忽略大小写 + token 精确比较”校验；畸形或缺失的认证头一律按认证失败处理；407 响应（凭据错误与缺失两条分支）携带 `Proxy-Authenticate: Basic realm="..."`。
- **握手边界修正**：`CONNECT` authority 用全串匹配解析；端口解析纳入保护范围并校验 `0 < port <= 65535`，使 400 分支真正可达；支持 IPv6 字面量 `[::1]:443`（剥离方括号后作为目标地址，线上 `connect.address` 使用裸主机名）。
- **握手期读超时**：HTTP 入站新增固定读超时；该 handler 在 200 OK 之后与 `HttpServerCodec`、`HttpObjectAggregator` 一同移除，不构成建链后的隧道空闲关闭。
- **技术债清理**：删除 `CredentialFactory` 接口、其唯一实现 `CredentialFactoryBasic`、从未被调用的 `setCredentialFactory` 以及对应的 `CredentialFactoryBasicTest`；`CONNECT` 正则的 `Pattern` 提升为静态常量；修正 `openspec/specs/wsl-proxy/design.md` 中“`HttpServerPathInterceptor` 打印 credential”与“`Configuration.toString()` 泄露敏感字段”两条与实现不符的陈述，并在 Test Coverage 表补充 HTTP 入站行。
- **规范补齐**：在「本地 HTTP 代理入站」中补充直连模式（未配置 `proxyUri`）、400 响应、单个入站连接只承载一个 CONNECT、认证匹配语义、IPv6 字面量与握手期读超时；在「超时与失败语义」的空闲场景中区分握手期与建链后。

## Capabilities

### New Capabilities

无。

### Modified Capabilities

- `wsl-proxy`: 「本地 HTTP 代理入站」新增直连、400、单连接单隧道、认证语义、IPv6 与握手期读超时契约；「超时与失败语义」补充 HTTP 握手期读超时并区分建链后的空闲行为。

## Impact

- 代码：`src/main/java/com/rex/proxy/http/HttpServerPathInterceptor.java`、`HttpServerInitializer.java`、`src/main/java/com/rex/proxy/websocket/WsProxyProtocol.java`；删除 `CredentialFactory.java`、`CredentialFactoryBasic.java` 与 `src/test/java/com/rex/proxy/http/CredentialFactoryBasicTest.java`。
- 测试：`src/test/java/com/rex/proxy/http/HttpServerPathInterceptorTest.java` 新增 405、缺失认证头 407、400、IPv6、隧道 `failure` → 406、隧道双向数据用例。
- 文档：`openspec/specs/wsl-proxy/design.md` 的日志陈述与测试覆盖表。
- 兼容性：认证比较收紧只影响大小写不规范的非法凭据；`406`、`405`、`407` 状态码语义不变；未配置认证时行为不变；服务端与 WebSocket 控制协议不受影响。
