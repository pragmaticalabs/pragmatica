# Security Policy

This repository contains two things with different security shapes: **Pragmatica Core** (an
in-process functional-programming library — `Result<T>`/`Option<T>`/`Promise<T>` — with no network
surface or trust boundary of its own) and **Aether** (a distributed application runtime with real
nodes, real network traffic, and a real trust model). Everything below the "Reporting" section is
about Aether; a memory-safety or logic bug in Core is reportable the same way, it just has no trust
model to describe.

## Reporting a Vulnerability

Please use [GitHub's private vulnerability reporting](https://docs.github.com/en/code-security/security-advisories/guidance-on-reporting-and-writing/privately-reporting-a-security-vulnerability)
for this repository (repository **Security** tab → **Report a vulnerability**) rather than a public
issue. This opens a private advisory visible only to maintainers until a fix is ready.

Do not open a public GitHub issue for a suspected vulnerability, and do not include exploit details
in a public PR.

## Supported Versions

Aether is pre-GA (`1.0.0-rc5` at this writing). There is currently one active release line — the
latest release candidate. Only the latest minor release receives fixes; when a new minor ships, the previous one
gets none. See
[`aether/docs/reference/versioning-and-compatibility.md`](aether/docs/reference/versioning-and-compatibility.md)
for versioning and for upgrades.

## Aether's Trust Model

### The single-trust-domain assumption

**Aether assumes every node in a cluster, and every slice deployed to it, belongs to one
application and is not mutually hostile.** [design intent — unverified] There is no per-tenant or
per-slice sandboxing against a *deliberately malicious* deployer. If you need to run mutually
untrusting workloads, run them in **separate clusters**, not as separate slices in one cluster.

Two consequences follow directly:

- **All nodes in a cluster trust each other completely.** Any node that can complete the join
  handshake is a full member — able to reach every slice, every KV key, and (if storage encryption
  is enabled) every data key in that cluster. There is currently no per-node revocation short of
  removing the node and rotating the shared secret. For the gossip layer specifically there is one
  in-place mitigation, `aether cluster rotate-gossip-key` (`POST /api/v1/cluster/gossip-key/rotate`,
  ADMIN), which pushes a fresh, non-derived gossip key through consensus without a restart (#683).
  Three facts about it, accepted and stated:
  - **The key material lives in the consensus log and its snapshots, readable by any KV reader** —
    accepted by the §5.8 delivery design because a per-node out-of-band channel would need a second
    trust root, and every KV reader is already a full member.
  - **After the first rotation the `cluster_secret`-derived daily key is permanently superseded on
    that cluster.** The delivered key is what every node encrypts under from then on. The first
    rotation carries NO decrypt overlap (there is no prior record to carry), so boot-key ciphertext
    is rejected from the moment it lands; subsequent rotations carry the previous key.
  - **A node that boots after a rotation is out of step with the cluster's gossip for a short
    window, and the seeds say so (#1200).** Its key is derived from `cluster_secret`, which the
    rotated cluster no longer accepts, so its SWIM datagrams are dropped and it cannot decrypt the
    cluster's. This does not strand it, because the node does not wait for SWIM to find the cluster:
    it dials the cores it was configured with (its `--peers`, set from `AETHER_PEERS` for every node
    the leader mints) itself. A core that has no installed configuration and no connection to any
    configured core after 2 seconds initiates that dial regardless of the single-dialer order
    (`MembershipAssembly.bootstrapInitiator`), and its dial targets come from two redundant feeds,
    the configured topology and SWIM seeding, neither of which needs a datagram to decrypt. It forms
    quorum, syncs, and the replay of the rotation record gives it the cluster key; SWIM then works.
    Measured on an in-JVM cluster (`EmberGossipKeyRotatedJoinTest`): the replacement's gossip was
    rejected for about a second and it was SWIM-present within seconds; the pin goes red when both
    target feeds, or the initiator rule, are removed. **Not measured on a multi-host cluster.** An
    earlier version of this text, and of the comment in `AetherNode`, called this an unrecoverable
    deadlock, and a later one named SWIM seeding as the mechanism; both were wrong.

    What an operator sees:
    - On the SEED nodes, the operator event `gossip-key-unknown-from-peer` (WARNING, once per sender
      address until it recovers, never a key; at most 16 new senders per minute, the rest summarised
      by one `gossip-key-unknown-senders-suppressed` event; the subject is the sender's `ip:port`) when a datagram arrives under a key id they do not hold, and the recovery
      `gossip-key-peer-decrypted` when that sender's gossip next decrypts. The per-datagram
      `Failed to decrypt gossip from <address>` WARN remains. Source addresses are spoofable, so the
      address in the event is a lead, not proof. An event that is not followed by its recovery means
      the sender never caught up.
    - A **restarted existing member** refuses to boot with a `FATAL` line naming gossip-key
      divergence (#683) when it sees gossip under a key id it does not hold.
    - A node whose peer list names no reachable core cannot join, rotated or not. Auto-heal and
      scale-up always give a node the live members (the leader refuses to provision with none).

    **The limit of rotation (#2474).** Gossip-key rotation replaces the SWIM encryption key. It does
    not change what admits a node: QUIC peers authenticate with mutual TLS whose certificate
    authority is derived from `cluster_secret` (`SelfSignedCertificateProvider`, `TlsConfig`,
    `QuicTlsProvider`). A node holding `cluster_secret` is admitted to consensus and receives the
    current gossip key by replaying the rotation record. Rotation therefore protects gossip
    confidentiality against a leaked GOSSIP KEY only; after a `cluster_secret` leak it changes nothing
    about who can join or read cluster state. Rotating the secret and CA in a running cluster comes
    after 1.0 (#2474); until then see [Recovery after a `cluster_secret` leak](#recovery-after-a-cluster_secret-leak).

    **Exposure introduced by the boot refusal, stated as capability.** The refusal counts
    same-key-id-consecutive undecryptable datagrams, and an unencrypted datagram is **not**
    distinguishable from a rotated peer's by that signal alone — anything at least as long as the
    16-byte header has its first four bytes read as a key id. So an attacker who can send UDP to a
    node's cluster UDP port (SWIM shares it with QUIC), while that node has gone a full minute without decrypting a single gossip
    datagram, can end that node's process. This needs **no privileged position**: the SWIM listener
    decrypts datagrams from any sender with no source check, and the default firewall preset opens
    the cluster UDP port (QUIC and SWIM) to `0.0.0.0/0`, so the packets are off-path and spoofable, and a restart supervisor will
    crash-loop the node.

    Two bounds contain it, and they are not equally load-bearing — **the first is the protection, the
    second only bounds what the first has not yet covered:**
    - **A node that has decrypted even once is immune, permanently.** One successful decrypt latches
      the check off for the life of the process, so no volume of later traffic can reach it —
      measured at 500 junk packets after a single successful decrypt, no effect. A healthy node in a
      healthy cluster decrypts within seconds of SWIM starting. **This, not the arming delay, is what
      keeps running nodes safe.**
    - **The arming delay only bounds the pre-decrypt interval, and it costs an attacker patience
      rather than bandwidth.** It removes the instant kill — before it, eight packets sufficed — but
      it does not make the attack expensive: **a one-packet-per-second stream that merely crosses the
      60-second boundary trips the gate at 68 packets, needing no knowledge of when the node booted.**
      The exposed population is therefore nodes that have not yet decrypted anything, for a bounded
      interval, at a price measured in seconds of waiting.

    **Do not "harden" this by lengthening the arming delay.** That widens the pre-decrypt interval,
    which is the only interval that was ever exposed; it makes the exposure worse, not better.

    **Both bounds are CHOSEN, not measured.** 60 seconds is intended to clear a healthy node's
    first-decrypt latency — expected to be seconds after SWIM starts, itself unmeasured — by roughly
    an order of magnitude, so a spurious refusal needs a node that is genuinely not communicating.
    10 minutes is intended to clear, by a similar margin, the time a restarted member takes to
    accumulate the threshold once its peers begin probing it, while still ending the interval in
    which the process can be killed. Neither number was derived from a measured distribution; both
    margins were chosen deliberately wide, and **whether the behaviour is sensitive to either is
    unknown until those distributions are measured** (#1208).

    Do not read the pre-existing alternatives as making this free: dropping traffic requires being
    on-path and flooding requires sustained bandwidth, whereas this requires a handful of spoofable
    packets aimed at a node in a state an attacker can wait for. It is a remote-input-triggered
    process exit that did not exist before #683.
- **The runtime/slice boundary is an accident boundary, not a security sandbox.** Each slice loads
  in its own `SliceClassLoader` [mechanism: `aether/slice/src/main/java/org/pragmatica/aether/slice/SliceClassLoader.java`],
  which isolates classpaths across slices/versions. This is **not** a hardened security boundary:
  the codebase does not currently use JPMS module encapsulation anywhere in the runtime (no
  `module-info.java` exists in `aether/`), so a slice that obtains a reference to a runtime object
  can use reflection against it like any other in-process Java code. Treat "a slice can't see the
  runtime's secrets" as a design goal under active work, not a guarantee you can currently rely on
  against a malicious slice author [design intent — unverified]. `Unsafe`, JNI, and deserialization
  gadgets are not defended against at all, by design — this is not a hard sandbox against
  intentionally malicious bytecode, on any Java runtime.

### What Aether actually defends against today

Given the above, the realistic threat this version defends against is **an untrusted network, not
an untrusted slice**: someone who can reach your cluster's ports but does not hold your
`cluster_secret` or a valid API key.

| Surface | Mechanism | Evidence |
|---|---|---|
| Node-to-node TCP (consensus, invocation, DHT) | mutual TLS, certs derived from a shared `cluster_secret` via HKDF | [mechanism: `aether/docs/operators/tls-certificates.md`; `SelfSignedCertificateProvider`] |
| SWIM gossip (UDP), self-signed certificate provider (the default; no cloud secret-store provider) | AES-256-GCM under a key HKDF-derived from `cluster_secret` and the current calendar day, re-derived on day change for the life of the process; datagrams under the previous and next UTC day's keys are accepted, so nodes whose clocks differ by less than a day at a UTC-day boundary decrypt each other regardless of uptime (#256, #1164, #1415). The day label is the UTC day of the clock's instant, whatever the host's time zone | [mechanism: `SelfSignedCertificateProvider.keysForToday` derives; `SwimGossipEncryptors.ProviderKeyedGossipEncryptor` follows it; `AesGcmGossipEncryptor` encrypts — per `aether/docs/architecture/10-security.md`] |
| SWIM gossip (UDP), AWS / GCP / Azure environments with a cloud certificate provider | AES-256-GCM under ONE static key that the node reads once from the cloud secret store at startup (`<prefix>/gossip-key` and `<prefix>/gossip-key-id` on AWS and GCP, `<prefix>-gossip-key` and `<prefix>-gossip-key-id` on Azure). **There is no daily rotation on these providers:** the key is not re-derived on day change, and no previous or next key is accepted (`previousGossipKey()` is empty). Changing it means replacing the secret-store entries; whether that takes effect without restarting every node was not checked [unverified]. `aether cluster rotate-gossip-key` (#683) is the in-place mechanism; whether it composes with a cloud certificate provider was not checked [unverified] | [mechanism: `CloudCertificateProvider` (AWS and GCP delegate to it) and `AzureCertificateProvider`: `currentGossipKey` returns the loaded key, `previousGossipKey` returns none] |
| Management API | API-key authentication + role-based authorization (ADMIN / OPERATOR / VIEWER) | [mechanism: see "Default posture" below] |
| Cluster secret at rest (file) | `aether.toml` and the CLI's persisted `api-key` file are written `chmod 600` | [mechanism: `aether/cli/.../cluster/SecureFiles.java` — `writeSecure`/`restrictToOwner`, owner-read/write only, POSIX systems] |

All five of these authenticate **the transport or the caller**, not the slice code running behind
it. None of them isolates one slice's data from another slice in the same cluster (see above).

### Default security posture (management API)

As of a hardening fix tracked under **#290**, a node with no explicit `security_mode` configured
runs in **`API_KEY`** mode, not open access — the management plane requires a
credential by default [mechanism: `aether/aether-config/src/main/java/org/pragmatica/aether/config/ConfigLoader.java`,
`populateAppHttpConfig`: `explicitMode.or(SecurityMode.API_KEY)`]. If you provisioned no API key
yourself, the first elected leader generates one random `ADMIN` key on first startup and prints it
**once**, prominently, to its log and stdout [mechanism: `aether/node/src/main/java/org/pragmatica/aether/node/BootstrapAdminKeyRegistrar.java`].
Capture that key — it is not retrievable afterward except by rotating it via `aether cluster rotate-key` or `/api/v1/cluster/keys`.

An operator can still explicitly set `security_mode = "none"` in `aether.toml` to disable
authentication entirely (an explicit setting wins over the default, with the `enabled = false` exception below) — appropriate only for a
single-node local/dev instance, never for anything reachable over an untrusted network.

The Management API can take its own mode (#962): an optional `[management] security_mode` (`"api-key"` or
`"none"`) decides whether the management plane authenticates; when it is absent the plane inherits
`[app-http] security_mode`. A value the plane cannot honour (`jwt`, or any unrecognised value) is refused at load, naming the key, the value and the allowed values; it is never rewritten to another mode.

The same default holds for the in-process config builders (`AppHttpConfig.appHttpConfig()` and
friends) since #665: with no `SecurityMode` named they yield `API_KEY`, and with no key configured
that is fail-closed — the cluster bootstrap admin key is the only credential accepted. `Main`'s
fallback when `[app-http]` is absent or disabled uses the same builder, so a node with no app-HTTP
section now has the same fail-closed posture for its Management API as an `aether.toml` with no
`security_mode`. **This is a behaviour change for such nodes, not a wording change:** before #665
that fallback yielded `NONE`, and under `NONE` the management server dispatches every request
without consulting any validator [mechanism: `ManagementServerImpl.handleRequest` gates on
`securityEnabled`; the #573 `denyUnlessPublicValidator` installed for that arm was never reached], so the
Management API, forwarded requests, websockets and unauthenticated artifact `PUT`
(`MavenProtocolRoutes.admitPush` → `SECURITY_DISABLED`) were all open. A node upgraded across #665
with no `[app-http]` section (or `enabled = false`) refuses those requests until the cluster
bootstrap admin key is presented; present that key, or declare `[app-http]` with the mode you
mean. Note the one case where an explicit setting does NOT win: `[app-http] enabled = false` with an
explicit `security_mode = "none"` is discarded whole by `Main`'s fallback (one flag governs two
planes — #573) and the fail-closed default applies; an explicit `[management] security_mode` is not part of that flag and is kept (#962). The only way
to `NONE` without naming the mode is
`AppHttpConfig.insecureAppHttpConfig(port)`, and its name is the opt-in: Ember passes `NONE`
explicitly (`EmberCluster.withAppHttpSecurity` overrides it, which is how Forge authenticates), and
unit tests that need an open listener call the insecure builder by name. Those harnesses are not
meant to be exposed to a network.

**To configure roles**, give each API key an `authorization_role` (default `VIEWER` if omitted):

```toml
[app-http.api-keys."your-api-key-value"]
name              = "ci-deploy"
authorization_role = "OPERATOR"   # ADMIN | OPERATOR | VIEWER
```

`ADMIN` has full access including configuration changes; `OPERATOR` can deploy/scale/update but not
change configuration; `VIEWER` is read-only. Keys can also be supplied via the `AETHER_API_KEYS`
environment variable at startup.

### `cluster_secret` hygiene

`cluster_secret` seeds the cluster's derived CA (mTLS) and, per the on-disk file, is chmod-600'd
when written by the CLI. The `aether cluster scaffold` compose template
(`DockerComposeTemplate.java`) and the shipped reference file (`aether/docker/docker-compose.yml`)
both emit `AETHER_CLUSTER_SECRET` as a `${AETHER_CLUSTER_SECRET:?...}` shell-substitution
reference, never a literal [mechanism: `DockerComposeTemplate.appendCommon`] — the generated
compose file itself carries no secret value, so a copy of it in git, in a backup, or on disk is not
secret-bearing on its own (#684, distinct from #287, which closed only the on-disk `aether.toml`
permission hygiene — chmod 600, via `SecureFiles.writeSecure`/`restrictToOwner`. A related exposure
of the same secret named in #287's own discussion — `docker run -e AETHER_CLUSTER_SECRET=...` and
inline-JVM-env-on-the-SSH-command-line, on live bootstrap/redeploy paths in
`BootstrapPhaseDeploy.java` — was closed by #828, see the next subsection; it is a distinct
code path from the generated-file vector #684 closes). The `DockerComposeGenerator`
class, which used to bake a literal `AETHER_CLUSTER_SECRET: "<value>"` into a separate,
never-wired code path, has been deleted rather than fixed — it had zero production callers, so
patching it would not have closed anything a real deployment used.

### How the cluster secret reaches a node (#828)

The node reads its secret from the file named by `AETHER_CLUSTER_SECRET_FILE`, and its API keys from `AETHER_API_KEYS_FILE` (any `${env:NAME}` in a node config likewise has a `NAME_FILE` form) (trailing line breaks
stripped). Setting both that variable and `AETHER_CLUSTER_SECRET` to *different* values is refused at start
(exit 65): the node cannot know which was meant. Setting both to the same value, or only one, is accepted.
Per launch path:

| Path | Process argv | Container env (`docker inspect`) | Log lines | At rest |
|---|---|---|---|---|
| CLI bootstrap / SSH source, container | no | no | no | scp'd 0600 to a staged path, installed 0400 owned by uid 1000 at `/opt/aether/config/cluster-secret`, bind-mounted read-only at `/run/secrets/aether-cluster-secret`; staged copy removed on every exit; installed file kept for the container's life |
| CLI bootstrap, JVM node | no | n/a | no | installed 0400 root at `/etc/aether/cluster-secret`; the unit's env file holds only the path |
| Cloud-init, container and JVM | no (`printf` is a shell builtin) | no | no | written under `umask 077`, same final paths and modes as above |
| Provider-minted replacement (`DockerComputeProvider`) | no | no | no | `docker create`, then the file is piped over stdin to `docker cp -` as a tar owned by uid 1000 mode 0400, then `docker start`; it lives in the container's own layer |
| Hand-written compose / `docker run -e AETHER_CLUSTER_SECRET=...` by an operator | operator's choice | **yes** | operator's choice | unchanged; prefer `AETHER_CLUSTER_SECRET_FILE` with a mounted file |

**Stated limits.** (1) Cloud-init user-data contains the secret in clear text. It is readable by the cloud
account holder through the provider's metadata/API and by processes on the VM through the metadata service
and `/var/lib/cloud`; no file mode on the node changes that. (2) The CLI-generated compose file (`aether cluster scaffold` / `DockerComposeTemplate`) still passes `AETHER_CLUSTER_SECRET` as a container environment variable, like a hand-written one. (3) For `CLOUD` sources the node's `aether.toml`
also carries `[tls] cluster_secret` (0600, uid 1000 since #287). (4) Operator-written compose and `docker run -e` keep the env-var form, and so show in `docker inspect`, unless the operator adopts `NAME_FILE`. (5) `AETHER_BACKUP_REMOTE` (a git remote path or URL) is forwarded to provider-minted nodes as `-e`; a URL with an embedded token would be on that argv and in `docker inspect`, so use a deploy key or a mounted path. (6) A `.staged` copy of a credential survives if the ssh session drops between the push and the launch line (removal is inside that line); the next launch overwrites and removes it. (7) The uid-1000 ownership of the bootstrap and cloud-init files inside a real container, and the JVM path under a real unit, are not exercised by the real-container check. (8) A bind-mounted secret file is re-resolved on every container start; removing the host
file makes a restart fail, loudly, because the mount is `--mount type=bind` (which errors on a missing source)
rather than `-v` (which would create a directory in its place).

**What this does not close.** Once `docker compose up` resolves the reference, the running
container's environment carries the actual secret value like any env-var-delivered secret, and
remains visible via `docker inspect` (or `/proc`) on any host that can reach the Docker socket.
This is unchanged by #684 and is inherent to env-var secret delivery generally, not specific to
Aether's compose path — treat any host that can run `docker inspect` against a cluster container as
able to read `cluster_secret`, and scope Docker socket access accordingly.

**Migrating a compose file generated before this fix.** A `docker-compose.yml` produced by
`aether cluster scaffold` before #684 has the literal value baked in under
`AETHER_CLUSTER_SECRET: "change-me-cluster-secret"` (or whatever you edited it to). To migrate:
note the actual secret value you are running with, `export AETHER_CLUSTER_SECRET=<that value>` in
the shell that runs `docker compose up` (or put it in a git-ignored `.env` file next to the compose
file), then either regenerate the file with `aether cluster scaffold` and reapply your local edits,
or hand-edit the `AETHER_CLUSTER_SECRET:` line to
`"${AETHER_CLUSTER_SECRET:?export AETHER_CLUSTER_SECRET before docker-compose up}"`. The
regenerated or hand-edited file carries no secret value of its own, but that does **not** make it
safe to commit outright — confirm every literal was replaced with the `${...}` reference form
first, and never commit the exported value itself. If the old file with the literal value was ever
committed or otherwise left where it could have been read, rotating `cluster_secret` is the only
way to invalidate that exposure; deleting the file does not undo a leak into git or shell history.

Separately: the daily-rotated gossip key of the self-signed provider (the first gossip row above; the AWS / GCP / Azure
providers hold one static secret-store key instead) is itself HKDF-derived from
`cluster_secret`, so rotating `cluster_secret` does not immediately revoke gossip decryption for
an attacker who captured it beforehand. To push independent gossip key material without a full
secret rotation/restart, use `aether cluster rotate-gossip-key` (see "All nodes in a cluster trust
each other completely" above), noting the limits stated there.

### Recovery after a `cluster_secret` leak

There is no in-place rotation of the secret or of the CA derived from it (#2474). The manual way out
is to replace the secret on every node at once. **The sequence as a whole is not tested.**

1. Treat cluster state as read, and possibly changed, by whoever held the secret.
2. Stop every node. The CA is derived from the secret, so a node holding the new secret and a node
   holding the old one cannot connect to each other: there is no node-by-node replacement.
3. Give every node the new secret, and replace any API key that node configuration or environment
   supplies.
4. Start the cluster as a whole-cluster restart. What that loses, and what the `[backup]` restore
   brings back, is described in
   [backup-recovery.md](aether/docs/operators/runbooks/backup-recovery.md#restarting-a-whole-cluster--a-regular-start-then-the-restore).
   A rotated gossip key is not in the backup, so gossip keys derive from the new secret.
5. The restore brings API keys back with the rest of the state, including the bootstrap admin key and
   any key an intruder created. Treat every restored key as known to the intruder. While any
   `ADMIN` key record is restored, whatever its status, no new bootstrap admin key is registered. Create a new one with
   `aether cluster rotate-key --role ADMIN --key-id <old admin key>`, then revoke every other key you
   did not create yourself, the old bootstrap key first:
   `aether cluster revoke-key <keyId> --immediate` (`aether cluster list-keys --audit` shows them).
   `rotate-key` needs a valid `ADMIN` key. If every restored `ADMIN` record is revoked or expired there is none; follow
   [When no stored ADMIN key is valid](aether/docs/operators/runbooks/backup-recovery.md#when-no-stored-admin-key-is-valid).
6. If you cannot trust the restored state, do not restore it: start with an empty `[backup]` remote
   and redeploy from your own blueprints and configuration.

### Recognizing an untrusted-network deployment

Ask these questions before exposing a cluster beyond a private network:

1. **Is `security_mode` anything other than the default or `API_KEY`/`JWT`?** An explicit `"none"`
   means the management API has no authentication at all.
2. **Is `cluster_secret` reachable by anyone who shouldn't have full cluster membership?** Anyone
   who obtains it can mint a trusted node identity and join as a full peer — there is no
   per-node revocation short of rotating it. Check both the config file (should be `chmod 600`) and,
   if using Docker Compose, the compose file / `docker inspect` output (see above).
3. **Are the consensus/gossip/DHT ports (not just the management API port) reachable from an
   untrusted network?** mTLS protects node traffic in transit, but a node that completes the join
   handshake is fully trusted — network exposure of these ports is exposure of cluster membership,
   not just of an API.
4. **Are you running workloads from more than one trust owner in the same cluster?** Don't — see
   "single-trust-domain" above. Use separate clusters.

### Storage-at-rest encryption

Aether's storage layer has an AEAD block-encryption mechanism. Storage segments are written
**unencrypted** unless `[storage.encryption]` is configured, with keys resolved through the node's
`SecretsProvider` (see the
[Configuration reference](aether/docs/reference/configuration.md#storage-encryption-configuration)).
There is no plaintext-to-encrypted migration (see
[Known Limitations](aether/docs/reference/known-limitations.md)). Do not assume at-rest
encryption of cluster storage unless you have configured it and checked that your deployment boots
with a resolvable keyring.

## Reference material

- [`aether/docs/architecture/10-security.md`](aether/docs/architecture/10-security.md) — current
  mTLS/gossip/RBAC architecture with diagrams.
- [`aether/docs/operators/tls-certificates.md`](aether/docs/operators/tls-certificates.md) —
  operator guide to certificate configuration and troubleshooting.
- [`aether/docs/specs/security-subsystem-spec.md`](aether/docs/specs/security-subsystem-spec.md) —
  **Draft**, forward-looking design for identity-based (SPIFFE-style) node auth, envelope
  encryption, and unified secrets management. Describes target architecture, not current behavior;
  most of it is not yet built. Read this policy document, not that spec, for what is true today.
