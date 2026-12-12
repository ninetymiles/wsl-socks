# Proposal

## Why

已发布的 `ninetymiles/wsl-socks:1.7.0` 镜像启动即失败：`/usr/local/` 下只有一个未解包的 `wsl-socks-1.7.0.tar`，`/usr/local/wsl-socks` 是指向不存在目录的软链，`ENTRYPOINT` 无法执行。

根因是 2026-06 的多阶段构建改造（`82559fd`）：运行时阶段由 `ADD build/distributions/wsl-socks-${VER}.tar /usr/local/` 改为 `COPY --from=builder ...`。`ADD` 在源为构建上下文中的本地 tar 时会自动解包，而 `COPY` 无论源是上下文还是其它 stage 都只做原样复制，镜像因此丢失了解包步骤。旧的自建流程（`gradle distTar` + `ADD`）不受影响，所以该问题直到 v1.7.0 经由 workflow 构建发布才暴露。

同一处多阶段改造还带来第二个问题：平台无关的 Java 产物被每个平台各构建一遍。加入 `linux/arm/v7` 后变成三个并行的 builder stage 同时从 Maven Central 解析同一批依赖，同一 runner IP 短时间爆量，构建直接失败于 `429 Too Many Requests`，且 `RUN ./gradlew dependencies ... || true` 掩盖了首次解析失败、也没有缓存任何依赖，使请求量再翻一倍。

## What Changes

- 镜像构建改为单阶段运行镜像：由 CI 或本地先执行 `./gradlew distTar -Pversion=<VER>`，`Dockerfile` 只负责把预构建的 tar 复制进镜像。
- 用 `ADD build/distributions/wsl-socks-${VER}.tar /usr/local/` 借助 Docker 对本地 tar 的自动解包展开分发包：既恢复解包语义，又不留下中间层里的 tar 副本。
- 保持镜像内布局与旧版本一致：`/usr/local/wsl-socks-<VER>/` 加 `/usr/local/wsl-socks` 软链，`ENTRYPOINT` 指向 `/usr/local/wsl-socks/bin/wsl-socks` 不变。
- workflow 在镜像构建前用 JDK 17 执行一次 `distTar`，使依赖解析从"每平台一次"降为"整次构建一次"；平台矩阵仍保留 `linux/amd64`、`linux/arm64`、`linux/arm/v7`。
- 新增 `.dockerignore`，把 `.git`、`third-party`、`dist`、`docs`、`openspec` 与除 `build/distributions` 外的构建产物排除在构建上下文之外。
- 不新增构建期自检（如 `test -x`）；镜像可用性由发布者在构建完成后手动验证。

**不在范围**：镜像 registry 目标与 tag 策略（GHCR / Docker Hub、`latest` 语义）、`dockerBuildx.sh` 与 `podmanBuildx.sh`（它们本就先跑 `gradle distTar`，无需改动）、镜像内配置挂载方式。

## Capabilities

本变更仅修复镜像打包步骤，代理运行时行为不变，未产生 spec 级行为差异。

### New Capabilities

无。

### Modified Capabilities

无。

## Impact

- 代码：`Dockerfile`（改为单阶段）、`.github/workflows/build-docker.yml`（新增 JDK 17 与 `distTar` 步骤）、新增 `.dockerignore`、`AGENTS.md` 命令说明同步。
- 发布：已发布的 1.7.0 镜像不可用，需要重新构建并发布（新 tag 或覆盖 `latest`）后修复才对外生效。
- 验证：`docker run --rm --entrypoint ls ninetymiles/wsl-socks:<VER> /usr/local` 应看到 `wsl-socks-<VER>/` 目录而非 tar 包，且 `/usr/local/wsl-socks/bin/wsl-socks` 可执行。
- 本地构建前置条件变化：直接 `docker build` 前必须先有 `build/distributions/wsl-socks-<VER>.tar`（`dockerBuildx.sh`、`podmanBuildx.sh` 已满足）。
- 无 Java 代码、协议、配置项与依赖变更。
