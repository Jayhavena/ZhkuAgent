# 后端多阶段构建：产出可同时运行受控试点服务端与全量手册入库 CLI 的轻量化镜像。
FROM maven:3.9.9-eclipse-temurin-21 AS build
WORKDIR /workspace

# 国内云服务器可通过 --build-arg MAVEN_MIRROR_URL=... 指定镜像源，默认走官方仓库。
ARG MAVEN_MIRROR_URL=""
RUN if [ -n "${MAVEN_MIRROR_URL}" ]; then \
        mkdir -p /root/.m2 && \
        printf '%s\n' \
            '<settings>' \
            '  <mirrors>' \
            '    <mirror>' \
            '      <id>custom-central</id>' \
            '      <mirrorOf>central</mirrorOf>' \
            "      <url>${MAVEN_MIRROR_URL}</url>" \
            '    </mirror>' \
            '  </mirrors>' \
            '</settings>' > /root/.m2/settings.xml; \
    fi

# 仅复制聚合 POM 与运行模块源码；避免把前端、文档或本地数据带入后端构建上下文。
COPY pom.xml ./
COPY agent-runtime/pom.xml agent-runtime/pom.xml
COPY agent/pom.xml agent/pom.xml
COPY knowledge/pom.xml knowledge/pom.xml
COPY agent-runtime/src agent-runtime/src
COPY knowledge/src knowledge/src

# 复用 persistent.jar 依赖并通过 Spring Boot jarmode=tools 扁平解包，
# 既能直接启动 ControlledPilotDockerServer，也能通过 --ingest 调起 StructuredHandbookIngestCli。
RUN mvn -B -pl knowledge -am -DskipTests package \
    && java -Djarmode=tools -jar knowledge/target/knowledge-*-persistent.jar extract --destination /app-extracted \
    && mv /app-extracted/knowledge-*-persistent.jar /app-extracted/app.jar

FROM eclipse-temurin:21-jre-jammy
ENV TZ=Asia/Shanghai

# 仅补充健康检查所需的 curl，不引入编译器或多余 CLI。
RUN apt-get update \
    && apt-get install -y --no-install-recommends curl ca-certificates tzdata \
    && rm -rf /var/lib/apt/lists/* \
    && groupadd --system zhku \
    && useradd --system --gid zhku --create-home zhku \
    && mkdir -p /app /var/zhku/vector-cache \
    && chown -R zhku:zhku /app /var/zhku

WORKDIR /app
COPY --from=build --chown=zhku:zhku /app-extracted /app

# 统一容器入口：默认启动全量预入库服务端（exec 直达 PID 1 承接 SIGTERM），--ingest 切换为一次性入库 CLI。
RUN cat <<'EOF' > /app/entrypoint.sh
#!/bin/sh
set -eu

DEFAULT_JAVA_OPTS="-XX:+UseContainerSupport -XX:MaxRAMPercentage=65.0 -XX:InitialRAMPercentage=35.0 -XX:+ExitOnOutOfMemoryError -Dfile.encoding=UTF-8"
CP="/app/app.jar:/app/lib/*"

if [ "${1:-}" = "--ingest" ]; then
    shift
    exec java ${JAVA_OPTS:-$DEFAULT_JAVA_OPTS} -cp "$CP" \
        com.zhku.knowledge.retrieval.structured.StructuredHandbookIngestCli "$@"
fi

if [ "${1:-}" = "--serve" ]; then
    shift
fi

exec java ${JAVA_OPTS:-$DEFAULT_JAVA_OPTS} -cp "$CP" \
    com.zhku.knowledge.controlled.ControlledPilotDockerServer "$@"
EOF
RUN chmod 0755 /app/entrypoint.sh && chown zhku:zhku /app/entrypoint.sh

USER zhku
EXPOSE 8124
ENTRYPOINT ["/app/entrypoint.sh"]
