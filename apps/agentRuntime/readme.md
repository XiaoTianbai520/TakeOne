# TakeOne AgentRuntime

`@toonflow/agent-runtime` 是 Spring Boot 网关调用的内部 Bun 智能体与媒体沙箱运行时，仅监听本机回环 `127.0.0.1`，不对外暴露，不托管前端。

## 启动与环境变量

启动前必须设置 `TOONFLOW_INTERNAL_TOKEN`；可用 `TOONFLOW_AGENT_RUNTIME_PORT` 覆盖默认端口 `3001`，用 `TOONFLOW_DATA_DIR` 指定共享数据目录（默认仓库 `data/`）。所有内部请求均校验 `X-Toonflow-Internal-Token` 并提取 `X-TakeOne-User-Id` 绑定至 `AsyncLocalStorage` 请求上下文，未配置令牌时入口拒绝启动，中间件拒绝所有非法请求。

在本目录执行：

```sh
bun run routes
bun run typecheck
bun run build
bun run start
```

`routes` 根据 `src/routes/` 自动生成 24 个接口路由（不要手工编辑 `src/router.ts`）；`build` 仅写入本包 `dist/`，并复制文档解析与图片处理所需的原生/WASM 依赖。开发时使用 `bun run dev`。

## 配置快照与用户隔离

- 运行时不直接写入权威数据库，只读 Spring Boot 同步至 `data/users/<userId>/` 下的派生快照（`settings.json`、`providers/*.ts`、`memories/memory.md`、`AGENTS.md`）以及项目内按用户隔离的会话目录 `.agent/sessions/<userId>/`。
- 内存缓存按 `userId` 隔离并基于文件 `mtime` / SHA-256 `revision` 自动刷新；损坏快照直接报错，不回退旧缓存。
- 媒体供应商源码经 Babel AST 静态安全校验后在 `node:vm` 沙箱隔离运行；涉及持久化修改（如 `memory` 保存或媒体供应商增删改）统一交由 Spring Boot 核心后端执行数据库 CAS 与快照同步。
