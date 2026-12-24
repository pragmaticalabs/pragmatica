# Current Docker Infrastructure

Status: **Development/Staging Ready**

## Overview

Aether includes Docker infrastructure for local development and staging environments. This document describes the current setup and how to use it.

**Note:** A cluster is at least three nodes — there is no supported single-node topology; a node
started with a smaller expected cluster size refuses to boot (#782). This is why the compose file
below runs three nodes; see "Single machine (three containers)" in
[Docker Deployment Guide](docker-deployment.md) for the quick start.

---

## Components

### Dockerfiles

#### `aether/docker/aether-node/Dockerfile`

Node container based on `eclipse-temurin:25-noble`:
- Multi-stage build for smaller images
- Proper Java options for containers
- Health check endpoint

#### `aether/docker/aether-forge/Dockerfile`

Forge simulator container for load testing and chaos experiments.

### Docker Compose

#### `aether/docker/docker-compose.yml`

3-node cluster configuration:

```yaml
services:
  aether-node-1:
    build: ...
    environment:
      NODE_ID: "node-1"
      CLUSTER_PORT: "8090"
      MANAGEMENT_PORT: "8080"
      PEERS: "node-1:aether-node-1:8090,node-2:aether-node-2:8090,node-3:aether-node-3:8090"
      AETHER_CLUSTER_NAME: "aether-local"
      AETHER_CLUSTER_SECRET: "${AETHER_CLUSTER_SECRET:?export AETHER_CLUSTER_SECRET before docker compose up}"
      JAVA_OPTS: "-Xmx256m -XX:+UseZGC"
    ports:
      - "8080:8080"   # Management API
      - "8090:8090/udp"   # Cluster port
    healthcheck:
      test: ["CMD", "wget", "--spider", "-q", "http://localhost:8080/health/live"]
      interval: 5s
      timeout: 3s
      retries: 10
      start_period: 20s
```

---

## Usage

### Prerequisites

- Docker with the Compose v2 plugin. `docker compose version` must work; the v1 `docker-compose` tool is not covered.
- For `--build` only: the jars. The images copy jars that were built on the host; Docker does not compile them.
  From the repository root run `./build.sh` (see "Build" in the [root README](../../../README.md)). It produces
  `aether/node/target/aether-node.jar` and `aether/forge/forge-core/target/aether-forge.jar`.

### Single machine (three containers)

```bash
cd aether/docker                             # from the repository root
export AETHER_CLUSTER_SECRET=<your-secret>   # required, no default is shipped
export AETHER_VERSION=<image-tag>            # required, no default
docker compose up -d                         # pulls the published node image
```

`AETHER_VERSION` is a published tag when you pull, and the checkout's `pom.xml` version when you build.
To build the node image from the checkout, make the jars first (see Prerequisites), then:

```bash
docker compose up -d --build
```

Compose passes `AETHER_VERSION` to the build, so the image's version label matches the tag.

### Start with Forge Simulator

The Forge image is always built locally, so it needs the jars from Prerequisites.

```bash
cd aether/docker                             # needs AETHER_CLUSTER_SECRET and AETHER_VERSION exported, as above
docker compose --profile forge up --build
```

### Access Points

| Service | Port | URL |
|---------|------|-----|
| Node 1 Management | 8080 | http://localhost:8080 |
| Node 2 Management | 8081 | http://localhost:8081 |
| Node 3 Management | 8082 | http://localhost:8082 |
| Node 1 Cluster | 8090 | - |
| Node 2 Cluster | 8091 | - |
| Node 3 Cluster | 8092 | - |
| Forge (optional) | 8888 | http://localhost:8888 |

### Health Check

```bash
curl http://localhost:8080/api/v1/health
```

---

## Generated Infrastructure

The `aether-setup` module provides generators that create deployment artifacts:

### LocalGenerator

Output: Shell scripts for single-machine deployment

### DockerGenerator

Output:
- `docker-compose.yml` - Service definitions
- `.env` - Environment variables
- `start.sh` - Cluster start script
- `stop.sh` - Cluster stop script
- `status.sh` - Status check script

### KubernetesGenerator

Output:
- `manifests/namespace.yaml`
- `manifests/configmap.yaml`
- `manifests/statefulset.yaml`
- `manifests/service.yaml`
- `manifests/service-headless.yaml`
- `manifests/pdb.yaml`
- `apply.sh` - Apply script
- `delete.sh` - Delete script

---

## Production Gaps

For production cloud deployment, the following are needed:

1. **Container Registry**: Push images to ECR/GCR/ACR
2. **Cloud VPC**: Network isolation
3. **Load Balancer**: ALB/NLB/Cloud LB for external access
4. **TLS Certificates**: HTTPS termination
5. **DNS**: Route53/Cloud DNS for service discovery
6. **Autoscaling**: ASG/MIG for elastic capacity

See `infrastructure-design.md` for the planned cloud infrastructure design.
