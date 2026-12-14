# Aether Node Container Image
# Distributed runtime node for the Aether cluster

# #3806 (CVE-2026-114938, Java4Shell): the base is pinned to a Temurin build at or above JDK_FLOOR, and the build FAILS if the JDK
# inside is below it (an unreadable version fails too). JDK_FLOOR is asserted equal to JvmVulnerabilityGate.JDK_FLOOR by
# JdkFloorPinnedTest; override JDK_BASE only to take a newer JDK.
ARG JDK_BASE=eclipse-temurin:25.0.5.1_2-jdk-noble
ARG JDK_FLOOR=25.0.5.1

FROM docker:27-cli AS docker-cli

FROM ${JDK_BASE}

ARG JDK_FLOOR
RUN v="$(java -XshowSettings:properties -version 2>&1 | sed -n 's/^ *java.version = //p')"; [ -n "$v" ] && [ "$(printf '%s\n%s\n' "$JDK_FLOOR" "$v" | sort -V | head -n1)" = "$JDK_FLOOR" ] || { echo "JDK ${v:-unknown} is below $JDK_FLOOR (CVE-2026-114938, Java4Shell)" >&2; exit 1; }

LABEL org.opencontainers.image.title="Aether Node"
LABEL org.opencontainers.image.description="Aether distributed runtime node"
ARG VERSION=dev
LABEL org.opencontainers.image.version="${VERSION}"
LABEL org.opencontainers.image.source="https://github.com/pragmaticalabs/pragmatica"

# Install iptables for network partition testing (E2E tests); git because [backup] shells out to it (#2007)
RUN apt-get update -qq && apt-get install -y -qq --no-install-recommends iptables wget git && rm -rf /var/lib/apt/lists/*

# Copy Docker CLI binary for scaling operations (used with mounted Docker socket)
COPY --from=docker-cli /usr/local/bin/docker /usr/local/bin/docker

# Rename existing ubuntu user (uid 1000) to aether
RUN usermod -l aether -d /home/aether -m ubuntu && \
    groupmod -n aether ubuntu && \
    groupadd -g 999 docker && \
    usermod -aG docker aether

# Create directories for app, data, and config
# /data/backups exists and is aether's, so a named volume mounted there inherits that ownership: a root-owned mount point makes
# [backup] unreadable (AccessDenied) and leaves the restore BLOCKED (#2007).
RUN mkdir -p /app /data /config /data/backups && \
    chown -R aether:aether /app /data /config

# Node state directory on the boot filesystem, NOT under /data (#1473): it holds the volume sentinels that tell an
# unmounted data volume from a first boot. It guards only while it outlives the data volume, so mount a small separate
# volume or bind mount here to survive container recreation; with no mount it lives in the container layer and covers
# restarts only. Override with AETHER_STATE_DIR.
RUN mkdir -p /var/lib/aether && chown aether:aether /var/lib/aether

WORKDIR /app

# Copy the shaded JAR from build context
# JAR_PATH can be overridden for Testcontainers which uses flat build context
ARG JAR_PATH=node/target/aether-node.jar
COPY --chown=aether:aether ${JAR_PATH} /app/aether-node.jar

# Copy default config (uses builtin repository for DHT-based artifact resolution)
# CONFIG_PATH can be overridden for Testcontainers
ARG CONFIG_PATH=docker/aether-node/aether.toml
COPY --chown=aether:aether ${CONFIG_PATH} /app/aether.toml

# Environment variables for configuration
# These map to Main.java command-line arguments
ENV NODE_ID=""
ENV CLUSTER_PORT="8090"
ENV MANAGEMENT_PORT="8080"
ENV PEERS=""
ENV CORE_MAX=""
ENV JAVA_OPTS="-Xmx512m -XX:+UseZGC -Djava.net.preferIPv4Stack=true"

# Expose ports
# 8090/udp - Cluster communication (QUIC: consensus, inter-node messaging)
# 8190/udp - SWIM health detection (cluster port + 100)
# 8080     - Management API (REST, WebSocket feeds)
EXPOSE 8090/udp 8190/udp 8080

# Health check using liveness probe (bypasses auth — no audit log spam).
#
# TLS-agnostic on purpose: the management listener serves HTTPS when `[cluster] tls = true` and
# plain HTTP otherwise, so probe HTTPS first and fall back. A plaintext-only probe was rejected
# with NotSslRecordException under TLS, the container never left `unhealthy`, and the bootstrap
# readiness gate then destroyed clusters that had actually formed quorum (#967).
#
# --no-check-certificate is correct here and not a weakening: the certificate is issued by the
# cluster's own auto-generated CA, which by design never lands on disk, and the probe targets
# localhost inside the container — there is no name to verify and no network to intercept.
HEALTHCHECK --interval=10s --timeout=5s --start-period=45s --retries=3 \
    CMD wget -q --tries=1 --spider --no-check-certificate https://localhost:${MANAGEMENT_PORT}/health/live \
     || wget -q --tries=1 --spider http://localhost:${MANAGEMENT_PORT}/health/live \
     || exit 1

# Switch to non-root user
USER aether

# Entrypoint builds command from environment variables
ENTRYPOINT ["sh", "-c", "\
    CORES=$(nproc 2>/dev/null || echo 2); \
    VTHREAD_PARALLELISM=$(( CORES > 8 ? CORES : 8 )); \
    java -XX:+ExitOnOutOfMemoryError -XX:+UseCompactObjectHeaders $JAVA_OPTS \
    -Djdk.virtualThreadScheduler.parallelism=$VTHREAD_PARALLELISM \
    -jar /app/aether-node.jar \
    --config=/app/aether.toml \
    ${NODE_ID:+--node-id=$NODE_ID} \
    --port=$CLUSTER_PORT \
    --management-port=$MANAGEMENT_PORT \
    ${PEERS:+--peers=$PEERS} \
"]
