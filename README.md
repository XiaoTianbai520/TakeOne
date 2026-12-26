# TakeOne

TakeOne 是面向短剧与漫剧团队的桌面浏览器工作台。创作者在共享项目中编写剧本、组织分镜、复用主体、生成媒体和合成成片。每个账号独立管理模型配置、私人素材和助手对话。

- [使用手册](docs/userManual.md)也可从应用的「设置 → 使用帮助」查看。
- [发布说明](docs/releaseNotes.md)介绍单入口切换、数据边界和回归复现。
- [开发指南](AGENTS.md)、[设计规范](docs/design.md)、[技术概览](docs/technicalDesign.md)和[接口契约](docs/apiContract.md)提供工程约束与模块说明。

## 本地开发

使用 Bun、Java 21 和 Maven。Web 源码在 [apps/web](apps/web/)，Java 服务在 [apps/server](apps/server/)。开发、联调与集成测试只能使用远程 PostgreSQL `192.168.1.102:5432/TakeOne` 的隔离 Schema，业务文件使用隔离对象存储空间。禁止使用本机或嵌入式数据库。数据库与对象存储凭据由环境注入，不提交到仓库。

在仓库根目录执行 `bun install --frozen-lockfile`。Windows 按[本地启动 SOP](docs/agents/localDev.md)在受管后台运行 `bun run dev:stack`。等待 `[dev] stack ready`，访问 [本地工作台](http://127.0.0.1:5173/)。仅检查状态时用 `bun run dev:status`。

`bun run build` 构建唯一 React 客户端到 `build/web`。`bun run verify` 执行工程检查、单测和构建。完整复验还需双主题烟测、服务端隔离集成和浏览器测试。
