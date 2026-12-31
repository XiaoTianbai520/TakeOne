# 本地开发启动 SOP（Agent 用）

## 结论先行

TakeOne 本地开发只需两个进程，均由脚本管理：

- **Java 后端**：`http://127.0.0.1:3000`（Spring Boot 3 + Java 21 + AgentScope Java 引擎）
- **Vite 前端**：`http://127.0.0.1:5173`，`/api` 代理到 `127.0.0.1:3000`

根目录 `start.bat` 是面向人的桌面启动器（会弹窗、开浏览器），Agent 不用它作为后台作业入口。

## 共享库保护

直接运行 JAR 或从 IDE 调用 Java 主入口也默认启用预检。两个入口都通过 `-Ptakeone-dev` 启动。新 Java 进程先校验 Flyway 及当前数据，遇到版本差异或不可读画布、绑定和配置时停止。已运行的进程不会重新预检，可独立执行 `bun run ops:compat` 核对共享环境。预检只限制启动迁移，服务就绪后正常业务仍可写入。

需要自动建表时，预先准备专用远程 Schema，名称须匹配 `dev_[a-z0-9_]+`。在标准 JDBC 地址后只加 `?currentSchema=<schema>`，同时将 `SPRING_FLYWAY_SCHEMAS`、`SPRING_FLYWAY_DEFAULT_SCHEMA` 指向同一 Schema，设置 `TOONFLOW_STORAGE_KEY_PREFIX=dev/<schema>/` 和 `TOONFLOW_STORAGE_MANAGE_BUCKET=false`。不满足隔离条件时不自动执行 SQL。集成测试仍由测试基类独立创建环境。

预检失败先核对实际入口、数据库和对象前缀，按[恢复流程](../dataRecovery.md)处理。不要关闭 Flyway、执行 repair、手改历史或用裸启动绕过检查。

## Agent 标准动作（最短路径）

1. 在仓库根用 **受管后台作业** 运行：

   ```powershell
   bun run dev:stack
   ```

2. 用 `job_output(wait=true)` 等到这一行出现即可（脚本已验证全部就绪）：

   ```text
   [dev] stack ready backend=http://127.0.0.1:3000 web=http://127.0.0.1:5173 logs=.tmp/dev-stack
   ```

3. 向用户汇报前端 `http://127.0.0.1:5173/` 与后端 `http://127.0.0.1:3000/` 即可，无需再读 `.env.local`、旧 bat 或源码重复验证。
4. 需要停止时，对上述后台作业执行 `job_kill`；脚本会连同 Maven 启动的 Java 与 Vite 子进程一起清理。
5. 只查状态不启动：`bun run dev:status`（退出码 `0` 表示全部就绪）。如果项目已在运行，再次运行 `bun run dev:stack` 会立即打印 `[dev] already running ...` 并以 `0` 退出，不会重复拉起进程。

## 就绪与健康契约

脚本只有在以下检查全部通过后才打印 `stack ready`：

| 检查 | 期望 |
| --- | --- |
| 后端 `GET /api/auth/bootstrap` | `200` |
| 前端 `GET /` | `200` 且页面标题包含 `TakeOne` |
| 经 Vite 代理 `GET /api/auth/bootstrap` | `200` |
| 未登录访问 `GET /api/settings/get` | `401` |

`bun run dev:status` 输出形如：

```text
[dev] status backend=ok web=ok proxy=ok authBoundary=401
```

## `scripts/devStack.ps1` 做了什么

- 入口：`package.json` 的 `dev:stack` / `dev:status` 调用 Windows PowerShell 5.1（`powershell.exe -NoLogo -NoProfile -ExecutionPolicy Bypass -File scripts/devStack.ps1`）。管理器特意用 PowerShell 而不是 Node/Bun：在当前 DSH 沙箱中 Node/Bun 的 `spawn` 会 `EPERM`，而 PowerShell 的 `Start-Process` 可正常拉起并托管子进程。脚本保持纯 ASCII，避免 Windows PowerShell 5.1 把无 BOM 的 UTF-8 脚本按 ANSI 解析导致语法错误。
- 在脚本进程及其子进程内加载 `.env.local`，**不向父进程或日志打印密钥**；缺失 `TOONFLOW_DB_PASSWORD` 时直接报错。
- 仅清理 `SERVER__PORT`、`SERVER__HOST`、`NODE_OPTIONS`、`ELECTRON_RUN_AS_NODE` 与 HTTP 代理变量，并设置 `NO_PROXY`；`TOONFLOW_DATA_DIR` 非绝对路径时统一落到仓库根 `data/`。
- 开发与联调仅使用远程 PostgreSQL `192.168.1.102:5432/TakeOne` 的隔离 Schema，不启动或连接本机及嵌入式数据库。脚本启动前检查 `.env.local` 中 `TOONFLOW_DB_URL` 指向的主机和端口是否可达。
- 后端通过 `cmd.exe /d /s /c "mvn -B -ntp -Ptakeone-dev spring-boot:run"` 启动，工作目录 `apps/server`，强制 `SERVER_ADDRESS=127.0.0.1`。开发服务单独使用 `.tmp/dev-stack/target`，避免测试清理常驻进程的类文件。
- 前端用 `node` 直接运行 `apps/web/node_modules/vite/bin/vite.js --host 127.0.0.1 --strictPort`，并通过 `--require scripts/devVitePreload.cjs` 只拦截 Vite 8 在 Windows 上的 `net use` 探测（DSH 沙箱下该探测会报 `spawn EPERM`）。
- 常驻循环同时监控两个子进程；任一异常退出时打印日志末尾并通过 `taskkill /PID <pid> /T /F` 停掉另一进程，退出码非 `0`。端口被其他进程占用时只报冲突，不擅自杀未知进程；先停掉旧的后台作业或人工桌面启动器再重试。
- 完整日志固定写到：
  - `.tmp/dev-stack/backend.log` / `backend.err.log`
  - `.tmp/dev-stack/web.log` / `web.err.log`

## 排障捷径

- 只跑 `bun run dev:web` 只会启动前端，后端会连不上；必须用 `bun run dev:stack`。
- 不要手工在单次工具调用里用 `Start-Process` / `cmd /c start` 拉起服务：工具调用结束时子进程会被回收；服务必须交给受管后台作业中的 `bun run dev:stack`（脚本内部常驻并托管子进程）。
- 看到 `spawn EPERM` 或 `Failed to start process` 时，不要改 Vite 源码或依赖：DSH 沙箱下 Node/Bun 无法自行 spawn 子进程，使用 PowerShell 管理器与 `scripts/devVitePreload.cjs` 即可。
- 启动失败先看脚本自动打印的日志末尾，或直接读 `.tmp/dev-stack/` 下的四个日志，不要凭猜测反复重启或重装依赖。前端先于后端就绪时 `web.err.log` 可能出现短暂的 `ECONNREFUSED 127.0.0.1:3000`；只要 `bun run dev:status` 通过就属于正常启动窗口。
- Windows PowerShell 下单独运行某几个 Vitest 测试文件时，先设置 `$env:TEMP = "$PWD\apps\web\node_modules"; $env:TMP = $env:TEMP` 再执行 `.\apps\web\node_modules\.bin\vitest run --root apps/web <file>`（避免 `package.json` 的 `TEMP=$PWD/node_modules` 在传参时落回系统 Temp 触发 `EPERM`）。
- 委派受 3 分钟单次调用上限约束的外部测试代理（如 `deepseek` MCP）时，**每次仅派发单个测试命令**，不要把 `test:ui-smoke` / `verify` / `test:e2e:built` 合并进一次调用。
