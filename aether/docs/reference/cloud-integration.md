# Cloud Integration

How to configure Aether for cloud deployment with automatic provisioning, discovery, load balancing, and secrets management.

## Overview

Aether supports four cloud providers for automated cluster operations:

| Provider | Module | Provider Name |
|----------|--------|---------------|
| Hetzner | `aether/environment/hetzner` | `hetzner` |
| AWS | `aether/environment/aws` | `aws` |
| GCP | `aether/environment/gcp` | `gcp` |
| Azure | `aether/environment/azure` | `azure` |

Key design points:

- **TOML `[cloud]` section** in `aether.toml` configures the provider and all subsystems
- **ServiceLoader-based provider selection** -- each provider registers an `EnvironmentIntegrationFactory` via `META-INF/services`
- **No cloud SDKs** -- all providers use raw HTTP API clients (`org.pragmatica.cloud.*`)
- **Faceted integration** -- each provider exposes optional facets: compute, secrets, load balancer, discovery
- **Environment variable interpolation** -- credential values support `${env:VAR_NAME}` syntax

## Quick Start

Add the provider module to your classpath (it registers via ServiceLoader automatically), then configure `aether.toml`:

**Hetzner:**
```toml
[cloud]
provider = "hetzner"

[cloud.credentials]
api_token = "${env:HCLOUD_TOKEN}"

[cloud.compute]
# EXAMPLE instance type — providers retire types; check your provider's current catalogue.
server_type = "cx22"
image = "ubuntu-24.04"
# EXAMPLE region — the region decides where your data resides; choose it deliberately.
region = "fsn1"
```

**AWS:**
```toml
[cloud]
provider = "aws"

[cloud.credentials]
access_key_id = "${env:AWS_ACCESS_KEY_ID}"
secret_access_key = "${env:AWS_SECRET_ACCESS_KEY}"
# EXAMPLE region — the region decides where your data resides; choose it deliberately.
region = "us-east-1"

[cloud.compute]
ami_id = "ami-0abcdef1234567890"
# EXAMPLE instance type — providers retire types; check your provider's current catalogue.
instance_type = "t3.medium"
subnet_id = "subnet-abc123"
```

**GCP:**
```toml
[cloud]
provider = "gcp"

[cloud.credentials]
project_id = "my-project"
# EXAMPLE region — the region decides where your data resides; choose it deliberately.
zone = "us-central1-a"
service_account_email = "aether@my-project.iam.gserviceaccount.com"
private_key_pem = "${env:GCP_PRIVATE_KEY}"

[cloud.compute]
# EXAMPLE instance type — providers retire types; check your provider's current catalogue.
machine_type = "e2-medium"
source_image = "projects/ubuntu-os-cloud/global/images/family/ubuntu-2404-lts-amd64"
network = "default"
subnetwork = "default"
```

**Azure:**
```toml
[cloud]
provider = "azure"

[cloud.credentials]
tenant_id = "${env:AZURE_TENANT_ID}"
client_id = "${env:AZURE_CLIENT_ID}"
client_secret = "${env:AZURE_CLIENT_SECRET}"
subscription_id = "${env:AZURE_SUBSCRIPTION_ID}"
resource_group = "aether-rg"
# EXAMPLE region — the region decides where your data resides; choose it deliberately.
location = "eastus"

[cloud.compute]
# EXAMPLE instance type — providers retire types; check your provider's current catalogue.
vm_size = "Standard_B2s"
image = "Canonical:0001-com-ubuntu-server-jammy:24_04-lts:latest"
admin_username = "aether"
ssh_public_key = "${env:SSH_PUBLIC_KEY}"
vnet_subnet_id = "/subscriptions/.../subnets/default"
```

## TOML Configuration Reference

All cloud configuration lives under the `[cloud]` section of `aether.toml`.

### `[cloud]`

| Key | Type | Required | Description |
|-----|------|----------|-------------|
| `provider` | string | Yes | Provider name: `hetzner`, `aws`, `gcp`, or `azure` |

The presence of `[cloud]` with a `provider` value triggers cloud integration. If omitted, Aether runs without cloud features.

### `[cloud.credentials]`

Provider-specific authentication keys. All values support `${env:VAR_NAME}` interpolation for environment variable injection. See provider sections below for required keys.

### `[cloud.compute]`

Instance/VM parameters for auto-provisioning. See provider sections below for supported keys. All providers accept a `user_data` key for cloud-init or startup scripts.

### `[cloud.load_balancer]`

Optional. Load balancer registration parameters. If omitted, no LB integration is configured.

### `[cloud.discovery]`

Optional. Peer discovery parameters.

| Key | Type | Default | Description |
|-----|------|---------|-------------|
| `cluster_name` | string | -- | Tag/label value used to identify cluster members |
| `poll_interval_ms` | string (long) | provider-dependent | Polling interval in milliseconds for discovery refresh |

### `[cloud.secrets]`

Optional. Secrets backend configuration. If omitted, `${secrets:...}` placeholders in config are not resolved.

### Settings That Cannot Be Read

For every provider (`hetzner`, `aws`, `gcp`, `azure`, `docker`), a setting in the table that is absent or blank keeps its default. One that is present and cannot be read refuses the cloud integration, and the node does not start (exit code 69). The message names the key and the expected form, never the value.

| Refused when | Keys |
|--------------|------|
| Not a whole number | `[cloud.discovery] poll_interval_ms` (not Docker); GCP `[cloud.load_balancer] port`; Hetzner `[cloud.load_balancer] load_balancer_id`, `destination_port`; Docker `[cloud.compute] management_port_base`, `app_port_base`, `cluster_port`, and the variables `AETHER_MGMT_PORT_BASE`, `AETHER_APP_PORT_BASE` |
| Neither `true` nor `false` | Docker `[cloud.compute] expose_host_ports` |
| Not whole numbers separated by commas | Hetzner `[cloud.compute] ssh_key_ids`, `network_ids`, `firewall_ids` |
| Not a valid cluster name | `[cloud.discovery] cluster_name` (not Docker) |
| Only some of the group are set | `[cloud.load_balancer]`: GCP `neg_name` and `port`; Hetzner `load_balancer_id` and `destination_port`; Azure `load_balancer_name`, `backend_pool_name` and `vnet_id` |

`[cloud.load_balancer]` and `[cloud.discovery]` values are not interpolated, so an `${env:...}` reference in a number or a cluster name there is refused.

A number with spaces around it (`" 15000"`) is refused, on every provider; only the items of a comma-separated list may have spaces around them.

Docker port bases: `AETHER_MGMT_PORT_BASE` and `AETHER_APP_PORT_BASE` win over `management_port_base` and `app_port_base`, and an unreadable variable is refused by its own name. In these two keys only, a value that is exactly `${env:NAME}` counts as not set while `NAME` is unset or blank, so the default (5150 or 8070) applies. The shipped image relies on this. Any other text that is not a number is refused, and so is an unresolved reference in `cluster_port` or `expose_host_ports`.

The `aether-port` tag or label of a discovered machine is different: if it cannot be read, the peer keeps port 9100 and the node logs one warning per machine and value.

### Environment Variable Interpolation

Any value in `[cloud.credentials]` or `[cloud.compute]` that matches the pattern `${env:VAR_NAME}` is resolved from the process environment at config load time. If the environment variable is not set, the raw placeholder string is passed through.

```toml
[cloud.credentials]
api_token = "${env:HCLOUD_TOKEN}"   # Resolved from HCLOUD_TOKEN env var
```

### Credential Propagation to Nodes

> **Important — read before configuring cloud credentials in production.**

When `aether cluster bootstrap` runs against a cluster TOML containing `credentials = "${env:...}"` for a cloud source, the placeholder is resolved on the operator's machine **before** the per-node configuration is generated. The CLI then writes the resolved literal token into each node's local `aether-config.toml` under `[cloud.credentials]` and SSHs that file to the node.

Consequence: **every cluster node holds a copy of the cloud API token on disk.**

Why: any core node may become the consensus leader at any time. The leader is the only node that calls `ComputeProvider.provision()` to grow the cluster on a `/api/v1/cluster/scale` request. If only the operator machine held the token, leader-failover would silently disable runtime auto-scaling. Distributing the token to every node keeps the scale path leader-failover safe.

Trade-off: compromise of any single cluster node leaks the cloud API token. The blast radius depends on how the token is scoped (see provider sections below). Mitigations:
- **Use a dedicated project/account for the cluster** so a leaked token is contained.
- **Restrict the token's permissions** where the provider supports it (AWS IAM, GCP service-account roles, Azure RBAC).
- **Rotate the token periodically.** Rotation means re-pushing the per-node TOML (`/etc/aether/aether-config.toml`, `[cloud.credentials]`) to every node out-of-band. Do not re-run `aether cluster bootstrap` for this: a fresh bootstrap against an existing cluster name is refused (see [Existing cluster name](cli.md#aether-cluster-bootstrap)).
- **Restrict file system access** to `/etc/aether/aether-config.toml` (mode `0600`, owned by the aether process user).

For higher-security deployments, configure a `[cloud.secrets]` backend (e.g., Vault, AWS Secrets Manager) and reference the credential via `${secrets:hcloud/api_token}` instead of `${env:...}`. With a secrets backend, only nodes that can authenticate to the secrets backend resolve the actual token at runtime; the per-node TOML carries the placeholder only.

> **RC1 limitation:** runtime credential resolution via `${secrets:...}` for cloud auto-scaling has not been validated end-to-end. The literal-token model described above is the supported path for v1.0.0-rc1.

## Provider Configuration

### Hetzner

Provider name: `hetzner`

#### Credentials

| Key | Required | Description |
|-----|----------|-------------|
| `api_token` | Yes | Hetzner Cloud API token |

> **Hetzner-specific security note.** Hetzner Cloud tokens are project-scoped and grant **full read+write access** to every resource in the project (servers, networks, firewalls, SSH keys, load balancers, billing-affecting actions). Hetzner does not currently expose finer-grained scopes (e.g., read-only or compute-only). Per the [Credential Propagation to Nodes](#credential-propagation-to-nodes) section, this token is written to each cluster node's local `aether-config.toml` so the consensus leader can auto-provision new nodes during scale-up. **Use a dedicated Hetzner project per Aether cluster** so a leaked node-side token cannot affect unrelated infrastructure. Token rotation is done in the Hetzner Console; after issuing a new token, re-push the per-node TOML to every node out-of-band to propagate the new value (a fresh `aether cluster bootstrap` against the existing cluster name is refused; see [Existing cluster name](cli.md#aether-cluster-bootstrap)).

#### Compute

| Key | Required | Description |
|-----|----------|-------------|
| `server_type` | Yes | Server type. The values shown are EXAMPLES (e.g., `cx22`, `cx32`) — providers retire instance types, so take yours from Hetzner's current catalogue. |
| `image` | Yes | OS image name or ID (e.g., `ubuntu-24.04`) |
| `region` | Yes | Datacenter location (e.g., `fsn1`, `nbg1`) |
| `user_data` | No | Cloud-init user data script |
| `ssh_key_ids` | No | Comma-separated SSH key IDs |
| `network_ids` | No | Comma-separated network IDs |
| `firewall_ids` | No | Comma-separated firewall IDs |

#### Load Balancer

| Key | Required | Description |
|-----|----------|-------------|
| `load_balancer_id` | Yes | Hetzner Load Balancer ID |
| `destination_port` | Yes | Backend port for target registration |

#### Discovery

Uses Hetzner server labels. Servers with label `aether-cluster=<cluster_name>` are discovered as peers.

| Key | Required | Description |
|-----|----------|-------------|
| `cluster_name` | Yes | Label value for cluster membership |
| `poll_interval_ms` | No | Discovery poll interval in ms |

#### Secrets

Hetzner uses environment variable-based secrets. Secrets are resolved from environment variables prefixed with `AETHER_SECRET_`. The secret path maps to the variable name: `${secrets:my_key}` resolves to the value of `AETHER_SECRET_MY_KEY`.

#### Full Example

```toml
[cloud]
provider = "hetzner"

[cloud.credentials]
api_token = "${env:HCLOUD_TOKEN}"

[cloud.compute]
# EXAMPLE instance type — providers retire types; check your provider's current catalogue.
server_type = "cx22"
image = "ubuntu-24.04"
# EXAMPLE region — the region decides where your data resides; choose it deliberately.
region = "fsn1"
user_data = "#!/bin/bash\ncurl -sSL https://example.com/install.sh | bash"
ssh_key_ids = "12345,67890"
network_ids = "11111"
firewall_ids = "22222"

[cloud.load_balancer]
load_balancer_id = "99999"
destination_port = "8090"

[cloud.discovery]
cluster_name = "production"
poll_interval_ms = "15000"
```

### AWS

Provider name: `aws`

Authentication uses IAM access keys. All AWS API calls use SigV4 request signing (handled internally by the `org.pragmatica.cloud.aws` HTTP client).

#### Credentials

| Key | Required | Description |
|-----|----------|-------------|
| `access_key_id` | Yes | AWS IAM access key ID |
| `secret_access_key` | Yes | AWS IAM secret access key |
| `region` | Yes | AWS region (e.g., `us-east-1`) |

#### Compute

| Key | Required | Description |
|-----|----------|-------------|
| `ami_id` | Yes | AMI ID for EC2 instances |
| `instance_type` | Yes | EC2 instance type. The value shown is an EXAMPLE (e.g., `t3.medium`) — providers retire instance types, so take yours from AWS's current catalogue. |
| `key_name` | No | EC2 key pair name for SSH access |
| `security_group_ids` | No | Comma-separated security group IDs |
| `subnet_id` | Yes | VPC subnet ID |
| `user_data` | No | Base64-encoded or plain text user data |

#### Load Balancer

Uses ELBv2 (ALB/NLB) target group registration.

| Key | Required | Description |
|-----|----------|-------------|
| `target_group_arn` | Yes | ELBv2 Target Group ARN |

#### Discovery

Uses EC2 tag-based instance discovery. Instances with tag `aether-cluster=<cluster_name>` in `running` state are discovered as peers.

| Key | Required | Description |
|-----|----------|-------------|
| `cluster_name` | Yes | Tag value for cluster membership |
| `poll_interval_ms` | No | Discovery poll interval in ms |

#### Secrets

Uses AWS Secrets Manager. The secret path is used as the Secrets Manager secret name.

#### Full Example

```toml
[cloud]
provider = "aws"

[cloud.credentials]
access_key_id = "${env:AWS_ACCESS_KEY_ID}"
secret_access_key = "${env:AWS_SECRET_ACCESS_KEY}"
# EXAMPLE region — the region decides where your data resides; choose it deliberately.
region = "us-east-1"

[cloud.compute]
ami_id = "ami-0abcdef1234567890"
# EXAMPLE instance type — providers retire types; check your provider's current catalogue.
instance_type = "t3.medium"
key_name = "aether-key"
security_group_ids = "sg-abc123,sg-def456"
subnet_id = "subnet-abc123"
user_data = "#!/bin/bash\nyum install -y java-21"

[cloud.load_balancer]
target_group_arn = "arn:aws:elasticloadbalancing:us-east-1:123456789:targetgroup/aether-tg/abc123"

[cloud.discovery]
cluster_name = "production"
poll_interval_ms = "15000"
```

### GCP

Provider name: `gcp`

Authentication uses service account credentials with JWT-based OAuth2 token management (handled internally by the `org.pragmatica.cloud.gcp` HTTP client).

#### Credentials

| Key | Required | Description |
|-----|----------|-------------|
| `project_id` | Yes | GCP project ID |
| `zone` | Yes | Compute Engine zone (e.g., `us-central1-a`) |
| `service_account_email` | Yes | Service account email |
| `private_key_pem` | Yes | PEM-encoded private key for JWT signing |

#### Compute

| Key | Required | Description |
|-----|----------|-------------|
| `machine_type` | Yes | VM machine type. The value shown is an EXAMPLE (e.g., `e2-medium`) — providers retire machine types, so take yours from GCP's current catalogue. |
| `source_image` | Yes | Source image URL or family reference |
| `network` | Yes | VPC network name |
| `subnetwork` | Yes | Subnetwork name |
| `user_data` | No | Startup script |

#### Load Balancer

Uses Network Endpoint Groups (NEGs) for load balancing.

| Key | Required | Description |
|-----|----------|-------------|
| `neg_name` | Yes | Network Endpoint Group name |
| `port` | Yes | Endpoint port |

#### Discovery

Uses Compute Engine instance labels. Instances with label `aether-cluster=<cluster_name>` are discovered as peers.

| Key | Required | Description |
|-----|----------|-------------|
| `cluster_name` | Yes | Label value for cluster membership |
| `poll_interval_ms` | No | Discovery poll interval in ms |

#### Secrets

Uses GCP Secret Manager. The secret path is used as the Secret Manager secret name.

#### Full Example

```toml
[cloud]
provider = "gcp"

[cloud.credentials]
project_id = "my-project"
# EXAMPLE region — the region decides where your data resides; choose it deliberately.
zone = "us-central1-a"
service_account_email = "aether@my-project.iam.gserviceaccount.com"
private_key_pem = "${env:GCP_PRIVATE_KEY}"

[cloud.compute]
# EXAMPLE instance type — providers retire types; check your provider's current catalogue.
machine_type = "e2-medium"
source_image = "projects/ubuntu-os-cloud/global/images/family/ubuntu-2404-lts-amd64"
network = "default"
subnetwork = "default"
user_data = "#!/bin/bash\napt-get install -y openjdk-21-jre"

[cloud.load_balancer]
neg_name = "aether-neg"
port = "8090"

[cloud.discovery]
cluster_name = "production"
poll_interval_ms = "15000"
```

### Azure

Provider name: `azure`

Authentication uses service principal (OAuth2 client credentials). Azure requires dual OAuth2 tokens -- one for ARM management APIs and one for Key Vault -- both handled internally by the `org.pragmatica.cloud.azure` HTTP client.

#### Credentials

| Key | Required | Description |
|-----|----------|-------------|
| `tenant_id` | Yes | Azure AD tenant ID |
| `client_id` | Yes | Service principal client ID |
| `client_secret` | Yes | Service principal client secret |
| `subscription_id` | Yes | Azure subscription ID |
| `resource_group` | Yes | Resource group name |
| `location` | Yes | Azure region (e.g., `eastus`) |

#### Compute

| Key | Required | Description |
|-----|----------|-------------|
| `vm_size` | Yes | VM size. The value shown is an EXAMPLE (e.g., `Standard_B2s`) — providers retire VM sizes, so take yours from Azure's current catalogue. |
| `image` | Yes | VM image reference (publisher:offer:sku:version) |
| `admin_username` | Yes | VM admin username |
| `ssh_public_key` | Yes | SSH public key for VM access |
| `vnet_subnet_id` | Yes | Full ARM resource ID of the VNet subnet |
| `user_data` | No | Custom data for cloud-init |

#### Load Balancer

Uses Azure Load Balancer with backend address pools.

| Key | Required | Description |
|-----|----------|-------------|
| `load_balancer_name` | Yes | Azure Load Balancer name |
| `backend_pool_name` | Yes | Backend address pool name |
| `vnet_id` | Yes | VNet resource ID for backend pool membership |

#### Discovery

Uses Azure Resource Graph queries. VMs with tag `aether-cluster=<cluster_name>` in the configured resource group are discovered as peers.

| Key | Required | Description |
|-----|----------|-------------|
| `cluster_name` | Yes | Tag value for cluster membership |
| `poll_interval_ms` | No | Discovery poll interval in ms |

#### Secrets

Uses Azure Key Vault. The secret path format is `vaultName/secretName` -- the vault name and secret name are extracted from the path.

#### Full Example

```toml
[cloud]
provider = "azure"

[cloud.credentials]
tenant_id = "${env:AZURE_TENANT_ID}"
client_id = "${env:AZURE_CLIENT_ID}"
client_secret = "${env:AZURE_CLIENT_SECRET}"
subscription_id = "${env:AZURE_SUBSCRIPTION_ID}"
resource_group = "aether-rg"
# EXAMPLE region — the region decides where your data resides; choose it deliberately.
location = "eastus"

[cloud.compute]
# EXAMPLE instance type — providers retire types; check your provider's current catalogue.
vm_size = "Standard_B2s"
image = "Canonical:0001-com-ubuntu-server-jammy:24_04-lts:latest"
admin_username = "aether"
ssh_public_key = "${env:SSH_PUBLIC_KEY}"
vnet_subnet_id = "/subscriptions/xxx/resourceGroups/aether-rg/providers/Microsoft.Network/virtualNetworks/aether-vnet/subnets/default"
user_data = "#!/bin/bash\napt-get install -y openjdk-21-jre"

[cloud.load_balancer]
load_balancer_name = "aether-lb"
backend_pool_name = "aether-backend"
vnet_id = "/subscriptions/xxx/resourceGroups/aether-rg/providers/Microsoft.Network/virtualNetworks/aether-vnet"

[cloud.discovery]
cluster_name = "production"
poll_interval_ms = "15000"
```

## Features

### Auto-Heal

The leader monitors cluster size and automatically provisions replacement nodes when a deficit is detected. The `ComputeProvider` facet handles instance creation with proper tagging, network configuration, and user data injection. The `NodeLifecycleManager` uses tag-based server lookup for instance termination.

> **Terminal-removal invariant — disable runtime auto-restart.** A failed node's NodeId is
> terminally removed and never re-admitted; auto-heal mints a brand-new replacement with a new
> ULID NodeId on a fresh instance. Provider user-data/cloud-init therefore launches the node
> with auto-restart **disabled** (`docker run --restart no`, systemd `Restart=no`). Do not
> configure instance- or container-level auto-restart for aether-node — reviving a crashed node
> under the same identity resurrects a terminally-removed NodeId and corrupts membership. See
> [`../operators/deployment-recovery.md`](../operators/deployment-recovery.md).

### Peer Discovery

Tag/label-based discovery replaces static peer lists in cloud deployments. Each provider queries its respective API (Hetzner labels, AWS EC2 tags, GCP instance labels, Azure Resource Graph tags) to find instances tagged with the configured `cluster_name`. The discovery provider polls at the configured interval and automatically registers/deregisters peers.

Configure via `[cloud.discovery]`:
```toml
[cloud.discovery]
cluster_name = "production"
poll_interval_ms = "15000"
```

### Load Balancer Integration

When `[cloud.load_balancer]` is configured, Aether automatically manages load balancer membership:

- **Registration** -- nodes are added to the load balancer target/backend pool on join
- **Deregistration** -- nodes are removed from the pool on departure
- **Reconciliation** -- on leader change, the new leader reconciles LB state
- **State query** -- `loadBalancerInfo()` returns current LB targets and health

Each provider uses its native LB mechanism:
- Hetzner: Load Balancer target management
- AWS: ELBv2 target group registration (with drain support via `deregisterWithDrain`)
- GCP: Network Endpoint Group endpoint management
- Azure: Backend address pool membership via ARM API

### Secrets Resolution

Config values using `${secrets:path}` syntax are resolved at startup via the provider's secrets backend.

| Provider | Backend | Path Format |
|----------|---------|-------------|
| Hetzner | Environment variables | `${secrets:key}` resolves `AETHER_SECRET_KEY` |
| AWS | AWS Secrets Manager | `${secrets:secret-name}` |
| GCP | GCP Secret Manager | `${secrets:secret-name}` |
| Azure | Azure Key Vault | `${secrets:vaultName/secretName}` |

The `CachingSecretsProvider` wraps all secrets backends with an in-memory TTL cache (configurable, evicts expired entries on access) to avoid repeated API calls for frequently accessed secrets.

### CDM Terminate-on-Drain

After a graceful drain completes (all slices evicted respecting disruption budgets), the CDM terminates the underlying cloud instance via the `ComputeProvider`. The node is identified by its `aether-node-id` tag/label. This prevents billing for drained VMs that are no longer serving traffic.

## Architecture

### ServiceLoader SPI

Each provider module contains a `META-INF/services/org.pragmatica.aether.environment.EnvironmentIntegrationFactory` file pointing to its factory class. At startup, `Main.resolveEnvironment` reads the `[cloud]` config (`AetherConfig::cloud`), calls `EnvironmentIntegrationFactory.createFromConfig(cloudConfig)`, which uses ServiceLoader to find the factory matching the configured provider name.

### Faceted Design

`EnvironmentIntegration` exposes four optional facets via `Option<T>`:

- `compute()` -- `ComputeProvider` for instance lifecycle
- `secrets()` -- `SecretsProvider` for secret resolution
- `loadBalancer()` -- `LoadBalancerProvider` for LB target management
- `discovery()` -- `DiscoveryProvider` for peer discovery

Each provider returns only the facets it supports. The rest of Aether checks for facet presence before using cloud features, so partial implementations work correctly.

### CloudConfig

The generic `CloudConfig` record holds provider name plus six string maps (`credentials`, `compute`, `loadBalancer`, `discovery`, `secrets`, `security`). Each factory knows how to interpret its provider-specific keys from these maps. This keeps the config layer provider-agnostic.
