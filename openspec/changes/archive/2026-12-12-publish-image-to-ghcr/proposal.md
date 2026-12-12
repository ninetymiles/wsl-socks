# Proposal

## Why

当前容器镜像只发布到 Docker Hub（`ninetymiles/wsl-socks`），单一分发渠道在 Docker Hub 限流、区域可达性或账号策略变化时会让全部使用者同时受影响。GitHub Container Registry 与代码仓库同源，认证和权限可直接复用 GitHub 身份，因此需要一次构建、双 registry 发布。

## What Changes

- 在 `.github/workflows/build-docker.yml` 中新增 GHCR 推送目标，镜像名为 `ghcr.io/${{ github.repository }}`，即由当前仓库 owner 与仓库名派生（`ghcr.io/ninetymiles/wsl-socks`）。
- 新增 job 级 `permissions`：`contents: read` 与 `packages: write`，使 `GITHUB_TOKEN` 具备推送 GHCR 的能力。
- 新增 GHCR 登录步骤，使用 `github.actor` 与 `secrets.GITHUB_TOKEN`。
- `docker/metadata-action` 的 `images` 由单行扩为两行（GHCR + Docker Hub），标签与 labels 对两个 registry 同时生效。
- Docker Hub 目标保持现状：仓库名 `wsl-socks` 写死，命名空间沿用 `secrets.DOCKERHUB_USERNAME`，向前兼容既有发布地址。
- 保留 `VER` 构建参数（`distTar -Pversion=${VER}` 依赖该名称），不采用参考文件中的 `APP_VERSION`。
- 保留现有标签策略：每次推 `main`/`master` 仍覆盖 `latest`，版本标签由 `type=semver` 生成。

**不在范围**：`README.md` 的拉取说明、本地脚本 `dockerBuildx.sh` 与 `podmanBuildx.sh`、`latest` 标签语义调整。

## Capabilities

### New Capabilities

无。本次仅调整 CI 发布流程，不改变代理行为；变更在 `.openspec.yaml` 中声明 `skip_specs: true`。

### Modified Capabilities

无。

## Impact

- 代码：仅 `.github/workflows/build-docker.yml`。
- CI 权限：仓库需允许 Actions 以 `GITHUB_TOKEN` 推送 packages（`packages: write` 已在 workflow 内显式声明）。
- 密钥：沿用既有 `DOCKERHUB_USERNAME` / `DOCKERHUB_TOKEN`，GHCR 侧无需新增密钥。
- 运维：GHCR 首次推送生成的 package 默认为 private，需在 GitHub 仓库的 Packages 设置中改为 public，匿名拉取才可用；此步骤为一次性人工操作，不落入 workflow。
