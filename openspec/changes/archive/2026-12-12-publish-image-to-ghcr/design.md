# Design

## Context

现状 `.github/workflows/build-docker.yml` 在 `push` 到 `main`/`master`、推 `v*.*.*` tag 与 `workflow_dispatch` 时触发，用 buildx 构建 `linux/amd64,linux/arm64` 并只推 Docker Hub，缓存走 `type=gha`。镜像标签由 `docker/metadata-action@v6` 生成：`type=semver,pattern={{version}}` 与 `type=raw,value=latest`。

两个既有事实约束了做法：Docker Hub 命名空间取自 `secrets.DOCKERHUB_USERNAME`，仓库名 `wsl-socks` 在当前 workflow 中写死；构建参数名为 `VER`，`Dockerfile` 以 `./gradlew distTar -Pversion=${VER}` 消费它，本地脚本 `dockerBuildx.sh`、`podmanBuildx.sh` 也用同名参数。动机见 proposal.md。

## Goals / Non-Goals

**Goals:**

- 一次构建、一次推送把同一镜像同时发布到 Docker Hub 与 GHCR。
- Docker Hub 的地址、标签语义、构建参数保持与现状完全一致。
- 改动收敛在单个 workflow 文件内。

**Non-Goals:**

- 不改 `Dockerfile`、不改镜像内容与架构矩阵。
- 不改 `README.md` 与本地构建脚本。
- 不调整 `latest` 标签的生成时机。
- 不引入新密钥或新的发布流水线。

## Decisions

### D1：一次 buildx 构建，多目标推送

`metadata-action` 的 `images` 写两行，`build-push-action` 拿到的是两套带 registry 前缀的标签，一次构建同时推到两个 registry。

替代方案是拆成两个 job 各构建一次，或先推 Docker Hub 再 `skopeo copy` 同步。前者让构建时间与缓存各翻一倍，多架构构建下代价更明显；后者要多引入一个工具和一次跨 registry 拷贝。单 job 多目标是在 `build-push-action` 原生支持范围内成本最低的做法。

### D2：GHCR 用派生名，Docker Hub 用写死名

GHCR 目标是 `ghcr.io/${{ github.repository }}`，Docker Hub 目标保持 `${{ secrets.DOCKERHUB_USERNAME }}/wsl-socks`。

两个 registry 的身份来源本就不同：GHCR 与 GitHub 仓库天然同源，`github.repository` 就是 `<owner>/<repo>`（当前为全小写 `ninetymiles/wsl-socks`，无大小写不合法问题），派生即正确；Docker Hub 的命名空间来自 secret，若仓库名也跟着 GitHub 派生，目标地址就有了两个来源，一旦 GitHub 仓库改名，镜像会被静默推到 `ninetymiles/<新名字>`，而 README 与既有使用者仍在拉 `ninetymiles/wsl-socks`——这种静默偏移比写死更难发现。

替代方案是两边都用 `github.event.repository.name` 派生，或两边都写死。前者结果是等价的，只是把上述风险引进来；后者会让 GHCR 地址硬编码 owner，仓库转移时失效。

### D3：job 级最小权限

显式声明 `permissions: contents: read` 与 `packages: write`，覆盖仓库默认的 `GITHUB_TOKEN` 权限。

不声明也能在某些仓库默认设置下推送成功，但那依赖仓库级配置且不可审计；显式声明把"这次 job 需要什么"写在文件里，同时把其余权限收窄为无。`packages: write` 正是 GHCR 推送所需，`contents: read` 是 checkout 所需。

### D4：GHCR 登录复用 `GITHUB_TOKEN`

用 `github.actor` + `secrets.GITHUB_TOKEN` 登录 `ghcr.io`。

替代方案是新建 PAT 存成 secret，好处只是能在仓库外推送，本场景用不到，反而多一份密钥轮换与泄露面。

### D5：保留 `VER` 构建参数名

`build-args` 继续写 `VER=${{ steps.meta.outputs.version }}`。

参考的 docker-buildx.yml 用 `APP_VERSION`，那是别的工程 `Dockerfile` 的变量名。改名为 `APP_VERSION` 需要同步改 `Dockerfile` 的 `ARG VER` 与两处引用，以及 `dockerBuildx.sh`、`podmanBuildx.sh` 的传参，收益为零。

### D6：`latest` 语义不变

继续在每次 `main`/`master` 推送与 tag 推送时覆盖 `latest`，两个 registry 同步覆盖。

替代方案是改成只在 semver tag 时生成 `latest`，语义更严谨但改变了既有发布行为，且会与当前 Docker Hub 上的 tag 历史不一致。本次只扩渠道，不动策略。

## Risks / Trade-offs

- [GHCR package 首次推送后默认 private，匿名拉取 404] → 推送后在仓库 Packages 设置中改为 public；tasks 2.3 已把匿名拉取纳入验证。
- [非 tag 事件下 `meta.outputs.version` 为 `latest`，`VER=latest` 构建出无来源版本号的镜像] → 既有行为，两个 registry 同等表现，不影响可用性；本次不修，如需修正另起变更。
- [组织策略可能把 `GITHUB_TOKEN` 锁成只读，`packages: write` 不生效] → 显式声明后若仍失败，报错直接指向权限而非镜像名，需管理员放开 Actions 写 packages。
- [`latest` 被分支推送覆盖，`latest` 与最新版本 tag 可能不一致] → 沿袭现状，使用者应固定版本 tag。
- [镜像同时在两个 registry 存储，占用翻倍] → 镜像基于 `eclipse-temurin:8-jre`，体积可控，接受。
- [`github.repository` 大小写：GitHub 允许 owner 含大写，而 GHCR 要求全小写] → 当前 owner 为小写 `ninetymiles`，无实际影响；若日后 owner 改名含大写，需在此处加小写转换。
