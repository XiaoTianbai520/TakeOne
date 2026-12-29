# TakeOne 内网 CI 工具镜像：JDK 21 + Maven + Bun 1.3.14 + Node 24 + Playwright Chromium。
# 只使用服务器本地已有的基础镜像（oven/bun、maven），避免依赖 Docker Hub 拉取。
FROM oven/bun:1.3.14

ENV DEBIAN_FRONTEND=noninteractive \
    LANG=C.UTF-8 \
    LC_ALL=C.UTF-8

RUN apt-get update \
    && apt-get install -y --no-install-recommends ca-certificates curl git xz-utils \
    && rm -rf /var/lib/apt/lists/*

COPY --from=maven:3.9-eclipse-temurin-21 /opt/java/openjdk /opt/java/openjdk
COPY --from=maven:3.9-eclipse-temurin-21 /usr/share/maven /usr/share/maven

ENV JAVA_HOME=/opt/java/openjdk \
    MAVEN_HOME=/usr/share/maven \
    PATH=/opt/java/openjdk/bin:/usr/share/maven/bin:$PATH \
    PLAYWRIGHT_BROWSERS_PATH=/ms-playwright

ARG NODE_VERSION=24.11.1
RUN curl -fsSL --retry 5 --retry-delay 3 --connect-timeout 20 --max-time 900 \
      -o /tmp/node.tar.gz "https://nodejs.org/dist/v${NODE_VERSION}/node-v${NODE_VERSION}-linux-x64.tar.gz" \
    && mkdir -p /opt/node \
    && tar -xzf /tmp/node.tar.gz -C /opt/node --strip-components=1 \
    && rm -f /tmp/node.tar.gz

ENV PATH=/opt/node/bin:$PATH

RUN bun --version && node --version && npm --version && java -version && mvn -version

# 安装与 bun.lock 锁定版本一致的 Chromium 及系统依赖，供 BrowserIT / Playwright 使用。
RUN mkdir -p /opt/pw \
    && printf '{"private":true}\n' > /opt/pw/package.json \
    && bun add --cwd /opt/pw playwright@1.66.0 \
    && node /opt/pw/node_modules/playwright/cli.js install --with-deps chromium \
    && apt-get update \
    && apt-get install -y --no-install-recommends fonts-noto-cjk \
    && rm -rf /var/lib/apt/lists/* \
    && chmod -R a+rX /ms-playwright

WORKDIR /workspace

# 将 ffmpeg 放在 Playwright Chromium 层之后安装，复用既有 3GB 浏览器镜像层缓存。
RUN apt-get update \
    && apt-get install -y --no-install-recommends ffmpeg util-linux \
    && command -v flock \
    && rm -rf /var/lib/apt/lists/* \
    && ffmpeg -version && ffprobe -version
