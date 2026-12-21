# TakeOne Agent 部署手册

本手册供负责发布的 Agent 与维护者使用。TakeOne 在 `192.168.1.102` 上采用**前后端分离**部署：宿主 Nginx 在 80 端口提供 Web 静态资源并反向代理 `/api/`；单个 Java 后端容器只监听回环地址 `127.0.0.1:3100`。`127.0.0.1:3000` 由宿主上的旧 ToonFlow 兼容栈占用，TakeOne 不得停止或改动旧栈，因此固定使用 3100。日常发布由 Jenkins 从 `main` 检出后，先通过发布闸门和全量自动测试，再由宿主脚本原子切换后端镜像与前端目录；任何切换后验收失败都会自动回滚。

FFmpeg 默认采用 `auto`，优先使用数据目录中的下载版，再查找系统版。修改 `TAKEONE_FFMPEG_MODE` 时，向 Java 服务容器传入对应值并重启。`download` 仅使用下载版，`system` 要求容器 PATH 中具备 FFmpeg 和 FFprobe。管理员在「设置 → FFmpeg」安装并核对就绪状态。

部署已提供可从服务端访问的 ComfyUI 时，在构建时启用 `VITE_TAKEONE_COMFYUI_PRESETS=true`（使用仓库根 Compose 可通过 `TAKEONE_COMFYUI_PRESETS=true` 传入），同时按需配置 `TOONFLOW_MEDIA_ALLOW_PRIVATE_NETWORK=true`，重新构建后预设才出现在添加列表中。

> **账号封禁运维约定**：封禁或停用用户账号时，**必须通过管理员后台或管理 API 操作**，严禁绕过应用层直接裸改 `sys_user.status` SQL——只有走管理接口才会触发 `UserStreamRegistry.abortAll()` 即时中断该用户正在进行的流式推理与子 Agent 会话。

需要续作旧版分集项目时，可将 `packages/optionalSkills/v118workflow/` 内的 `SKILL.md` 与 `references/` 一起压缩为 ZIP，在「设置 → 技能管理」按账号安装。

## 1. 拓扑与版本

| 项目 | 线上部署 |
| --- | --- |
| 服务入口 | `http://192.168.1.102`（Nginx 80 端口；`/#/home` 为工作台） |
| Compose 项目 | `toonflow-live`，仅一个服务 `server` |
| 宿主机部署目录 | `/opt/apps/toonflow/deployment`（`compose.yaml`、`.env`、`deploy.sh`、`rollback.sh`） |
| Jenkins | `TakeOne` 任务，`http://192.168.1.102:18081/job/TakeOne/`；流水线定义在仓库根 `Jenkinsfile` |
| Jenkins 工作区与缓存 | `/opt/apps/takeone-ci/workspace`、`/opt/apps/takeone-ci/m2`、`/opt/apps/takeone-ci/bun-cache` |
| 后端容器 | `toonflow-live-server-1`，镜像 `toonflow-server:<提交SHA>`，`network_mode: host`，`SERVER_ADDRESS=127.0.0.1`，`TOONFLOW_SERVER_PORT=3100` |
| 前端 | 宿主 `/var/www/takeone/releases/<提交SHA>/`，`/var/www/takeone/current` 为原子切换的符号链接 |
| Nginx 站点 | `/etc/nginx/sites-available/takeone.conf` → `/etc/nginx/sites-enabled/takeone.conf` |
| 外网入口（宿主既有） | cpolar `takeone` 隧道 → 宿主既有 `/etc/nginx/toonflow-public.conf`（`127.0.0.1:13002`）→ 宿主 Nginx `:80`；随机公网域名以 cpolar 在线隧道为准，不写入发布脚本 |
| 数据库 | 复用服务器现有 `192.168.1.102:5432` 上的 `toonflow` 库 |
| 数据与备份 | `/data/toonflow` → 容器 `/app/data`；迁移前备份在 `/data/backup/postgres/takeone-toonflow-<运行ID>.dump` |
| 版本记录 | `currentRelease`（后端 SHA）、`currentWebRelease`（前端 SHA）、`currentMigrationsHash`（Flyway 脚本集指纹） |

SSH 别名 `myServer` 的 Tailscale 域名不可解析时，沿用已核验的主机密钥从局域网连接：

```bash
ssh -o BatchMode=yes -o ConnectTimeout=8 -o HostName=192.168.1.102 \
  -o StrictHostKeyChecking=yes myServer
```

Jenkins 运行在 Docker 容器 `jenkins` 中，仅挂载 `/opt/apps`、`/data/jenkins` 与 `/var/run/docker.sock`。流水线用 `nsenter` 进入宿主机命名空间执行 `deploy.sh`，不要修改 Jenkins 挂载。仓库根 `compose.yaml` 会编排独立 PostgreSQL 与相对路径挂载，仅供本地独立栈参考；线上始终使用 `/opt/apps/toonflow/deployment/compose.yaml`。

## 2. 首次接入（一次性）

### 2.1 GitHub Actions 与测试角色

[CI 工作流](../.github/workflows/ci.yml) 托管运行器只跑不依赖内网的检查；不向其提供内网凭据。完整测试在 Jenkins 的 `takeone-ci:<SHA>` 工具镜像内执行（JDK 21、Maven 3.9、Bun 1.3.14、Node.js 24、Playwright 1.66.0 Chromium 与中文字体）。

集成测试按 `TestDatabase.java` 的硬性约束只允许连接 `jdbc:postgresql://192.168.1.102:5432/toonflow`，每次随机创建 `test_v11_<hex>` Schema 并在结束时 `DROP SCHEMA ... CASCADE`。使用独立的最小权限角色 `takeone_ci`：`LOGIN NOSUPERUSER NOCREATEDB NOCREATEROLE INHERIT`，数据库级仅授予 `CONNECT, CREATE, TEMPORARY`；不授予 `public` Schema 的 `CREATE` 和业务表权限。

```bash
# 以服务器 postgres 容器超级用户执行；密码由部署方生成，不写入 Shell 历史或日志
docker exec postgres psql -U root -d toonflow -v ON_ERROR_STOP=1 -v pw='<生成的高熵密码>' <<'SQL'
CREATE ROLE takeone_ci LOGIN PASSWORD :'pw' NOSUPERUSER NOCREATEDB NOCREATEROLE INHERIT;
GRANT CONNECT, CREATE, TEMPORARY ON DATABASE toonflow TO takeone_ci;
ALTER ROLE takeone_ci SET statement_timeout = '20min';
ALTER ROLE takeone_ci SET idle_in_transaction_session_timeout = '5min';
SQL
```

测试凭据放在宿主机 `/opt/apps/takeone-ci/ci.env`，权限 `0600`，由 Jenkins 以 Docker `--env-file` 注入测试容器。Jenkins 进程以 uid `1000` 运行：`ci.env` 必须对该 uid 可读（`chown 1000:1000 /opt/apps/takeone-ci/ci.env`），并让该 uid 对 `/opt/apps/takeone-ci` 有写权限（例如 `chown 1000:1000 /opt/apps/takeone-ci`），否则会在读取 env 文件或创建工作区 `workspace@tmp` 时失败：

```dotenv
TOONFLOW_DB_URL=jdbc:postgresql://192.168.1.102:5432/toonflow
TOONFLOW_DB_USERNAME=takeone_ci
TOONFLOW_DB_PASSWORD=<与数据库角色一致的密码>
```

凭据只保存在服务器，不提交到 Git、不写进 Jenkinsfile 或日志；需要轮换时同时 `ALTER ROLE takeone_ci PASSWORD ...` 并更新该文件。

### 2.2 Jenkins 任务改为读取仓库 Jenkinsfile

原 `TakeOne` 任务为内联脚本，只调用旧 `deploy.sh`。接入后改为 **Pipeline script from SCM**：

- SCM：Git，仓库 `https://github.com/XiaoTianbai520/TakeOne.git`，分支 `main`。
- Script Path：`Jenkinsfile`（仓库根）。
- 任务 `TakeOne` 名称与 `http://192.168.1.102:18081/job/TakeOne/` 地址不变；保留构建保留数与禁止并发构建设置。
- 不要启用外部 PR 构建；该节点持有内网测试凭据与 Docker 权限。
- 任务 `TakeOne` 已启用 **Poll SCM**（`H/5 * * * *`）；仓库中的 Jenkinsfile 不自行启用定时轮询。推送事件经轮询发现后执行完整闸门并部署。
- 合并保护规则见 `.github/mainRuleset.json`，需要仓库管理员单独应用；它不是部署必需前置，但建议启用。

流水线阶段：

1. **Checkout main**：固定记录完整 `RELEASE_SHA`。
2. **Build CI toolchain image**：`docker build --network host -f deploy/ci/Dockerfile -t takeone-ci:<SHA>`，只基于服务器已有的 `oven/bun`、`maven` 镜像。
3. **Release gate, build and full verification**：注入 `ci.env`，在 `takeone-ci:<SHA>` 中执行 `bun run release:check <SHA>`。闸门容器以 root 运行、工作区由 Jenkins uid `1000` 检出，因此通过 `GIT_CONFIG_COUNT=1`、`GIT_CONFIG_KEY_0=safe.directory`、`GIT_CONFIG_VALUE_0=/workspace` 仅对该工作区放行 Git `safe.directory`。发布闸门要求：工作区干净且 HEAD 等于目标 SHA；GitHub Actions `ci.yml` 针对该 SHA 的 `main` 推送成功且包含镜像构建检查；远端 `main` 仍指向同一 SHA；随后执行锁定安装与 `bun run verify:all`，结束后再次核对。若 GitHub Actions 仍在排队或执行，闸门每 15 秒轮询一次，最多等待 20 分钟；超时或检查失败则中止。镜像源偶发返回损坏 tarball 时，冻结安装最多重试两次（不跳过完整性校验），仍失败则中止，不进入部署。
4. **Deploy on host**：`nsenter` 进入宿主，从已验证的工作区执行 `/bin/bash /opt/apps/takeone-ci/workspace/deploy/deploy.sh <SHA> /opt/apps/takeone-ci/workspace`；参数 `CONFIRM_MIGRATIONS` 映射为 `TAKEONE_MIGRATIONS_CONFIRMED=true|false`。无需预先覆盖宿主旧脚本，首次成功后脚本会把自身与 `rollback.sh` 安装到部署目录。

首次接入先手动触发一次 `TakeOne`。若这是首次建立迁移基线，脚本在构建前以退出码 3 停下并提示需确认；核对后勾选 `CONFIRM_MIGRATIONS` 再跑一次。非迁移变更成功后，才启用 Poll SCM 实现 `main` 提交自动发布。

## 3. 迁移闸门与备份

`deploy.sh` 对 `apps/server/src/main/resources/db/migration` 下全部 `.sql` 排序后计算 SHA-256 指纹：

- 指纹与 `currentMigrationsHash` 相同：普通发布，不改数据库结构。
- 指纹变化、基线文件不存在或无法比较：在**构建镜像和改动线上之前**记录原因并 `exit 3`，等待人工确认；仅当 `TAKEONE_MIGRATIONS_CONFIRMED=true` 时继续。
- 确认后、切换前执行 `docker exec postgres pg_dump -Fc -U root -d toonflow`，校验非空且 `pg_restore --list` 可读，保存为 `/data/backup/postgres/takeone-toonflow-<运行ID>.dump`（权限 0600），路径写入 `lastMigrationBackup`。
- 迁移由新版本启动时 Flyway 执行。**自动回滚只恢复上一版应用镜像与前端，不回滚数据库**；不兼容迁移需要按备份人工恢复并先停写。

## 4. 自动测试与发布前验证

同一提交在 CI 工具镜像与 Jenkins 中执行：

```bash
bun run verify:all   # verify:all = verify + test:integration + test:e2e:built
```

- `verify`：门禁测试、Web 机械约束/旧品牌词检查、前端类型检查、Web 单元测试、Maven 后端编译与快速测试（排除 integration 组）、前端生产构建 `build/web`。
- `test:integration`：经独立角色在远程 `toonflow` 的临时 Schema 上验证登录、权限、项目与迁移；不碰 `public` 真实数据。
- `test:e2e:built`：编译 `tests/e2e` 后运行 `BrowserIT`，用真实 Java 后端、生产前端产物与 Playwright Chromium 验证；结果在 `output/` 与 `apps/server/target/surefire-reports/`，Jenkins 每次构建归档。
- E2E 服务只监听随机本机端口，`BrowserIT` 为它追加 `--toonflow.media.allow-private-network=true`，让含占位公网 URL 的测试模板不依赖运行环境的 DNS/代理解析；全部 Java 集成测试与生产 `deploy/compose.yaml` 均不启用该覆盖。
- 前端构建输出由 `apps/web/vite.config.ts` 固定到仓库根 `build/web`。

镜像与宿主脚本仍在开发机或服务器单独预检时可执行：

```bash
sha="$(git rev-parse HEAD)"
docker build --network host --platform linux/amd64 \
  --build-arg BUN_TARBALL_REGISTRY=https://registry.npmjs.org \
  -t "takeone-preflight-server:$sha" -f apps/server/Dockerfile --target backend .
docker run --rm --network none --entrypoint sh "takeone-preflight-server:$sha" -ec '
  test -s /app/server.jar
  test -r "$TOONFLOW_SKILLS_BUILTINDIR/canvas/SKILL.md"
  test -r "$TOONFLOW_SKILLS_BUILTINDIR/workflow/SKILL.md"
'
```

以上 `docker run` 检查只验证纯后端镜像内的 Jar 与内置技能，不依赖前端；Web 由 Nginx 从 `/var/www/takeone/current` 提供。

## 5. 正常发布流程

1. 合并到 `main`（或推送 `main`），等待 GitHub Actions 与 Jenkins 轮询触发。首次接入、手工发布可在 Jenkins 点 **Build with Parameters**。
2. 观察日志阶段：`Build CI toolchain image` → `Release gate, build and full verification` → `Deploy on host`。闸门失败不会构建生产镜像或改线上；测试失败同样不部署。
3. `deploy.sh` 顺序：获取 `deploy.lock` → 校验提交/工具/前端产物 → 迁移闸门 → 构建 `toonflow-server:<SHA>`（`--target backend`）→ 前端目录原子就位 → 必要时备份数据库 → 快照旧 compose/Nginx/版本标记 → 启动新后端并做本机 200/401 门禁（3100）→ 原子切换前端 `current` → `nginx -t`、启用并重载 Nginx → 经 80 端口验收首页、bootstrap、401 门禁、全部 `/assets/` 哈希资源 200 与 gzip → 确认 3000、3100 端口均不能经局域网直连 → 写 `currentRelease`/`currentWebRelease`/`currentMigrationsHash` → 归档 `rollback/` → 清理超过 5 个的历史前端与镜像。
4. 脚本在切换前把旧 compose、Nginx 配置、站点启用状态、版本标记与上一版本后端地址（`PREV_BACKEND_URL`：旧 bridge 形态为 `http://192.168.1.102:3000`，新 host 形态为 `http://127.0.0.1:3100`）保存在部署目录的临时快照中；此后任一步失败或收到中断信号，`trap` 会用该快照自动恢复旧后端与旧前端、恢复 Nginx 站点及原启用状态，并按上一版本地址再次检查旧版；只有回滚验证也通过才算安全收尾，成功后才把快照归档为 `rollback/`。
5. 运行中版本只读取非敏感诊断字段：

```bash
cd /opt/apps/toonflow/deployment
cat currentRelease currentWebRelease currentMigrationsHash
docker ps --filter label=com.docker.compose.project=toonflow-live \
  --format '{{.Names}} {{.Image}} {{.Ports}} {{.Status}}'
docker inspect --format '{{.Name}} {{.Config.Image}} {{.State.Health.Status}} {{range .Mounts}}{{.Source}} -> {{.Destination}} {{end}}' \
  toonflow-live-server-1
readlink -f /var/www/takeone/current
```

脚本自动从宿主发布工作区安装自身（`/opt/apps/toonflow/deployment/deploy.sh`）与 `rollback.sh`；人工重新执行脚本使用 `/bin/bash deploy.sh <SHA> /opt/apps/takeone-ci/workspace`，不要在未确认迁移时手动设置 `TAKEONE_MIGRATIONS_CONFIRMED=true`。

## 6. 从线上验收

基础健康检查之外，涉及功能的发布还要完成对应业务验证；登录态验收使用已授权的测试账号或现有会话，缺少访问时由发布发起人提供获准通道并记为待验收。

```bash
appUrl=http://192.168.1.102
for path in / /api/auth/bootstrap; do
  test "$(curl -sS --max-time 10 -o /dev/null -w '%{http_code}' "$appUrl$path")" = 200 || exit 1
done
for path in settings/get skills/get; do
  test "$(curl -sS --max-time 10 -o /dev/null -w '%{http_code}' "$appUrl/api/$path")" = 401 || exit 1
done
curl -sS --max-time 3 http://192.168.1.102:3000/api/auth/bootstrap >/dev/null && exit 1 || true
curl -sS --max-time 3 http://192.168.1.102:3100/api/auth/bootstrap >/dev/null && exit 1 || true
curl -fsS --max-time 10 http://127.0.0.1:3100/api/auth/bootstrap >/dev/null
```

| 验收项 | 通过标准 |
| --- | --- |
| 版本与持久化 | `currentRelease` 等于发布提交与后端镜像标签，`currentWebRelease` 指向同名前端目录；容器 `healthy`，`/data/toonflow` 挂载不变 |
| 页面与登录边界 | `http://192.168.1.102/` 与 `/api/auth/bootstrap` 200；未登录 `/api/settings/get`、`/api/skills/get` 401；经局域网直连 3000、3100 均不可达；仅本机回环 `127.0.0.1:3100` 可达 |
| 静态资源 | 首页引用的哈希 JS/CSS 经 80 端口全部 200；JS/CSS 请求 gzip 返回 `Content-Encoding: gzip`；带 hash 的 `/assets/` 为长缓存，`index.html` 不缓存 |
| 桌面布局 | 用已授权账号或固定测试响应核对首页在 `1280×800`、`1920×1080`、`2560×1440` 下无横向溢出且项目区布局正常 |
| 内置技能 | 打开技能设置页，在测试项目查询 `GET /api/agent/skills` 确认启用的内置技能可见；用 Agent 只读打开 `workflow` 的 `SKILL.md` 与一份 `references/` |
| Agent 与媒体 | 涉及运行时、代理或 FFmpeg 的发布，用已有测试账号验证相应入口；流式响应逐段到达；带费用的生成使用事先授权用例 |
| 数据回归 | 涉及账号、项目或存量迁移时，用既定测试账号与测试项目验证权限、读取与打开流程；日志不输出凭据或完整项目内容 |

### 6.1 外网入口验证

宿主已安装并常驻 cpolar 服务，`takeone` 隧道只回送到本机回环代理 `127.0.0.1:13002`，再由该代理转发到 TakeOne 宿主 Nginx `:80`；部署脚本不管理 cpolar 隧道，也不改动机密配置。公网随机域名可能随隧道重启或套餐周期变化，以 cpolar 在线隧道或日志中的 `Tunnel established at` 为准。

- 外层代理只信任本机回环投递的 `X-Forwarded-For`（取末端真实客户端），转发时重写 `X-Real-IP`、`X-Forwarded-For`、`X-Forwarded-Proto: https`，并保留 `Authorization` 与流式响应所需头部。
- 宿主 `takeone.conf` 仅信任回环来源的 `X-Real-IP`，并且仅在回环来源声明 HTTPS 时向后端传递 `X-Forwarded-Proto: https`；局域网直连仍使用真实 TCP 来源与 `http`。
- 验收：从外网请求公网地址的 `/` 与 `/api/auth/bootstrap` 均为 200；未登录取 `/api/settings/get` 应为 401；外层代理日志应记录真实客户端 IP，而宿主 Nginx 的转发头仍应为公网正常值，不因穿透退化成回环地址。若公网地址返回旧的 401，先检查外层代理运行配置是否落后于磁盘配置（`systemctl reload toonflow-public-nginx`）。

## 7. 回滚与恢复

- **切换前失败**：镜像构建、迁移闸门或后端启动失败时，旧容器与旧前端仍在运行或已由 trap 恢复，记录失败点并修复后重跑。
- **切换后自动回滚**：脚本停止在非零状态，日志会显示是否恢复成功；Jenkins 失败不代表一定未回滚，要核对 `currentRelease`、容器健康与 80 端口验收。
- **手动回滚一层**：`rollback/` 保留最近一次成功切换的快照（旧 compose、旧前端目录、Nginx 配置与站点启用状态、旧迁移指纹、`PREV_BACKEND_URL`）。确认上一版本镜像与数据兼容后，在宿主机执行 `bash /opt/apps/toonflow/deployment/rollback.sh`；脚本恢复旧后端/前端/Nginx 并按上一版本后端地址复验，完成后把快照改名留档，原 `rollback-consumed-*` 不删除。对缺少 `PREV_BACKEND_URL` 的旧快照，脚本按快照 compose 是否 `network_mode: host` 推断（否则回退到旧的局域网 3000 地址）。
- **保留策略**：脚本保留最近 5 个前端目录和镜像（含运行版本与上一版），不清理旧数据库备份；不要删除 `/data/toonflow`、卷或整批 Docker 资源来“重试”。
- **数据库恢复**：仅用于迁移不兼容且已决定人工恢复时。先停止新版本后端写入，按备份时间与 `pg_restore --list` 核对对象，再在独立库或按变更方案恢复；不要直接用自动回滚脚本还原数据库。
- **Nginx 站点保护**：首次部署前若 Nginx 未运行，脚本把其他 `sites-enabled` 临时软链移到部署目录 `nginx-disabled-backup/<运行ID>/` 并停用 Nginx；回滚时恢复原启用列表并停止 Nginx。若 Nginx 原本运行，回滚会恢复旧 `takeone.conf` 与旧启用列表并重载。
- 保留每次发布的 Jenkins 构建号、完整 SHA、镜像 ID、上一版标签、迁移指纹/备份路径、实际执行的测试与回滚结果，向发起人如实说明未验证项。
