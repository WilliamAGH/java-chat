# syntax=docker/dockerfile:1

# ================================
# JAVA CHAT DOCKERFILE
# ================================
# Multi-stage build for Frontend and Backend
# Switched to Debian/Ubuntu-based images to resolve Alpine network issues
# Base images pull through the registry mirror named by BASE_REGISTRY; anonymous public.ecr.aws pulls hit 429 data limits in CI.
# Note: Requires DOCKER_BUILDKIT=1 for cache mount support

# CI overrides this public default with the configured registry mirror.
ARG BASE_REGISTRY=docker.io

# ================================
# FRONTEND BUILD STAGE
# ================================
FROM ${BASE_REGISTRY}/library/node:24.22.1-bookworm-slim AS frontend-builder
WORKDIR /app/frontend

# Copy dependency definitions first for cache layer
COPY frontend/package*.json ./

# Install with cache mount
RUN --mount=type=cache,target=/root/.npm \
    npm ci

# Copy source files, validate, test, and build
COPY frontend/ .
COPY cli/package.json cli/tsconfig.json /app/cli/
COPY cli/bin/ /app/cli/bin/
COPY cli/test/ /app/cli/test/
COPY src/test/resources/static/assets/application-a1b2c3d4.js /app/src/test/resources/static/assets/
COPY .gitignore /app/.gitignore
COPY Dockerfile /app/Dockerfile
COPY docs/getting-started.md /app/docs/getting-started.md

# Vite inlines VITE_-prefixed variables at build time, so the Clerk publishable
# key must be present in this stage; the runtime stage never sees it. The key is
# mounted as a BuildKit secret so it is never an ARG or ENV in image metadata.
# BuildKit does not hash secret contents into the layer cache key, so the build
# also takes a non-secret SHA-256 fingerprint of the key as an ARG: a changed
# key changes the fingerprint and invalidates this layer. Left unset, the
# frontend starts with authentication disabled (clerkAuthentication.svelte.ts).
ARG CLERK_PUBLISHABLE_FINGERPRINT
RUN --mount=type=secret,id=vite_clerk_publishable_key,env=VITE_CLERK_PUBLISHABLE_KEY \
    npm run validate && npm run test && npm run build

# ================================
# BACKEND BUILD STAGE
# ================================
FROM ${BASE_REGISTRY}/bellsoft/liberica-openjdk-debian:25.0.3-11 AS builder
ARG SOURCE_COMMIT=unknown
WORKDIR /app

# 1. Gradle wrapper (rarely changes)
COPY gradlew .
COPY gradle/ gradle/
RUN chmod +x gradlew

# 2. Build configuration (changes occasionally)
COPY build.gradle.kts settings.gradle.kts gradle.properties ./
COPY config/pmd/ config/pmd/
COPY config/spotbugs/ config/spotbugs/

# 3. Download dependencies with cache mount (redirect to /dev/null to avoid massive logs)
RUN --mount=type=cache,target=/root/.gradle \
    ./gradlew dependencies --no-daemon > /dev/null 2>&1 || true

# 4. Copy source code (excluding static assets which come from frontend build)
COPY src ./src/

# 5. Copy built frontend assets (includes favicons + Svelte build)
COPY --from=frontend-builder /app/src/main/resources/static ./src/main/resources/static/

# 6. Build application with cache mount
RUN --mount=type=cache,target=/root/.gradle \
    --mount=type=bind,source=.git,target=/app/source-control,readonly \
    resolved_source_commit="${SOURCE_COMMIT}" && \
    if [ "${resolved_source_commit}" = "unknown" ]; then \
      source_control_head="$(cat /app/source-control/HEAD)" && \
      case "${source_control_head}" in \
        "ref: "*) \
          source_reference="${source_control_head#ref: }" && \
          if [ -f "/app/source-control/${source_reference}" ]; then \
            resolved_source_commit="$(cat "/app/source-control/${source_reference}")"; \
          else \
            resolved_source_commit="$(awk -v source_reference="${source_reference}" \
              '$2 == source_reference { print $1; exit }' /app/source-control/packed-refs)"; \
          fi \
          ;; \
        *) resolved_source_commit="${source_control_head}" ;; \
      esac; \
    fi && \
    case "${resolved_source_commit}" in \
      unknown|"") echo "Source commit could not be resolved." >&2; exit 1 ;; \
    esac && \
    SOURCE_COMMIT="${resolved_source_commit}" ./gradlew clean build -x test --no-daemon && \
    printf '%s\n' "${resolved_source_commit}" > build/source-commit && \
    cp $(ls build/libs/*.jar | grep -v '\-plain\.jar' | head -n 1) build/app.jar

# ================================
# ONE-SHOT INGESTION STAGE
# ================================
FROM builder AS ingestion

RUN apt-get update && apt-get install -y --no-install-recommends jq python3 \
    && rm -rf /var/lib/apt/lists/* \
    && groupadd --gid 1001 appuser \
    && useradd --uid 1001 --gid 1001 --create-home --shell /bin/bash appuser \
    && mkdir -p /etc/aventure && printf 'java-chat-ingestion\n' > /etc/aventure/container-image

COPY scripts/process_all_to_qdrant.sh scripts/
COPY scripts/qdrant_writer_lease.py scripts/
COPY scripts/with_build_state_lock.sh scripts/BuildStateLock.java scripts/
COPY scripts/lib/common_qdrant.sh scripts/lib/shell_bootstrap.sh \
    scripts/lib/env_loader.sh scripts/lib/embedding_preflight.sh scripts/lib/

ENV DOCS_DIR=/app/corpus \
    SPRING_PROFILE=prod \
    APP_LOCAL_EMBEDDING_ENABLED=false \
    DOCS_SNAPSHOT_DIR=/app/data/qwen3-embedding-4b-2560/prod/snapshots \
    DOCS_PARSED_DIR=/app/data/qwen3-embedding-4b-2560/prod/parsed \
    DOCS_INDEX_DIR=/app/data/qwen3-embedding-4b-2560/prod/index

RUN mkdir -p /app/corpus /app/data/qwen3-embedding-4b-2560/prod/snapshots \
        /app/data/qwen3-embedding-4b-2560/prod/parsed \
        /app/data/qwen3-embedding-4b-2560/prod/index \
    && chown -R appuser:appuser /app /home/appuser

USER 1001:1001
HEALTHCHECK NONE
ENTRYPOINT ["/app/scripts/process_all_to_qdrant.sh", "--app-jar=/app/build/app.jar"]

# ================================
# RUNTIME STAGE
# ================================
FROM ${BASE_REGISTRY}/bellsoft/liberica-openjre-debian:25.0.3-11 AS runtime
# Keep split while stdout is still scraped for plain-text logs and alerts (java-chat-error-log).
# Change to otlp only after log shipping and alerts move off stdout scraping.
LABEL io.iocloudhost.logs.owner=split

# 1. System packages (never changes) - FIRST for maximum cache reuse
RUN apt-get update && apt-get install -y --no-install-recommends curl \
    && rm -rf /var/lib/apt/lists/*

# 2. Create non-root user (never changes)
RUN useradd -u 1001 -m -s /bin/bash appuser

# Tells LlmGatewayClientHost this process runs in the image, where the container's host name is its container id:
# X-LGW-Client-Host then comes only from the /run/aventure/node-name mount, and is omitted (with one ERROR) without it.
RUN mkdir -p /etc/aventure && printf 'java-chat\n' > /etc/aventure/container-image

WORKDIR /app

# 3. Create writable data directories (rarely changes)
RUN mkdir -p logs \
    /app/data/qwen3-embedding-4b-2560/local/snapshots \
    /app/data/qwen3-embedding-4b-2560/local/parsed \
    /app/data/qwen3-embedding-4b-2560/local/index \
    /app/data/qwen3-embedding-4b-2560/dev/snapshots \
    /app/data/qwen3-embedding-4b-2560/dev/parsed \
    /app/data/qwen3-embedding-4b-2560/dev/index \
    /app/data/qwen3-embedding-4b-2560/prod/snapshots \
    /app/data/qwen3-embedding-4b-2560/prod/parsed \
    /app/data/qwen3-embedding-4b-2560/prod/index

# 4. Environment variables (rarely changes)
ENV PORT=8085
ENV SPRING_PROFILE=prod
ENV APP_LOCAL_EMBEDDING_ENABLED=false
ENV DOCS_SNAPSHOT_DIR=/app/data/qwen3-embedding-4b-2560/prod/snapshots
ENV DOCS_PARSED_DIR=/app/data/qwen3-embedding-4b-2560/prod/parsed
ENV DOCS_INDEX_DIR=/app/data/qwen3-embedding-4b-2560/prod/index

# 5. Application JAR (changes every build) - LAST for optimal caching
COPY --from=builder /app/build/app.jar app.jar
COPY --from=builder /app/build/source-commit source-commit

# 6. Finalize permissions
RUN chown -R appuser:appuser logs /app/data app.jar
USER appuser

EXPOSE 8085

# Gate Dokploy's Swarm update on the JVM accepting traffic with a valid Qdrant generation.
HEALTHCHECK --interval=30s --timeout=5s --start-period=120s --retries=3 \
    CMD curl --fail --silent --show-error http://localhost:${PORT:-8085}/actuator/health/readiness || exit 1

ENTRYPOINT ["/bin/sh", "-c", "SOURCE_COMMIT=$(cat /app/source-commit); export SOURCE_COMMIT; exec java \
  -XX:+IgnoreUnrecognizedVMOptions \
  --enable-native-access=ALL-UNNAMED \
  --sun-misc-unsafe-memory-access=allow \
  -Xms64m -Xmx192m \
  -XX:MaxMetaspaceSize=192m \
  -XX:ReservedCodeCacheSize=32m \
  -XX:MaxDirectMemorySize=32m \
  -Xss256k \
  -XX:+UseStringDeduplication \
  -XX:+ExitOnOutOfMemoryError \
  -Dreactor.schedulers.defaultBoundedElasticSize=32 \
  -Dreactor.schedulers.defaultBoundedElasticQueueSize=256 \
  -Dreactor.netty.ioWorkerCount=2 \
  -Dio.netty.allocator.maxOrder=7 \
  -Djava.security.egd=file:/dev/./urandom \
  -jar app.jar --spring.main.banner-mode=off --spring.jmx.enabled=false --server.port=${PORT}"]
