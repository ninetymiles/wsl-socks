# Tasks

## 1. 文档：IPv6-only 部署

- [x] 1.1 在 `README.md` 增加 IPv6-only 部署小节：服务端必须显式设置 `bindAddress`（`::` 或具体 IPv6 地址），默认 `0.0.0.0` 只监听 IPv4；客户端 `proxyUri` 可用 `ws://[<ipv6>]:<port>` 或带 AAAA 记录的域名。验证：逐项对照 `WslServer`/`WslLocal` 的实际配置项与默认值，确认没有编造参数名。
- [x] 1.2 在同一小节写明 IPv4 目标的限制：IPv6-only 服务端无法直连 IPv4-only 目标，表现为隧道建链失败后的 `406`（HTTP 入站）或 `FAILURE`（SOCKS5 入站），需要 NAT64/DNS64、双栈服务端或目标自身具备 AAAA。验证：与「超时与失败语义」的入站失败映射场景一致。
- [x] 1.3 说明 `bindAddress=::` 的双栈行为取决于操作系统 `IPV6_V6ONLY`，若还需 IPv4 客户端访问需自行确认，或改用具体地址绑定。验证：文字表述不承诺代码未保证的行为。

## 2. 测试：local → IPv6 服务端

- [x] 2.1 新增集成测试：`WslServer` 绑定 `::1`，`WslLocal` 的 `proxyUri` 设为 `ws://[::1]:<port>`，目标为绑在 `::1` 的回显服务，断言隧道建立后双向数据可通。验证：本机运行通过；测试同时覆盖连接池与 WebSocket 握手路径。
- [x] 2.2 当环境没有 IPv6 回环时用 `Assume.assumeNoException` 跳过，并在跳过消息中写明原因。验证：在纯 IPv4 环境下用例显示 skipped 而非 failed。
- [x] 2.3 修复 HTTP 隧道接管丢数据的时序缺陷：写 200 与拆除 HTTP 处理器合并为本地事件循环上的同一个任务。验证：`testWsProxyOverIpv6` 连跑 3 次全部通过，`./gradlew build` 全量通过。

## 3. 已知缺口记录

- [x] 3.1 在 `openspec/specs/wsl-proxy/design.md` 的 Known Gaps 新增 G21：`proxyCertVerify=true` 时只校验证书链，未设置 `endpointIdentificationAlgorithm("HTTPS")`，因此不校验证书主机名；写明触发条件、影响面与修复方式。验证：编号接续现有最大编号 G20，且不与既有条目重复。

## 4. 集成验证

- [x] 4.1 运行 `./gradlew build`，确认编译与全部测试通过（含新增用例或跳过）。
- [x] 4.2 运行 `openspec validate "support-ipv6-endpoint" --strict`，确认变更通过校验。

## Workflow follow-up

- 归档变更：实现与验证完成后按项目流程执行 `openspec archive`。
