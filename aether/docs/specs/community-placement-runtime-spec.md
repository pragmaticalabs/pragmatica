# Community placement, movement and capacity admission

Scope: normative target for runtime PR #1390; present-tense requirements do not assert that
`release-1.0.0-rc4` implements them. Baseline observations are explicitly labelled below.

This specification complements `hierarchical-cluster-contract-spec.md`. It defines the
core-authoritative implementation boundary; it does not delegate new actuation authority
to disconnected communities. Node roles remain immutable.

## Desired placement

A community is a stable coordination identity, independent of provider, account, region or
zone. A source selects a configured provider/account/region; a location additionally selects
an optional provider-observed zone. There is no limit on the number of zones.

```toml
[community.eu-shopping]
target_size = 20

[community.eu-shopping.placement.primary]
source = "eu-west"
zone = "west-a"
minimum = 5
weight = 2

[community.eu-shopping.placement.secondary]
source = "eu-central"
zone = "central-b"
minimum = 3
weight = 1
```

A target of zero intentionally represents an empty community and permits draining its final members.
Targets and minimums must be nonnegative; weights must be positive. Minimums sum to no more than
the target. Sources must declare workers. Explicit zones must belong to the source's
configured zone set. Duplicate locations, and unzoned locations overlapping a zoned
location of the same source, are rejected.

Minimums reserve the first slots. Remaining slots use weighted largest remainders with
source/zone lexical tie breaking. The result sums exactly to the community target.

A definitive provider capacity refusal installs leader-authorized availability evidence keyed
by community/source/zone, with canonical policy identity, resolved provider binding, refusal
time and bounded attempt count. Effective desired counts retain every hard minimum and
redistribute only discretionary slots among locations without matching refusal evidence.
Allocation and excess detection use the same effective counts, preventing immediate migration
back to an unavailable preference. If all locations are unavailable, configured counts remain
unsatisfied obligations; no capacity is invented. An unavailable minimum cannot be fulfilled
by another source. Existing workers are retained when unavailable locations prevent progress.

The refusal transition atomically completes only the failed create attempt and records its
availability evidence; it never removes the previous worker. This transition requires proof
that capacity accounting was released (or no reservation exists). Ambiguous effects remain
`CREATE_UNCERTAIN` with their original identity and reservation, without fallback.

After ordinary effective deficits are addressed, a due preferred-location deficit may receive
one recovery probe. The sole active community operation is its persisted exclusivity token.
The probe requires the same resolved source binding as the refusal and a fresh stable node
identity. Retry delay starts at 30 seconds, doubles, and caps at 10 minutes; attempt count caps
at 31. A successful create or verified inventory recovery clears matching refusal evidence
atomically with `AWAITING_READY`, then normal make-before-break movement restores preferences.
Refusals survive leader changes. Each refusal also retains its failed attempt's node identity.
Planning reads refusal records and their old capacity reservations from one committed snapshot;
those exact values are transaction witnesses. When resolved provider binding changes, old
refusal evidence becomes inapplicable only if its failed attempt's reservation is absent or
explicitly released with the original source/binding. A fresh attempt may then use the newly
resolved binding. Success clears the old evidence under the same proof; a new definitive
refusal replaces it. Active or uncertain operations remain subject to their original binding
and cannot use this completed-attempt rule to escape unresolved effects. Policy changes invalidate only evidence for the old policy;
they do not erase unresolved operations. UTC retry timestamps require the deployment clock
assumption; clock rollback delays probes rather than allowing earlier retries.

[limit: fallback-probe-rate] Recovery is serialized per community, not globally per provider;
several communities sharing a source may each issue one due probe subject to the shared
capacity ledger. Provider-wide backoff is not inferred from one community's refusal.

When explicit communities exist, their targets are the worker-capacity intent. Legacy
source worker counts do not independently create or destroy workers, including sources
no longer present in a community's desired placement. Core and spot capacity retain their
own role-specific control. Reactive application scaling continues to update slice demand;
this specification does not introduce a competing predictive controller.

## Community policy

Sizing and growth are one cluster-wide policy, committed with the cluster config so that every leader reads the same
numbers (#241). The node-level `CommunitySizing` knob is only the fallback for a cluster whose committed config has no
`[community_policy]` table, and a test override.

```toml
[community_policy]
max_size               = 100    # per-community worker cap; stamped as target_size on every derived community
viability_floor        = 3      # live members a community needs to be ACTIVE; the DHT replication factor
max_communities        = 20     # per-source bound on derived communities
dissolve_grace_seconds = 300    # a derived community stays empty this long before the leader dissolves it
growth                 = false  # OFF unless true: a source keeps its single <source>-w-0 community
allow_below_rf         = false  # a floor below 3 weakens redundancy and must be allowed on purpose
```

**The floor and a silent target (#3815).** A community is ACTIVE only with `viability_floor` live members, so a cluster with fewer
workers than the floor (one worker, the default 3) places no `WORKERS_ONLY` target. The floor stays: it is the DHT replication factor.
The stall is not silent: a committed target whose placement audience is empty (any policy kind, computed at the one site
`Placement.reconcileWithPolicy`) raises the operator warning `placement-audience-empty` once per episode, naming the target, the policy,
every community with its state and live members, and the floor, and pointing at `allow_below_rf`. It is closed by
`placement-audience-available` when the audience is non-empty (the target then places), when the placement no longer parses, or when the
target is removed. To place on fewer workers than the floor, set `viability_floor` below it together with `allow_below_rf = true`.

`max_size` lies between `viability_floor` and 200, `max_communities` between 1 and 100, and a mistyped value or an
unknown key refuses the whole apply. A declared `[community.<id>]` may not take an id of the shape `<source>-w-<number>`
(the derived ids) and may not exceed 200.

**Derived and declared communities.** A *derived* community is one the cluster mints itself: `<source>-w-N`, for the
sources of a cluster that declares no `[community.*]`. A *declared* community is one the operator names. The policy
resizes derived communities only; a declared community is never resized, grown or dissolved except by its own
`target_size`.

**Growth** (`growth = true`). A worker joining a source takes a community once, at admission, and keeps it for life
(assignment is immutable; moving a worker is a make-before-break replacement under a new node id). The choice is a pure
function of the source's derived communities:

1. a FORMING or DEGRADED community below the floor with room is filled first (an undersized community cannot take work);
2. otherwise the fullest ACTIVE community below `max_size` (pack);
3. otherwise a new `<source>-w-N` is minted for the joiner, up to `max_communities`;
4. at that bound the joiner goes to the least-full community up to the 200 ceiling; beyond it the join is refused and the
   operator is told (`community-growth-blocked`).

A member counts toward `max_size` only while it is live; a dead member that still holds a directive does not keep a slot.
The cap is soft. The leader also counts the joins it has decided but not yet seen commit (for 30 seconds at most), so one
leader does not hand the last slot to two joiners. A leader change forgets those, so two joins that commit in the same round after
a failover can both take it, and a community can pass `max_size` by that few. The ceiling of 200 is checked against the same
count. Growth never moves an existing member into a new community, so a new community starts small and fills from joiners only.

**Dissolve** (`growth = true`). A derived community that has been empty for `dissolve_grace_seconds`, while another open
community of its source exists, is dissolved by the leader: the newest idle community of a source first, one at a time, and the
last community of a source never. "Empty" means no activation directive names it at all: a dead worker whose directive has not been
garbage-collected still counts as a member. Emptiness is timed in the leader's memory, so a new leader restarts the grace, which
delays a dissolve and never hastens one. Dissolving is two committed steps. The first writes DISSOLVING over the empty community;
from then on a joiner's commit is refused. The second, on a later pass, reads the directives again: still empty, the community
becomes DISSOLVED; a directive that committed before the first step reopens the community (FORMING) instead of stranding its
member. With `growth = false` nothing is dissolved, but a community the policy had begun to dissolve is still settled.

**Resize.** When `max_size` changes in the committed policy, the leader re-stamps the `target_size` of every derived community to it,
whatever `growth` says. A declared community keeps its own `target_size`.

**Operator events.** A join the policy cannot place (every community of the source at the ceiling and the source at
`max_communities`) raises `community-growth-blocked` for the source, with what to raise; the next admission for that source raises
its recovery, `community-growth-resumed`. The refused worker has no community and takes one when it is admitted again.


## Facts and assignment

`NodePlacementKey(node)` stores source, provider instance identity and observed zone. The
zone comes from the provider's instance description/readiness result, never copied from
requested placement or caller labels. Unknown observation does not satisfy a zoned policy.

A provider observation is not membership admission. Only a worker admitted through the
membership protocol may receive activation. A pending placement reservation identifies the
community for its particular replacement; it takes precedence over ordinary load-balanced
assignment. Existing workers keep their community while desired locations change.

The source binding used for movement is resolved by `NodeLifecycleManager.sourceBinding`.
Its digest includes the actual protected provider/account credentials and region/zone
configuration. Raw credentials must never enter events, failure messages or operation
records. A changed binding blocks the operation; source name alone is insufficient proof
that a resumed effect still addresses the same account.

## Atomic authority primitive

`LeaderTransaction` carries a correlation ID, the expected committed `LeaderValue`, read
witnesses and mutations with exact previous values. The KV applier verifies the complete
read/write set and all existing epoch/version fences before changing anything. Duplicate
mutation keys and attempts to mutate `LeaderKey` are rejected. No notification is emitted
on refusal. Accepted transactions install every value before routing notifications.

The result is `TransactionResult(transactionId, accepted)`. Submitters select their own ID
from a merged batch response. They must not infer success from an unqualified successful
consensus promise. A single write also uses a caller-correlated `LeaderTransaction` containing one mutation.

Ordinary Put/Remove cannot modify leader-authorized records. An authorized transaction may
remove a non-owner-fenced reservation with an exact witness; owner-fenced authority uses
retirement tombstones to retain its epoch high-water mark.

## Movement protocol

There is at most one active operation per community. Its committed record contains:

- A unique operation ID and stable replacement node ID.
- Target source, optional zone and resolved source binding.
- Optional previous worker and its original source.
- Phase, issuer leader, start time, phase-change time and explanation.

The normal sequence is:

1. `RESERVED`: commit intent, bounded overlap and the read witnesses used for selection.
2. `CREATE_REQUESTED`: commit before calling the provider once.
3. `AWAITING_READY`: observe the actual destination, admit it to the intended community,
   and require current readiness. Exclude the old worker from new workload placement while
   existing work continues; make replacement workload instances active before unloading old
   instances.
4. `DRAIN_REQUESTED`: require the retirement-safety predicate, then commit and send a typed
   drain request with operation ID. The worker validates current core leader, issuer,
   previous-node identity and committed phase.
5. `DRAINED`: after admission closes, in-flight work quiesces and required departure transfer
   succeeds, the worker sends `DrainCompleted`. The core commits completion and replies
   `DrainAccepted`. Successful graceful shutdown waits for that acknowledgement.
6. `TERMINATING`: commit before idempotent provider termination in the previous source.
7. `COMPLETE`: require provider-confirmed absence, release capacity and remove obsolete
   activation/placement facts. A termination request acknowledgement alone is insufficient.

Growth has no previous worker and completes after destination readiness. Reduction retains
a ready worker and uses the same retirement/drain/absence protocol for the surplus worker.

A new leader first adopts the operation through a guarded transaction. Adoption preserves
the phase deadline. An old leader callback cannot mint a new phase or initiate the next
effect after losing committed authority.

`CREATE_UNCERTAIN` retains the stable identity and capacity reservation. An absent response,
or an empty inventory result for an unconfirmed create, does not authorize another create.
A subsequently observed matching destination can resume readiness checking.

`DRAIN_UNCERTAIN` retains the operation when acknowledgement expires. Membership removal is
not a drain acknowledgement. A late authenticated completion can still be committed;
otherwise operator intervention is required. `BLOCKED` covers changed bindings and invalid
preconditions. Unknown phase values never actuate. Escalations go to the cluster event
stream with community, operation, target and phase identifiers.

## Shared capacity admission

Every production `NodeLifecycleManager.provisionNode` passes through
`CapacityControlledLifecycle`, including core replacement, legacy scaling and placement.
A small versioned ledger counts admitted managed-instance allocations; per-node records
retain source and dispatch/observation state. One guarded transaction changes the ledger
and reservation together. A stable node ID is required before the provider boundary.

Before initial admission, inventory all configured managed sources and adopt existing
instances in bounded batches. An incomplete or failed inventory is not zero capacity.
Externally managed SSH capacity is not a provider allocation in this ledger.

Commit `DISPATCHED` before create. Ambiguous failures retain capacity across leader changes.
Explicit provider capacity rejection, which proves no create occurred, can release that
attempt for bounded source or zone fallback within the community policy. Reusing an existing unresolved identity is refused.
A successful provider observation changes the reservation to `OBSERVED`.

Release an observed allocation only after source-bound node inventory confirms absence.
Do not release an unconfirmed create merely because a list is empty. Released records can
be removed atomically with the count decrement, preventing unbounded terminal-record growth.
The ledger does not claim to prevent out-of-band cloud administration; provider identity and
inventory correctness remain boundary assumptions.

## Persistence and validation

Operation and capacity records belong to consensus snapshots and durable consensus state.
They are runtime resource bindings, excluded from the human configuration export alongside
other runtime provisioning records. A configuration export is not a replacement for the
consensus recovery checkpoint.

Required validation includes real KV application, not only reducer tests:

- A conflict on the final mutation leaves every earlier mutation untouched.
- Competing reservations cannot both consume the last shared slot.
- An ambiguous create survives leader replacement without another provider request.
- Old-leader acknowledgements and wrong-node drain completions cannot advance movement.
- Destination readiness alone cannot retire a worker with live workload or failed data transfer.
- Drain timeout does not imply completion, and deletion acknowledgement does not release
  capacity until absence is confirmed.
- A changed source binding cannot redirect an old operation into another account.
- Full node codec registration and strict system-tag checks cover every new wire value.

The implementation must be exercised under leader loss at each effect boundary and under
multi-source provider failures. Passing unit tests alone is not evidence of a 10,000-node
operational capacity limit.

## Bounded community health observations

Core health probing targets admitted core nodes and current committed governors. A governor probes its own community; ordinary workers retain community SWIM and bounded core uplinks. A core never uses a persisted governor roster as a heartbeat.

Each core challenges each governor using a random process-incarnation challenge token and monotonic request sequence. The token is
matched for equality, never ordered; restart invalidates outstanding challenges. A response must match the outstanding challenge, authenticated sender, committed governor term, governor assignment and every reported member assignment. Duplicate members, excessive report size, stale terms and expired challenges are rejected. One pending challenge per community bounds request state. A new core process cannot accept an old response.

Governor observations come from direct worker pongs, with durable producer-process incarnation/sequence
and timestamp freshness checks as specified in metrics-distribution-spec. This replay identity is
separate from the pong’s SWIM membership incarnation carried in MemberHealth and membership evidence. Relayed metrics and cached SWIM ALIVE labels cannot refresh this evidence. Reported age includes the producer observation age and elapsed governor-local time. The core adds the challenge round trip and its own elapsed receipt time, using monotonic clocks for elapsed durations. Readiness requires both fresh positive reachability and READY lifecycle evidence. A governor records its own lifecycle locally.

Accepted evidence retains provenance `(community, governor, governor term, member incarnation)` when supplied to the membership integration. Missing, stale or incomplete reports make workers unavailable for placement; they do not declare worker death, authorize instance termination or release capacity reservations. A governor change immediately invalidates prior positive evidence. Initial governor nomination requires a fresh direct candidate observation and committed worker assignment, avoiding a circular dependency on a report from a governor that has not yet been appointed.

### Bootstrap and governor reporting-path recovery

A trusted provisioning reservation must record immutable intended role before provider dispatch. For local Ember operations, the controller records distinct core and worker admissions before creating the instance. A peer-supplied role is not admission authority. An admitted, unassigned worker is probed directly with a bounded admission queue; a fresh advancing SYNCING or READY pong supplies explicitly named `WorkerAdmissionHealthy` evidence. This promotes the worker through the normal worker join channel and permits a committed activation assignment without retaining the worker in every core's SWIM probe set. READY is not required at this stage because readiness depends on activation. The pending/accepted evidence budget is bounded, uses a rotating cursor, rejects replay and releases entries after assignment or loss of admission authority.

After assignment, metadata projection may make a worker READY while its community is still FORMING and has no governor. The active core leader can therefore obtain direct READY candidate proof and grant initial governor authority without a circular dependency on governor reports.

Local worker election remains a nomination mechanism. It is not responsible for recovering an incumbent that remains alive inside the community while losing its core uplink. The core leader independently tracks current-term report freshness. After one full configured community-absence window in which no current report shows the governor itself READY (including a fresh grace period after leader or term change), it probes alternative assigned candidates in a bounded rotation. Only fresh direct READY proof and a known network address permit a core-initiated grant. The existing atomic leader/prior-authority/community/directive guards commit a strictly newer term. Rejected or ambiguous grants are retried by rereading committed state. No worker request is synthesized, and no worker is declared dead or released from its capacity reservation by this process. A report stays current for one community-absence window, so a governor that falls silent is replaced after about two windows; `hierarchical-cluster-contract-spec.md` section 8 lists each case with its time. A nomination never replaces a governor that is still in the roster.

Community viability counts explicit assigned identities with fresh positive liveness evidence. Persisted member counts, incomplete rosters and old-term reports cannot keep an unreachable community ACTIVE. Report expiry changes availability, not ownership or instance existence.
