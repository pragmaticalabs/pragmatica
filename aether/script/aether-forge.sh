#!/bin/bash
#
# Aether Forge - Standalone cluster simulator (load and chaos REST API)
#
# Usage:
#   ./aether-forge.sh [options]
#
# CLI options:
#   --blueprint <file.toml>     Blueprint to deploy on startup
#   --load-config <file.toml>   Load test configuration
#   --config <forge.toml>       Forge cluster configuration
#   --auto-start                Start load generation after config loaded
#
# Environment variables:
#   FORGE_PORT    Forge API port (default: 8888)
#   CLUSTER_SIZE  Number of simulated nodes (default: 5, minimum: 3)
#   LOAD_RATE     Initial requests per second (default: 1000)
#
# Examples:
#   ./aether-forge.sh
#   ./aether-forge.sh --blueprint my-app.toml
#   ./aether-forge.sh --blueprint my-app.toml --load-config load.toml
#   CLUSTER_SIZE=10 ./aether-forge.sh --blueprint my-app.toml

SCRIPT_DIR="$(cd "$(dirname "${BASH_SOURCE[0]}")" && pwd)"
PROJECT_DIR="$(dirname "$SCRIPT_DIR")"

JAR_FILE="$PROJECT_DIR/forge/forge-core/target/aether-forge.jar"

if [ ! -f "$JAR_FILE" ]; then
    echo "Forge JAR not found. Building..."
    mvn -f "$PROJECT_DIR/pom.xml" package -pl forge/forge-core -am -DskipTests -q
fi

exec java -XX:+UseCompactObjectHeaders -jar "$JAR_FILE" "$@"
