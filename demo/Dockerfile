# syntax=docker/dockerfile:1
# SPDX-FileCopyrightText: 2026 北京公富信息技术有限公司 and AI WorkDeck contributors
# SPDX-License-Identifier: AGPL-3.0-or-later
#
# 5-minute demo image: backend (H2, no PostgreSQL) + browser workbench + editor engine + seeded demo project.
# Build context is the repository root:  docker compose -f demo/compose.yml up --build
# This is a demo, not a deployment: single local user, no sign-in, never expose the port to a network.

# ---- 1. backend jar ----
FROM maven:3.9-eclipse-temurin-21 AS backend
WORKDIR /src
COPY backend backend
COPY sdk/plugin-sdk sdk/plugin-sdk
COPY official-plugins/lawfirm-management official-plugins/lawfirm-management
COPY demo/tools/maven-cn.xml demo/tools/maven-cn.xml
COPY .github/actions/maven-setup/ci-settings.xml demo/tools/maven-fallback.xml
# DEMO_MIRROR=cn: Maven and npm downloads go through mainland mirrors (docs/demo.md, "In mainland China").
# Otherwise Maven Central first, Google's Central mirror when Central fails (HTTP 429 on busy CI runners,
# master Demo run 48574109848), with CI's short retries.
ARG DEMO_MIRROR=
ENV MAVEN_ARGS="-Daether.connector.http.retryHandler.count=1 -Daether.connector.http.retryHandler.interval=1000 -Daether.connector.http.retryHandler.serviceUnavailable=429,503"
RUN --mount=type=cache,target=/root/.m2 \
    MVN_SETTINGS="-s demo/tools/maven-fallback.xml"; [ "$DEMO_MIRROR" = cn ] && MVN_SETTINGS="-s demo/tools/maven-cn.xml"; \
    mvn -B -q $MVN_SETTINGS -f backend/plugin-api/pom.xml install -DskipTests \
 && mvn -B -q $MVN_SETTINGS -f backend/pom.xml -DskipTests package \
 && cp backend/target/backend-*.jar /backend.jar

# ---- 2a. editor engine download: its own layer, so it is fetched once and cached ----
FROM node:20-bookworm AS lowa
WORKDIR /src
COPY desktop/scripts desktop/scripts
# fetch-lowa-assets.js checks the bundle against the font list the editor requests (dev-board#2231)
COPY frontend/src/zetaoffice/bundled-fonts.js frontend/src/zetaoffice/bundled-fonts.js
COPY .github/workflows/desktop-build.yml .github/workflows/desktop-build.yml
COPY demo/tools/lowa-pin.sh demo/tools/fetch-lowa.mjs demo/tools/
COPY demo/lowa-engine.sha256.json demo/lowa-engine.sha256.json
ARG DEMO_STRICT_ENGINE=0
# Per-source time cap in seconds; empty = none (the default: slow mainland lines need it uncapped, #2240). CI sets it.
ARG DEMO_ENGINE_TIMEOUT=
RUN DEMO_STRICT_ENGINE=$DEMO_STRICT_ENGINE DEMO_ENGINE_TIMEOUT=$DEMO_ENGINE_TIMEOUT node demo/tools/fetch-lowa.mjs \
 && mv frontend/dist/zetaoffice /lowa

# ---- 2b. workbench + editor engine (the same script demo/run.sh uses) ----
FROM node:20-bookworm AS web
WORKDIR /src
COPY frontend frontend
COPY sdk sdk
COPY shared shared
COPY backend/src/main/resources/style-profiles backend/src/main/resources/style-profiles
COPY official-plugins official-plugins
COPY .github/workflows/desktop-build.yml .github/workflows/desktop-build.yml
COPY demo/tools/build-web.sh demo/tools/lowa-pin.sh demo/tools/
COPY --from=lowa /lowa /lowa
ARG DEMO_MIRROR=
RUN --mount=type=cache,target=/root/.npm \
    [ "$DEMO_MIRROR" = cn ] && export npm_config_registry=https://registry.npmmirror.com/; \
    cd frontend && npm ci --no-audit --no-fund
RUN [ "$DEMO_MIRROR" = cn ] && export npm_config_registry=https://registry.npmmirror.com/; \
    AWD_DEMO_LOWA_DIR=/lowa demo/tools/build-web.sh /out

# ---- 3. runtime: JRE + Node (web server, seed script) ----
FROM eclipse-temurin:21-jre AS runtime
LABEL org.opencontainers.image.title="AI WorkDeck Demo" \
      org.opencontainers.image.description="Self-contained local demo of AI WorkDeck: reviewable AI DOCX tracked changes, linked evidence jumps, and Git document version merge." \
      org.opencontainers.image.source="https://github.com/AI-WorkDeck/aiworkdeck" \
      org.opencontainers.image.url="https://www.aiworkdeck.com/en" \
      org.opencontainers.image.documentation="https://github.com/AI-WorkDeck/aiworkdeck/blob/master/docs/demo.md" \
      org.opencontainers.image.licenses="AGPL-3.0-or-later"
RUN apt-get update && apt-get install -y --no-install-recommends curl ca-certificates \
 && rm -rf /var/lib/apt/lists/*
COPY --from=node:20-bookworm-slim /usr/local/bin/node /usr/local/bin/node
WORKDIR /demo
COPY --from=backend /backend.jar /demo/backend.jar
COPY --from=web /out/web /demo/web
COPY --from=web /out/official-plugins /demo/official-plugins
COPY backend/skills /demo/skills
COPY demo/entrypoint.sh demo/serve.mjs demo/seed.mjs /demo/
COPY demo/seed /demo/seed
RUN chmod +x /demo/entrypoint.sh && mkdir -p /data
ENV AWD_DEMO_JAR=/demo/backend.jar AWD_DEMO_WEB=/demo/web AWD_DEMO_PLUGINS=/demo/official-plugins \
    AWD_DEMO_SKILLS=/demo/skills AWD_DEMO_DATA=/data PORT=8080 \
    DEMO_LANG=en
EXPOSE 8080
HEALTHCHECK --interval=5s --timeout=3s --start-period=20s --retries=90 CMD curl -sf http://127.0.0.1:8080/healthz || exit 1
ENTRYPOINT ["/demo/entrypoint.sh"]
