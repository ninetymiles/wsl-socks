# Tasks

## 1. 镜像构建方式调整

- [x] 1.1 `Dockerfile` 改为单阶段：用 `ADD build/distributions/wsl-socks-${VER}.tar /usr/local/` 借助 Docker 自动解包，软链与 `ENTRYPOINT` 保持不变
- [x] 1.2 workflow 在 metadata 步骤之后新增 JDK 17 与 `./gradlew distTar -Pversion=<ver>` 步骤，验证 `build-args` 仍为 `VER=${{ steps.meta.outputs.version }}` 且 `platforms` 保留 `linux/amd64,linux/arm64,linux/arm/v7`
- [x] 1.3 新增 `.dockerignore`，验证构建上下文不再包含 `.git`、`third-party`、`dist`、`docs`、`openspec`，且 `build/distributions/*.tar` 仍可被 `COPY` 读取

## 2. 提交与多平台构建

- [x] 2.1 提交并推送变更，验证 `Build Docker Image` 的 `build-and-push` job 在三个平台上全部成功，日志中不再出现 `429 Too Many Requests`，且依赖解析只发生一次

## 3. 镜像可用性验证

- [x] 3.1 检查新镜像运行时目录布局，验证 `docker run --rm --entrypoint ls ninetymiles/wsl-socks:<VER> /usr/local` 输出 `wsl-socks-<VER>/` 目录，且不存在 `wsl-socks-<VER>.tar`
- [x] 3.2 用实际配置启动容器，验证容器不再因 `No such file or directory` 立即退出，日志出现正常启动信息（代理监听端口）

## Workflow follow-up

- 镜像验证通过后归档本变更：`openspec archive fix-docker-image-extract`，并确认归档结果。
