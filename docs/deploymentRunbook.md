# TakeOne Agent 部署手册

本手册供负责发布的 Agent 与维护者使用。TakeOne 在 `192.168.1.102` 上采用**前后端分离**部署：宿主 Nginx 在 80 端口提供 Web 静态资源并反向代理 `/api/`；单个 Java 后端容器只监听回环地址 `127.0.0.1:3100`。日常发布由 Jenkins 从 `main` 检出后，先通过发布闸门和全量自动测试，再由宿主脚本原子切换后端镜像与前端目录；任何切换后验收失败都会自动回滚。

FFmpeg 默认采用 `auto`，优先使用数据目录中的下载版，再查找系统版。修改 `TAKEONE_FFMPEG_MODE` 时，向 Java 服务容器传入对应值并重启。`download` 仅使用下载版，`system` 要求容器 PATH 中具备 FFmpeg 和 FFprobe。管理员在「设置 → FFmpeg」安装并核对就绪状态。

在设置中添加或选择已授权的 ComfyUI 服务实例，再安装单个预设或整个预设系列。连接内网实例前由系统管理员授权目标地址。

> **账号封禁运维约定**：封禁或停用用户账号时，**必须通过管理员后台或管理 API 操作**，严禁绕过应用层直接裸改 `sys_user.status` SQL——只有走管理接口才会触发 `UserStreamRegistry.abortAll()` 即时中断该用户正在进行的流式推理与子 Agent 会话。

## 1. 拓扑与版本

| 项目 | 线上部署 |
| --- | --- |
| 服务入口 | `http://192.168.1.102`（Nginx 80 端口；`/#/home` 为工作台） |
| Compose 项目 | `takeone`，仅一个服务 `server` |
| 宿主机部署目录 | `/opt/apps/takeone`（`compose.yaml`、`.env`、`deploy.sh`、`rollback.sh`） |
| Jenkins | `TakeOne` 任务，`http://192.168.1.102:18081/job/TakeOne/`；流水线定义在仓库根 `Jenkinsfile` |
| Jenkins 工作区与缓存 | `/opt/apps/takeone-ci/workspace`、`/opt/apps/takeone-ci/m2`、`/opt/apps/takeone-ci/bun-cache` |
| 后端容器 | `takeone-server`，镜像 `takeone-server:<提交SHA>`，`network_mode: host`，`SERVER_ADDRESS=127.0.0.1`，`TOONFLOW_SERVER_PORT=3100` |
| 前端 | 宿主 `/var/www/takeone/releases/<提交SHA>/`，`/var/www/takeone/current` 为原子切换的符号链接 |
| Nginx 站点 | `/etc/nginx/sites-available/takeone.conf` → `/etc/nginx/sites-enabled/takeone.conf` |
| 外网入口（宿主既有） | cpolar `takeone` 隧道 → 宿主既有 `/etc/nginx/toonflow-public.conf`（`127.0.0.1:13002`）→ 宿主 Nginx `:80`；随机公网域名以 cpolar 在线隧道为准，不写入发布脚本 |
| 数据库 | 复用服务器现有 `192.168.1.102:5432` 上的 `TakeOne` 库 |
| 数据与备份 | `/data/takeone` → 容器 `/app/data`；迁移前备份在 `/data/backup/postgres/takeone-<运行ID>.dump` |
| 版本记录 | `currentRelease`（后端 SHA）、`currentWebRelease`（前端 SHA）、`currentMigrationsHash`（SQL 与持久化读写代码指纹） |

SSH 别名 `myServer` 的 Tailscale 域名不可解析时，沿用已核验的主机密钥从局域网连接：

```bash
ssh -o BatchMode=yes -o ConnectTimeout=8 -o HostName=192.168.1.102 \
  -o StrictHostKeyChecking=yes myServer
```

Jenkins 运行在 Docker 容器 `jenkins` 中，仅挂载 `/opt/apps`、`/data/jenkins` 与 `/var/run/docker.sock`。流水线用 `nsenter` 进入宿主机命名空间执行 `deploy.sh`，不要修改 Jenkins 挂载。仓库根 `compose.yaml` 和部署编排都连接远程 PostgreSQL，线上始终使用 `/opt/apps/takeone/compose.yaml`。

## 2. 首次接入（一次性）

### 2.1 GitHub Actions 与测试角色

[CI 工作流](../.github/workflows/ci.yml) 托管运行器只跑不依赖内网的检查；不向其提供内网凭据。完整测试在 Jenkins 的 `takeone-ci:<SHA>` 工具镜像内执行（JDK 21、Maven 3.9、Bun 1.3.14、Node.js 24、Playwright 1.66.0 Chromium 与中文字体）。

集成测试按 `TestDatabase.java` 的硬性约束只允许连接 `jdbc:postgresql://192.168.1.102:5432/TakeOne`，每次随机创建 `test_v11_<hex>` Schema 并在结束时 `DROP SCHEMA ... CASCADE`。使用独立的最小权限角色 `takeone_ci`：`LOGIN NOSUPERUSER NOCREATEDB NOCREATEROLE INHERIT`，数据库级仅授予 `CONNECT, CREATE, TEMPORARY`；不授予 `public` Schema 的 `CREATE` 和业务表权限。

```bash
# 以服务器 postgres 容器超级用户执行；密码由部署方生成，不写入 Shell 历史或日志
docker exec postgres psql -U root -d TakeOne -v ON_ERROR_STOP=1 -v pw='<生成的高熵密码>' <<'SQL'
CREATE ROLE takeone_ci LOGIN PASSWORD :'pw' NOSUPERUSER NOCREATEDB NOCREATEROLE INHERIT;
GRANT CONNECT, CREATE, TEMPORARY ON DATABASE "TakeOne" TO takeone_ci;
ALTER ROLE takeone_ci SET statement_timeout = '20min';
ALTER ROLE takeone_ci SET idle_in_transaction_session_timeout = '5min';
SQL
```

测试凭据放在宿主机 `/opt/apps/takeone-ci/ci.env`，权限 `0600`，由 Jenkins 以 Docker `--env-file` 注入测试容器。Jenkins 进程以 uid `1000` 运行：`ci.env` 必须对该 uid 可读（`chown 1000:1000 /opt/apps/takeone-ci/ci.env`），并让该 uid 对 `/opt/apps/takeone-ci` 有写权限（例如 `chown 1000:1000 /opt/apps/takeone-ci`），否则会在读取 env 文件或创建工作区 `workspace@tmp` 时失败：

```dotenv
TOONFLOW_DB_URL=jdbc:postgresql://192.168.1.102:5432/TakeOne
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
4. **Migration approval** 在宿主计算迁移计划。变化时 Jenkins 等待有审批权限的维护者核对提交和新旧指纹，20 分钟超时或取消均中止。批准后再次检查工作区、GitHub CI 和 main。
5. **Deploy on host** 通过 nsenter 在宿主执行已验证的 deploy/deploy.sh。持锁重算指纹，审批只适用于当次 SHA 和新旧指纹。首次接入也走同一流程。

## 3. 迁移闸门与备份

Jenkins 和宿主使用同一份 `deploy/migrationPlan.sh`，按仓库相对路径排序，覆盖 Flyway SQL、应用配置、启动检查、服务端文件与绑定、文本编解码、对象存储、设置、声明式供应商模板、画布落位、模型字段与媒体类型，以及 Web 画布读写与设置。范围以脚本清单为准，新增入口须同步维护。目录内重构也可能触发审批。首次从旧指纹升级预期要求重新审批。

批准前核对[隔离演练和恢复清单](dataRecovery.md)。宿主构建目标镜像后，在切换和执行 SQL 前通过一次性容器运行 `--check-release-data`，允许待执行 SQL，空 public 首装跳过业务扫描。缺表、当前数据无法读取或对象不可达时停止，按受控离线方案处理后重新核验。该检查不执行迁移，正式 Compose 使用完整版本 SHA 标明发布启动，由 Flyway 校验和执行 SQL。禁止在开发环境手工模拟发布启动。

- 指纹与 `currentMigrationsHash` 相同仍执行数据可读性检查。宿主自动备份仅覆盖 PostgreSQL。涉及正式数据转换时，单独完成并验证 RustFS 全量备份，确认停写、恢复点和回退权限。
- 指纹变化或首次建立基线需要审批。损坏的指纹会阻止发布。宿主脚本收到不匹配的迁移审批时以 3 退出。
- 确认后、切换前执行 `docker exec postgres pg_dump -Fc -U root -d TakeOne`，校验非空且 `pg_restore --list` 可读，保存为 `/data/backup/postgres/takeone-<运行ID>.dump`（权限 0600），路径写入 `lastMigrationBackup`。
- 迁移由新版本启动时 Flyway 执行。**自动回滚只恢复上一版应用镜像与前端，不回滚数据库**；不兼容迁移需要按备份人工恢复并先停写。

## 4. 自动测试与发布前验证

同一提交在 CI 工具镜像与 Jenkins 中执行：

```bash
bun run verify:all   # verify:all = verify + test:ui-smoke + test:integration + test:e2e:built
```

- `verify`：门禁测试、`check:architecture`、Web 机械约束/旧品牌词检查、前端类型检查、Web 单元测试、Maven 后端编译与快速测试（排除 integration 组）、前端生产构建 `build/web`。
- `test:ui-smoke` 使用 Playwright Chromium 和模拟接口，在 1280、1600、2560 像素宽度下检查生产构建的深浅主题布局与交互。截图保存在工作区 `.tmp/ui-smoke/`，不随 Jenkins 测试报告归档。
- `test:integration`：经独立角色在远程 `TakeOne` 的临时 Schema 上验证登录、权限、项目与迁移；不碰 `public` 真实数据。
- `test:e2e:built` 编译 `tests/e2e` 后运行 `BrowserIT`，用真实 Java 后端、生产前端产物与 Playwright Chromium 验证。Jenkins 仅归档本次构建生成的 `output/playwright/` 脱敏报告和 `apps/server/target/surefire-reports/` 测试结果，详见[排障说明](agents/verification.md)。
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

1. 合并到 `main`（或推送 `main`），等待 GitHub Actions 与 Jenkins 轮询触发。首次接入、手工发布可在 Jenkins 点 **Build Now**。
2. 观察日志阶段：`Build CI toolchain image` → `Release gate, build and full verification` → `Migration approval` → `Deploy on host`。闸门失败不会构建生产镜像或改线上；测试失败同样不部署。
3. `deploy.sh` 顺序：获取 `deploy.lock` → 校验提交/工具/前端产物 → 迁移闸门 → 构建 `takeone-server:<SHA>`（`--target backend`）→ 前端目录原子就位 → 必要时备份数据库 → 快照旧 compose/Nginx/版本标记 → 启动新后端并做本机 200/401 门禁（3100）→ 原子切换前端 `current` → `nginx -t`、重载运行中的 Nginx → 经 80 端口验收首页、bootstrap、401 门禁、全部 `/assets/` 哈希资源 200 与 gzip → 确认 3000、3100 端口均不能经局域网直连 → 写 `currentRelease`/`currentWebRelease`/`currentMigrationsHash` → 归档 `rollback/` → 清理超过 5 个的历史前端与镜像。
4. 脚本在切换前把旧 compose、Nginx 配置、站点启用状态、版本标记与上一版本后端地址（`PREV_BACKEND_URL`：`http://127.0.0.1:3100`）保存在部署目录的临时快照中；此后任一步失败或收到中断信号，`trap` 会用该快照自动恢复旧后端与旧前端、恢复 Nginx 站点及原启用状态，并按上一版本地址再次检查旧版；只有回滚验证也通过才算安全收尾，成功后才把快照归档为 `rollback/`。
5. 运行中版本只读取非敏感诊断字段：

```bash
cd /opt/apps/takeone
cat currentRelease currentWebRelease currentMigrationsHash
docker ps --filter label=com.docker.compose.project=takeone \
  --format '{{.Names}} {{.Image}} {{.Ports}} {{.Status}}'
docker inspect --format '{{.Name}} {{.Config.Image}} {{.State.Health.Status}} {{range .Mounts}}{{.Source}} -> {{.Destination}} {{end}}' \
  takeone-server
readlink -f /var/www/takeone/current
```

脚本在发布成功时安装 deploy.sh、rollback.sh 和 site.sh。通过 Jenkins 重试发布。详见[巡检命令](agents/operations.md)和[数据恢复](dataRecovery.md)。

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
| 版本与持久化 | `currentRelease` 等于发布提交与后端镜像标签，`currentWebRelease` 指向同名前端目录；容器 `healthy`，`/data/takeone` 挂载不变 |
| 页面与登录边界 | `http://192.168.1.102/` 与 `/api/auth/bootstrap` 200；未登录 `/api/settings/get`、`/api/skills/get` 401；经局域网直连 3000、3100 均不可达；仅本机回环 `127.0.0.1:3100` 可达 |
| 静态资源 | 首页引用的哈希 JS/CSS 经 80 端口全部 200；JS/CSS 请求 gzip 返回 `Content-Encoding: gzip`；带 hash 的 `/assets/` 为长缓存，`index.html` 不缓存 |
| 桌面布局 | 用已授权账号或固定测试响应核对首页在 `1280×800`、`1920×1080`、`2560×1440` 下无横向溢出且项目区布局正常 |
| 内置技能 | 系统管理员在「设置 → 技能管理」核对全站开关，普通账号无该入口。在测试项目用普通账号查询 `GET /api/agent/skills`，应仅包含启用的内置技能。若 `workflow` 已启用，助手可读其 `SKILL.md` 和一份参考资料。若已停用，目录与助手读取均不可用，管理员仍可在设置中查看。验收时不改变全站开关。 |
| Agent 与媒体 | 涉及运行时、代理或 FFmpeg 的发布，用已有测试账号验证相应入口；流式响应逐段到达；带费用的生成使用事先授权用例 |
| 数据回归 | 涉及账号、项目或存量迁移时，用既定测试账号与测试项目验证权限、读取与打开流程；日志不输出凭据或完整项目内容 |

### 6.1 外网入口验证

仓库 deploy/nginx/public.conf 和 toonflow-public-nginx.service 对应宿主 /etc/nginx/toonflow-public.conf 和 /etc/systemd/system/toonflow-public-nginx.service。仅在代理已运行时快照并更新，服务定义变化时重启该代理。代理只监听回环，为素材 API 改写上传地址与下载跳转，同源 /takeone-assets/ 只转发限定路径的 GET 和暂存 PUT，RustFS 验证签名。禁止记录签名或转发 Cookie 到存储。部署后执行 `bun run ops:verify`。

宿主已安装并常驻 cpolar 服务，`takeone` 隧道只回送到本机回环代理 `127.0.0.1:13002`，再由该代理转发到 TakeOne 宿主 Nginx `:80`；部署脚本不管理 cpolar 隧道，也不改动机密配置。公网随机域名可能随隧道重启或套餐周期变化，以 cpolar 在线隧道或日志中的 `Tunnel established at` 为准。

- 外层代理只信任本机回环投递的 `X-Forwarded-For`（取末端真实客户端），转发时重写 `X-Real-IP`、`X-Forwarded-For`、`X-Forwarded-Proto: https`，并保留 `Authorization` 与流式响应所需头部。
- 宿主 `takeone.conf` 仅信任回环来源的 `X-Real-IP`，并且仅在回环来源声明 HTTPS 时向后端传递 `X-Forwarded-Proto: https`；局域网直连仍使用真实 TCP 来源与 `http`。
- 验收：从外网请求公网地址的 `/` 与 `/api/auth/bootstrap` 均为 200；未登录取 `/api/settings/get` 应为 401；外层代理日志应记录真实客户端 IP，而宿主 Nginx 的转发头仍应为公网正常值，不因穿透退化成回环地址。若公网地址返回旧的 401，先检查外层代理运行配置是否落后于磁盘配置（`systemctl reload toonflow-public-nginx`）。

## 7. 回滚与恢复

- **切换前失败**：镜像构建、迁移闸门或后端启动失败时，旧容器与旧前端仍在运行或已由 trap 恢复，记录失败点并修复后重跑。
- **切换后自动回滚**：脚本停止在非零状态，日志会显示是否恢复成功；Jenkins 失败不代表一定未回滚，要核对 `currentRelease`、容器健康与 80 端口验收。
- **手动回滚一层**：`rollback/` 保留最近一次成功切换的快照（旧 compose、旧前端目录、Nginx 配置与站点启用状态、旧迁移指纹、`PREV_BACKEND_URL`）。确认上一版本镜像与数据兼容后，在宿主机执行 `bash /opt/apps/takeone/rollback.sh`；脚本恢复旧后端/前端/Nginx 并按上一版本后端地址复验，完成后把快照改名留档，原 `rollback-consumed-*` 不删除。回滚快照的后端地址必须与当前部署一致。
- **保留策略**：脚本保留最近 5 个前端目录和镜像（含运行版本与上一版），不清理旧数据库备份；不要删除 `/data/takeone`、卷或整批 Docker 资源来“重试”。
- **数据库恢复**：仅用于迁移不兼容且已决定人工恢复时。先停止新版本后端写入，按备份时间与 `pg_restore --list` 核对对象，再在独立库或按变更方案恢复；不要直接用自动回滚脚本还原数据库。
- **Nginx 站点保护** 只管理 takeone.conf 与对应启用链接，要求宿主 Nginx 已运行。其他站点冲突时停止发布并检查配置。自动和手动回滚都只还原本项目文件及原链接。
- 保留每次发布的 Jenkins 构建号、完整 SHA、镜像 ID、上一版标签、迁移指纹/备份路径、实际执行的测试与回滚结果，向发起人如实说明未验证项。

## 8. 首次部署当前基线

使用独立数据库 `TakeOne`，SQL 中数据库标识符须写作 `"TakeOne"`。只对空库应用 `V1__takeOne.sql`，禁止在有历史迁移记录的数据库上重放基线或修改历史校验和。后续发布通过新增 Flyway 版本升级。

正式切换前停止写入，在隔离 Schema 演练恢复并校验账号权限、项目归属、文件与版本、对象内容摘要和 ID 序列。核对有效管理员后切换连接。旧库备份与本地文件保全副本仅用于离线核查，不作为运行时读取路径。清除副本需单独确认。

## 9. 浏览器直传 CORS 与传输失败恢复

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
