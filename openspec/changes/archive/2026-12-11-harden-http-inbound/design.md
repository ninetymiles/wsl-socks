# Design

## Context

见 proposal.md - Why。当前 HTTP 入站由 `HttpServerInitializer`（`HttpServerCodec` + `HttpObjectAggregator` + `HttpServerPathInterceptor`）组成；`CONNECT` 成功后 interceptor 自己从 pipeline 移除，200 OK 之后只剩裸转发 handler。认证只支持配置中的 Basic 凭据，目标地址来自 `CONNECT` 的 authority 部分，隧道与直连的切换只看 `proxyUri` 是否为空。

约束：

- 线上协议不变：`connect.address` 沿用字符串主机名，服务端无需改动。
- 状态码语义不变：405/407/406 保持现状，`400` 是本次补齐而不是替换。
- 已有入站状态机（200 OK → 拆除 HTTP 解码层 → 裸转发）不改结构，只在同一拆除点追加一件事。

## Goals / Non-Goals

**Goals:**

- 认证比较符合 Basic 语义，407 可被标准客户端识别并重试。
- 非法 `CONNECT` 输入稳定映射到 `400`，IPv6 字面量可用。
- 握手期有读超时，且不改变建链后的隧道空闲行为。
- 删除无使用者的 `CredentialFactory` 抽象，修正文档陈旧陈述。

**Non-Goals:**

- 不支持 `CONNECT` 以外的 HTTP 代理形式（明文 GET 转发）。
- 不引入认证算法扩展点（Digest/Bearer）；出现真实第二实现时再抽象。
- 不调整握手期 `autoRead` 与解码器拆除的时序（已知的边缘客户端风险另案处理）。
- 不调整 `406` 状态码语义。

## Decisions

### 1. Basic 认证：分离 scheme 与 token，token 精确比较

将 `Proxy-Authorization` 按第一个空格拆成 scheme 与 token：scheme 用 `equalsIgnoreCase("Basic")`，token 与本端生成的 Base64 字符串做精确 `equals`；头缺失、为空、无空格、scheme 不匹配或 token 不匹配，一律走 407。凭据生成内联为 interceptor 内的私有静态方法，不再经过工厂。

- 备选一：保留整头 `equalsIgnoreCase`（现状）。错误：Base64 大小写敏感，等于把凭据空间按大小写折叠。
- 备选二：Base64 解码后对 `user:password` 字节做 `MessageDigest.isEqual`。正确但对固定 Basic 凭据收益极小，且多一条解码失败分支；`ControlAuthBuilder.matches` 已覆盖 HMAC 场景，这里保持简单精确比较。
- 备选三：保留 `CredentialFactory` 只改签名。它只生成期望字符串、比较逻辑仍在调用方，换实现改变不了认证语义，不构成真正扩展点。

### 2. authority 解析：全串匹配 + 端口保护 + IPv6 去括号

保留单一静态 `Pattern`，匹配方式由 `find()` 改为 `matches()`，要求整个 URI 都是 `host:port` 形式。端口解析包在保护范围内，`NumberFormatException` 与非 `1..65535` 的取值统一映射为 400。主机以 `[` 开头且以 `]` 结尾时剥离方括号，得到裸 IPv6 地址；`[` 开头但未闭合视为 400。

- 备选一：在服务端解析方括号。需要两端同时理解两种地址格式，且旧服务端会把 `[::1]` 当主机名解析失败；不可取。
- 备选二：显式拒绝 IPv6 并返回 400。实现更少，但 IPv6 目标是合法需求，去括号成本仅几行。

线上 `connect.address` 始终是裸主机名（如 `::1`），服务端 `Bootstrap.connect(String, int)` 可直接解析，因此服务端零改动。

### 3. 握手期读超时：固定常量，并在同一拆除点移除

`ReadTimeoutHandler` 加入 HTTP 入站 pipeline，超时值作为固定常量放在 `WsProxyProtocol`（与其它固定预算集中管理），默认 30 秒。`REMOTE_READY` 的拆除块在移除 `HttpServerCodec`、`HttpObjectAggregator`、interceptor 的同一处追加移除 `ReadTimeoutHandler`；直连与隧道两条路径共用该拆除块，因此只需改一处。

- 备选一：`IdleStateHandler` 全空闲。会连同写空闲一起计时，语义超出“握手期读超时”。
- 备选二：不移除读超时。等价于给隧道加 30 秒空闲关闭，违反 spec 中“建链后无空闲关闭”的承诺。
- 备选三：可配置超时。当前无配置需求，固定常量更符合既有预算策略。

为可测性，`HttpServerInitializer` 增加一个包级构造重载接收超时秒数（生产路径仍用常量）。测试用 1 秒超时验证“握手期超时关闭”与“建链后超时不再生效”两个可观察行为，避免依靠 pipeline 内省，也避免 30 秒长测试。

### 4. 单连接单隧道：只记录契约，不改代码

200 OK 后 interceptor 已从 pipeline 移除，第二个 `CONNECT` 会被当作隧道裸字节转发。这是既有行为，本次不做拦截，只在 spec 中把“一个入站连接只承载一个 CONNECT”写成契约。

### 5. 文档修正作为独立任务

`openspec/specs/wsl-proxy/design.md` 中“打印 credential”与“`Configuration.toString()` 泄露敏感字段”两条与实现不符，作为任务在实现阶段直接修正，并给 Test Coverage 表补 HTTP 入站行。

## Risks / Trade-offs

- [认证收紧可能拒绝历史上“大小写错误”的凭据] → 正常客户端发送标准 Base64，实际影响接近零；测试覆盖大小写不同的 scheme 与 token 两个方向。
- [读超时 handler 漏移除，隧道被 30 秒关闭] → 在共用拆除块移除，并用“建链后超过超时仍可转发数据”的行为测试兜底。
- [`matches()` 收紧后，带参数的 authority 从“静默接受”变为 400] → 属预期收紧，spec 中明确 400 范围。
- [IPv6 去括号后若目标不可达] → 由既有 406 失败映射处理，不新增分支。
- [删除工厂后测试需要自建期望凭据] → 测试直接使用固定 Base64 常量，避免让测试依赖被测实现。

## Migration Plan

无配置项与线上协议变化，单版本发布即可。回滚为普通代码回滚；已建立连接不受影响。

## Open Questions

- 只配置 `authUser` 而未配置 `authPassword` 时，当前会以 `user:null` 作为凭据参与比较。是否在启动时拒绝这种部分配置，留待后续决策，不影响本次实现。
