# Proposal

## Why

同一 WebSocket 上，`connect` 的成功回调已经校验 generation，失败回调没有。一条 WebSocket 被复用时，旧请求的迟到失败会关闭仍有活跃目标的新隧道：

- 请求 A 连接慢目标，用户取消后本地发送 `disconnect`，服务端关闭 A 的目标并递增 generation；
- 请求 B 复用同一 WebSocket 并建链成功，generation 再次递增；
- A 的 TCP 连接随后失败，失败回调不校验 generation，向 WebSocket 写 `failure` 并关闭，B 的隧道被连带终止。

## What Changes

- `handleConnect` 捕获本次 `connect` 的 generation，失败回调先比对；只有当前 generation 的失败才回复 `failure` 并关闭 WebSocket，迟到失败直接忽略。
- 不改变控制消息格式、鉴权方式与数据帧格式。
- 不新增握手/授权超时配置：`WsChannelAuthenticator` 已用固定 10 秒实现并有单元测试，本次只更正文档中把它写成配置项的表述。
- 不新增目标空闲配置：目标连接空闲保持固定 900 秒；需要调整时修改常量并发布新版本。

## Capabilities

### New Capabilities

- 无

### Modified Capabilities

- `wsl-proxy`: 超时与失败语义补充“迟到失败按 generation 过滤”。

## Impact

- 代码：`WsProxyControlHandler`（失败回调 generation 校验）。
- 规格：`wsl-proxy` 的“超时与失败语义”；更正“连接就绪语义”与 design 中把固定 10 秒写成配置项的表述。
- 测试：迟到失败不关闭 WebSocket；当前 generation 的失败仍回复 `failure` 并关闭。
- 兼容性：不改变线上消息；旧配置与旧版本行为不变。
- 依赖：`keep-ws-on-connect-failure` 与 `enforce-ws-tunnel-isolation` 复用本次 generation 校验。
