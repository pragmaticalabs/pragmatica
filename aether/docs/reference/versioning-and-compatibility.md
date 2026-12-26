# Versioning & Compatibility

This page is the map across the versioning surfaces Aether actually has, and the policy for each. Four surfaces get confused with
each other because they all use the word "version"; they are independent by design:

| Surface | What it versions | Status |
|---|---|---|
| Product release (`1.0.0-rcN`) | The whole codebase, as a release artifact | rc series, pre-GA; SemVer committed from GA (#321) |
| Envelope format (`ENVELOPE_FORMAT_VERSION`) | Slice-processor generated-code structure | Built, frozen at `1000` until GA |
| Slice HTTP API versions (`v1`, `v2`, ...) (#198) | An individual slice's own routes | Built |
| Management HTTP API (`/api/v1/...`) (#300) | The cluster's control-plane routes | Prefix scheme built (Commit 1, 2026-08-28); stream-route consolidation still in flight |

Node-to-node wire-protocol version skew is discussed separately below: mixed builds are not supported
before GA — see "Node version skew and upgrades."

## Product release versioning

Aether is pre-GA (`1.0.0-rcN`; the root `pom.xml` carries the current version) with one active release line
[mechanism: `CHANGELOG.md`, current branch]. **Aether commits to semantic versioning for the
product release from GA (`v1.0.0`) onward** [owner ruling 2026-08-28, #321]: minor releases
(`1.x.0`) are additive only — no removed or renamed public surface, no breaking behavior change;
breaking changes are reserved for major releases (`2.0.0`, ...). This governs the "Product
release" row in the table above. It is a separate axis from, and does not itself change, the
management API's own version axis (`/api/v1`, `/api/v2`, ...): that surface keeps its own
additive/breaking rules independently, per
[`../specs/management-api-versioning-spec.md`](../specs/management-api-versioning-spec.md) §2.6 —
an additive management-API change never mints a new API version, and an API major bump is not
*required* to coincide with a product major (though in practice a `v2` would normally coincide
with one).

**Pre-GA, this commitment does not apply.** Every rc may still break compatibility with the
previous one until GA ships — treat every `1.0.0-rcN` that way until the product
version itself reaches `1.0.0`.

### Which releases receive fixes

Only the latest minor release receives fixes. When a new minor release ships, the previous one gets none.
There is no backport or long-term-support line.

Separately, what *is* an explicit, recorded policy — scoped to the management API surface only,
and still in Draft — is a **pre-GA no-backward-compatibility stance**: "pre-GA, a rename is free
(no-compat policy)" [mechanism: `aether/docs/specs/management-api-versioning-spec.md` §1, §2.3].
Do not read that as a blanket statement about every surface in the codebase (the envelope format,
for instance, already carries an explicit accept-set across rc's — see below); it is that one
Draft spec's stated design principle for its own surface, and it does not conflict with the
product-level SemVer commitment above — both apply pre-GA, to different axes.

For the authoritative statement of what "pre-GA" means for production-readiness (not a versioning
question, a scope one), see [`known-limitations.md`](known-limitations.md#release-maturity--rc-series-toward-ga)
— GA is gated on the scale-validation epic (#365), not a calendar date.

## Envelope format versioning (slice/runtime compatibility)

This is the one compatibility check on the slice-loading path of a rolling upgrade or a mixed-rc-version
cluster today: the slice-processor stamps every generated slice with an integer `ENVELOPE_FORMAT_VERSION`,
and the runtime checks it against an accept-set (`SliceManifest.SUPPORTED_ENVELOPE_VERSIONS`)
before loading a slice [mechanism: `aether/slice/.../SliceManifest.java`,
`checkEnvelopeCompatibility()`]. It versions the generated-code *structure* (factory signatures,
dependency-wiring protocol), not the release version, and only changes when that structure
changes — most releases ship no bump at all.

**Frozen at `1000` until GA** (owner ruling 2026-07-18, #386): pre-GA structural changes to the
generated code ride without a version bump, because the rc series is rebuild-together and the
stamp is treated as a membership-checked compatibility gate, not a structural dispatch. Full
version history, the bump/no-bump rules, and the file-level mechanism are the single source of
truth at [`../contributors/envelope-versioning.md`](../contributors/envelope-versioning.md) — this
page doesn't duplicate that table.

## HTTP API versioning — two independent surfaces

### Slice-facing API versions (#198) — built

A slice can expose multiple versions of its own routes side by side (`v1`, `v2`, ...), selected by
URL path (default) or by request header, with `deprecated`/`sunset` metadata per version that adds
`Deprecation`/`Sunset` response headers a client can observe
[mechanism: `aether/docs/slice-developers/api-versioning-and-media-types.md`; `ApiVersioningDetection`
enum, `aether/aether-config/.../config/ApiVersioningDetection.java`]. This is per-slice and
independent of both the product version and the management API below.

### Management (control-plane) API versioning (#300) — prefix scheme built, rest still landing

The `/api/v1` path-prefix scheme from `aether/docs/specs/management-api-versioning-spec.md` §2.1 is
now built (Commit 1, 2026-08-28): `ManagementRoute`'s canonical constructor prepends the
`API_BASE = "/api/v1"` constant at one site, so every route declared with a plain-string suffix
mounts under `/api/v1/...` [mechanism: `aether/aether-management-api/.../route/ManagementRoute.java`].
The §2.2 carve-outs — health probes (`/health/live`, `/health/ready`) and the artifact-repository
routes (`/repository/**`) — opt out via the enum's distinct `raw(...)` constructor and stay
unversioned, matching the spec's stated design. RBAC, the security-guard layer, the CLI, and the
test consumers were synced to the new prefix in the same change.

**Not yet exercised:** the spec's post-GA dual-serve window (§2.6 — v_{n-1} served in parallel for
≥1 minor release once a `v2` is minted) and the `Deprecation`/`Sunset` header mechanism it depends on
have nothing to exercise them yet, since `/api/v1` is still the only version that has ever existed;
pre-GA the spec's stance is hard-cutover (§2.3), which is what this landing was. Treat the
dual-serve/deprecation machinery as design intent until a `v2` actually ships.

**Also not yet landed:** the spec's stream-surface consolidation (§3.2–§3.3 — folding the stream and
stream-namespace routes into a single catalog) is a separate, still in-flight piece of the same
effort; this page does not describe it until it lands.

## Node version skew and upgrades

**Before GA, never run old and new nodes in one cluster. Stop every node, then start every node.**
No compatibility between builds is promised, and the software does not catch every mix.

What the code checks:

- Each node's handshake (`Hello`) carries a label with its **wire generation**, an integer compiled into the binary
  [mechanism: `JoinGenerationGuard`].
- A starting node compares its own generation with that of every core member it has handshaken with. If one is
  lower, or has no readable label (counted as generation 1), the starting node refuses to start consensus and
  logs `Refusing to join: ...` [verified: `JoinGenerationGuardTest`].
- It waits up to 10 seconds for core members to handshake. A member that has not handshaken by then is not
  judged.
- **Only the newer node is protected.** An older node does not refuse a newer cluster.
- **The generation is held constant until GA**, and wire changes land without raising it. Two release candidates
  with the same generation are **not told apart**, even if they cannot decode each other's records.

### How to upgrade before GA

1. Configure `[backup]` with a `remote` and check that it is pushing. Consensus state is in memory, so stopping
   every node loses whatever the backup does not hold. Read
   [Restarting a whole cluster](../operators/runbooks/backup-recovery.md#restarting-a-whole-cluster--a-regular-start-then-the-restore)
   for what a restart does not bring back, including stream records.
2. Read the upgrade notes below. Some releases cannot restore an older backup
   ([Backups across releases](../operators/runbooks/backup-recovery.md#backups-across-releases)).
3. Stop **every** node.
4. Install the new version and start the cluster with it.

`aether cluster upgrade` replaces nodes one at a time, so old and new nodes share the cluster while it runs.
Do not use it between different builds before GA. See the [Rolling Upgrade guide](../guides/rolling-upgrade.md).

### Upgrade note: flag day for consumer cursors (#1961, PR-5a)

Crossing this release is a flag day for stream consumer cursors: the
> advance-only cursor-checkpoint arm lives in the consensus applier, so it holds only when every node runs a build that has
> it. While any node runs an older build, that node's applier can admit a late lower checkpoint that upgraded nodes refuse,
> so the cursor can regress (the pre-fix #1961 behaviour) and replicas' KV values for it can differ until the next advancing
> commit. The consequence is at most redelivery (at-least-once). Do not run mixed builds: stop every node, then start
> every node.

### Upgrade note: rc4 backups are not restorable into rc5 (#3310)

A cluster running rc4 cannot be carried to rc5 by restoring its backup: a backup written by rc4 does not decode in rc5 (the stream
configuration and auto-heal records changed layout, and rc5 has no legacy decoders; pre-GA, no users to migrate). An rc5 cluster started over
an rc4 backup under `restore = "auto"` stays in `backup-restore-blocked`; start it with `[backup] restore = "fresh"` instead. See
[Backups across releases](../operators/runbooks/backup-recovery.md#backups-across-releases).

### Upgrade note: no rollback past the content-store trusted-ref change (#2263)

**Rolling a node back to a binary from before #2263 is unsupported.** Upgrading is safe: names written before it stay
readable, and move to the new layout when they are next written. The way back is not:

- After the upgrade, the content store writes every name under a trusted ref (`|` + name), and retires the bare ref of
  any name it rewrites or deletes.
- **Back to a build that has the `format=2` snapshot encoding (#2257) but not #2263:** the snapshot
  restores, but that binary looks names up under their bare refs. Every name written since the upgrade is invisible
  to it (reads answer "not found"), and a name rewritten since the upgrade has lost its bare ref. The trusted refs and
  their blocks stay in the snapshot. If the node later rolls forward again, the trusted refs come back, and they shadow
  anything the older binary wrote under the same names in between.
- **Back to a build from before #2257:** #2257's own note applies. That binary cannot read a `format=2` snapshot, so it
  falls back to an older retained snapshot that validates, and refuses to boot (`NothingRestorable`) when none does.

**Which path triggers it.** The hazard needs an older binary to boot over a content snapshot directory that a newer
binary has written:
- **A node restarted in place on the older binary** (same storage paths) is affected.
- **A replacement node** started by `aether cluster upgrade --version <older>` ([`../guides/rolling-upgrade.md`](../guides/rolling-upgrade.md))
  is affected only if its storage resolves to the same directory. The content snapshot path is
  `<artifacts path>/../content/snapshots` and carries no node-id segment, so nodes that share one host mount share it.
  [mechanism: `StorageFactory`, the `content` path derivation]
- A replacement node on fresh storage reads no such snapshot and is not affected by this note. Whether replacement
  nodes reuse the retiring node's storage in a given deployment is a property of that deployment.
  [unverified: not traced per deployment target]

Pre-GA, this is a decision, not an oversight: a downgrade across this change is not supported.
[mechanism: the pre-#2263 `DefaultContentStore.get` resolves the bare name only; `DefaultSnapshotManager.parseSnapshotContent`
dispatches on `format`; `nothingRestored` and `StorageFactory.restoreAndSignalReady` refuse the boot]

### Upgrade note: applying a cluster configuration needs an ADMIN key

`POST /api/v1/cluster/config`, and `aether cluster apply` which calls it, need a key with `authorization_role = "ADMIN"`.
An `OPERATOR` key was enough before; it is now refused with HTTP 403, also with `--dry-run`. Before upgrading, give
every script or pipeline that applies a cluster configuration an `ADMIN` key. No other route changes its minimum role
[mechanism: `ManagementRoutePermissions`].

### Upgrade note: the configuration text needs an ADMIN key

`GET /api/v1/cluster/config` no longer returns `tomlContent`. The text is answered by `GET /api/v1/cluster/config/text`,
which needs a key with `authorization_role = "ADMIN"`, and `aether cluster export` calls that route. Before upgrading,
give every script that exports the configuration an `ADMIN` key, and use a CLI of the same version as the cluster:
an older CLI prints an empty text, a newer CLI gets HTTP 404 from an older cluster [mechanism: `ClusterExportCommand`,
`ManagementRoutePermissions`].

### Upgrade note: reading slice configuration values needs an ADMIN key

`GET /api/v1/slices/config/{id}`, and `aether slices config` which calls it, need a key with
`authorization_role = "ADMIN"`. A `VIEWER` or `OPERATOR` key was enough before; it is now refused with HTTP 403
[mechanism: `ManagementRoutePermissions`].

### Upgrade note: a removed core stops after a healed network split

When a network split lasts long enough for the majority to remove a core, that core now stops with exit code 78 after the
network heals. Before, it could keep running outside the cluster for an unlimited time, and writes sent through it timed out.
If auto-heal is off, start a new node under a new node-id for each core that stopped this way; the old node-id is not
accepted again [mechanism: `SwimProtocol.refuseDeparted`].

## Reference material

- [`../contributors/envelope-versioning.md`](../contributors/envelope-versioning.md) — envelope
  format version history and the bump/no-bump rules.
- [`../slice-developers/api-versioning-and-media-types.md`](../slice-developers/api-versioning-and-media-types.md) —
  slice-facing API versioning and the deprecation lifecycle.
- [`../specs/management-api-versioning-spec.md`](../specs/management-api-versioning-spec.md) —
  Draft design for management-API versioning; not yet implemented.
- [`../guides/rolling-upgrade.md`](../guides/rolling-upgrade.md) — the operational rolling-upgrade
  procedure.
- [`known-limitations.md`](known-limitations.md) — the single source of truth for Aether's current
  scope; this page defers to it rather than restating release-maturity boundaries.
- [`../../../SECURITY.md`](../../../SECURITY.md) — trust model and default security posture.
