# TakeOne 生产巡检

在仓库根目录操作。需要可信的 SSH 别名 `myServer`、Bun、Node、JDK 21、Maven、锁定的依赖和 Playwright Chromium 或 Edge。对象校验使用当前工作站未跟踪的 `.env.local`，由 Node 24 解析并通过环境变量向 Java 注入所需的连接值。不要把密钥传到 GitHub 或复制到工单。

| 命令 | 范围 |
| --- | --- |
| `bun run ops:status` | 单次 SSH 汇总生产 SHA、最新 Jenkins 构建、服务、容器、cpolar 日志最近的 TakeOne HTTPS 地址。构建状态与线上版本分开判断。 |
| `bun run ops:preflight` | 在状态检查上核对前后端和镜像、Compose、两层 Nginx、PG 就绪、后端端口隔离、磁盘、FFmpeg 编码和容器访问 Windows ComfyUI 的能力。 |
| `bun run ops:verify` | 检查生产 SHA 与本地 HEAD 一致，执行预检和内外网真实浏览器登录页、开放注册标志、匿名接口 401 验收。签名探针对内网和 HTTPS 各创建两个随机对象，检查上传和下载内容、拒绝无签名、篡改和方法不符的公网请求，在 finally 中删除这些探针。 |
| `bun run ops:data` | 在远程 TakeOne 执行[只读核对](../dataRecovery.md)，会下载全部被引用的原件计算摘要，避开高峰。 |
| `bun run ops:compat` | 用工作树构建的 Java 产物只读检查共享库版本、活动画布、绑定、正文和配置，按失败阶段汇总。 |
| `bun run ops:rehearse` | 仅在远程隔离 Schema 和测试桶演练合成历史样本，结束清理。 |

先预检，再按[发布手册](../deploymentRunbook.md)跟踪目标 SHA。线上验收失败时保留阶段、状态码和构建号，不转发原始日志、签名查询串或环境变量。外网域名变动时先确认隧道归属。SSH 不通时先确认局域网路径，不修改防火墙。ComfyUI 依赖工作站 192.168.1.111:8188 在线。

生产验收不登录管理员、不创建账号、不提交付费推理。回滚会更换线上版本，先核实旧版与数据库兼容性和操作授权。公网验收在部署后独立运行，失败时须人工判断回滚。
