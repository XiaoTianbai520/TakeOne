# TakeOne Java Server

Java 21（虚拟线程）与 Spring Boot 3 统一提供 88 个接口，默认端口为 `3000`。AgentScope Java 负责智能体会话和多智能体编排，声明式媒体引擎负责生成、估价、余额订阅及异步任务。3 个公开接口用于初始化、注册与登录，其余 85 个接口需要有效会话。

业务需求、架构设计与接口约束分别见仓库 [`docs/takeOnePrd.md`](../../docs/takeOnePrd.md)、[技术设计](../../docs/technicalDesign.md) 与 [`docs/apiContract.md`](../../docs/apiContract.md)。

## 编译与运行

在仓库根目录执行 `bun run dev:stack`。单独打包用 `node scripts/maven.mjs -B -ntp -f apps/server/pom.xml clean package -DskipTests`。
开发与联调只连接指定远程 PostgreSQL 的独立 Schema。IDE、直接 JAR 和开发脚本启动默认只校验共享库，不自动执行迁移。按[本地启动说明](../../docs/agents/localDev.md)配置独立开发环境。正式切换遵循[部署手册](../../docs/deploymentRunbook.md)。

| 环境变量 | 默认值 / 说明 |
| --- | --- |
| `TOONFLOW_SERVER_PORT` | `3000` |
| `TOONFLOW_DB_URL` | `jdbc:postgresql://192.168.1.102:5432/TakeOne` |
| `TOONFLOW_DB_USERNAME` | `root` |
| `TOONFLOW_DB_PASSWORD` | 空；部署或本地启动时注入数据库密码 |
| `TOONFLOW_DATA_DIR` | `../../data`，相对于进程工作目录。部署时指向受管数据根目录 |

## 数据归属

- PostgreSQL 是设置、供应商、个性化文档、技能元数据、智能体会话和媒体任务的权威数据源。Java 引擎直接读取当前用户的数据。
- RustFS 保存个人素材、项目文件与自定义技能。按项目 ID 和成员权限授权，文件更新发生版本冲突时返回 HTTP 409 和 `FILE_VERSION_CONFLICT`。

## 依赖约定

固定使用 Spring Boot 3.5.7、MyBatis-Plus Spring Boot 3 starter（3.5.14）与 Apache Commons Compress 1.28.0。JSONB 字段使用专用 TypeHandler 与 PostgreSQL `PGobject`，实体开启 `autoResultMap`，时间字段统一使用 `OffsetDateTime`。
