# Tasks

## 1. 发布目标改造

- [x] 1.1 在 `.github/workflows/build-docker.yml` 顶层新增 `env.GHCR_IMAGE_NAME: ghcr.io/${{ github.repository }}`；验证：以 `ruby -ryaml` 解析该文件，确认 `env.GHCR_IMAGE_NAME` 等于 `ghcr.io/${{ github.repository }}`
- [x] 1.2 为 `build-and-push` job 增加 `permissions`：`contents: read` 与 `packages: write`；验证：同法解析 YAML，确认 `jobs['build-and-push']['permissions']` 恰好为 `{contents: read, packages: write}`
- [x] 1.3 新增 GHCR 登录步骤（`docker/login-action@v4`，`registry: ghcr.io`，`username: ${{ github.actor }}`，`password: ${{ secrets.GITHUB_TOKEN }}`），置于 Docker Hub 登录之前；验证：解析 YAML 确认步骤列表中同时存在 registry 为 `ghcr.io` 的登录步骤与原有 Docker Hub 登录步骤，且前者在前
- [x] 1.4 将 `metadata-action` 的 `images` 扩为两行：`${{ env.GHCR_IMAGE_NAME }}` 与 `${{ secrets.DOCKERHUB_USERNAME }}/wsl-socks`，`tags` 保持 `type=semver,pattern={{version}}` 与 `type=raw,value=latest`；验证：解析 YAML 确认 `images` 同时包含两个目标、`tags` 与改动前一致
- [x] 1.5 复核构建参数与 Dockerfile 不变：`build-args` 仍为 `VER=${{ steps.meta.outputs.version }}`；验证：`grep -n "APP_VERSION" .github/workflows/build-docker.yml` 无输出，且 `git diff --stat` 仅涉及 workflow 文件

## 2. 校验

- [x] 2.1 本地静态校验 workflow 结构合法、无重复 step `id`、YAML 可解析；验证：`ruby -ryaml -e 'YAML.load(File.read(".github/workflows/build-docker.yml"))'` 无异常，且 1.1–1.5 的断言脚本全部通过（`actionlint` 本机未安装，未执行）
- [ ] 2.2 推送后触发一次 workflow（版本 tag 或 `workflow_dispatch`），确认两个 registry 均完成登录与推送；验证：Actions 日志中 GHCR 与 Docker Hub 两个登录步骤为 success，且 `docker pull ghcr.io/ninetymiles/wsl-socks:<tag>` 与 `docker pull ninetymiles/wsl-socks:<tag>` 取到同一版本镜像
- [ ] 2.3 确认 GHCR package 已设为 public，匿名拉取可用；验证：在未登录 GHCR 的环境中执行 `docker pull ghcr.io/ninetymiles/wsl-socks:<tag>` 成功

## Workflow follow-up

- 变更满足评审要求后归档。
- 若后续决定在 README 中补充 GHCR 拉取说明，另起变更，不在本次范围内。
