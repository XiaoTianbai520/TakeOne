# 使用 BuildKit 内置 frontend，避免离线环境拉取 docker/dockerfile:1
# 默认目标 allinone：前端作为 Spring Boot 静态资源交付，保留单容器交付形态。
# 前后端分离部署使用 `docker build --target backend`，不构建、也不打包前端产物。
FROM oven/bun:1.3.14 AS web-build
WORKDIR /app
COPY package.json bun.lock tsconfig.base.json ./
COPY packages ./packages
COPY apps/web ./apps/web
ARG BUN_TARBALL_REGISTRY=""
# 可选：离线/内网部署时把 bun.lock 锁定的 tarball 源改写为可达镜像源，仓库锁文件保持不变。
RUN if [ -n "$BUN_TARBALL_REGISTRY" ]; then \
      sed -i "s|https://registry.npmmirror.com|$BUN_TARBALL_REGISTRY|g" bun.lock; \
    fi && bun install --frozen-lockfile
COPY docs/userManual.md ./docs/userManual.md
RUN bun run --cwd apps/web build

# 依赖层：纯后端与合包共用，源码变化时仍可命中依赖缓存。
FROM maven:3.9-eclipse-temurin-21 AS maven-build
WORKDIR /app
COPY apps/server/pom.xml ./pom.xml
RUN --mount=type=secret,id=maven_settings,target=/root/.m2/settings.xml mvn -B -ntp dependency:go-offline

# 纯后端产物：只有 Java 服务，不含任何 web 静态文件。
FROM maven-build AS backend-build
COPY apps/server/src ./src
RUN --mount=type=secret,id=maven_settings,target=/root/.m2/settings.xml mvn -B -ntp package -DskipTests

# 合包产物：把前端构建结果并入 Spring Boot 静态资源。
FROM maven-build AS server-build
COPY apps/server/src ./src
COPY --from=web-build /app/build/web ./src/main/resources/static
RUN --mount=type=secret,id=maven_settings,target=/root/.m2/settings.xml mvn -B -ntp package -DskipTests

FROM eclipse-temurin:21-jre-jammy AS runtime
WORKDIR /app
RUN apt-get update \
    && apt-get install -y --no-install-recommends ca-certificates curl fontconfig fonts-noto-cjk \
    && test -s /usr/share/fonts/opentype/noto/NotoSansCJK-Regular.ttc \
    && fc-list ':charset=4e00 7530' family | grep -Fq 'Noto Sans CJK SC' \
    && rm -rf /var/lib/apt/lists/*
COPY packages/skills /app/packages/skills
ENV TOONFLOW_DATA_DIR=/app/data
ENV TOONFLOW_SKILLS_BUILTINDIR=/app/packages/skills
# 压缩静态前端资源，保持 API 流式响应的协议原样。
ENV SERVER_COMPRESSION_ENABLED=true
ENV SERVER_COMPRESSION_MIMETYPES=text/html,text/css,text/javascript,application/javascript,application/wasm
EXPOSE 3000

# 前后端分离部署目标：前端由宿主 Nginx 直接提供，本镜像只运行后端。
FROM runtime AS backend
COPY --from=backend-build /app/target/server-1.0.0-SNAPSHOT.jar ./server.jar
ENTRYPOINT ["java", "-jar", "/app/server.jar"]

# 默认目标（保持为文件中最后一个阶段）：前端内嵌 jar，供本地与旧部署形态使用。
FROM runtime AS allinone
COPY --from=server-build /app/target/server-1.0.0-SNAPSHOT.jar ./server.jar
ENTRYPOINT ["java", "-jar", "/app/server.jar"]
