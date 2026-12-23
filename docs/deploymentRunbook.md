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

## 8. 存量迁移、校验与一次性切换（#40）

> **授权与适用边界**：本节提供切换前检查、迁移/校验/切换/回滚步骤，以及在隔离环境的验收记录。它**不授权生产部署，也不授权清理旧文件或 `/data/toonflow`**；旧数据清理需另行确认。当前分支基于 `fa725fa`（`integration/asset-library-rustfs`，17 张工单 `#14/#15/#16/#17/#19/#20/#22/#24/#26/#28/#30/#33/#35/#36/#38/#39/#40` 已合入）并叠加 `ticket/code-review-fixes` 的审查修复；运行时收口已完成并通过隔离集成验证，但生产一次性切换、停用旧目录后的真实重启验收与浏览器 E2E 尚未执行，**未完成 8.6 所列验收前不得直接用于生产一次性切换**。

### 8.1 切换前检查

1. **版本与前置**：确认待发布镜像基于 `fa725fa`（全部 17 张工单已合入）并包含 `ticket/code-review-fixes` 的运行时收口改动；Flyway 迁移脚本覆盖 V1–V26 与 V30（V27–V29 为并行工单保留空号；V15 新增 `storage_migration_job`、`storage_migration_entry`、`storage_migration_issue`、`storage_migration_state`；V20 删除确认、V21 分析请求摘要、V22 素材最近使用、V23 素材个人收藏/最近使用按创作者隔离、V24 存储清理任务与墓碑、V25 素材原件内容更新会话、V26 合成输入版本与引用保护、V30 迁移条目唯一键纳入归属维度；项目空间历史共享值保留原列且不归属成员）。任一前置缺失即中止。
2. **备份**：按第 3 节闸门完成 PostgreSQL 备份，并用 `pg_restore --list` 核对对象；对 `TOONFLOW_DATA_DIR`（线上 `/data/toonflow`）做只读快照或文件级备份并记录校验和。迁移、切换、回滚都不会删除或改写旧业务文件，但备份仍是误操作与磁盘故障的唯一兜底。
3. **对象存储就绪**：确认 RustFS endpoint、bucket 与凭据仅通过环境变量（`TOONFLOW_STORAGE_*`，参考 `.env.example`）注入，且不会进入日志、清单或报告；确认后端可公开读取目标前缀 `migrations/<jobId>/`，桶有足够容量与正确策略。不得把既有 `ragent-assets/`、`ragent-sources/` 桶内容当作迁移目标。
   - **浏览器直传 CORS**：`TOONFLOW_STORAGE_CORS_ORIGINS` 只列部署实际使用的精确来源（协议 + 主机 + 端口，如 `https://takeone.example.com`），禁止 `*`；开发默认包含 `5173`（Vite）与 `3000`（Java 同源预览/正式端口），E2E 由隔离测试桶追加随机端口。预签名 URL 仍按对象、操作与有效期受限。完整配置与传输失败排障见 8.7。
   - **桶级配置所有权**：`TOONFLOW_STORAGE_MANAGE_BUCKET=true` 时服务端会幂等创建桶并写入上述 CORS；若桶由运维预置或与其它系统共享，必须设为 `false`，服务端只做 `HEAD` 可访问校验，绝不改写 CORS。集成测试固定使用 `false` 和独立测试桶。
4. **写入冻结**：迁移扫描期间停止对旧目录 `data/users/<userId>/{assets,skills}`、`data/workspaces/<projectKey>` 的并发上传、技能安装、文档保存与成片写入；若只能在线执行，必须先暂停这些写入，迁移后按校验清单逐项核对。
5. **管理员会话**：以下操作全部要求 `admin` 角色，非管理员返回 `403 FORBIDDEN_ROLE`。示例使用 `curl -c/-b` 本地 Cookie 文件保存管理员会话；不要把 Cookie、密码或对象存储密钥写入脚本、命令行历史或日志。
6. **盘点点名**：保留来源为个人 `users/<userId>/assets/**` 与 `users/<userId>/skills/**`、项目 `workspaces/<directory>/**`（画布 JSON、Markdown、媒体、空目录）以及 `agent_message.mentions` 中的旧素材/旧本地读取引用；通过 `workspace_project.directory` 映射项目，未映射目录不猜测归属。`.agent` 会话缓存不迁移并记录为保留项；符号链接不跟随并记为阻断/提示；非数字用户目录记为 `OWNER_NOT_FOUND` 阻断。

### 8.2 迁移与校验步骤

```bash
appUrl=http://127.0.0.1:3100   # 线上经回环端口；本地开发为 :3000，均经管理员会话
# 1) 查看状态：默认 phase=legacy，legacyEndpointsEnabled=true
curl -fsS -b admin.cookies "$appUrl/api/admin/storage-migration/status"
# 2) 创建并执行迁移任务（同一时刻只允许一个活动任务）
curl -fsS -b admin.cookies -H 'Content-Type: application/json' \
  -d '{}' "$appUrl/api/admin/storage-migration/jobs"
# 3) 查看任务报告、逐条清单（sourceRef 为逻辑来源，不含凭据或绝对路径）
curl -fsS -b admin.cookies "$appUrl/api/admin/storage-migration/jobs/<jobId>"
curl -fsS -b admin.cookies "$appUrl/api/admin/storage-migration/jobs/<jobId>/items"
# 4) 修复阻断项后，对同一 jobId 重试（幂等、可续跑）
curl -fsS -b admin.cookies -H 'Content-Type: application/json' \
  -d '{}' "$appUrl/api/admin/storage-migration/jobs/<jobId>/run"
```

- **报告字段**：`report.checklist` 含 `inventoryComplete`、`contentValid`、`objectsVerified`、`metadataVerified`、`permissionsVerified`、`referencesResolved`；`report.summary` 含 `total/migrated/failed/blocked/pending/bytes/objectsVerified/byKind`；`report.issues` 每项含 `severity`、`code`、`itemKind`、`sourceRef`、`message`。只有任务 `status=verified` 且 `blockingCount=0` 才允许进入切换。
- **隔离命名与身份**：每次任务使用独立前缀 `migrations/<jobId>/`；目标 ID 由来源作用域与源引用确定性派生，重复执行不重复建立内容。私有个人素材/技能只写入个人作用域，项目文件按项目成员权限共享，不把个人数据挂到共享空间。
- **校验范围**：通过对象存储读回校验对象键、大小、SHA-256、权威元数据指针、归属与作用域，并检查助手历史 `mentions` 已重建为 `assetLibrary` 个人作用域引用、不再包含旧本地读取地址。缺失对象、损坏内容、归属或引用不一致都会产生阻断项并阻止切换；校验只读，不清理或改写旧数据。
- **失败重试**：常见阻断码包括 `OWNER_NOT_FOUND`、`UNRESOLVED_REFERENCE`、`MENTION_CHANGED`、`CONTENT_CORRUPT`、`UNSUPPORTED_MEDIA`、`EMPTY_CONTENT`、`CONTENT_TOO_LARGE`、`PATH_CONFLICT`、`CANONICAL_CONFLICT`、`VERIFY_OBJECT_MISSING`、`VERIFY_SIZE_MISMATCH`、`VERIFY_CHECKSUM_MISMATCH`、`VERIFY_OWNERSHIP_MISMATCH`、`VERIFY_REFERENCE_*`。按清单修复来源或对象后对同一 jobId 调用 `/run`；对象丢失或被改动时重试会从旧文件重写并重新校验（自愈）。若在已有活动任务时创建新任务返回 `409 MIGRATION_ALREADY_ACTIVE`，切换态禁止重跑返回 `409 CUTOVER_ACTIVE`。

### 8.3 一次性切换、验证与回滚

1. **执行切换**（仅在写入冻结且任务 `verified` 后）：

   ```bash
   curl -fsS -b admin.cookies -H 'Content-Type: application/json' \
     -d '{"jobId":"<jobId>"}' "$appUrl/api/admin/storage-migration/cutover"
   ```

   切换前服务端会再次只读复核对象、元数据、归属与引用；任一项不通过返回 `409 CUTOVER_BLOCKED`，任务转为 `failed`，`phase` 保持 `legacy`，旧路径不受影响。成功后返回 `phase=cutover`、`legacyEndpointsEnabled=false`。
2. **切换后行为**：
   - 旧 `/api/assets/**` 与 `/api/ffmpeg/execute` 入口返回 `409 LEGACY_STORAGE_DISABLED`；`/api/ai/**`、`/api/comfyui/**` 与智能体运行时只走对象存储与逻辑文件层（`#33/#38/#39` 已合入并完成收口）。
   - `WorkspaceDirectoryMigrationService` 在 `cutover` 态跳过旧项目目录移动/重建；项目访问、项目删除、移出成员、管理员删号不再创建、移动、清理旧本地目录或做旧快照同步，旧文件保留原位以支持回滚。
   - 切换后不再向旧本地工作区写业务文件或兼容镜像：`ProjectAccess.workspaceRef()` 返回 `logical://project/<projectId>`，媒体生成只用临时执行目录并经 `GeneratedAssetCaptureService` + `WorkspaceFileService` 落逻辑工作区；`AssetLibraryToolkit`/`FfmpegToolkit`/`MediaGenerationToolkit` 及助手引用只经对象存储与逻辑文件层读写；无项目的试运行不落业务文件。旧本地目录只作为离线迁移源与回滚保留。
3. **重启与公开读取验收**：分别以空环境和通过校验的存量环境启动，确认 Flyway 幂等、状态仍为 `cutover`、旧目录未被新建或删除；登录后从浏览器与 HTTP 验证画布、文档、个人技能、助手引用、项目权限、生成与成片回放。隔离环境未能执行的部分见 8.5/8.6，不得以集成测试替代浏览器验收。
4. **回滚**：

   ```bash
   curl -fsS -b admin.cookies -H 'Content-Type: application/json' \
     -d '{"jobId":"<当前生效 jobId>"}' "$appUrl/api/admin/storage-migration/rollback"
   ```

   回滚立即把 `phase` 置为 `rolled_back`、`legacyEndpointsEnabled=true`，旧读接口与旧目录运行路径恢复；**旧文件原位保留，新对象与逻辑元数据也保留**，不丢数据。非当前生效任务返回 `409 JOB_MISMATCH`，未切换时返回 `409 NOT_IN_CUTOVER`，任务不存在返回 `404`。回滚后可再次 `POST /jobs/{jobId}/run` 校验并重新 `cutover`。若回滚是因为新路径数据异常，不要删除新对象或旧文件；按第 7 节数据库备份方案单独决策恢复。

### 8.4 故障与恢复矩阵（已在隔离环境验证的行为）

| 场景 | 服务端行为 | 恢复步骤 |
| --- | --- | --- |
| 对象存储不可用、写入或读回失败 | 条目 `failed`，清单 `objectsVerified=false`，任务 `failed`、存在阻断项；不可切换；旧文件未动 | 恢复网络/凭据/容量后对同一 jobId 重试 |
| 源内容损坏、空文件、超限或格式不支持 | `CONTENT_CORRUPT` / `EMPTY_CONTENT` / `CONTENT_TOO_LARGE` / `UNSUPPORTED_MEDIA` 阻断 | 修复旧源文件后重试同一 jobId |
| 对象缺失、大小或校验和不符、对象键越界 | 校验检出 `VERIFY_OBJECT_*` / `VERIFY_SIZE_MISMATCH` / `VERIFY_CHECKSUM_MISMATCH` 并阻止切换 | 直接 `run` 从旧文件重写并复核自愈；源也损坏则先修源 |
| 助手引用无法解析或被改写 | `UNRESOLVED_REFERENCE` / `MENTION_CHANGED` / `VERIFY_REFERENCE_*` 阻断 | 恢复旧素材或原始消息引用后重试；不要伪造归属 |
| 归属/权限不匹配 | `OWNER_NOT_FOUND` / `PROJECT_OWNER_MISSING` / `VERIFY_OWNERSHIP_MISMATCH` 阻断 | 修正数据库归属关系后重新扫描/重试；不把私有数据写入共享空间 |
| 切换前复核失败 | `409 CUTOVER_BLOCKED`，任务 `failed`，`phase` 仍为 `legacy` | 修复后对同一任务重试并再次切换 |
| 切换后新路径异常 | 旧入口已门禁 | 管理员 `rollback` 立即恢复旧路径；修复后重新校验与切换 |

迁移期间不删除旧文件；失败状态下切换会被拒绝；回滚不会清理新数据。异常中止时先读取 `GET /status` 与 `GET /jobs/{jobId}` 的清单和阻断项，再决定修复后重试还是回滚，禁止手工删除 `storage_migration_*` 记录或目标前缀来“强行切换”。

### 8.5 本次隔离环境验证记录

- 运行测试：`LegacyStorageMigrationIntegrationTest`（真实 HTTP + 远程 PostgreSQL 隔离 schema + 真实 RustFS；对象只写隔离前缀并在用例结束后清理，不触碰 `ragent-assets/ragent-sources` 既有内容）**6/6 通过**，覆盖：管理员权限边界与初始 `legacy` 状态、首次运行阻断清单与不可切换、修复来源后重试同一任务并通过校验与幂等、对象缺失阻断切换及重试自愈、一次性切换门禁/公开读取/回滚恢复/再次切换不丢数据、切换态对项目删除/移出成员/管理员删号旧目录副作用的保护及旧数据保留。
- 回归：`AdminGovernanceRegressionTest` **6/6 通过**；`ProjectDirectoryNamingIntegrationTest`、`ProjectIdentityIntegrationTest`、`ProjectRbacRegressionTest` 在基线 `9556779` 即因 `#19/#20` 将旧本地文件断言替换为逻辑文件层而失败（不是本工单引入；本工单默认 `phase=legacy` 不改旧行为）。
- 未执行项：生产部署、生产迁移/切换、旧文件清理（工单不授权）；真浏览器 E2E（当前沙箱无 Chromium/Edge）；停用旧目录并真实重启后的全链路浏览器验收（依赖 `#38/#39` 合入后在 CI/容器环境执行）；真实 RustFS 宕机演练（通过移除已迁移对象模拟缺失并验证阻断与自愈）。

### 8.6 基线已知限制（生产切换前必须关闭）

1. 本分支基于 `fa725fa`（17 张工单已合入），并叠加 `ticket/code-review-fixes` 的审查修复；迁移/校验/切换/回滚 API、`/api/assets/**` 与 `/api/ffmpeg/execute` 的 `cutover` 门禁、旧目录副作用保护均已交付，媒体生成产物落盘、成片合成/回放、智能体运行时工具已改为只经对象存储与逻辑文件层（旧本地兼容镜像双写已移除）。**尚未执行**：生产部署、生产一次性切换、停用旧目录后的真实重启验收、真浏览器 E2E（当前沙箱无浏览器自动化）。必须在部署环境完成这些验收后，才能进行生产一次性切换。
2. 迁移条目/对象写入与业务表写入非跨存储分布式事务：中断或失败由阻断清单、同一 jobId 幂等重试与切换前复核兜底，旧文件始终保留。
3. `cutover` 期间被删除项目/移除成员/删除账号所保留的旧目录或文件会被下一次库存扫描视为无主阻断项，重新切换前需要人工确认清理或归档（另行授权）后再重试；这是安全拒绝，不是自动删除。
4. 不迁移旧 `.agent` 会话缓存、符号链接指向的外部内容与既有 `ragent-*` 桶内容；空环境可无存量直接跳过迁移，运行时已全部切到对象存储后可整体切换。
5. 本工单交付管理员 HTTP API，未新增独立前端管理页面；切换由运维/管理员按本节执行并留档，不授权生产操作。

## 8.7 浏览器直传 CORS 与传输失败恢复

素材库的图片、视频、音频与文本导入由浏览器直接向 RustFS 发起预签名 `PUT`，列表/预览通过 `302` 跳转到预签名 `GET`/`HEAD`，音视频播放使用 `Range` 分段（`206 Partial Content`）。桶级 CORS 必须只允许部署实际使用的精确来源：

- **允许来源 `allowedOrigins`（精确匹配，禁止 `*`）**：
  - 本地开发/联调默认：`http://localhost:5173`、`http://127.0.0.1:5173`（Vite）与 `http://localhost:3000`、`http://127.0.0.1:3000`（Java 后端同源预览/正式端口）；
  - 正式部署：通过 `TOONFLOW_STORAGE_CORS_ORIGINS` 追加实际访问来源（协议 + 主机 + 端口，如 `https://takeone.example.com`，多个以英文逗号分隔）；
  - 严禁配置 `*`、`https://*.example.com` 等通配来源。服务端会剔除非精确来源（含 `*`、带路径/查询或末尾斜杠的来源），不会把通配授权写入桶 CORS；修改配置后需重启后端（服务在启动 bootstrap 时幂等应用一次桶 CORS）。
- **CORS 规则**：`allowedMethods` 包含 `GET, PUT, HEAD`；`allowedHeaders` 显式放行 `Content-Type`、`Content-Length`、`Range`、`If-Range`、`Accept`（不使用通配 `*`）；`exposeHeaders` 至少包含 `ETag, Content-Range, Accept-Ranges, Content-Length`，否则浏览器无法读取分片续传与 `Range` 响应头，大文件重试或音视频定位会失败；`maxAgeSeconds` 默认 3600。
- **业务桶与隔离测试桶分离**：
  - 生产/共享桶：`TOONFLOW_STORAGE_MANAGE_BUCKET=true` 时服务端只对 `TOONFLOW_STORAGE_BUCKET` 幂等应用上述 CORS；若桶由运维预置或与其他系统共享，必须设为 `false`，服务端只做桶 `HEAD` 可访问校验，绝不改写桶级配置。
  - 集成/E2E：每个测试类派生独立测试桶 `<bucket>-it-<schema>`，由测试夹具在应用启动前按精确来源写入 CORS（开发默认来源 + 本测试通过 `browserOrigins()`/`extraOrigins` 传入的 `BrowserIT` 随机端口来源），应用以 `manage-bucket=false` 运行；测试结束只清理 `tests/<schema>/` 前缀并删除测试桶，共享业务桶及其 CORS 在测试前后逐字一致。严禁把随机测试端口写入共享业务桶，测试代码也不得对共享业务桶执行任何桶级写操作。
- **传输失败排障与恢复**：
  - 预检失败（`OPTIONS` 403 或无 `Access-Control-Allow-Origin`）：核对页面实际 `Origin`（协议/主机/端口）是否在桶 CORS 精确列表中、是否误加末尾斜杠或误用 `*`；`manage-bucket=true` 时查看启动日志是否出现 `storage_cors_setup_skipped`，修正环境变量后重启。`manage-bucket=false` 时先用 `aws s3api get-bucket-cors` 核对现状，再用确认的精确来源人工同步桶 CORS，禁止改成通配。
  - `PUT` 返回 403/`SignatureDoesNotMatch`：多为预签名过期（默认 300 秒或上传会话到期）、`Content-Type`/`Content-Length` 与签名不一致或服务器时钟偏差；前端会用同一幂等键自动续签重试，无需重建素材。
  - 音视频无法拖动/加载或 `Range` 不是 `206`：检查桶 CORS 的 `allowedMethods` 是否含 `GET/HEAD`、`allowedHeaders` 是否放行 `Range`、`exposeHeaders` 是否含 `Content-Range`/`Accept-Ranges`/`ETag`/`Content-Length`，以及对象 `HEAD` 是否可访问；补齐后重新打开预览或重试。
  - 上传中断/超时/失败：未完成 `PUT` 的 `complete` 返回 `409 UPLOAD_INCOMPLETE`，中止、超时或校验失败的会话不会残留 `ready` 素材；在导入弹窗点击「重试」/「重试失败项」会用原幂等键重新打开同一 `assetId/uploadId` 并签发新地址，成功后只保留一条 ready 记录。不要手工改 `asset_item.status` 或复制对象来“修复”；暂存对象会随会话过期或中止接口清理。
  - 未知来源、非法方法（如 `DELETE`/`POST`）、篡改签名/对象路径与过期预签名均被对象存储拒绝；排查时先核对来源与签名有效期，切勿通过放宽为 `*` 绕过。
