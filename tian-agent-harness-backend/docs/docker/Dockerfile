FROM maven:3.9-amazoncorretto-21 AS builder
WORKDIR /workspace

COPY pom.xml ./pom.xml
COPY docs/mysql/tian_ai_agent.sql ./docs/mysql/
COPY tian-agent-harness-api ./tian-agent-harness-api
COPY tian-agent-harness-app ./tian-agent-harness-app
COPY tian-agent-harness-domain ./tian-agent-harness-domain
COPY tian-agent-harness-infrastructure ./tian-agent-harness-infrastructure
COPY tian-agent-harness-trigger ./tian-agent-harness-trigger
COPY tian-agent-harness-types ./tian-agent-harness-types
RUN mvn -B -pl tian-agent-harness-app -am clean package -DskipTests

FROM amazoncorretto:21-alpine
WORKDIR /app
RUN apk add --no-cache curl \
    && addgroup -S app \
    && adduser -S -G app -u 10001 app \
    && mkdir -p /app/tmp /app/data /app/parsed /app/runtime \
    && chown -R app:app /app
COPY --from=builder --chown=app:app /workspace/tian-agent-harness-app/target/tian-agent-harness-backend.jar /app/app.jar

EXPOSE 8123
USER app
HEALTHCHECK --interval=30s --timeout=5s --start-period=40s --retries=5 \
  CMD curl -fsS http://localhost:8123/api/health || exit 1
ENTRYPOINT ["sh", "-c", "exec java $JAVA_OPTS -jar /app/app.jar"]
