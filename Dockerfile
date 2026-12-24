# Multi-stage build for ClauseClear (pure JDK, zero external dependencies)
FROM eclipse-temurin:21-jdk-alpine AS build
WORKDIR /src
COPY src ./src
RUN mkdir -p /out \
 && javac -encoding UTF-8 --release 21 -Xlint:all -Werror -d /out \
      src/state/*.java src/llm/*.java src/agents/*.java src/web/*.java src/Main.java

FROM eclipse-temurin:21-jre-alpine
RUN addgroup -S clauseclear && adduser -S clauseclear -G clauseclear \
 && mkdir -p /app/out /app/data \
 && chown -R clauseclear:clauseclear /app
WORKDIR /app
COPY --from=build /out ./out
COPY samples ./samples

ENV HOST=0.0.0.0 \
    PORT=8080 \
    STATE_PATH=/app/data/state.json \
    REPORT_PATH=/app/data/report.md

EXPOSE 8080
USER clauseclear

HEALTHCHECK --interval=30s --timeout=5s --start-period=5s --retries=3 \
  CMD wget -qO- "http://127.0.0.1:${PORT}/health" >/dev/null || exit 1

CMD ["sh", "-c", "exec java -cp /app/out Main --web --host \"${HOST}\" --port \"${PORT}\" --state \"${STATE_PATH}\" --report \"${REPORT_PATH}\""]
