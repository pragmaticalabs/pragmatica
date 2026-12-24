# Aether Forge Container Image
# Cluster testing simulator (load and chaos REST API)

# #3806 (CVE-2026-114938, Java4Shell): the base is pinned to a Temurin build at or above JDK_FLOOR, and the build FAILS if the JDK
# inside is below it (an unreadable version fails too). JDK_FLOOR is asserted equal to JvmVulnerabilityGate.JDK_FLOOR by
# JdkFloorPinnedTest; override JDK_BASE only to take a newer JDK.
ARG JDK_BASE=eclipse-temurin:25.0.5.1_2-jdk-alpine
ARG JDK_FLOOR=25.0.5.1

FROM ${JDK_BASE}

ARG JDK_FLOOR
RUN v="$(java -XshowSettings:properties -version 2>&1 | sed -n 's/^ *java.version = //p')"; [ -n "$v" ] && [ "$(printf '%s\n%s\n' "$JDK_FLOOR" "$v" | sort -V | head -n1)" = "$JDK_FLOOR" ] || { echo "JDK ${v:-unknown} is below $JDK_FLOOR (CVE-2026-114938, Java4Shell)" >&2; exit 1; }

LABEL org.opencontainers.image.title="Aether Forge"
LABEL org.opencontainers.image.description="Aether cluster testing simulator with load and chaos REST API"
ARG VERSION=dev
LABEL org.opencontainers.image.version="${VERSION}"
LABEL org.opencontainers.image.source="https://github.com/pragmaticalabs/pragmatica"

# Create non-root user for security
RUN addgroup -g 1000 aether && \
    adduser -u 1000 -G aether -s /bin/sh -D aether

# Create directories
RUN mkdir -p /app && \
    chown -R aether:aether /app

WORKDIR /app

# Copy the shaded JAR from build context
COPY --chown=aether:aether forge/forge-core/target/aether-forge.jar /app/aether-forge.jar

# Environment variables matching ForgeServer.java
ENV FORGE_PORT="8888"
ENV CLUSTER_SIZE="5"
ENV LOAD_RATE="1000"
ENV JAVA_OPTS="-Xmx1g -XX:+UseZGC"

# Forge API port
EXPOSE 8888

# Health check against Forge API. /api/forge/status is Forge's constant-time readiness route
# (answers {"forge":true} once the HTTP server is up). Do NOT probe /api/metrics: Forge does not serve
# it, so it is a 404 (#960).
# /health is registered in StatusRoutes but is shadowed -- ForgeRequestHandler sends only /api/* to the API handler.
HEALTHCHECK --interval=10s --timeout=5s --start-period=60s --retries=3 \
    CMD wget --no-verbose --tries=1 --spider http://localhost:${FORGE_PORT}/api/forge/status || exit 1

# Switch to non-root user
USER aether

ENTRYPOINT ["sh", "-c", "java -XX:+ExitOnOutOfMemoryError -XX:+UseCompactObjectHeaders $JAVA_OPTS -jar /app/aether-forge.jar"]
