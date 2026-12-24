#!/bin/bash
# SPDX-License-Identifier: Apache-2.0
# Copyright (c) 2025 Pragmatica Labs - Sergiy Yevtushenko
# Licensed under the Apache License, Version 2.0. See LICENSE-APACHE-2.0 in the repository root for full terms.
#
# test-self-drain-quorum-loss.sh — Spec §16 rows S19 + S20.
#
# Outcome by engine (SURVIVOR_OUTCOME, below). FSM2 is the default engine of every node: an ARMED
# FSM2 core (its quorum monitor has returned serving at least once) that loses the majority does
# NOT exit. It closes its serving gate: new slice execution is refused (503), management stays
# answerable, the process stays up, and it resumes after a majority heartbeat and a voter's record read. Only a LEGACY
# core, a worker or a never-armed FSM2 core keeps the QUORUM_LOSS drain and its exit code 2
# (AETHER_S19_SURVIVOR_OUTCOME=exit asserts that path, S19 text below). The default, "gate",
# asserts the gate: both survivors refuse slice calls with 503 and are still up after the
# window in which the drain would have exited them.
#
# Scenarios:
#   S19: Three of five nodes are killed simultaneously via SIGKILL. The two
#        surviving nodes each see (connectedPeers=1 + self=1) = 2 < (N/2)+1 = 3,
#        which trips SelfDrainCoordinator's "sustained below quorum" debounce
#        (configured 8s window). Each survivor MUST:
#          (a) flip InFlightRequestTracker to !acceptingNewWork at +~8s,
#          (b) wait up to 30s grace for in-flight requests to drain,
#          (c) Runtime.halt(2) — JVM exits with code 2.
#        Total wall-clock budget: 8s threshold + 30s grace = 38s. We allow
#        7s headroom for SSH/RTT/scheduler jitter → 45s.
#        The drain is UNINTERRUPTIBLE: even if connectivity were somehow
#        restored mid-drain (it cannot here — the killed peers stay dead),
#        the CAS-guarded phase transition prevents abort.
#        NO consensus / KV writes happen from survivors after DRAINING — this
#        is the structural guarantee of SelfDrainCoordinator (no KV/consensus
#        imports, asserted by unit test `noConsensusOrKvImports`). We
#        additionally observe this via log inspection: after the drain-trigger
#        log line, NO further KV-write log lines should appear.
#
#   S20: After all 5 containers are restarted, the cluster MUST recover to
#        5 ON_DUTY healthy cores within 60s. This exercises the cold-boot
#        path post-self-drain: fresh JOINING transitions, SWIM convergence,
#        aggregator periodic-emission cycle, NORMAL phase.
#
# Mechanics:
#   `docker kill aether-${CLUSTER_ID}-node-X aether-${CLUSTER_ID}-node-Y
#    aether-${CLUSTER_ID}-node-Z` issued as a single remote_exec invocation
#   so the three SIGKILLs land within a few ms of each other on the daemon
#   side. Cluster B's docker-compose uses `restart: "no"` so the kill is
#   authoritative (no auto-restart absorbs the kill).
#
# Exit code expectation:
#   `SelfDrainCoordinator.performExit()` invokes the configured `jvmExit`
#   runnable, which the production factory wires to
#   `Runtime.getRuntime().halt(2)` (selfDrainCoordinator.java:104). We
#   assert `docker inspect --format '{{.State.ExitCode}}'` == 2 on each
#   survivor. Any other exit code (0, 137, 143) would indicate a different
#   shutdown path (graceful, SIGKILL, SIGTERM) — i.e. self-drain did NOT
#   fire as designed.
#
# Smoking-gun signal (T3.1):
#   At the SelfDrainCoordinator CAS transition into DRAINING the
#   coordinator publishes a `SELF_DRAIN_INITIATED` event into the cluster-
#   scoped replicated event log (Severity=WARNING, details.nodeId=<self>,
#   details.reason=<sustained-below-quorum|quorum-disappeared|rabia-paused>,
#   details.graceMs=<n>). The event is NOT leader-gated — the draining
#   node itself is the only authoritative source for "I'm self-draining".
#   We consume it from /api/v1/events via `wait_for_self_drain_event`
#   (lib/topology.sh) filtering by type AND nodeId.
#
#   Caveat: the publish goes through Rabia. In S19 quorum is gone on the
#   survivor side, so the publish may not commit before `Runtime.halt(2)`
#   lands. The event is therefore a SOFT signal — missing it falls back
#   to `log_warn`. The exit-code-2 + container-exit-state assertions
#   remain the HARD contract.
#
#   This REPLACES the prior `docker logs | grep 'Self-drain: DRAINING on'`
#   workaround which suffered from SSH-RTT + docker-daemon log-flush race
#   and was a single-cluster-only signal.
#
# Regression coverage for the topology-observation refactor:
#   * Step 5 (SelfDrainCoordinator implementation): the entire test
#     exercises this. If `initiateDrain()` doesn't fire, survivors will
#     remain RUNNING and the docker-state assertion will fail.
#   * Step 5 — uninterruptibility: not directly observable here (kills are
#     final, no reconnect mid-drain), but exit-code=2 plus single
#     drain-trigger log line per survivor confirms `performExit()` ran
#     exactly once.
#   * Step 5 — no consensus/KV dependency: structurally guaranteed at
#     compile time by the test `noConsensusOrKvImports`; here we
#     additionally verify it empirically (post-DRAINING logs carry no
#     KV-write lines from the survivor).

set -euo pipefail

# BASH_SOURCE, not $0: identical for a direct run, and correct when
# test/test-chaos-harness.sh sources this file to drive its functions.
SCRIPT_DIR="$(cd "$(dirname "${BASH_SOURCE[0]}")" && pwd)"
source "${SCRIPT_DIR}/../../lib/common.sh"
source "${SCRIPT_DIR}/../../lib/cluster.sh"
source "${SCRIPT_DIR}/../../lib/topology.sh"

# Wall-clock budget for survivor exit measured from the kill timestamp:
# 8s SelfDrainConfig.triggerThreshold (default) + 30s inflightGrace
# (default) + 7s headroom for SSH RTT, JVM shutdown hooks, docker daemon
# state reconciliation. The headroom is intentionally conservative — a
# fast pass at ~38s + ~2s daemon update is normal; we just avoid flaky
# failures from slow remotes.
SURVIVOR_EXIT_BUDGET_S=45

# What a survivor of the triple kill does: "gate" (an armed FSM2 core, the default engine: it stays up and
# refuses slice execution) or "exit" (LEGACY engine, worker, or a never-armed core: QUORUM_LOSS drain, exit 2).
SURVIVOR_OUTCOME="${AETHER_S19_SURVIVOR_OUTCOME:-gate}"

# Post-restart cluster-recovery budget. 5 fresh JVMs cold-boot, SWIM
# converges, aggregator emits its first periodic snapshot, NORMAL phase
# is reached. Spec §16 row S20 sets 60s as the contract. Applies to
# docker/remote and to the cloud quorum-held branch (restart_all_nodes, then a
# wait_for that scales it by TIMEOUT_SCALE) — NOT to a confirmed cloud full
# self-drain, which uses CLOUD_FULL_DRAIN_RECOVERY_BUDGET_S below (#1051).
RECOVERY_BUDGET_S=60

# #1051 (owner ruling 2026-09-13): on cloud, S20 after a full self-drain recovers by
# reap + fresh bootstrap (_cloud_full_drain_recover, lib/cluster.sh) within a budget
# sized to provisioning, ~10 minutes. It is measured from the START of drain
# confirmation to 5 healthy cores, so it covers drain confirmation, reap, bootstrap
# and the core-count wait. Parts:
#   - drain confirmation: at most CLOUD_DRAIN_CONFIRM_BOUND_S (120s, below);
#   - reap + bootstrap + reaching 5 cores: the one recorded cloud full-drain S20 (the
#     2026-09-13 --runtime jvm 02-chaos run behind #1051) took 614s, 369s of which was
#     the partial-drain probe this path no longer runs, leaving at most 245s for the
#     revive loop, reap, bootstrap and barriers.
# 120 + 245 = 365s worst observed; 600s is the ruling's ~10 minutes, about 1.6x that
# single sample. NOT scaled by TIMEOUT_SCALE: the figure is already a cloud wall-clock
# measurement and the ruling is stated in wall-clock time, so the cloud default scale
# of 3 would turn ~10 minutes into 30. The bootstrap's own `--timeout 600` is an inner
# ceiling, not a part of this sum: a bootstrap needing most of it has already overrun
# the ruling, and S20 records that as a FAIL printing the measured elapsed time.
CLOUD_FULL_DRAIN_RECOVERY_BUDGET_S=600

# Bound on starting another drain-confirmation round (#1051), spent inside the budget
# above and likewise unscaled. A round is one hcloud listing (<=10s) plus one SSH read
# per labelled VM (<=20s each; S19 deletes the 3 victims and leaves the 2 survivors),
# about 50s plus a 5s pause, so 120s allows a second round for a VM whose first read
# failed. It is checked BETWEEN rounds, so confirmation can overrun it by one pause
# plus one round; the 600s budget above is the enforced ceiling.
CLOUD_DRAIN_CONFIRM_BOUND_S=120

# Files ferrying state between test functions. run_test isolates each
# function in its own shell context, so env vars don't survive.
VICTIMS_FILE="/tmp/s19-victims.$$"
SURVIVORS_FILE="/tmp/s19-survivors.$$"
# #441 run 9 (Defect 1): survivor public IPs resolved ONCE, pre-kill, while the
# cluster is still healthy and /api/v1/nodes/endpoint is reliable — every later
# corroboration call site reads this cache instead of re-resolving via
# cloud_public_ip mid-quorum-loss, when a CTM-replacement survivor's endpoint
# lookup depends on the very cluster that's down. Format: "<node_id> <ip>"
# lines, one per survivor.
SURVIVOR_IPS_FILE="/tmp/s19-survivor-ips.$$"
KILL_TS_FILE="/tmp/s19-kill-ts.$$"
# Event-baseline timestamp captured immediately BEFORE the kill so the
# subsequent /api/v1/events poll for SELF_DRAIN_INITIATED only sees events
# emitted by survivors AFTER the kill landed. Format: ISO-8601 UTC,
# accepted by /api/v1/events?since= and produced by `topology_now`.
EVENT_BASELINE_FILE="/tmp/s19-event-baseline.$$"
# #441 run 8 (Defect A): pre-kill roster + verdict files ferrying state from
# test_pick_victims_and_kill_three_simultaneously through the new
# test_confirm_quorum_loss_race arbitration step into
# test_survivors_self_drain_and_exit.
PRE_KILL_ROSTER_FILE="/tmp/s19-pre-kill-roster.$$"
VERDICT_FILE="/tmp/s19-verdict.$$"
# Set by _s19_survivor_membership_direct when a membership read comes back from a node that is
# NOT the survivor we addressed. A FILE, not a variable: that function runs inside $( ), i.e. a
# subshell, so an assignment there would never reach the arbitration loop.
IDENTITY_VIOLATION_FILE="/tmp/s19-identity-violation.$$"
# #441 run 8 (Defect C): the local ssh CLIENT's own stderr (host-key banner,
# PAM password-expiry refusal text) is captured here rather than left to
# bleed unrouted into the suite log — see the tier-2 comment in
# _confirm_survivor_departure below.
SSH_STDERR_FILE="/tmp/s19-ssh-stderr.$$"

# #441 run 8 (Defect A): CLOUD_MODE-only bound on the auto-heal race —
# CTM can provision a replacement core fast enough to refill quorum before
# the two survivors ever cross SelfDrainCoordinator's "sustained below
# quorum" threshold (observed on run 8: a replacement landed ~60s after the
# first delete while the cluster was still quorate at 4/5). 180s base,
# scaled by TIMEOUT_SCALE like every other cloud wait in this file, and
# QUORUM_RACE_MAX_EXTRA_KILLS caps the newcomer-kill loop so a persistently
# over-eager auto-heal cannot turn this into an unbounded VM-deletion spree.
QUORUM_RACE_BOUND_S=180
QUORUM_RACE_MAX_EXTRA_KILLS=3

# Enumerate the REAL running core containers in this cluster by docker name.
#
# History (test-readiness-contract.md §1.1, "Property 4 retirement"): we used
# to enumerate by fixed compose ordinals 1..NODE_COUNT. That broke under CTM
# auto-heal: replacement cores are provisioned with KSUID names like
# `aether-b-node-3EJfeb32h1qsy4MUXETqOntBWcA` that fall outside the 1..N
# ordinal range, so an ordinal scan reported only the survivors of earlier
# scenarios as "running". The fix mirrors `pick_non_leader` (cluster.sh:247):
# enumerate by ACTUAL running containers / membership, never by static
# ordinal.
#
# The `name=aether-<cluster>-node-` filter is a SUBSTRING match — it matches
# both `aether-b-node-1` and `aether-b-node-3EJ...` but NOT
# `aether-b-mgmt-gateway`. We additionally defend against any surprise match
# by confirming the prefix and excluding the mgmt-gateway explicitly. Emits
# one container NAME per line (sorted for determinism).
running_core_containers() {
    # Cloud: there is no single Docker host to `docker ps` against — each node is its
    # own VM and CTM replacements never carry the operator SSH key. Liveness comes from
    # the cluster's own membership instead: cloud_running_cores prints every READY core's
    # runtime node-id (one per line) via the mgmt API /api/v1/nodes/lifecycle. Sort to keep
    # the deterministic victim/survivor split the docker path relies on.
    if [ "${CLOUD_MODE:-false}" = "true" ]; then
        cloud_running_cores | grep -v '^$' | sort
        return 0
    fi
    local prefix
    prefix="aether-${CLUSTER_ID:-b}-node-"
    local out rc names line
    # #628 (shape B): the unbounded, rc-unchecked form let an SSH/daemon failure be
    # filtered away and read as "0 running containers" — an emptiness verdict rendered
    # over a dead transport, verbatim the reported `got 0 ()`. Bounded (a hung docker
    # ps on a contended daemon is the case ConnectTimeout cannot guard) and rc-checked:
    # unreachable prints a non-name marker and returns 1 so no caller can count it.
    out=$(remote_exec_bounded 20 "docker ps --filter name=${prefix} --filter status=running --format '{{.Names}}'" 2>&1) && rc=0 || rc=$?
    if [ "$rc" -ne 0 ]; then
        echo "UNREACHABLE(rc=${rc})"
        return 1
    fi
    names=$(printf '%s' "$out" | tr -d '\r')
    printf '%s\n' "$names" | while IFS= read -r line; do
        [ -z "$line" ] && continue
        # Defensive: only accept real core containers carrying the prefix, and
        # never the mgmt-gateway (which does not share this prefix, but guard
        # anyway in case of future naming drift).
        case "$line" in
            "${prefix}"*) ;;
            *) continue ;;
        esac
        case "$line" in
            *mgmt-gateway*) continue ;;
        esac
        printf '%s\n' "$line"
    done | sort
}

# Read `docker inspect --format '{{.State.ExitCode}}'` for a container NAME.
# Returns the exit code on stdout (or empty + rc=1 if the container is
# missing / still running). The caller decides whether "still running"
# is a failure.
container_exit_code() {
    local name="$1"
    local out rc
    out=$(remote_exec "docker inspect --format '{{.State.ExitCode}}' ${name} 2>&1")
    rc=$?
    if [ $rc -ne 0 ]; then
        return 1
    fi
    printf '%s' "$out" | head -1 | tr -d '\r '
}

# Read `docker inspect --format '{{.State.Status}}'` for a container NAME.
# Returns the status string (running / exited / created / ...) on stdout.
container_status() {
    local name="$1"
    local out
    out=$(remote_exec "docker inspect --format '{{.State.Status}}' ${name} 2>&1" 2>&1)
    printf '%s' "$out" | head -1 | tr -d '\r '
}

# Poll until the named container is in state=exited, capped at
# $2 seconds. Returns 0 on observed exit; 1 on timeout.
#
# Race fix (2026-05-22): the 1s sleep can land *after* deadline expires,
# causing the loop to exit without ever sampling the final state. If the
# container exits during that gap, the previous `return 1` would lie even
# when `container_status` after the loop reads "exited". Add an explicit
# post-loop sample so the result is always tied to the most recent
# observation — failure log already evidenced this ("Current state: exited"
# alongside a wait_for_container_exit timeout).
wait_for_container_exit() {
    local name="$1" timeout="$2"
    local deadline=$((SECONDS + timeout))
    local status
    while [ $SECONDS -lt $deadline ]; do
        status=$(container_status "$name")
        if [ "$status" = "exited" ]; then
            return 0
        fi
        sleep 1  # sleep-ok: poll interval of a loop with a deadline, waiting for the container to exit
    done
    # Final post-deadline sample — guards against the 1s sleep landing past
    # deadline and missing a container that exited within the budget.
    status=$(container_status "$name")
    if [ "$status" = "exited" ]; then
        return 0
    fi
    return 1
}

# Smoking-gun for the `ACTIVE → DRAINING` CAS transition: the
# `SELF_DRAIN_INITIATED` cluster event published by `SelfDrainCoordinator.
# initiateDrain(String)`. This event is intentionally NOT leader-gated (the
# draining node itself is the only authoritative source for "I'm self-
# draining" — a partition victim cannot rely on the leader to publish on
# its behalf). We poll the unioned-multi-node /api/v1/events stream via
# `wait_for_self_drain_event` (lib/topology.sh) filtering by
# `type=SELF_DRAIN_INITIATED` AND `details.nodeId=<ordinal-mapped-id>`.
#
# T3.1 (test-readiness-contract.md §6): this REPLACES the prior `docker
# logs | grep 'Self-drain: DRAINING on'` workaround. Event-driven assertion
# avoids the SSH-RTT + docker-daemon log-flush race and produces a stable
# acceptance signal that survives log-driver rotation.
#
# Caveat — Rabia publish under quorum loss: SelfDrainCoordinator publishes
# the event synchronously at the CAS, but the publish flows through Rabia.
# In the S19 scenario quorum is GONE on the survivor side, so the publish
# may not commit before `Runtime.halt(2)` lands. The event MAY still reach
# the cluster via a victim's pre-shutdown gossip OR via post-restart
# replay; either way it's best-effort. We therefore poll on a generous
# budget (the survivor exit budget is the natural bound) and tolerate
# timeout as a soft signal — the exit-code-2 + container-exit-state
# assertions remain the hard contract. The `--soft` flag below downgrades
# a missing event to a `log_warn` instead of a `log_fail`, mirroring the
# negative-assertion pattern of `verify_no_kv_writes_after_drain`.
SELF_DRAIN_EVENT_TIMEOUT_S=60

# After the drain-trigger line, the SelfDrainCoordinator MUST NOT initiate
# any KV write — its design forbids consensus/KV dependency (asserted at
# compile time by `noConsensusOrKvImports` unit test). We additionally
# verify this empirically: after the smoking-gun line, NO log entries
# matching consensus/KV write activity from the local node may appear.
#
# Pattern: we look for the post-drain region of the log (everything after
# the smoking-gun line) and check for ConsensusEngine / RabiaEngine /
# KvStoreCommand / NodeLifecycleKey write markers. Empty match = pass.
#
# This is a NEGATIVE assertion (absence-of-evidence) and so is inherently
# weaker than the positive smoking-gun check; if it passes it's strong
# evidence, if it fails it's worth investigating but may be a logging
# artifact (e.g. an unrelated background task logged after drain but
# before halt). We log_warn rather than log_fail on a match.
verify_no_kv_writes_after_drain() {
    local name="$1"
    local drain_kv_writes
    # Capture full log, split at the drain-trigger line. `awk` is portable
    # and avoids spawning grep -A with an unknown line count.
    drain_kv_writes=$(remote_exec "docker logs ${name} 2>&1 | awk '/Self-drain: DRAINING on/{seen=1; next} seen' | grep -E 'ConsensusEngine|RabiaEngine|KvStoreCommand|applyAtomic' | head -5 || true" 2>/dev/null)
    if [ -n "$drain_kv_writes" ]; then
        printf '%s' "$drain_kv_writes"
        return 1
    fi
    return 0
}

# ---------------------------------------------------------------------------
# Test cases
# ---------------------------------------------------------------------------

test_initial_state() {
    wait_for_cluster_ready 60
    # NORMAL phase ensures the aggregator's periodic emission has stabilized
    # and the cold-start fallback paths in SelfDrainCoordinator are no
    # longer in effect. Soft (log_warn) to align with sibling tests; the
    # downstream container-state and exit-code assertions are the real
    # signal.
    wait_for_phase "NORMAL" 180 || \
        log_warn "Cluster phase did not reach NORMAL within 180s — self-drain timing may be elongated by cold-start aggregator behavior"
    wait_for_leader 60
    # Poll-with-settle (up to 60s): the prior suite's restore gates on leader
    # deficit=0 which can precede active core count convergence by up to one
    # reconciler tick while a CTM replacement finalises admission.
    wait_for "Initial: 5 healthy cores" '[ "$(cluster_active_core_count)" -ge 5 ]' 60 || true
    local count
    count=$(cluster_active_core_count)
    assert_eq "$count" "5" "Initial: 5 healthy cores"
}

test_pick_victims_and_kill_three_simultaneously() {
    # Enumerate the REAL running core containers (ordinal AND KSUID-named
    # CTM replacements alike). After earlier 02-chaos scenarios, auto-heal
    # may have rotated some compose slots out for KSUID-named replacements,
    # so we MUST NOT assume names are 1..NODE_COUNT. See running_core_containers
    # and pick_non_leader (cluster.sh:247) for the precedent.
    # SETTLE BARRIER: after earlier chaos scenarios the FSM-counted membership can be
    # back at 5 while a just-drained surplus replacement's container lingers RUNNING
    # for its drain grace (~30s) — docker-running is a TRAILING indicator. Sampling
    # during that lag yields 6 running containers, breaks the 3-victim/2-survivor
    # math, and invalidates the S19 quorum-loss premise (bit Hetzner gate-C1: killed
    # 3 of 6 → 3 survivors legitimately KEPT quorum → "fence did not fire" was
    # correct behavior on a broken premise). Wait bounded for running==5, and ABORT
    # on a broken premise instead of killing into it.
    local running running_count settle_deadline
    settle_deadline=$((SECONDS + 120))
    while :; do
        # #628: distinguish transport failure from a genuinely empty cluster — the
        # old form counted an SSH failure's residue as a container tally.
        if running=$(running_core_containers); then
            running_count=$(printf '%s\n' "$running" | grep -c '.' || true)
        else
            running_count=-1
        fi
        [ "$running_count" -eq 5 ] && break
        [ "$SECONDS" -ge "$settle_deadline" ] && break
        sleep 3  # sleep-ok: poll interval of a loop with a deadline, waiting for five running nodes
    done
    if [ "$running_count" -eq -1 ]; then
        log_fail "Pre-kill precondition: docker host UNREACHABLE (${running}) — this is a transport failure, NOT an empty cluster"
        return 1
    fi
    if [ "$running_count" -eq 0 ]; then
        # #628 fix 4: zero containers here means an earlier scenario's restore never
        # brought the cluster back. run_suite now gates that, but standalone runs
        # (single-file invocation) have no runner — one explicit restore attempt
        # before failing, using the same semantic restore the cleanups use.
        log_warn "Pre-kill precondition found 0 running cores — attempting one baseline restore before failing"
        restore_cluster_baseline || true
        running=$(running_core_containers) || running=""
        running_count=$(printf '%s\n' "$running" | grep -c '.' || true)
    fi
    if [ "$running_count" -ne 5 ]; then
        log_fail "Pre-kill precondition: expected 5 running core containers after 120s settle wait, got ${running_count} ($(printf '%s' "$running" | tr '\n' ' '))"
        return 1
    fi
    log_pass "Pre-kill: 5 running core containers ($(printf '%s' "$running" | tr '\n' ' '))"
    # #441 run 8 (Defect A): persist the pre-kill roster so the race-arbitration
    # step (test_confirm_quorum_loss_race) can tell an auto-heal REPLACEMENT
    # apart from an original member when scanning strict-core membership.
    printf '%s\n' "$running" > "$PRE_KILL_ROSTER_FILE"

    # Pick exactly 3 victims (first 3 of the sorted set) and record the
    # remaining 2 as survivors. `running` is already sorted for determinism
    # (reproducible victim set across runs). Which 3 we pick is incidental
    # for S19 — the surviving 2 lose quorum visibility regardless of who held
    # the leader lease.
    local victims survivors
    victims=$(printf '%s\n' "$running" | grep -v '^$' | head -3)
    survivors=$(printf '%s\n' "$running" | grep -v '^$' | tail -n +4)
    printf '%s\n' "$victims" > "$VICTIMS_FILE"

    local victim_count survivor_count
    victim_count=$(printf '%s\n' "$victims" | grep -c '.' || true)
    survivor_count=$(printf '%s\n' "$survivors" | grep -c '.' || true)
    assert_eq "$victim_count" "3" "Victims identified (3 containers): $(printf '%s' "$victims" | tr '\n' ' ')"
    assert_eq "$survivor_count" "2" "Survivors identified (2 containers): $(printf '%s' "$survivors" | tr '\n' ' ')"

    # #441 run 9 (Defect 1): resolve BOTH survivors' public IPs NOW, while the
    # cluster is still healthy — every later S19 corroboration tier reads this
    # cache (_s19_resolve_survivor_ip) instead of re-resolving via
    # cloud_public_ip mid-quorum-loss, when a CTM-replacement survivor's
    # /api/v1/nodes/endpoint lookup depends on the very cluster that just lost
    # quorum. Run-9 false negative: both substantive drain assertions
    # passed, but a corroboration-tier IP lookup failed during the
    # quorum-loss window and its diagnostic text leaked into the log
    # looking like a test failure. Best-effort: a cache-write failure here
    # for one survivor just means _s19_resolve_survivor_ip falls back to a
    # live lookup for that survivor later, same as today's behavior.
    if [ "${CLOUD_MODE:-false}" = "true" ]; then
        : > "$SURVIVOR_IPS_FILE"
        local surv surv_ip surv_ip_rc
        for surv in $survivors; do
            [ -z "$surv" ] && continue
            surv_ip=$(cloud_public_ip "$surv" 2>/dev/null)
            surv_ip_rc=$?
            if [ "$surv_ip_rc" -eq 0 ] && [ -n "$surv_ip" ]; then
                printf '%s %s\n' "$surv" "$surv_ip" >> "$SURVIVOR_IPS_FILE"
                log_info "Pre-kill: cached survivor ${surv} public IP (${surv_ip}) for later S19 corroboration"
            else
                log_warn "Pre-kill: could not resolve survivor ${surv} public IP ahead of the kill (rc=${surv_ip_rc}) — later corroboration tiers will fall back to a live lookup"
            fi
        done
    fi

    # Assemble the kill list as space-separated real container names.
    local victim_list
    victim_list=$(printf '%s\n' "$victims" | tr '\n' ' ' | sed 's/ *$//')
    log_info "Killing core containers [${victim_list}] simultaneously"
    # T3.1: capture the /api/v1/events baseline timestamp BEFORE issuing the
    # kill so the SELF_DRAIN_INITIATED poll later sees only events emitted
    # AFTER the kill landed. The since-filter is exclusive on the server
    # side; a couple of seconds of pre-baseline drift is irrelevant
    # because the WARNING-severity SELF_DRAIN_INITIATED event isn't
    # emitted by anything other than `SelfDrainCoordinator.initiateDrain`.
    topology_now > "$EVENT_BASELINE_FILE"
    # Record kill timestamp BEFORE the kill returns so any RTT
    # latency is counted against us, not against the budget (worst-case
    # for the test; if anything, we under-count the wall-clock available,
    # making the assertion strictly stronger).
    date +%s > "$KILL_TS_FILE"

    if [ "${CLOUD_MODE:-false}" = "true" ]; then
        # Cloud: there is no shared docker daemon to issue a single multi-kill against —
        # each victim is its own VM, DELETED via the provider compute API (cloud_kill_vm:
        # no test revives these victims; survivors self-drain and restore_cluster_baseline
        # re-scales fresh replacements). To preserve the "simultaneous" semantics the docker
        # single-RTT kill provided, fire each delete in the BACKGROUND (&) and `wait` for
        # all — the three provider API calls dispatch concurrently rather than serially.
        local v kill_pids=() kill_fail=0
        for v in $victims; do
            [ -z "$v" ] && continue
            cloud_kill_vm "$v" &
            kill_pids+=("$!")
            proc_track "$!"
        done
        local p
        # `${kill_pids[@]+...}` guards the empty-array expansion under `set -u` on
        # bash 3.2 (macOS), mirroring the `${base_urls[*]-}` idiom in lib/topology.sh.
        for p in ${kill_pids[@]+"${kill_pids[@]}"}; do
            wait "$p" || kill_fail=1
            proc_untrack "$p"
        done
        if [ "$kill_fail" -ne 0 ]; then
            log_fail "cloud delete of one or more victims [${victim_list}] failed (see cloud_kill_vm FAIL lines above)"
            return 1
        fi
        log_info "Cloud delete issued for all ${victim_count} victims (parallel cloud_kill_vm)"
    else
        local kill_cmd kill_out kill_rc
        # Single remote_exec → single SSH RTT → single docker daemon call:
        # the three SIGKILLs are issued within microseconds of each other.
        # This is the closest practical approximation to "simultaneous".
        kill_cmd="docker kill ${victim_list}"
        kill_out=$(remote_exec "$kill_cmd" 2>&1)
        kill_rc=$?
        if [ $kill_rc -ne 0 ]; then
            log_fail "docker kill of victims [${victim_list}] failed (rc=${kill_rc}): ${kill_out}"
            return 1
        fi
        log_info "Kill issued; docker daemon response: $(printf '%s' "$kill_out" | head -c 200)"
    fi

    printf '%s\n' "$survivors" > "$SURVIVORS_FILE"
}

# #441 run 9 (Defect 1): pre-kill IP cache lookup. Returns 0 + prints the
# cached IP on stdout if this survivor's IP was captured at pre-kill time
# (see the SURVIVOR_IPS_FILE write in test_pick_victims_and_kill_three_simultaneously
# above); rc=1 (nothing printed) on a cache miss.
_s19_cached_survivor_ip() {
    local survivor="$1"
    [ -f "$SURVIVOR_IPS_FILE" ] || return 1
    local line ip
    line=$(grep "^${survivor} " "$SURVIVOR_IPS_FILE" 2>/dev/null | head -1)
    [ -z "$line" ] && return 1
    ip="${line#* }"
    [ -z "$ip" ] && return 1
    printf '%s' "$ip"
    return 0
}

# #441 run 9 (Defect 1): survivor IP resolution for every S19 corroboration
# call site below. Cache-first (_s19_cached_survivor_ip) — the pre-kill
# resolution is reliable because it runs while the cluster is still healthy.
# On a cache miss, falls back to a live cloud_public_ip lookup. A miss there is a
# probe miss (stderr log_warn + rc 1, never a counted [FAIL] — since the fail-file latch of
# #1511 a log_fail captured by $(...) would count even though its text is swallowed): a
# corroboration TIER failing to resolve an IP mid-quorum-loss is expected, recoverable
# degradation — callers must fall through to their next corroboration tier, not report a
# hard failure.
# Prints the IP on stdout; rc=1 (nothing on stdout; the log_warn goes to stderr, because callers capture stdout)
# if no IP could be resolved by either path.
_s19_resolve_survivor_ip() {
    local survivor="$1" ip ip_rc
    ip=$(_s19_cached_survivor_ip "$survivor")
    if [ -n "$ip" ]; then
        printf '%s' "$ip"
        return 0
    fi
    ip=$(cloud_public_ip "$survivor" 2>/dev/null)
    ip_rc=$?
    if [ "$ip_rc" -ne 0 ] || [ -z "$ip" ]; then
        log_warn "Survivor ${survivor} IP unavailable (no pre-kill cache entry AND live cloud_public_ip lookup failed, rc=${ip_rc}) — degrading to next corroboration tier" >&2
        return 1
    fi
    printf '%s' "$ip"
    return 0
}

# The cloud runtime this run provisioned, which selects how a VM's drain state is
# read (#1051). run-tests.sh exports CLOUD_RUNTIME from --runtime. On cloud an unset
# or unknown value is refused, never defaulted: defaulting to `container` sent a JVM
# run's reads to docker inspect and turned its halt-reason step into a SKIP.
_s19_require_cloud_runtime() {
    case "${CLOUD_RUNTIME:-}" in
        jvm|container) return 0 ;;
    esac
    log_fail "CLOUD_RUNTIME is '${CLOUD_RUNTIME:-<unset>}' on a cloud run — expected 'jvm' or 'container' (run-tests.sh exports it from --runtime; a standalone suite run must export it)"
    return 1
}

# <survivor> <observed id read from the VM> <ip>: rc 0 when the VM at the (cached, possibly recycled) address is the survivor;
# otherwise a counted log_fail and rc 1 — a recycled address answers with a stranger's unit state, and a read that SUCCEEDS
# from the wrong subject is a false pass, not a degraded tier. An unreadable id is void evidence, not a pass.
_s19_survivor_identity_ok() {
    local survivor="$1" observed="$2" ip="$3" expected="$1"
    [[ "$expected" =~ ^node-([0-9]+)$ ]] && expected="${CLOUD_SOURCE_NAME}-core-$(( ${BASH_REMATCH[1]} - 1 ))"
    if [ -z "$observed" ]; then
        log_fail "S19 tier-2 identity indeterminate: ${ip} returned no node id for expected survivor '${expected}', so it cannot be shown WHICH VM answered — the read is void, not a pass"
        return 1
    fi
    if [ "$observed" != "$expected" ]; then
        log_fail "S19 tier-2 identity violation: read ${ip} expecting survivor '${expected}' but node '${observed}' answered — the cached survivor IP has been recycled onto another VM; its exit state says nothing about ${expected}"
        return 1
    fi
    return 0
}

# Confirm a survivor's self-drain DEPARTURE on cloud, tolerant of the
# re-resolve-at-kill race. Tiered proof, each tier only consulted when the
# previous one is unavailable/times out:
#
#   1. PRIMARY (wait_for_node_departure, lib/topology.sh): membership state
#      "Dead" on a surviving node's /api/v1/cluster/membership, corroborated by
#      NODE_LEFT/NODE_FAILED on /api/v1/events. Requires a LIVE node to query.
#
#   2. #441 S19: when BOTH last survivors self-drain within the same ~38s
#      window, tier 1 structurally cannot observe it — by the time either
#      survivor is checked, the OTHER may already be dead too, leaving no live
#      core to answer membership/events at all. Reach past the mgmt API
#      entirely: SSH to the survivor's own VM (cloud_ssh_ip at the pre-kill
#      cached address, reuses $AETHER_SSH_KEY) and read the DESIGNED drain-halt state directly from
#      `docker inspect aether-node` — exit code 2 (Runtime.halt(2), the exact
#      halt reason SelfDrainCoordinator wires) with a non-zero FinishedAt is
#      authoritative: this is a direct read of the actual JVM exit state, not
#      a proxy signal, so a hit here is treated the same as tier 1 (log_info,
#      hard pass). No timestamp-window arithmetic is needed to bound this to
#      "within budget": test_initial_state already asserted all 5 containers
#      RUNNING immediately before the kill step in THIS run, so any Exited
#      state observed here necessarily happened during this scenario's
#      kill-to-now window, not a stale leftover from an earlier suite.
#
#   3. Tier 2 degrades gracefully whenever SSH-based corroboration is
#      unavailable or AMBIGUOUS — not only the known, separately-tracked
#      #441 item 3 gap (2 of 3 revived/replacement VMs refuse non-TTY SSH:
#      root password expiry / incomplete cloud-init authorized_keys
#      propagation, surfaced by openssh as a connection/auth-level rc=255),
#      but also #441 run 7 (2026-07-12): a CTM-replacement VM whose root
#      password is EXPIRED lets SSH key-auth succeed, then PAM refuses
#      non-TTY command execution — openssh reports a non-255, non-zero rc
#      with NO captured output (the PAM refusal text comes back on the ssh
#      client's stderr — outside a capture whose 2>&1 sits inside the
#      remote command). Both cases carry NO interpretable diagnostic, so both
#      degrade to a warning and fall through — a non-255 rc WITH actual
#      captured output is still a genuine, hard remote-command failure
#      (S19 violation); only the no-evidence case degrades. On degrade,
#      fall back to an APPROXIMATE proof: hit the survivor's OWN mgmt
#      endpoint directly (bypassing _resolve_live_endpoint, which would
#      silently rotate to a DIFFERENT node) and check for a TRANSPORT
#      failure (curl status "000" — nothing listening), not an HTTP 404.
#      This is weaker evidence (a dead process is consistent with, but does
#      not prove, exit code 2) so it is log_warn, not log_pass.
#
#   4. Last-resort fallback (pre-existing): if the survivor's VM no longer
#      resolves at all (deleted/replaced), it has departed. Self-drain alone
#      does NOT power off the VM (only the container/JVM inside it halts —
#      see the GAP-A comment in test_survivors_self_drain_and_exit below), so
#      this tier rarely fires for a pure self-drain; it remains for the case
#      where CTM later replaces the slot.
#
# We only ever relax HOW departure is observed, never WHETHER it happened —
# every tier below tier 1 requires positive evidence, not merely an absence.
# Returns 0 on confirmed/satisfied departure, 1 otherwise.
_confirm_survivor_departure() {
    local survivor="$1" baseline="$2"
    if wait_for_node_departure "$survivor" "$baseline" "$SURVIVOR_EXIT_BUDGET_S"; then
        return 0
    fi

    # Tier 2: SSH + a runtime-specific direct read of the drain-halt state on
    # the survivor's own VM.
    #   --runtime container: `docker inspect` (unchanged, existing behaviour).
    #   --runtime jvm (H1, 2026-09-13): a JVM-runtime cloud VM has NO docker
    #     daemon at all — the node runs as systemd unit `aether-node` — so the
    #     unconditional `docker inspect` here used to fail every time with
    #     "docker: command not found" (rc=127), scoring a real S19 violation
    #     regardless of what the product did (#1051). Read `systemctl show`
    #     instead: ActiveState=failed + ExecMainStatus=2 is the drain-halt
    #     signature (jvm_unit_is_drain_halt, lib/common.sh) — `Restart=no` is
    #     deliberate product design, so a self-drained unit stays
    #     ActiveState=failed rather than being relaunched.
    #
    # #441 run 8 (Defect C): the REMOTE command's own stderr is already
    # merged into $insp via the inline `2>&1` above (inside the quoted
    # remote command string) — that capture is untouched below and its
    # empty-vs-nonempty classification (tier-2 hard-fail vs degrade-and-
    # fall-through) is exactly what the branches beneath this call rely on.
    # Separately, the LOCAL ssh client process itself writes its own
    # diagnostics (host-key banner "Warning: Permanently added ... to the
    # list of known hosts", PAM password-expiry refusal text) to ITS OWN
    # stderr — a channel `$(...)` never captures. Left unrouted, that text
    # was bleeding straight into the suite log. Redirect it into
    # SSH_STDERR_FILE and surface it via log_info (attributed, not a raw
    # passthrough) instead of silently discarding it.
    _s19_require_cloud_runtime || return 1
    local insp="" ssh_rc="none" ssh_attempted=false ssh_stderr remote_cmd runtime="$CLOUD_RUNTIME" ip mgmt_port status
    if [ "$runtime" = "jvm" ]; then
        remote_cmd="grep -m1 '^AETHER_NODE_ID=' /etc/aether/node.env 2>&1; systemctl show aether-node --property=ActiveState,ExecMainStatus 2>&1"
    else
        remote_cmd="docker inspect --format '{{.State.ExitCode}}|{{.State.FinishedAt}}|{{index .Config.Labels \"aether-node-id\"}}' aether-node 2>&1"
    fi
    # Resolve through the pre-kill cache first (_s19_resolve_survivor_ip) and SSH to that address: a live
    # cloud_public_ip lookup mid-quorum-loss cannot resolve a CTM-replacement survivor (it is not in
    # bootstrap-state.json and the endpoint API died with the quorum), so tier 2 never ran for them.
    ip=$(_s19_resolve_survivor_ip "$survivor")
    if [ -n "$ip" ]; then
        ssh_attempted=true
        insp=$(cloud_ssh_ip "$ip" "$remote_cmd" 2>"$SSH_STDERR_FILE")
        ssh_rc=$?
        if [ -s "$SSH_STDERR_FILE" ]; then
            ssh_stderr=$(tr '\n' ' ' < "$SSH_STDERR_FILE" | head -c 300)
            log_info "ssh(${survivor} @ ${ip}) local client diagnostics (host-key banner / PAM text, not part of the remote command's own output): ${ssh_stderr}"
        fi
        rm -f "$SSH_STDERR_FILE"
    else
        log_warn "Survivor ${survivor} tier-2 (SSH drain-state read, ${runtime} runtime) skipped: IP unresolvable — SSH not attempted — falling through to mgmt-port/VM-existence corroboration"
    fi
    if [ "$ssh_attempted" = true ] && [ "$ssh_rc" -eq 0 ]; then
        # The address came from a PRE-KILL cache and cloud IPs are recycled: prove WHICH VM answered before trusting its
        # exit state. Identity source on both runtimes is the id the node's user-data gave it: JVM /etc/aether/node.env
        # AETHER_NODE_ID, container the `aether-node-id` label of the aether-node container (NodeUserDataRenderer).
        local observed_id
        if [ "$runtime" = "jvm" ]; then
            observed_id=$(jvm_unit_field "$insp" "AETHER_NODE_ID" | tr -d '"')
        else
            observed_id=$(printf '%s' "$insp" | tr -d '\r' | awk -F'|' 'NF >= 3 { print $3; exit }')
        fi
        _s19_survivor_identity_ok "$survivor" "$observed_id" "$ip" || return 1
        if [ "$runtime" = "jvm" ]; then
            local active_state exec_status
            # jvm_unit_field and jvm_unit_is_drain_halt (lib/common.sh) are
            # shared with jvm_unit_assert_drain_halt, which
            # test_survivor_exit_codes_are_two below uses, so both read and judge
            # the halt reason the same way.
            active_state=$(jvm_unit_field "$insp" "ActiveState")
            exec_status=$(jvm_unit_field "$insp" "ExecMainStatus")
            if jvm_unit_is_drain_halt "$active_state" "$exec_status"; then
                log_info "Survivor ${survivor} systemd unit ActiveState=failed ExecMainStatus=2 (Runtime.halt(2)) — designed drain halt confirmed via SSH systemctl-show (event/membership signal was unavailable, consistent with simultaneous last-survivor drain)"
                return 0
            fi
            log_fail "S19 violation (cloud/jvm): survivor ${survivor} reachable via SSH but systemd unit reports ActiveState='${active_state}' ExecMainStatus='${exec_status}' — not a designed drain halt (expected ActiveState=failed, ExecMainStatus=2)"
            return 1
        fi
        local code finished_at
        code="${insp%%|*}"
        finished_at="${insp#*|}"
        finished_at="${finished_at%%|*}"
        if [ "$code" = "2" ] && [ -n "$finished_at" ] && [ "$finished_at" != "0001-01-01T00:00:00Z" ]; then
            log_info "Survivor ${survivor} container exit code=2 (Runtime.halt(2)) FinishedAt=${finished_at} — designed drain halt confirmed via SSH docker-inspect (event/membership signal was unavailable, consistent with simultaneous last-survivor drain)"
            return 0
        fi
        log_fail "S19 violation (cloud): survivor ${survivor} reachable via SSH but docker inspect reports exit-code='${code}' FinishedAt='${finished_at}' — not a designed drain halt (expected exit code 2)"
        return 1
    fi
    if [ "$ssh_attempted" = true ] && [ "$ssh_rc" -ne 255 ] && [ -n "$insp" ]; then
        # SSH connected and returned real diagnostic output; the REMOTE
        # command itself failed (e.g. docker daemon error / missing systemd
        # unit, unexpected container/unit name). Distinct from the known #441
        # item 3 lockout AND from the no-evidence probe-infrastructure case
        # below — surface loudly rather than silently degrading to the
        # approximate mgmt-port proof.
        log_fail "S19 violation (cloud): survivor ${survivor} SSH connected but the remote drain-state read (${runtime} runtime) failed (rc=${ssh_rc}): ${insp}"
        return 1
    fi
    if [ "$ssh_attempted" = true ] && [ "$ssh_rc" -ne 0 ]; then
        # Tier-2 corroboration is unavailable/ambiguous, not a genuine,
        # interpretable command failure: rc=255 is the known #441 item 3
        # SSH transport/auth lockout; any OTHER non-zero rc with EMPTY
        # captured output (#441 run 7, 2026-07-12) is a CTM-replacement VM
        # whose expired root password lets SSH key-auth succeed but then
        # PAM refuses non-TTY exec — openssh surfaces this as a non-255 rc
        # with nothing captured (the PAM refusal text comes back on the ssh
        # client's stderr, outside the remote-side 2>&1). Neither case gives us
        # anything to interpret, so both degrade to a warning instead of a
        # hard S19 violation, and fall through to the remaining
        # corroboration tiers.
        log_warn "Survivor ${survivor} tier-2 (SSH drain-state read, ${runtime} runtime) corroboration unavailable (rc=${ssh_rc}, no interpretable output — likely #441 item 3 SSH lockout or a non-TTY PAM exec gate, not a genuine command failure) — falling through to mgmt-port/VM-existence corroboration"
    fi

    # Tier 3 (approximate, log_warn): SSH-based corroboration above was
    # unavailable/ambiguous (rc=${ssh_rc}) — the known #441 item 3
    # keyless-lockout gap, or the run-7 non-TTY PAM exec gate; neither fixed
    # here. Check the survivor's own mgmt endpoint directly for a
    # transport-dead signal.
    #
    # #441 run 9 (Defect 1): the address is the one tier 2 already resolved via the pre-kill IP cache
    # (_s19_resolve_survivor_ip), not a live cloud_public_ip call — a
    # CTM-replacement survivor's live /api/v1/nodes/endpoint lookup depends on
    # the very cluster that just lost quorum, which is exactly when this
    # tier runs. A resolution miss degrades with a log_warn (cloud_public_ip no longer
    # counts a miss as a [FAIL]).
    if [ -z "$ip" ]; then
        log_info "Survivor ${survivor} public IP could not be resolved (cache miss + live lookup failed) — tier 3 unavailable, falling through to VM-existence tier"
    fi
    if [ -n "$ip" ]; then
        mgmt_port="${CLOUD_MGMT_PORT:-8080}"
        status=$(http_status "${MGMT_SCHEME:-http}://${ip}:${mgmt_port}/health/live" -m 3)
        if [ "$status" = "000" ]; then
            log_warn "Survivor ${survivor} tier-2 SSH corroboration unavailable (rc=${ssh_rc}) AND its mgmt endpoint (${ip}:${mgmt_port}) is transport-dead (curl status 000, not an HTTP response) — treating as APPROXIMATE departure proof (process not listening is consistent with a self-drain halt, but exit-code-2 could not be verified)"
            return 0
        fi
        log_fail "S19 violation (cloud): survivor ${survivor} tier-2 SSH corroboration unavailable (rc=${ssh_rc}) and its mgmt endpoint (${ip}:${mgmt_port}) returned HTTP status '${status}' (still responding — not departed)"
        return 1
    fi

    # Tier 4: last-resort VM-existence fallback (pre-existing).
    # Only rc 1 (address known, no server holds it) is POSITIVE evidence the VM is gone. rc 3 = UNKNOWN (address
    # unresolvable / hcloud list failed): says nothing about the VM, so departure is unproven — a visible failure.
    local sid_rc=0
    cloud_server_id "$survivor" >/dev/null 2>&1 || sid_rc=$?
    case "$sid_rc" in
        0) ;;
        1)
            log_info "Survivor ${survivor} VM no longer resolves — already departed (event lost to publish-vs-halt race or pre-baseline); treating as satisfied departure"
            return 0
            ;;
        *)
            log_fail "S19 violation (cloud): survivor ${survivor} departure UNPROVEN — no departure event, SSH proof unavailable (rc=${ssh_rc}), mgmt endpoint unresolvable, and its VM's existence is UNKNOWN (cloud_server_id rc=${sid_rc}: address unresolvable or hcloud list failed), which is not evidence of departure"
            return 1
            ;;
    esac
    log_fail "S19 violation (cloud): survivor ${survivor} did not DEPART membership within ${SURVIVOR_EXIT_BUDGET_S}s — no NODE_LEFT/NODE_FAILED on /api/v1/events, SSH docker-inspect proof unavailable (rc=${ssh_rc}) with mgmt endpoint unresolvable, and its VM still resolves (still running)"
    return 1
}

# Direct membership read from ONE specific survivor's own mgmt endpoint,
# bypassing _resolve_live_endpoint (which could rotate to a DIFFERENT node
# and answer for the wrong survivor). Mirrors the existing tier-3 pattern in
# _confirm_survivor_departure. Prints the raw JSON body on stdout; empty +
# rc=1 on any resolution/transport failure.
# #441 run 9 (Defect 1): IP resolution goes through the pre-kill cache
# (_s19_resolve_survivor_ip) — same rationale as tier 3 above.
# Usage: _s19_survivor_membership_direct "$survivor"
# Reads a survivor's LOCAL membership view AND proves the survivor is what answered.
#
# The IP comes from a pre-kill cache, and cloud providers recycle public IPs across recreated
# VMs — run 3 (2026-09-14) had two IPs serving SIX distinct VMs each. Without this check a
# replacement landing on a cached survivor IP answers happily with belowThreshold=false, the
# read SUCCEEDS, and therefore neither the empty-read degrade path nor the survivor-2 fallback
# (gated on an EMPTY read) ever fires: the arbitration spends its whole budget interrogating a
# stranger and calls it "quorum held". A read that FAILS is suspicious; a read that SUCCEEDS
# from the wrong subject is not, which is why identity is asserted rather than assumed.
_s19_survivor_membership_direct() {
    local survivor="$1"
    local ip body observed rc
    ip=$(_s19_resolve_survivor_ip "$survivor") || return 1
    [ -z "$ip" ] && return 1
    body=$(curl -sfk -m 3 -H "X-API-Key: ${API_KEY}" "${MGMT_SCHEME:-http}://${ip}:${CLOUD_MGMT_PORT:-8080}/api/v1/cluster/membership" 2>/dev/null) || return 1
    [ -z "$body" ] && return 1

    observed=$(membership_identity_matches "$body" "$survivor")
    rc=$?
    if [ "$rc" -eq 0 ]; then
        printf '%s' "$body"
        return 0
    fi
    if [ "$rc" -eq 1 ]; then
        # POSITIVE evidence we polled a stranger. Terminal: never retry, never fall through to
        # a verdict, because every later reading from this address is equally untrustworthy.
        printf 'MISMATCH survivor=%s ip=%s answered=%s\n' "$survivor" "$ip" "$observed" \
            >> "$IDENTITY_VIOLATION_FILE"
        log_fail "S19 identity violation: polled ${ip} expecting survivor '${survivor}' but node '${observed}' answered — the cached survivor IP has been recycled onto another VM. This round measures NOTHING about ${survivor}; scoring it would report a stranger's quorum state as the survivor's."
        return 2
    fi
    printf 'INDETERMINATE survivor=%s ip=%s answered=%s\n' "$survivor" "$ip" "${observed:-<none>}" \
        >> "$IDENTITY_VIOLATION_FILE"
    log_fail "S19 identity indeterminate: membership body from ${ip} carries no usable top-level nodeId (expected survivor '${survivor}'). Cannot establish WHICH node answered, so the round is VOID rather than lost."
    return 2
}

# #441 run 8 (Defect A): CLOUD-ONLY arbitration for the auto-heal race. The
# S19 premise (2 survivors alone see < quorum) only holds if CTM auto-heal
# does not refill the lost core before the survivors notice. On slow-but-
# automatic cloud provisioning, a fresh replacement can join and push
# strictCoreMemberCount back up to >= requiredThreshold while the two
# original survivors are still merely treating the 3 dead peers as
# unreachable — the unconditional drain assertion in
# test_survivors_self_drain_and_exit would then fail on a premise the kill
# never actually established (run 8: a replacement landed ~60s after the
# first delete while the cluster was still quorate at 4/5). docker/remote
# never exercise this: auto-heal there is not slow-but-automatic in the same
# way, so this whole step is a cloud-only no-op there.
#
# Verdict is written to VERDICT_FILE for test_survivors_self_drain_and_exit
# to consult:
#   "quorum-lost"  — a survivor directly reported belowThreshold=true (with
#                    or without a bounded kill-newcomers detour first); the
#                    unconditional drain assertion applies unchanged. Also
#                    the SAFE DEFAULT whenever we lack positive evidence
#                    either way (missing state, unreachable survivors,
#                    ambiguous reads) — this preserves the pre-fix hard-
#                    assertion behavior as the fallback.
#   "quorum-held"  — the bound exhausted with POSITIVE evidence
#                    (belowThreshold=false observed on a live read) that
#                    quorum survived a newcomer refill; downstream
#                    assertion softens to an availability/convergence check
#                    instead of a hard drain requirement.
test_confirm_quorum_loss_race() {
    if [ "${CLOUD_MODE:-false}" != "true" ]; then
        log_info "Race-arbitration step is cloud-only (docker/remote auto-heal does not exhibit the slow-provisioning race) — skipping"
        echo "quorum-lost" > "$VERDICT_FILE"
        return 0
    fi

    local s1 s2 pre_kill_roster
    s1=$(sed -n '1p' "$SURVIVORS_FILE")
    s2=$(sed -n '2p' "$SURVIVORS_FILE")
    pre_kill_roster=$(cat "$PRE_KILL_ROSTER_FILE" 2>/dev/null || echo "")
    if [ -z "$s1" ] || [ -z "$s2" ] || [ -z "$pre_kill_roster" ]; then
        log_warn "Race-arbitration: missing survivors/pre-kill-roster state — defaulting to quorum-lost (existing hard-assertion path)"
        echo "quorum-lost" > "$VERDICT_FILE"
        return 0
    fi

    local bound=$((QUORUM_RACE_BOUND_S * ${TIMEOUT_SCALE:-1}))
    local deadline=$((SECONDS + bound))
    local extra_kills=0
    local verdict="" membership="" below=""

    while [ $SECONDS -lt $deadline ]; do
        # No outer stderr redirect needed: _s19_survivor_membership_direct
        # already keeps its internals quiet — IP resolution goes through
        # _s19_resolve_survivor_ip (cache-first, log_warn-only on failure,
        # never a leaking log_fail) and its own curl is routed to /dev/null.
        # An outer `2>/dev/null` here would only ever suppress the
        # function-call boundary itself, which produces none. `|| true`
        # alone keeps this bare assignment from aborting the whole script
        # under `set -e` when the function returns 1 (no live read yet).
        membership=$(_s19_survivor_membership_direct "$s1" || true)
        [ -z "$membership" ] && membership=$(_s19_survivor_membership_direct "$s2" || true)
        # An identity failure on EITHER survivor voids the round immediately. Continuing would
        # accumulate polls whose subject is unknown, which is how run 3 produced 0/180 readings
        # that turned out to be evidence of nothing.
        if [ -s "$IDENTITY_VIOLATION_FILE" ]; then
            verdict="void"
            log_fail "Race-arbitration VOID: $(head -1 "$IDENTITY_VIOLATION_FILE") — this round is NOT a lost race and MUST NOT be counted as an attempt."
            break
        fi
        if [ -n "$membership" ]; then
            below=$(membership_bool_field "$membership" belowThreshold)
            if [ "$below" = "true" ]; then
                verdict="quorum-lost"
                log_pass "Race-arbitration: belowThreshold=true observed directly on a survivor — quorum-loss confirmed"
                break
            fi
            if [ "$below" = "false" ]; then
                # Quorum currently held. Look for a NEWCOMER — a strict-core
                # member not present in the pre-kill roster — evidence
                # auto-heal refilled the lost slot before the kill was ever
                # detected as quorum loss.
                local live newcomer="" id
                live=$(membership_live_member_ids "$membership")
                for id in $live; do
                    if ! printf '%s\n' "$pre_kill_roster" | grep -Fxq -- "$id"; then
                        newcomer="$id"
                        break
                    fi
                done
                if [ -n "$newcomer" ] && [ "$extra_kills" -lt "$QUORUM_RACE_MAX_EXTRA_KILLS" ]; then
                    log_warn "Race-arbitration: auto-heal newcomer '${newcomer}' refilled quorum before belowThreshold tripped (extra kill $((extra_kills + 1))/${QUORUM_RACE_MAX_EXTRA_KILLS}) — killing it and re-polling"
                    if cloud_kill_vm "$newcomer"; then
                        extra_kills=$((extra_kills + 1))
                    else
                        log_warn "Race-arbitration: cloud_kill_vm failed for newcomer '${newcomer}' — re-polling without crediting an extra kill"
                    fi
                fi
            fi
        fi
        sleep 3  # sleep-ok: poll interval of a loop with a deadline, waiting for a verdict
    done

    if [ -z "$verdict" ]; then
        # Bound exhausted. Only POSITIVE evidence of sustained quorum (a live
        # read showing belowThreshold=false) earns the softened branch; any
        # other outcome (never got a usable reading) defaults to the safe,
        # pre-fix hard-assertion path.
        if [ -n "$membership" ] && [ "$below" = "false" ]; then
            verdict="quorum-held"
            log_warn "Race-arbitration: bound (${bound}s, ${extra_kills} extra kill(s)) exhausted with quorum still held — S19 quorum-loss branch NOT exercised this run (auto-heal outran the kill window)"
        else
            verdict="quorum-lost"
            log_warn "Race-arbitration: bound (${bound}s) exhausted without ever obtaining a usable membership reading from either survivor — defaulting to the existing hard drain-assertion path (no positive evidence either way)"
        fi
    fi
    echo "$verdict" > "$VERDICT_FILE"
}

test_survivors_self_drain_and_exit() {
    local s1 s2
    s1=$(sed -n '1p' "$SURVIVORS_FILE")
    s2=$(sed -n '2p' "$SURVIVORS_FILE")
    if [ -z "$s1" ] || [ -z "$s2" ]; then
        log_fail "Survivors file missing entries (s1='${s1}', s2='${s2}') — upstream test_pick_victims... failed silently?"
        return 1
    fi

    # GAP-A (cloud): a VM power-off yields no docker container exit state, and the
    # survivors here self-drain via Runtime.halt(2) WITHOUT their VM being powered off,
    # so `docker inspect .State.ExitCode == 2` is unverifiable on cloud (no docker access).
    # The drain OUTCOME contract on cloud is therefore observed through membership instead
    # of the halt-reason: each survivor must DEPART membership (NODE_LEFT/NODE_FAILED on
    # /api/v1/events) once it self-drains and halts. The exit-code-2 *reason* assertion is
    # kept only for docker/local (test_survivor_exit_codes_are_two). Best-effort
    # SELF_DRAIN_INITIATED corroboration is asserted in test_drain_trigger_log_signature_present.
    if [ "${CLOUD_MODE:-false}" = "true" ]; then
        local baseline verdict
        baseline=$(cat "$EVENT_BASELINE_FILE" 2>/dev/null || echo "")
        verdict=$(cat "$VERDICT_FILE" 2>/dev/null || echo "quorum-lost")

        if [ "$verdict" = "quorum-held" ]; then
            # #441 run 8 (Defect A): test_confirm_quorum_loss_race found
            # POSITIVE evidence that auto-heal refilled quorum before the
            # survivors ever tripped SelfDrainCoordinator's threshold — the
            # S19 quorum-loss premise was never established this run.
            # Asserting an unconditional drain here would fail on a premise
            # the kill never actually created (exactly the run-8 false
            # FAIL). Assert availability/convergence instead: the cluster is
            # still healthy and non-split-brain after the kill + refill.
            log_warn "S19 (cloud): quorum-loss branch NOT exercised this run (auto-heal outran the kill window) — asserting availability/convergence instead of a hard drain requirement"
            if ! assert_cluster_healthy "S19 (cloud, quorum-held branch): cluster remains healthy/converged after the triple kill + auto-heal refill"; then
                return 1
            fi
            log_pass "S19 (cloud): quorum-loss race not won this run — availability/convergence branch satisfied instead (honest skip, not a false pass)"
            return 0
        fi

        log_info "GAP-A (cloud): asserting drain OUTCOME = survivors (${s1}, ${s2}) DEPART membership within ${SURVIVOR_EXIT_BUDGET_S}s (NODE_LEFT/NODE_FAILED on /api/v1/events); exit-code-2 halt-reason is unverifiable without docker"
        if ! _confirm_survivor_departure "$s1" "$baseline"; then
            return 1
        fi
        log_info "Survivor ${s1} departed membership (self-drain outcome confirmed)"
        if ! _confirm_survivor_departure "$s2" "$baseline"; then
            return 1
        fi
        log_info "Survivor ${s2} departed membership (self-drain outcome confirmed)"
        log_pass "S19 (cloud): both survivors (${s1}, ${s2}) departed membership within budget — drain outcome contract met"
        return 0
    fi

    log_info "Awaiting survivor exits within ${SURVIVOR_EXIT_BUDGET_S}s budget (8s threshold + 30s grace + 7s headroom)"

    # Wait for survivor 1 first, then survivor 2. Both should exit
    # within roughly the same wall-clock window (their drain debounce
    # started at the same moment). Sequential wait is fine because the
    # budget is shared (we cap at SURVIVOR_EXIT_BUDGET_S total elapsed
    # from kill, not per-survivor).
    local kill_ts now elapsed remaining
    kill_ts=$(cat "$KILL_TS_FILE")

    now=$(date +%s)
    elapsed=$((now - kill_ts))
    remaining=$((SURVIVOR_EXIT_BUDGET_S - elapsed))
    if [ "$remaining" -le 0 ]; then
        log_fail "Survivor exit budget exhausted before wait began (elapsed=${elapsed}s) — upstream step took too long"
        return 1
    fi
    if ! wait_for_container_exit "$s1" "$remaining"; then
        log_fail "S19 violation: survivor ${s1} did not exit within budget. Current state: $(container_status "$s1")"
        return 1
    fi
    log_info "Survivor ${s1} exited"

    now=$(date +%s)
    elapsed=$((now - kill_ts))
    remaining=$((SURVIVOR_EXIT_BUDGET_S - elapsed))
    if [ "$remaining" -le 0 ]; then
        # If we ran out while waiting for s1, s2 may still exit shortly.
        # Allow a small additional grace (5s) — both should be exiting
        # in parallel, so this only flexes the test under abnormal jitter.
        remaining=5
    fi
    if ! wait_for_container_exit "$s2" "$remaining"; then
        log_fail "S19 violation: survivor ${s2} did not exit within budget. Current state: $(container_status "$s2")"
        return 1
    fi
    log_info "Survivor ${s2} exited"

    now=$(date +%s)
    elapsed=$((now - kill_ts))
    log_pass "S19: both survivors (${s1}, ${s2}) exited within ${elapsed}s (budget=${SURVIVOR_EXIT_BUDGET_S}s)"
}

# H2 (#1051): on cloud --runtime jvm the HALT REASON is each survivor's systemd unit
# state, asserted by jvm_unit_assert_drain_halt (lib/common.sh) — the JVM-runtime
# analog of container_exit_code's `docker inspect .State.ExitCode`. Where it cannot be
# read, _s19_record_exit_code_step records SKIPPED and never calls this function.

test_survivor_exit_codes_are_two() {
    # On cloud this runs only with --runtime jvm after a quorum-lost S19 (see
    # _s19_exit_code_disposition): cloud --runtime container has no docker access
    # from the test host, and a quorum-held run has no drained survivor to read.
    if [ "${CLOUD_MODE:-false}" = "true" ]; then
        local s1 s2
        s1=$(sed -n '1p' "$SURVIVORS_FILE" 2>/dev/null)
        s2=$(sed -n '2p' "$SURVIVORS_FILE" 2>/dev/null)
        if [ -z "$s1" ] || [ -z "$s2" ]; then
            log_fail "Survivors file missing entries (s1='${s1}', s2='${s2}') — no survivor to read the halt reason from"
            return 1
        fi
        # Read at the PRE-KILL cached address, with the VM's identity proven (see jvm_unit_assert_drain_halt): after the
        # quorum-loss drain a CTM survivor does not resolve live, which made this step FAIL on VMs that had halted with
        # exit 2 (S19 tier 2 had already read ExecMainStatus=2 from the same VMs).
        local ip1 ip2
        ip1=$(_s19_resolve_survivor_ip "$s1") || ip1=""
        ip2=$(_s19_resolve_survivor_ip "$s2") || ip2=""
        jvm_unit_assert_drain_halt "$s1" "Survivor ${s1}" "$ip1"
        jvm_unit_assert_drain_halt "$s2" "Survivor ${s2}" "$ip2"
        return
    fi
    # The node's DrainProcedure ends in its jvmExit hook, which
    # AetherNode.aetherNode(...) wires to `Runtime.getRuntime().halt(2)`.
    # Any other exit code indicates a different shutdown path:
    #   0   — graceful clean shutdown (not self-drain)
    #   137 — SIGKILL from outside (e.g. docker kill itself)
    #   143 — SIGTERM (e.g. docker stop)
    # We assert exactly 2 on both survivors.
    local s1 s2 ec1 ec2
    s1=$(sed -n '1p' "$SURVIVORS_FILE")
    s2=$(sed -n '2p' "$SURVIVORS_FILE")
    ec1=$(container_exit_code "$s1" || true)
    ec2=$(container_exit_code "$s2" || true)
    assert_eq "$ec1" "2" "Survivor ${s1} exit code is 2 (Runtime.halt(2) via DrainProcedure)"
    assert_eq "$ec2" "2" "Survivor ${s2} exit code is 2 (Runtime.halt(2) via DrainProcedure)"
}

# Status of a slice call (the baseline echo route) answered by one survivor's own app port, or 000 when
# nothing answered. A closed serving gate answers 503 (InvocationAdmission refusal).
_s19_survivor_slice_status() {
    local endpoint
    endpoint=$(_app_endpoint_for_node "$1")
    [ -n "$endpoint" ] || { printf '000'; return 0; }
    http_status "${endpoint}/api/echo/health" -m 5 -H "X-API-Key: ${API_KEY}" || true
}

# Poll one survivor until it refuses a slice call with 503, at most until epoch second <deadline>.
_s19_await_slice_refusal() {
    local survivor="$1" deadline="$2" status=""
    while [ "$(date +%s)" -lt "$deadline" ]; do
        status=$(_s19_survivor_slice_status "$survivor")
        [ "$status" = "503" ] && return 0
        sleep 2  # sleep-ok: poll interval of a loop with a deadline, waiting for a 503 from a survivor
    done
    status=$(_s19_survivor_slice_status "$survivor")
    [ "$status" = "503" ] && return 0
    log_fail "S19 (gate) violation: survivor ${survivor} did not refuse a slice call with 503 within ${SURVIVOR_EXIT_BUDGET_S}s of the kill (last status ${status:-none})"
    return 1
}

# After the window in which the drain would have exited it, a gated survivor is still up, still refusing slice
# calls, and (cloud) still answering the management plane with its own identity.
_s19_assert_survivor_up_and_gated() {
    local survivor="$1" status
    if [ "${CLOUD_MODE:-false}" != "true" ]; then
        status=$(container_status "$survivor")
        if [ "$status" != "running" ]; then
            log_fail "S19 (gate) violation: survivor ${survivor} is '${status}' (exit code $(container_exit_code "$survivor" || echo '?')), a gated core must stay up"
            return 1
        fi
    elif ! _s19_survivor_membership_direct "$survivor" >/dev/null; then
        log_fail "S19 (gate) violation: survivor ${survivor} no longer answers its management plane after the exit window"
        return 1
    fi
    status=$(_s19_survivor_slice_status "$survivor")
    if [ "$status" != "503" ]; then
        log_fail "S19 (gate) violation: survivor ${survivor} answered ${status:-none} to a slice call after the exit window, expected 503 (gate closed)"
        return 1
    fi
    log_info "Survivor ${survivor} is up, management answers, slice calls refused with 503"
}

# The FSM2 outcome: both survivors close the gate (503 on slice calls) and are still up once the legacy exit budget has
# passed. The reopening on a majority heartbeat without a restart is pinned by the Java gate tests; the kill-three shape
# has no live peers to heal it, and S20 restarts every container.
test_survivors_gate_and_stay_up() {
    local s1 s2 survivor kill_ts window_end
    s1=$(sed -n '1p' "$SURVIVORS_FILE")
    s2=$(sed -n '2p' "$SURVIVORS_FILE")
    if [ -z "$s1" ] || [ -z "$s2" ]; then
        log_fail "Survivors file missing entries (s1='${s1}', s2='${s2}') — upstream test_pick_victims... failed silently?"
        return 1
    fi
    # Cloud quorum-held verdict: auto-heal refilled the quorum, so no survivor lost the majority and neither gate nor drain
    # is expected; the legacy test asserts availability for exactly that branch and returns before any drain assertion.
    if [ "${CLOUD_MODE:-false}" = "true" ] && [ "$(cat "$VERDICT_FILE" 2>/dev/null)" = "quorum-held" ]; then
        test_survivors_self_drain_and_exit
        return
    fi
    kill_ts=$(cat "$KILL_TS_FILE")
    window_end=$((kill_ts + SURVIVOR_EXIT_BUDGET_S))
    for survivor in "$s1" "$s2"; do
        _s19_await_slice_refusal "$survivor" "$window_end" || return 1
    done
    while [ "$(date +%s)" -lt "$window_end" ]; do
        sleep 1  # sleep-ok: waits out the exit window; the assertion after it is that nothing exited
    done
    for survivor in "$s1" "$s2"; do
        _s19_assert_survivor_up_and_gated "$survivor" || return 1
    done
    log_pass "S19 (gate): both survivors (${s1}, ${s2}) refuse slice calls with 503 and are still up ${SURVIVOR_EXIT_BUDGET_S}s after the kill"
}

test_drain_trigger_log_signature_present() {
    # Smoking gun (T3.1): each survivor MUST emit `SELF_DRAIN_INITIATED`
    # at the SelfDrainCoordinator ACTIVE→DRAINING CAS. We consume it from
    # /api/v1/events via `wait_for_self_drain_event` (lib/topology.sh) using
    # the baseline captured immediately pre-kill. The event is NOT
    # leader-gated (a partition victim is the only authoritative source
    # for "I'm self-draining"), so the publish originates on the survivor
    # itself; `topology_events_since` unions across all live node
    # endpoints so it will be picked up whichever node first replays it
    # to the cluster-scoped event log.
    #
    # Caveat: in S19 quorum is gone on the survivor side, so the Rabia
    # publish may not commit before `Runtime.halt(2)` lands. We therefore
    # treat a timeout as a SOFT signal (`log_warn`, not `log_fail`) — the
    # exit-code-2 + container-exit-state assertions above are the hard
    # contract. If the event reliably lands in CI we can upgrade to
    # `log_fail` later; for now we honor the publish-vs-halt race.
    local s1 s2 baseline
    s1=$(sed -n '1p' "$SURVIVORS_FILE")
    s2=$(sed -n '2p' "$SURVIVORS_FILE")
    baseline=$(cat "$EVENT_BASELINE_FILE" 2>/dev/null || echo "")
    if [ -z "$baseline" ]; then
        log_warn "Missing /api/v1/events baseline (s19-event-baseline file empty) — SELF_DRAIN_INITIATED poll will scan from epoch=0"
    fi
    if wait_for_self_drain_event "$s1" "$baseline" "$SELF_DRAIN_EVENT_TIMEOUT_S"; then
        log_pass "SELF_DRAIN_INITIATED observed via /api/v1/events for ${s1}"
    else
        log_warn "No SELF_DRAIN_INITIATED event observed on /api/v1/events for ${s1} after ${SELF_DRAIN_WAIT_ELAPSED:-?}s (budget ${SELF_DRAIN_EVENT_TIMEOUT_S}s x TIMEOUT_SCALE) — Rabia publish may have lost the race against Runtime.halt(2); exit-code-2 assertion above remains the hard contract"
    fi
    if wait_for_self_drain_event "$s2" "$baseline" "$SELF_DRAIN_EVENT_TIMEOUT_S"; then
        log_pass "SELF_DRAIN_INITIATED observed via /api/v1/events for ${s2}"
    else
        log_warn "No SELF_DRAIN_INITIATED event observed on /api/v1/events for ${s2} after ${SELF_DRAIN_WAIT_ELAPSED:-?}s (budget ${SELF_DRAIN_EVENT_TIMEOUT_S}s x TIMEOUT_SCALE) — Rabia publish may have lost the race against Runtime.halt(2); exit-code-2 assertion above remains the hard contract"
    fi
}

test_no_kv_writes_after_drain_trigger() {
    # Docker only: the check reads `docker logs` (verify_no_kv_writes_after_drain). On cloud it is not
    # run at all (_s19_record_no_kv_writes_step records a SKIP): an early `return 0` here was scored
    # PASS with zero assertions.
    # Empirical complement to the compile-time assertion
    # `SelfDrainCoordinatorTest.noConsensusOrKvImports`. After the drain
    # signature line, the survivor MUST NOT log evidence of consensus/KV
    # write activity (the coordinator is structurally forbidden from
    # initiating one, but a buggy wiring could route through some other
    # subsystem). This is a NEGATIVE assertion and so is inherently
    # weaker than a positive observation; we log_warn (not log_fail) on
    # match because legitimate unrelated background-task log lines
    # could appear in the post-drain window before halt(2) lands.
    local s1 s2 leak
    s1=$(sed -n '1p' "$SURVIVORS_FILE")
    s2=$(sed -n '2p' "$SURVIVORS_FILE")
    leak=$(verify_no_kv_writes_after_drain "$s1" || true)
    if [ -n "$leak" ]; then
        log_warn "Post-drain KV-write evidence on ${s1} (investigate, may be benign): $(printf '%s' "$leak" | head -c 300)"
    else
        log_pass "No KV-write log signatures after drain trigger on ${s1}"
    fi
    leak=$(verify_no_kv_writes_after_drain "$s2" || true)
    if [ -n "$leak" ]; then
        log_warn "Post-drain KV-write evidence on ${s2} (investigate, may be benign): $(printf '%s' "$leak" | head -c 300)"
    else
        log_pass "No KV-write log signatures after drain trigger on ${s2}"
    fi
}

test_cluster_recovers_to_five_on_duty() {
    if [ "${CLOUD_MODE:-false}" = "true" ]; then
        local verdict
        verdict=$(cat "$VERDICT_FILE" 2>/dev/null || echo "quorum-lost")
        if [ "$verdict" = "quorum-held" ]; then
            # test_confirm_quorum_loss_race found POSITIVE evidence that
            # auto-heal refilled quorum before the survivors ever tripped
            # self-drain (S19's quorum-held branch) — no full self-drain
            # happened this run, so there is nothing to reap. The standard
            # partial-drain/CTM-auto-heal recovery path applies unchanged.
            log_info "S20 (cloud, quorum-held branch): S19's quorum-loss branch was not exercised this run — using the standard restart_all_nodes recovery path"
            if ! restart_all_nodes; then
                log_fail "S20 violation (cloud, quorum-held branch): restart_all_nodes returned non-zero"
                return 1
            fi
            local held_budget=$((RECOVERY_BUDGET_S * ${TIMEOUT_SCALE:-1}))
            if ! wait_for "5 healthy cores after restart (cloud, quorum-held branch)" \
                '[ "$WAIT_FOR_VALUE" -eq 5 ]' "$RECOVERY_BUDGET_S" 2 "_cluster_active_core_count_checked"; then
                log_fail "S20 violation (cloud, quorum-held branch): cluster did not return to 5 healthy cores within ${held_budget}s after restart_all_nodes (RECOVERY_BUDGET_S=${RECOVERY_BUDGET_S} x TIMEOUT_SCALE=${TIMEOUT_SCALE:-1}; last read in the line above)"
                return 1
            fi
            assert_cluster_healthy "S20 (cloud, quorum-held branch): cluster recovered to 5 healthy cores within ${held_budget}s after restart_all_nodes"
            return 0
        fi

        # H3 (#1051, owner ruling 2026-09-13). verdict="quorum-lost": S19 asserted
        # both survivors departed, and the 3 victims were deleted — a full
        # self-drain. restart_all_nodes' cloud path is built for a PARTIAL drain
        # (a poweron that is a no-op for a VM whose JVM exited, then a 360s probe)
        # and would spend most of any budget before reaching the reap. So: confirm
        # the drain from per-VM evidence and reap + rebootstrap through
        # _cloud_reap_after_confirmed_drain (an unreachable node is not a dead one, so
        # management-API silence confirms nothing and any unreadable VM refuses the
        # reap), then assert 5 healthy cores within CLOUD_FULL_DRAIN_RECOVERY_BUDGET_S
        # measured from the start of confirmation. The clock is SECONDS, not the scaled
        # wait_for budget, so the figure printed is the figure enforced.
        _s19_require_cloud_runtime || return 1
        local cluster_name="${BOOTSTRAP_CLUSTER_NAME:-}" budget="$CLOUD_FULL_DRAIN_RECOVERY_BUDGET_S"
        local start=$SECONDS elapsed remaining recover_rc
        log_info "S20 (cloud): confirming full self-drain of '${cluster_name}' from per-VM evidence (runtime ${CLOUD_RUNTIME}) before reap+rebootstrap — budget ${budget}s starts now"
        _cloud_reap_after_confirmed_drain "S20 (cloud)" "$CLOUD_DRAIN_CONFIRM_BOUND_S" && recover_rc=0 || recover_rc=$?
        case "$recover_rc" in
            0) ;;
            3)
                log_fail "S20 violation (cloud): full self-drain not positively confirmed on every VM — did NOT reap (elapsed $((SECONDS - start))s, budget ${budget}s)"
                return 1
                ;;
            2)
                log_fail "S20 violation (cloud): full-drain recovery refused in preflight — nothing destroyed, no reap attempted (elapsed $((SECONDS - start))s, budget ${budget}s)"
                return 1
                ;;
            *)
                log_fail "S20 violation (cloud): full-drain recovery (reap + rebootstrap) failed (elapsed $((SECONDS - start))s, budget ${budget}s)"
                return 1
                ;;
        esac
        elapsed=$((SECONDS - start))
        remaining=$((budget - elapsed))
        if ! _s20_within_budget "$elapsed" "$budget"; then
            log_fail "S20 violation (cloud): drain confirmation + reap + rebootstrap took ${elapsed}s, not under the ${budget}s budget, before 5 healthy cores could be checked"
            return 1
        fi
        # TIMEOUT_SCALE=1: remaining is a slice of the unscaled budget.
        # #1226/B8: a poll that starts inside this slice and finishes late is
        # a real (slow) read, not a hang — wait_for now lets an in-flight poll
        # run to completion rather than truncating it at the slice boundary,
        # and it is THIS check plus the elapsed check below that judges
        # timeliness against the ${budget}s S20 budget, not wait_for itself.
        if ! TIMEOUT_SCALE=1 wait_for "5 healthy cores after full-drain rebootstrap (remaining ${remaining}s of the ${budget}s S20 budget)" \
                '[ "$WAIT_FOR_VALUE" -eq 5 ]' "$remaining" 5 "_cluster_active_core_count_checked"; then
            log_fail "S20 violation (cloud): cluster not back to 5 healthy cores (elapsed $((SECONDS - start))s, budget ${budget}s; last read in the line above)"
            return 1
        fi
        elapsed=$((SECONDS - start))
        if ! _s20_within_budget "$elapsed" "$budget"; then
            log_fail "S20 violation (cloud): 5 healthy cores reached only after ${elapsed}s, not under the ${budget}s budget"
            return 1
        fi
        log_pass "S20 (cloud): recovered to 5 healthy cores ${elapsed}s after drain confirmation began (budget ${budget}s: confirmation + reap + rebootstrap + core-count wait)"
        # S7 (#1051): the same post-recovery barriers restart_all_nodes' cloud branch
        # applies, test-echo baseline redeploy included. Outside the budget: the
        # ruling bounds recovery to 5 healthy cores.
        if ! _cloud_recovery_barriers "S20 (cloud)" "${NODE_COUNT:-5}"; then
            log_fail "S20 violation (cloud): post-recovery barriers (leader election / test-echo baseline) failed after full-drain recovery"
            return 1
        fi
        assert_cluster_healthy "S20 (cloud): cluster healthy after full-drain recovery and post-recovery barriers"
        return 0
    fi

    # docker/remote: S20 contract unchanged — restart all 5 nodes via
    # restart_all_nodes (compose cycle), then assert the cluster reaches 5
    # ON_DUTY healthy within RECOVERY_BUDGET_S. restart_all_nodes itself
    # waits for cluster readiness + leader + generation quiescence + per-node
    # /health/ready, so by the time it returns the cluster is mostly there;
    # we add a final assertion on the ON_DUTY healthy count to pin the S20
    # contract.
    log_info "Restarting all 5 compose nodes (S20: post-self-drain recovery)"
    if ! restart_all_nodes; then
        log_fail "S20 violation: restart_all_nodes returned non-zero — cluster did not recover cleanly from self-drain exits"
        return 1
    fi
    # restart_all_nodes already drove the cluster back to leader + quorum,
    # but the healthy core count is the actual S20 acceptance signal.
    if ! wait_for "5 healthy cores after self-drain recovery" \
        '[ "$WAIT_FOR_VALUE" -eq 5 ]' "$RECOVERY_BUDGET_S" 2 "_cluster_active_core_count_checked"; then
        log_fail "S20 violation: cluster did not return to 5 healthy cores within $((RECOVERY_BUDGET_S * ${TIMEOUT_SCALE:-1}))s of restart (last read in the line above)"
        return 1
    fi
    assert_cluster_healthy "S20: cluster recovered to 5 healthy cores within $((RECOVERY_BUDGET_S * ${TIMEOUT_SCALE:-1}))s of restart"

    # #426 review follow-up (item 3): the echo-baseline redeploy formerly
    # duplicated here is now centralized in restart_all_nodes itself
    # (lib/cluster.sh _reestablish_echo_baseline, called from both its
    # docker/compose AND cloud branches) — restart_all_nodes at line 607
    # above already re-pushed/redeployed the echo blueprint and gated on all
    # target instances ACTIVE before returning. Keeping a second copy here
    # risked copy-drift between the two call sites; nothing further to do.
}

# How the "Survivor exit codes are 2" step is recorded (#1051). Prints "run",
# "skip <reason>" or "refuse". The halt reason is readable on docker/remote (docker
# inspect) and on cloud --runtime jvm (systemd unit state). It is not readable on
# cloud --runtime container, and there is none to read when S19's race arbitration
# found quorum held (the survivors never drained): both are SKIPPED, never a
# zero-assertion PASS and never a guaranteed FAIL. An unset or unknown runtime on
# cloud is refused.
_s19_exit_code_disposition() {
    if [ "${CLOUD_MODE:-false}" != "true" ]; then
        echo "run"
        return 0
    fi
    case "${CLOUD_RUNTIME:-}" in
        jvm) ;;
        container)
            echo "skip GAP-A (cloud --runtime container): no docker access from the test host to read the halt reason — drain OUTCOME (membership departure) is asserted in S19"
            return 0
            ;;
        *)
            echo "refuse"
            return 0
            ;;
    esac
    if [ "$(cat "$VERDICT_FILE" 2>/dev/null)" = "quorum-held" ]; then
        echo "skip S19 quorum-held: auto-heal refilled quorum before the survivors drained, so no survivor halted and there is no halt reason to read"
        return 0
    fi
    echo "run"
}

# The post-drain KV-write check is docker-log based. On cloud it is a visible SKIP, never a PASS: a test
# that returns 0 before asserting anything is scored PASS by run_test. The structural guarantee remains the
# compile-time SelfDrainCoordinatorTest.noConsensusOrKvImports. (The old reason, "no docker/SSH on cloud",
# was false: tier 2 SSHes to the same survivors. A journalctl-based check is not implemented.)
_s19_record_no_kv_writes_step() {
    local name="No KV-writes after drain trigger (negative assertion)"
    if [ "${CLOUD_MODE:-false}" = "true" ]; then
        skip_test "$name" "log-based KV-write check not implemented for cloud runtimes (compile-time noConsensusOrKvImports remains the structural guarantee)"
    else
        run_test "$name" test_no_kv_writes_after_drain_trigger
    fi
}

_s19_record_exit_code_step() {
    local name="Survivor exit codes are 2 (Runtime.halt(2))" disposition
    disposition=$(_s19_exit_code_disposition)
    case "$disposition" in
        run)     run_test "$name" test_survivor_exit_codes_are_two ;;
        skip\ *) skip_test "$name" "${disposition#skip }" ;;
        *)       run_test "$name" _s19_require_cloud_runtime ;;
    esac
}

# Whether <elapsed> seconds is inside the S20 budget <budget>: strictly under it. The
# one comparison both S20 budget checks use, so they cannot disagree at the boundary
# (#1051 round 3).
_s20_within_budget() {
    [ "$1" -lt "$2" ]
}

# The S20 step name states the budget that the branch about to run enforces
# (#1051). Evaluated after S19 wrote VERDICT_FILE. docker/remote keep the spec's
# 60s name.
_s20_test_label() {
    if [ "${CLOUD_MODE:-false}" != "true" ]; then
        printf '%s' "Cluster recovers to 5 healthy cores within ${RECOVERY_BUDGET_S}s (S20)"
    elif [ "$(cat "$VERDICT_FILE" 2>/dev/null)" = "quorum-held" ]; then
        printf '%s' "Cluster recovers to 5 healthy cores within $((RECOVERY_BUDGET_S * ${TIMEOUT_SCALE:-1}))s after restart (S20, cloud quorum-held)"
    else
        printf '%s' "Cluster recovers to 5 healthy cores within ${CLOUD_FULL_DRAIN_RECOVERY_BUDGET_S}s of drain confirmation (S20, cloud full drain)"
    fi
}

cleanup() {
    rm -f "$VICTIMS_FILE" "$SURVIVORS_FILE" "$SURVIVOR_IPS_FILE" "$KILL_TS_FILE" "$EVENT_BASELINE_FILE" \
        "$PRE_KILL_ROSTER_FILE" "$VERDICT_FILE" "$SSH_STDERR_FILE" "$IDENTITY_VIOLATION_FILE"

    # Semantic baseline restore. After S19+S20 the cluster should already
    # be back at 5 ON_DUTY (restart_all_nodes was invoked in
    # test_cluster_recovers_to_five_on_duty), but a failure earlier in
    # the test could have left containers exited. restore_cluster_baseline
    # handles both: if the cluster is already healthy it's effectively a
    # no-op; if it's degraded it'll attempt restart + scale-back.
    # Idempotent.
    # #628: failure is FLAGGED to run_suite (marker), which captures evidence and
    # quarantines the remaining test files — the old warn-and-continue let a broken
    # cluster fail every downstream scenario on its own subject.
    restore_cluster_baseline_or_flag
}

# Sourced (test/test-chaos-harness.sh drives the functions above against stubs):
# stop before the trap and the scenario. A direct run (`bash "$test_file"`) goes on.
if [ "${BASH_SOURCE[0]}" != "$0" ]; then
    return 0
fi

# Run cleanup on ANY exit path — including a `return 1` from inside a
# test function that propagates up through `set -e` and aborts the
# script. Pattern matches Step 7's test-joining-window-kill.sh and
# Step 8's test-partition-quorum-gate.sh.
trap 'cleanup' EXIT

# --- Arm D (#W3): auto-heal suppression, OFF unless explicitly requested -------------------
#
# The stock S19 path leaves auto-heal ON. Arm D exists because the quorum-loss branch is what
# #1053's JVM drain code needs exercised, and auto-heal refilling quorum prevents it. Auto-heal
# cannot be declared off in the cluster TOML — PF-25 (#575) REFUSES `[operations.auto_heal]
# enabled = false` precisely because the runtime never read it, and an operator who set it "gets
# silent no-op". The only real mechanism is the imperative toggle (#603), durable in the
# consensus KV (#685).
test_arm_d_disable_autoheal() {
    if ! arm_d_requested; then
        log_info "Arm D not requested (S19_ARM_D_DISABLE_AUTOHEAL unset/false) — auto-heal stays ON, stock S19 path unchanged"
        return 0
    fi

    if ! api_post "$AUTOHEAL_DISABLE_PATH" '{"reason":"Arm D: S19 quorum-loss branch"}' >/dev/null 2>&1; then
        log_fail "Arm D: POST ${AUTOHEAL_DISABLE_PATH} failed — the arm's independent variable was never set, so this run is NOT Arm D"
        return 1
    fi

    # CONTROL: prove it took, before the kill, while a leader still exists to answer.
    local state
    state=$(autoheal_enabled_field "$(api_get "$AUTOHEAL_STATUS_PATH" 2>/dev/null)")
    if [ "$state" = "false" ]; then
        log_pass "Arm D: auto-heal read back DISABLED before the kill (independent variable confirmed set)"
        return 0
    fi
    log_fail "Arm D: auto-heal read back '${state:-<unreadable>}' before the kill, expected 'false' — the arm is not set up; this round is VOID, not a result"
    return 1
}

# Attempted DURING quorum loss. Expected to be unreadable, and that expectation is the finding:
# the status route is LEADER-scoped, and S19 destroys the quorum that elects a leader. Setting the
# flag is not the same as the flag HOLDING through the window it is relied upon — so this records
# which of the three outcomes actually occurred rather than assuming persistence.
test_arm_d_autoheal_state_in_window() {
    if ! arm_d_requested; then
        return 0
    fi
    local state
    state=$(autoheal_enabled_field "$(api_get "$AUTOHEAL_STATUS_PATH" 2>/dev/null)")
    case "$state" in
        false) log_pass "Arm D: auto-heal still reads DISABLED during the quorum-loss window — precondition VERIFIED to have held" ;;
        true)  log_fail "Arm D: auto-heal reads ENABLED during the window — it re-armed mid-run and THIS ARM WAS ARM R ALL ALONG; do not report it as Arm D" ;;
        *)     log_warn "Arm D: auto-heal status UNREADABLE during the quorum-loss window (LEADER-scoped route, no leader without quorum). The flag's state across the window is UNVERIFIED — 'we set it' is not 'it held'. Expected outcome; bounds Arm D's conclusions (see plan S18/S19)." ;;
    esac
    return 0
}

# After S20 recovery a leader exists again, so the durable fact is readable. This cannot prove the
# flag held DURING the window, only that it survived to the other side — weaker, and stated as such.
test_arm_d_autoheal_state_after_recovery() {
    if ! arm_d_requested; then
        return 0
    fi
    local state
    state=$(autoheal_enabled_field "$(api_get "$AUTOHEAL_STATUS_PATH" 2>/dev/null)")
    case "$state" in
        false) log_pass "Arm D: auto-heal reads DISABLED after recovery — the durable fact survived the window (does NOT prove it held throughout)" ;;
        true)  log_fail "Arm D: auto-heal reads ENABLED after recovery — the disable did not survive; the arm's variable was not held" ;;
        *)     log_warn "Arm D: auto-heal status still unreadable after recovery — cannot assess persistence at all" ;;
    esac
    # Restore for whatever runs next; best-effort, never fails the suite.
    api_post "$AUTOHEAL_ENABLE_PATH" '{"reason":"Arm D teardown"}' >/dev/null 2>&1 || true
    return 0
}

run_test "Initial 5 healthy cores" test_initial_state
run_test "Arm D: disable auto-heal (skipped unless requested)" test_arm_d_disable_autoheal
run_test "Pick 3 victims and kill simultaneously" test_pick_victims_and_kill_three_simultaneously
run_test "Confirm quorum-loss vs auto-heal race (cloud-only arbitration)" test_confirm_quorum_loss_race
if [ "$SURVIVOR_OUTCOME" = "gate" ]; then
    run_test "Survivors close the serving gate and stay up (S19, FSM2)" test_survivors_gate_and_stay_up
else
    run_test "Survivors self-drain and exit within ${SURVIVOR_EXIT_BUDGET_S}s (S19)" test_survivors_self_drain_and_exit
fi
run_test "Arm D: auto-heal state during the quorum-loss window" test_arm_d_autoheal_state_in_window
if [ "$SURVIVOR_OUTCOME" = "gate" ]; then
    skip_test "Survivor exit codes are 2 (Runtime.halt(2))" "an armed FSM2 core does not exit; set AETHER_S19_SURVIVOR_OUTCOME=exit for the LEGACY/worker/never-armed path"
    skip_test "Drain-trigger log signature present on survivors" "an armed FSM2 core raises an operator warning on its closing edge, not SELF_DRAIN_INITIATED"
    skip_test "No KV-writes after drain trigger (negative assertion)" "no drain trigger fires on a gated core"
else
    _s19_record_exit_code_step
    run_test "Drain-trigger log signature present on survivors" test_drain_trigger_log_signature_present
    _s19_record_no_kv_writes_step
fi
if [ "$SURVIVOR_OUTCOME" = "gate" ] && [ "${CLOUD_MODE:-false}" = "true" ] && [ "$(cat "$VERDICT_FILE" 2>/dev/null)" != "quorum-held" ]; then
    skip_test "$(_s20_test_label)" "cloud recovery after a full self-drain reaps only VMs confirmed drained; idle gated survivors need an operator stop (or the provider's reap) first, which this harness does not do"
else
    run_test "$(_s20_test_label)" test_cluster_recovers_to_five_on_duty
fi
run_test "Arm D: auto-heal state after recovery" test_arm_d_autoheal_state_after_recovery
print_summary
