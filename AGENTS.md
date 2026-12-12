# WSL Socks

## 项目概述

基于 Netty 的隧道代理：本地端以 SOCKS5 或 HTTP 代理接收客户端流量，经 WebSocket（可选 TLS）隧道转发到服务端，再由服务端访问目标主机。用于在仅放行 HTTP/HTTPS 的网络环境中穿越防火墙。

```
客户端 -> [wsl-local] SOCKS5 / HTTP CONNECT
        -> WebSocket 隧道（可选 TLS）
        -> [wsl-server] -> 目标主机
```

- 同一程序通过配置 `mode` 切换本地端（`local`）与服务端（`server`）。
- 当前版本 1.7.x，核心特性见 `CHANGELOG.md`。

## 技术栈

- Java 8（`sourceCompatibility` / `targetCompatibility` 均为 1.8），CI 以 JDK 17 构建、以 JDK 8 运行
- 构建: Gradle Wrapper（`./gradlew`），依赖仓库为 Maven Central
- 网络框架: Netty 4.1.x

## 项目结构

- `src/main/java/com/rex/proxy/` - 入口、配置与本地/服务端两个角色
  - `socks/` - SOCKS5 入站
  - `http/` - HTTP 代理入站
  - `websocket/` - WebSocket 隧道
  - `common/` - 通用组件
- `src/test/java/com/rex/proxy/` - 单元测试与集成测试
- `docs/` - 面向开发者和维护人员的说明、指南和手册
- `openspec/` - 面向 AI 的 SDD 规范
- `third-party/` - 外部工程临时参考目录，只放参考工程，不参与构建与业务逻辑，不提交代码仓库；需要参考外部实现时到此查找
- `dist/`、`release/` - 分发包与历史发布产物
- `bin/` - IDE 构建输出，非源码

## 运行模式与配置

运行角色由配置文件的 `mode` 决定；配置文件路径优先取 `-c|--config`，其次取 `WSL_CONF` 系统属性或环境变量。配置项与用法见 `README.md`。

## 项目规范

所有开发工作必须遵循以下规范文档，如果无法读取部分规范文档，请明确告知用户，不要自行假设规范内容:

- 需求规范: `openspec/specs/*/spec.md`
- 架构设计: `openspec/specs/*/design.md`
- 变更提案: `openspec/changes/`
- 用户手册: `README.md`
- 版本记录: `CHANGELOG.md`

## 关键约定

- `docs/` 和 `openspec/` 目录下的文档使用中文书写；代码注释（包括 Javadoc 注释）使用英文。
- Java 代码风格：类名 `UpperCamelCase`，方法与局部变量 `lowerCamelCase`；常量使用 `UPPER_SNAKE_CASE`，不加 `s` 前缀；实例成员沿用 `m` 前缀，`Logger` 等共享静态引用沿用 `s` 前缀；4 空格缩进。

## 常用命令

- `./gradlew build` - 编译并运行测试
- `./gradlew test` - 仅运行单元测试
- `./gradlew distTar -Pversion=<ver>` - 生成 `build/distributions/` 分发包
- `./runLocal.sh` / `./runServer.sh` - 以 `dist/local.properties` 或 `dist/server.properties` 启动
- `./gradlew distTar -Pversion=<ver>` && `docker build --build-arg VER=<ver> -t wsl-socks .` - 构建镜像
