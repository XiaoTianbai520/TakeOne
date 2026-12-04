# TakeOne Java Server

JDK 21（开启虚拟线程）、Spring Boot 3.5.7、MyBatis-Plus 3.5.14、PostgreSQL 16、Flyway 核心业务后端与对外唯一 HTTP 网关。对外监听 `3000` 端口，直接实现 63 个 REST/SSE 接口，并将 24 个 Agent 与媒体生成接口以零缓冲流式代理透传至本机回环 `apps/agentRuntime`（`127.0.0.1:3001`）。

完整业务与契约约束以仓库 [`docs/takeOnePrd.md`](../../docs/takeOnePrd.md) 与 [`docs/apiContract.md`](../../docs/apiContract.md) 为准。

## 编译与运行

在本目录执行 `mvn package -DskipTests`，然后执行 `java -jar target/server-1.0.0-SNAPSHOT.jar`。
启动前准备 PostgreSQL 16 数据库与对应用户。Flyway 自动执行 `V1__initSchema.sql` 与 `V2__userSystemAndProjectAcl.sql`，管理 10 张核心表（用户、会话、系统配置、用户级设置/个性化/模型供应商/技能、项目与项目成员）；不写入演示数据。

| 环境变量 | 默认值 / 说明 |
| --- | --- |
| `TOONFLOW_SERVER_PORT` | `3000` |
| `TOONFLOW_DB_URL` | `jdbc:postgresql://192.168.1.102:5432/toonflow` |
| `TOONFLOW_DB_USERNAME` | `root` |
| `TOONFLOW_DB_PASSWORD` | 空；部署或本地启动时注入数据库密码 |
| `TOONFLOW_INTERNAL_TOKEN` | 服务间内部鉴权令牌，转发至 `agentRuntime` 时写入 `X-Toonflow-Internal-Token` |
| `TOONFLOW_AGENT_RUNTIME_PORT` | `3001` |
| `TOONFLOW_DATA_DIR` | `../../data`，相对于进程工作目录；容器部署应传入共享目录绝对路径 |
| `TOONFLOW_SNAPSHOT_MAX_ATTEMPTS` | `3`，单轮 1~10 次 |
| `TOONFLOW_SNAPSHOT_BACKOFF_MS` | `50`，首次退避 1~5000ms，后续指数递增，最高 5000ms |
| `TOONFLOW_SNAPSHOT_RECOVERY_DELAY_MS` | `5000`，待恢复队列轮询间隔，应大于零 |
| `TOONFLOW_SNAPSHOT_RECONCILIATION_DELAY_MS` | `60000`，全量对账间隔，应大于零 |

## 按用户隔离的快照同步（`DataSnapshotSyncService`）

数据库写服务在 Spring 事务内调用 `DataSnapshotSyncService.syncAfterCommit(...)`，事务提交成功后将对应用户的权威配置同步至 `data/users/<userId>/` 供 `agentRuntime` 只读消费；事务回滚不写文件。

| 权威数据（按 `user_id` 隔离） | 派生文件（`data/users/<userId>/` 下） |
| --- | --- |
| `sys_setting`、语言/媒体供应商表、`skill_meta` 禁用状态 | `settings.json` |
| `ai_media_provider.source_code`、`revision` | `providers/<fileName>` |
| `sys_personalization` 的 `memory` | `memories/memory.md` |
| `sys_personalization` 的 `agents` | `AGENTS.md` |

- 所有覆盖写入经 `PathSandbox`，比较原始字节 SHA-256，仅在缺失或不一致时重写；同目录临时文件写完并 `force(true)` 后通过 `ATOMIC_MOVE + REPLACE_EXISTING` 原子替换。
- 首次启动通过 `ApplicationRunner` 全量对账；单轮重试耗尽后保留待恢复队列由后台调度持续恢复；请求触发的同步失败抛出 HTTP 500 业务异常并附带 `{ code: "SNAPSHOT_SYNC_PENDING", partial: true }`。
- 日志仅记录 `event=...`、`file=...`、`revision=...` 等元信息，不输出配置正文、SQL 或凭据。

## 路径沙箱与并发保护

- `PathSandbox` 通过 `toRealPath()` 校验所有工作区与数据目录操作，拒绝 `..`、`.toonflow`、符号链接、根外路径以及 Windows ADS / 尾随点空格别名。
- 文件覆盖写与 `writeIfRevision` 使用同路径公平互斥队列与 SHA-256 `revision` 乐观锁，版本不匹配返回 HTTP `409` / `ESTALE`。

## 依赖约定

固定使用 Spring Boot 3.5.7、MyBatis-Plus Spring Boot 3 starter（3.5.14）与 Apache Commons Compress 1.28.0。JSONB 字段使用专用 TypeHandler 与 PostgreSQL `PGobject`，实体开启 `autoResultMap`，时间字段统一使用 `OffsetDateTime`。
