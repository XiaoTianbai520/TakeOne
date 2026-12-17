# TakeOne Agent 部署手册

本手册供负责发布的 Agent 使用。日常发布从已确认的 `main` 提交构建 Linux 镜像，再按同一套验收项检查本地生产构建和线上。收到发布授权后执行上线，发布结果以线上页面、接口和容器状态为准。

FFmpeg 默认采用 `auto`，优先使用数据目录中的下载版，再查找系统版。修改 `TAKEONE_FFMPEG_MODE` 时，向 Java 服务容器传入对应值并重启。`download` 仅使用下载版，`system` 要求容器 PATH 中具备 FFmpeg 和 FFprobe。管理员在「设置 → FFmpeg」安装并核对就绪状态。

部署已提供可从服务端访问的 ComfyUI 时，在构建时启用 `VITE_TAKEONE_COMFYUI_PRESETS=true`（使用仓库根 Compose 可通过 `TAKEONE_COMFYUI_PRESETS=true` 传入），同时按需配置 `TOONFLOW_MEDIA_ALLOW_PRIVATE_NETWORK=true`，重新构建后预设才出现在添加列表中。

> **账号封禁运维约定**：封禁或停用用户账号时，**必须通过管理员后台或管理 API 操作**，严禁绕过应用层直接裸改 `sys_user.status` SQL——只有走管理接口才会触发 `UserStreamRegistry.abortAll()` 即时中断该用户正在进行的流式推理与子 Agent 会话。

需要续作旧版分集项目时，可将 `packages/optionalSkills/v118workflow/` 内的 `SKILL.md` 与 `references/` 一起压缩为 ZIP，在「设置 → 技能管理」按账号安装。

## 1. 确认目标与版本

| 项目 | 线上部署 |
| --- | --- |
| 服务入口 | `http://192.168.1.102:3000/#/home` |
| Compose 项目 | `toonflow-live` |
| 宿主机部署目录 | `/opt/apps/toonflow/deployment` |
| Jenkins 入口 | `TakeOne` 任务，管理入口 `http://192.168.1.102:18081/job/TakeOne/` |
| 容器与持久化 | 单后端容器 `toonflow-live-server-1` 挂载宿主机 `/data/toonflow` 到容器内 `/app/data`（原 Bun `agentRuntime` 容器已下线） |
| 数据库 | 复用服务器现有的 `192.168.1.102:5432` 上的 `toonflow` 库 |
| 版本记录 | 部署目录下的 `currentRelease` 记录最近通过发布脚本基础检查的版本，业务验收结果另存于该次发布记录 |

使用 MyUbuntu 已配置的 SSH 入口。若 `ssh myServer` 的域名解析失败，沿用已核验的 SSH 主机密钥，通过局域网连接。Jenkins 在发布工具容器内把部署目录挂载为 `/deploy`，因此容器标签里的 `/deploy/compose.yaml` 对应宿主机部署目录内的文件。宿主机 `/opt/apps/toonflow/compose.yaml` 是旧的回环服务配置，生产操作使用 `deployment/compose.yaml`。仓库根目录的 `compose.yaml` 会编排独立的 PostgreSQL 和相对宿主机路径挂载，仅作为独立栈配置，线上发布及需要使用服务器数据库的验证均按各自的既有配置执行。

发布前记录目标提交、`currentRelease`、生产容器实际使用的镜像标签及 ID，并核对端口、数据挂载。旧版本镜像应保留用于回滚。部署目录下的 `.env` 由现有流程读取，排查时只输出所需的非敏感字段。容器检查使用指定字段的 `docker inspect --format`，发布记录中只保留状态、标识与诊断结果。

```bash
cd /opt/apps/toonflow/deployment
cat currentRelease
docker ps --filter label=com.docker.compose.project=toonflow-live \
  --format '{{.Names}} {{.Image}} {{.Ports}} {{.Status}}'
docker inspect --format '{{.Name}} {{.Config.Image}} {{.Image}} {{range .Mounts}}{{.Source}} -> {{.Destination}} {{end}}' \
  toonflow-live-server-1
```

## 2. 上线前验证同一份代码

### 2.1 首次接入门禁

GitHub 托管运行器在目标为 `main` 的 PR、合并队列和 `main` 推送时执行 [CI 工作流](../.github/workflows/ci.yml)。检查覆盖门禁用例、类型检查、快速测试、前后端构建和 Linux 镜像内容。公开工作流不接收内网凭据。数据库和浏览器测试仅在受信任的内网环境中执行。

**合并门禁**需要管理员单独启用。确认 PR 上的 `TakeOne / verify` 已成功且工作流已进入主分支后，在仓库根目录核对远端规则。首次安装时运行以下命令。已有同名规则时先对比配置，避免重复创建。

```bash
repo=XiaoTianbai520/TakeOne
gh api "repos/$repo/rulesets" --jq '.[] | [.id,.name,.enforcement]'
gh api --method POST "repos/$repo/rulesets" --input .github/mainRuleset.json
gh api "repos/$repo/rules/branches/main" --jq '.[].type'
```

[规则模板](../.github/mainRuleset.json) 要求经 PR 合并、解决未完成讨论、保持分支最新并通过指定 GitHub Actions 检查，禁止删除和强推。默认不要求额外审批人数。安装后用草稿 PR 核对 `gh pr checks <编号> --required`，确认失败或未完成的检查会阻止合并。

**发布门禁**需要在现有 Jenkins 任务中单独接入。将下面的步骤放在获取部署锁、固定检出目标提交之后，构建镜像或切换容器之前。使用一次性干净目录和可信的 `main`，准备 Git、Bun、Node.js 24、JDK 21、Maven、Playwright Chromium 和指定远程库的隔离测试凭据。禁止在该节点运行外部 PR。用 Jenkins 凭据绑定注入测试库环境变量，关闭命令跟踪。

```bash
set -eu
: "${RELEASE_SHA:?需要审批时记录的完整提交 SHA}"
bun run release:check "$RELEASE_SHA"
test "$(git rev-parse HEAD)" = "$RELEASE_SHA"
```

检查脚本要求当前目录与指定 SHA 一致，校验 GitHub 最新一次对应的 `main` 推送及镜像检查，然后执行锁定安装和 `bun run verify:all`，结束后再次检查工作区和远端分支。GitHub 不可达、结果缺失、测试失败或分支前移均返回非零状态。Jenkins 必须在非零时中止，后续构建复用已验证的提交，不得再次拉取浮动分支。若旧脚本自行检出 `main`，先将检查移入其检出步骤之后。保留手动发布授权和原回滚路径。

接入验收时只运行检查阶段。先用错误 SHA 验证失败后不会进入构建，再用已通过推送检查的当前 SHA 验证通过，核对日志中的提交和运行链接。仓库中的配置文件不会自动修改远端规则或 Jenkins 任务。

### 2.2 每次发布

1. **固定发布来源。** 在新的检出或独立工作树验证已纳入正式发布的改动，记录完整 SHA，避免本地忽略文件或环境覆盖混入生产验证。触发 Jenkins 前核对部署脚本实际使用的 Git 仓库和分支，可用 `git ls-remote <部署脚本中的仓库地址> refs/heads/main` 对照目标 SHA。现有任务在执行时读取 `main` 的头部，发布方需要暂停合并或直接推送，直至 Jenkins 日志的 `Building <SHA>` 确认检出目标提交。若无法保持分支稳定，等到可确认的发布窗口再触发。工作区临时版若尚未进 `main`，先核对这次提交是否已包含需要保留的线上修复。
2. **跑生产构建。** 使用仓库锁定的 Bun、JDK 和依赖，在开发机运行下面的检查。验证前端时使用 `vite preview` 打开的生产产物，另外用 Linux 镜像验证依赖安装、路径大小写、文件权限和运行时资源。需要数据库的测试沿用服务器 PostgreSQL 的独立测试 Schema，浏览器布局也可用固定测试数据验证，避免改动真实项目。
3. **验证镜像内容。** 生产单后端镜像由 [服务端 Dockerfile](../apps/server/Dockerfile) 构建，内含编译后的 Web 静态资源、Java 21 AgentScope 单后端 Jar 和 `/app/packages/skills`。修改 Dockerfile、锁文件或内置技能时，发布前在现有 Linux 构建环境上先构建镜像，至少检查最终镜像中的资源路径和可读性。预检以线上 `linux/amd64` 平台和 Jenkins 的非敏感构建参数为准。
4. **识别迁移。** 检查本次是否修改 Flyway 脚本、共享数据格式或生产挂载。涉及迁移时，按 Ubuntu 服务器规范备份相关数据库和持久化文件，核对恢复方式与新旧版本的兼容性，再执行发布。镜像回滚解决的是应用版本，已执行的数据库迁移需要按该变更的回退方案处理。

```bash
git status --short
git rev-parse HEAD
bun run release:check "$RELEASE_SHA"
bun run --cwd apps/web preview --host 127.0.0.1
```

`vite preview` 可用于静态页面验证。验证登录后的布局时使用固定的测试响应，或在隔离环境接入 Java 网关。打开服务实际使用的 `/#/home` 路由，对比本地生产产物与线上。同一组截图使用相同的 CSS 视口、浏览器缩放、界面字体设置和数据。验收首页至少覆盖 `1280×800`、`1920×1080` 和 `2560×1440` 桌面视口，关注创作区、项目区、项目卡列数和横向溢出。

在 Linux 上执行镜像预检时，从目标 SHA 的干净检出运行下面的命令。镜像标签含提交 SHA，发布记录注明预检与最终部署的镜像 ID。以下容器检查覆盖打包资源，Web 静态资源的实际 HTTP 状态在第 4 节验证。

```bash
sha="$(git rev-parse HEAD)"
registry=https://registry.npmjs.org

docker build --platform linux/amd64 --network host \
  --build-arg "BUN_TARBALL_REGISTRY=$registry" \
  -t "takeone-preflight-server:$sha" -f apps/server/Dockerfile .

docker run --rm --network none --entrypoint sh "takeone-preflight-server:$sha" -ec '
  test -s /app/server.jar
  test "$TOONFLOW_SKILLS_BUILTINDIR" = /app/packages/skills
  test -r "$TOONFLOW_SKILLS_BUILTINDIR/canvas/SKILL.md"
  test -r "$TOONFLOW_SKILLS_BUILTINDIR/workflow/SKILL.md"
'
```

## 3. 执行正式发布

1. 在 Jenkins 手动运行 **TakeOne** 任务。该任务使用宿主机部署目录内的 `deploy.sh`、`compose.yaml` 与 `.env`。脚本获取部署锁，在 Linux 上从同一提交构建两张镜像，使用提交 SHA 标记，再通过 `toonflow-live` Compose 切换版本。
2. 监控同一个 Jenkins 任务直到结束。先核对 `Building <SHA>`。如果 SHA 不符，在切换前停止该任务，核实仍在运行的版本。若错误版本已切换，按第 5 节恢复。随后核对构建结果、两项容器健康检查与脚本的 HTTP 验证。新镜像构建失败时，先处理构建错误，继续保留运行中的版本。切换后基础验证失败时，检查脚本是否已回滚以及旧版是否恢复。
3. 若首发或临时发布需要从工作区构建，必须有单独授权。记录基础 SHA 和补丁校验和，用唯一镜像标签标记版本并保留源码与上一版镜像。正式发布仍按已确认的 `main` 提交流程执行。

## 4. 从线上验收

基础健康检查之外，按下表完成业务验证。本次发布引入的功能回归也要作为发布失败处理。登录态验收使用已授权的测试账号或现有浏览器会话。缺少访问时，由发布发起人指明获准的凭据入口或提供已登录会话，并将对应项目记为待验收。

| 验收项 | 通过标准 |
| --- | --- |
| 版本与持久化 | `currentRelease`、容器镜像和发布记录吻合。`toonflow-live-server-1` 为 `healthy`，端口和持久化挂载符合第 1 节 |
| 页面与登录边界 | 从局域网入口访问首页和 `/api/auth/bootstrap` 返回 200，未登录访问 `/api/settings/get`、`/api/skills/get` 返回 401 |
| 桌面布局 | 同第 2 节条件对比线上与本地生产产物。当前首页从 1920 到 2560 CSS 像素时，创作区从 860 扩到 1100，项目区从 1080 扩到 1400。若两页整体呈固定倍率差异，检查浏览器的站点缩放和账号字号 |
| 内置技能 | 核对两张最终镜像的内置技能目录。使用已有测试账号打开技能设置页，再在测试项目查询 `GET /api/agent/skills`，确认启用的内置技能可见。当前有 4 个内置技能。用 Agent 读取 `workflow` 的 `SKILL.md` 与一份 `references/` 文件，确认正文和引用均可打开 |
| 静态资源 | 线上 HTML 引用的哈希 JS/CSS 返回 200。对工作台 JS 请求 gzip 时，响应应有 `Content-Encoding: gzip` |
| Agent 与媒体 | 涉及运行时、代理或 FFmpeg 的发布，用已有测试账号验证相应入口。流式响应应按 [接口契约](apiContract.md) 逐段到达。先选只读检查，带费用的生成使用事先授权的测试用例 |
| 数据回归 | 涉及账号、项目或存量迁移时，用既定测试账号和测试项目验证权限、读取与打开流程。相关日志和记录只含排查所需信息 |

基础 HTTP 验证可从有局域网访问权限的机器执行：

```bash
appUrl=http://192.168.1.102:3000
for path in / /api/auth/bootstrap; do
  status=$(curl -sS --max-time 10 -o /dev/null -w '%{http_code}' "$appUrl$path")
  printf '%s %s\n' "$path" "$status"
  test "$status" = 200 || exit 1
done
for path in settings/get skills/get; do
  status=$(curl -sS --max-time 10 -o /dev/null -w '%{http_code}' "$appUrl/api/$path")
  printf '%s %s\n' "$path" "$status"
  test "$status" = 401 || exit 1
done
```

## 5. 失败回滚与交接

先核对 Jenkins 日志和现场状态。如果脚本已恢复旧版并通过验证，记录失败点并结束本次发布。若切换后才发现回归，且旧镜像兼容当前数据，使用第 1 节记录的上一健康版本，在同一生产 Compose 项目内回滚。旧镜像不可用、版本不匹配或已执行不兼容迁移时，按事先核对的恢复方案处理。

下面是可在 Ubuntu 宿主机执行的应用镜像回滚。先确认 `previous` 及其两张镜像 ID 与发布前的记录一致，配置仍兼容该版本，再执行命令。命令执行后用第 4 节复查受影响功能。

```bash
cd /opt/apps/toonflow/deployment
previous='<发布前记录的上一健康版本>'
(
  set -euo pipefail
  umask 077
  exec 9>deploy.lock
  flock -n 9
  docker image inspect --format '{{.Id}}' "toonflow-server:$previous" "toonflow-agent-runtime:$previous"
  export TOONFLOW_RELEASE="$previous"
  compose=(docker compose --project-name toonflow-live --project-directory "$PWD" --env-file .env -f compose.yaml)
  "${compose[@]}" config --quiet
  test "$("${compose[@]}" config --images | sort)" = \
    "$(printf '%s\n' "toonflow-server:$previous" "toonflow-agent-runtime:$previous" | sort)"
  "${compose[@]}" up -d --no-build --pull never --wait --wait-timeout 135
  appUrl=http://192.168.1.102:3000
  test "$(curl -sS --max-time 10 -o /dev/null -w '%{http_code}' "$appUrl/")" = 200
  bootstrap=$(curl -fsS --max-time 10 "$appUrl/api/auth/bootstrap")
  grep -Eq '"code"[[:space:]]*:[[:space:]]*200[[:space:]]*[,}]' <<< "$bootstrap"
  test "$(curl -sS --max-time 10 -o /dev/null -w '%{http_code}' "$appUrl/api/settings/get")" = 401
  marker=$(mktemp ./currentRelease.XXXXXX)
  printf '%s\n' "$previous" > "$marker"
  mv -- "$marker" currentRelease
  "${compose[@]}" ps
)
```

跟踪一次发布时，保留线上地址、提交 SHA、实际镜像 ID、Jenkins 构建编号、上一版标签、迁移情况和验收结果。向发起人说明哪些检查实际执行了，以及是否有待处理的回归或回滚。保留上一健康版镜像和对应配置，生产更新沿用持久化数据，避免通过删除卷或清理整个 Docker 环境来重试。
