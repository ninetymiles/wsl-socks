# Tasks

## 1. 认证协商、开关与凭据比较

- [x] 1.1 `Socks5InitialRequestHandler` 改为按 `request.methods()` 选择认证方法：所选方法在列表中才回复该方法，否则回复 `Socks5AuthMethod.UNACCEPTED` 并关闭连接；验证：`Socks5InitialRequestHandlerTest` 新增"客户端提供 NO_AUTH+PASSWORD 时按配置选择"与"列表不含所选方法时返回 0xFF 并关闭"两个用例通过
- [x] 1.2 HTTP 入站的认证开关改为与 SOCKS 一致：`authUser` 与 `authPassword` 成对配置才启用认证，只配一项时不启用；并在本地代理启动时输出 WARN；验证：`HttpServerPathInterceptorTest` 新增"仅配置 `authUser` 时不带 `Proxy-Authorization` 的 CONNECT 成功"用例，且启动日志包含 WARN
- [x] 1.3 `Socks5PasswordAuthRequestHandler` 与 HTTP 的 `authorize()` 都改用 `MessageDigest.isEqual` 比较 UTF-8 字节；验证：两侧现有成功/失败用例通过
- [x] 1.4 在 CHANGELOG 的下一个版本条目中记录"HTTP 入站在只配置一项凭据时不再要求认证（此前实际必然 407），并在启动时输出 WARN"；验证：条目文字与实际行为一致，且不声称与旧行为兼容

## 2. 隧道模式下的命令支持范围

- [x] 2.1 `Socks5CommandRequestHandler` 在命令分发处集中判断：`proxyUri != null` 且命令不是 `CONNECT` 时回复 `COMMAND_UNSUPPORTED` 并关闭连接，不进入 BIND/UDP 分支；验证：新增 `EmbeddedChannel` 用例，配置 `proxyUri` 后分别发送 BIND 与 UDP_ASSOCIATE，断言返回 `COMMAND_UNSUPPORTED` 且 channel 关闭
- [x] 2.2 确认直连模式的 BIND/UDP 行为未被改变；验证：现有 `Socks5CommandRequestHandlerTest.testBind`、`testUdpAssociate`、`testUdpAssociateAbort` 与 `WslLocalTest.testBind` 全部通过
- [x] 2.3 在 README 的 SOCKS 说明处注明"配置 `proxyUri` 时仅支持 CONNECT，BIND 与 UDP ASSOCIATE 返回 COMMAND_UNSUPPORTED"；验证：按 README 描述的操作在隧道模式下复现该响应

## 3. 直连转发的引用计数

- [x] 3.1 `BridgeChannelHandler.channelRead` 去掉多余的 `retain`：目的 active 时直接 `writeAndFlush` 并转移所有权，不 active 时显式 `release`；验证：新增用例在目的通道关闭后写入消息，断言消息的 `refCnt()` 归零，且 `BridgeChannelHandlerTest` 现有用例通过
- [x] 3.2 复核 BIND 分支复用的同一转发组件没有其他引用计数路径；验证：`grep` 确认该 handler 内不再出现 `retain`，且 `WslLocalTest.testBind` 双向数据用例通过

## 4. SOCKS 建链时序与建链前数据

- [x] 4.1 隧道 `CONNECT` 命令解码完成后暂停本地读取，并保留 `Socks5CommandRequestDecoder` 不在此时摘除；验证：新增用例在建链前连续写入命令与载荷，确认建链期间没有字节被丢弃或提前解码
- [x] 4.2 `WsClientHandler` 的本地侧 handler 装配调度到本地 channel 事件循环并在同一任务内 fire `REMOTE_READY`；状态处理依次摘除命令解码器、写 SUCCESS、摘除编码器、恢复读取；验证：新增端到端用例（CONNECT 与载荷同一次写入）在读到的 SUCCESS 之后能收到完整回显，目标侧收到完整载荷
- [x] 4.3 失败路径保持"写 FAILURE 并关闭"，不恢复读取；验证：`ConnectionPoolIntegrationTest.socksExpectFailure` 与隧道建链失败用例通过
- [x] 4.4 确认 HTTP 入站不因共享的 `WsClientHandler` 改动而回归（其 `established` 任务在本地事件循环内联执行）；验证：`HttpServerPathInterceptorTest` 与 `WslLocalTest.testWsProxyOverIpv6` 通过

## 5. 死代码清理与文档

- [x] 5.1 HTTP 直连改为 connect promise：connect 成功监听器直接执行本地装配（写 200 + 摘 HTTP 解码器），与隧道 `REMOTE_READY` 分支共用同一私有方法，跨事件循环时 dispatch 到本地 loop，不再向直连远端管线挂 state handler；同时删除 `BridgeChannelInitializer` 中 fire `REMOTE_READY` 的 handler；验证：`grep -n "REMOTE_READY" src/main/java` 只剩 WebSocket 路径，`HttpServerPathInterceptorTest.testProxy`/`testAuthorization` 与 `WslLocalTest.testBind` 等直连用例通过
- [x] 5.2 删除 `Socks5CommandRequestHandlerTest` 中两个 `FIXME` 空测试，其协议面由 `ConnectionPoolIntegrationTest` 的 SOCKS 端到端用例覆盖；验证：测试类中不再存在空测试方法，`./gradlew test --tests 'com.rex.proxy.socks.*'` 通过
- [x] 5.3 修正主 `openspec/specs/wsl-proxy/design.md` 中"failure 后关闭 WebSocket"的陈旧描述（控制消息表、状态机、目标生命周期三处），使其与 as-built 的"保留 WS 并归还池"一致；验证：文档内不再出现该表述，`openspec validate --specs` 通过
- [x] 5.4 把直连模式缺口（UDP 中继不可用、BIND 多 accept、无背压、半关闭）写入主 `design.md` 的 Known gaps，并确认"建链前数据丢弃"不再作为缺口存在；验证：条目含可复核的代码位置，且不与现有 G1-G21 编号冲突
- [x] 5.5 修正 `ControlMessage` javadoc 中"failure 后 3 秒强制关闭、客户端应立即关闭 socket"的描述；验证：javadoc 与 `WsClientHandler`/`WsProxyControlHandler` 的实际行为一致

## 6. 集成验证

- [x] 6.1 运行 `./gradlew build`，确认编译、全部单元测试与集成测试通过
- [x] 6.2 运行 `openspec validate harden-socks-inbound --strict`，确认变更无校验告警

## Workflow follow-up

- 评审通过后按项目流程归档该变更（`openspec archive`）。
- 归档前确认 CHANGELOG 条目与 README 的限制说明已随本次变更落地。
