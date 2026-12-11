# Proposal

## Why

IPv6-only 环境部署时，服务端默认监听 `0.0.0.0`（仅 IPv4），必须手工改成 IPv6 才能被客户端访问；而"能否用 IPv6 字面量作为 `proxyUri`"这一关键能力目前没有任何自动化测试守着，只靠实现细节偶然成立。同时，IPv6-only 服务端无法直连 IPv4-only 目标这一拓扑限制，以及 `proxyCertVerify=true` 时不校验证书主机名这一安全取舍，都没有被记录，运维和后续维护者只能靠试错发现。

## What Changes

- **文档补齐 IPv6-only 部署方式**：`README.md` 说明服务端需显式设置 `bindAddress`（如 `::`），`proxyUri` 可使用 IPv6 字面量或带 AAAA 的域名，并说明默认 `0.0.0.0` 只监听 IPv4。
- **文档写明 IPv4 目标的限制**：IPv6-only 服务端无法直连 IPv4-only 目标（除非有 NAT64/DNS64 或目标本身有 AAAA），表现为隧道建链失败后的既有 406 映射，属拓扑限制而非缺陷。
- **补齐 local→server 的 IPv6 回归测试**：新增一条以 `ws://[<ipv6>]:<port>` 为 `proxyUri`、以 IPv6 目标为终点的集成测试，覆盖连接池、WebSocket 握手与双向数据。
- **记录已知缺口**：在 `openspec/specs/wsl-proxy/design.md` 的 Known Gaps 中新增一条，说明 `proxyCertVerify=true` 只校验证书链、不校验证书主机名。
- **修复 HTTP 隧道接管丢数据**：补齐 IPv6 端到端测试时发现，客户端在收到 `200 OK` 后立即发送的首批字节会被尚未拆除的 HTTP 解码链吞掉（IPv4 同样复现）。把写 200 与拆除 HTTP 处理器合并为本地 channel 事件循环上的一个任务，使"响应送达"与"切换为纯 TCP 转发"对本地读取原子生效。
- **spec 显式化监听能力**：在「双运行模式」中补充绑定 IPv6 地址的场景，并写明默认值只监听 IPv4。

不包含：为 IP 直连场景发送 SNI（该组合明确不在需求内，且 RFC 6066 不允许 IP 出现在 SNI）、修改 `bindAddress` 默认值、补证书主机名校验。

## Capabilities

### New Capabilities

无。

### Modified Capabilities

- `wsl-proxy`: 「双运行模式」补充绑定 IPv6 地址的场景，并明确 `0.0.0.0` 默认值只监听 IPv4。

## Impact

- 文档：`README.md`、`openspec/specs/wsl-proxy/design.md`（Known Gaps）。
- 测试：新增一条 IPv6 端到端集成测试；无 IPv6 回环的环境自动跳过。
- 代码：`HttpServerPathInterceptor` 一处时序修复（写 200 与管线切换合并到本地事件循环的同一任务）。无配置项变化、无协议变化；行为变化仅限"建链后首批数据不再丢失"。
- 依赖与协议：不变。
