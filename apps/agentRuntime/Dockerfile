# 使用 BuildKit 内置 frontend，避免离线环境拉取 docker/dockerfile:1
FROM oven/bun:1.3.14
WORKDIR /app
RUN apt-get update \
    && apt-get install -y --no-install-recommends ca-certificates curl socat \
    && rm -rf /var/lib/apt/lists/*
COPY package.json bun.lock tsconfig.base.json ./
COPY patches ./patches
COPY packages ./packages
COPY apps/web/package.json ./apps/web/package.json
COPY apps/agentRuntime ./apps/agentRuntime
ARG BUN_TARBALL_REGISTRY=""
# 可选：离线/内网部署时把 bun.lock 锁定的 tarball 源改写为可达镜像源，仓库锁文件保持不变。
RUN if [ -n "$BUN_TARBALL_REGISTRY" ]; then \
      sed -i "s|https://registry.npmmirror.com|$BUN_TARBALL_REGISTRY|g" bun.lock; \
    fi && bun install --frozen-lockfile
ENV NODE_ENV=production
ENV TOONFLOW_DATA_DIR=/app/data
ENV TOONFLOW_SKILLS_BUILTINDIR=/app/packages/skills
ENV TOONFLOW_AGENT_RUNTIME_PORT=3001
WORKDIR /app/apps/agentRuntime
EXPOSE 3001
# 保留源码的回环监听约束，仅在容器网卡上转发 3001；不发布宿主机端口。
# Runtime -> Java 的内部调用通过 TOONFLOW_SERVER_INTERNAL_URL 直达 server 容器，无需回环转发。
# 任一子进程退出即停止容器，Compose init 负责回收子进程。
CMD ["bash", "-ec", "trap 'kill $(jobs -p) 2>/dev/null || true' EXIT; trap 'exit 0' TERM INT; socat TCP-LISTEN:3001,bind=\"$(hostname -i)\",fork,reuseaddr TCP:127.0.0.1:3001 & bun src/index.ts & wait -n; exit 1"]
