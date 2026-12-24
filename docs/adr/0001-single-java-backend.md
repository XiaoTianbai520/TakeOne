# 单一 Java 后端

> 旧运行时保留策略已由 [ADR 0008](0008-current-configuration-only.md) 取代。

原 Java 与 Bun 协同运行依赖跨进程身份传递及配置快照同步，存在配置过期与恢复成本。已将业务和智能体运行时统一到 Spring Boot 与 AgentScope Java，以 PostgreSQL 直接管理会话、配置与异步媒体任务，默认关闭配置快照双写；旧运行时仅保留历史兼容路径。

来源：[历史决议 DEC-16](../apiContract.md#41-已锁定基准决策台账resolved-decisions)。
