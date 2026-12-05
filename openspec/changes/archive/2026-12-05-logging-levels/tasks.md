# Tasks

## 1. 入口与服务端提级

- [x] 1.1 `Wsl` 启动分派时以 `INFO` 输出当前运行模式（local/server），未指定模式保持 `WARN`；验证：以两份配置分别启动，日志可见对应模式
- [x] 1.2 `WslServer.start()` 以 `INFO` 输出实际监听地址，`stop()` 以 `INFO` 输出停止；验证：启动服务端后日志出现绑定地址
- [x] 1.3 服务端 WebSocket 握手完成、授权成功保持 `INFO`，`proxy <src> - <dst>` 事件保留 `INFO` 并确保含地址；验证：客户端连一次后日志可见握手与代理事件

## 2. 客户端 HTTP 模式提级

- [x] 2.1 `HttpServerPathInterceptor` 收到 `CONNECT` 时以 `INFO` 输出目标 `addr:port` 与来源，非 CONNECT 保持 `WARN`；验证：`bindProtocol=http` 下发起一次 CONNECT
- [x] 2.2 HTTP 隧道建立成功以 `INFO` 输出，失败保持 `WARN`；验证：分别连接可达与不可达目标核对日志

## 3. 客户端 SOCKS 模式提级

- [x] 3.1 `Socks5CommandRequestHandler` 以 `INFO` 输出命令与目标地址，建链成功以 `INFO` 输出目标；验证：SOCKS 模式发起 CONNECT
- [x] 3.2 `Socks5PasswordAuthRequestHandler` 认证通过提为 `INFO`、拒绝保持 `WARN`，且删除用户名密码明文日志；验证：正确与错误密码各一次，日志不含明文
- [x] 3.3 `SocksServerInitializer`/`SocksBindInitializer` 的空闲日志改为仅在 `IdleStateEvent` 时按语义输出；验证：非空闲用户事件不再打印 "Idle connection"

## 4. 客户端公共与 WebSocket 降噪

- [x] 4.1 正常连接关闭（`PooledWebSocketConnector`、`WsClientInitializer` 的 `Remote/Local connection lost`、`WsProxyControlHandler` 的 close listener）从 `WARN` 降为 `DEBUG`；验证：正常断开连接后无新增 `WARN`
- [x] 4.2 `BridgeChannelHandler`、`Socks5UdpRelayHandler` 及各类 `exceptionCaught` 的常态网络异常降为 `DEBUG`，真正的建链失败保留 `WARN`；验证：模拟对端重置，日志无 `WARN`
- [x] 4.3 池化握手日志合并去重（`PooledWsClientInitializer` 两条 `INFO` 收敛为一条）；验证：新建池连接只出现一条握手完成日志

## 5. 错误形态统一

- [x] 5.1 全量排查 `warn/error(..., throwable)` 与 `exceptionCaught`，改为 `WARN/ERROR` 输出"消息+异常类名"单行、另以 `DEBUG` 输出堆栈；验证：触发一次异常，`INFO` 基线日志为单行且含异常类名
- [x] 5.2 提升日志级别到 `DEBUG` 复跑同一场景，确认堆栈可见；验证：`DEBUG` 运行下日志出现堆栈

## 6. 敏感信息脱敏

- [x] 6.1 删除 HTTP `Authorization`/credential、SOCKS 用户名密码、WebSocket token/nonce/expectedCredential 的输出或改为掩码；验证：`grep` 源码无明文敏感字段日志，运行一次后日志不含这些值

## 7. 集成验证

- [x] 7.1 以 `INFO` 基线分别运行服务端、SOCKS 客户端、HTTP 客户端，确认能仅凭日志看出启动、建链、认证、关闭等事件；验证：人工核对三种角色日志时间线
- [x] 7.2 `./gradlew build` 通过；验证：构建与现有测试全部成功
