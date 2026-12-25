#!/bin/bash
# test-03-scale-down.sh — Scale 7 -> 5 under load
# Runs after scale-up (cluster restored to 5 nodes)
set -euo pipefail

SCRIPT_DIR="$(cd "$(dirname "$0")" && pwd)"
source "${SCRIPT_DIR}/../../lib/common.sh"
source "${SCRIPT_DIR}/../../lib/cluster.sh"
source "${SCRIPT_DIR}/../../lib/load.sh"

LOAD_RPS="${LOAD_RPS:-5}"
LOAD_DURATION="${LOAD_DURATION:-180}"
# Operational event tier — see aether/docs/specs/test-readiness-contract.md §4 (2.0%).
# Single moderate disruption (one node drained); small percentage lost during cutover window.
MAX_ERROR_RATE="${MAX_ERROR_RATE:-2.0}"
ECHO_BLUEPRINT="${ECHO_BLUEPRINT:-org.pragmatica.aether.test:test-echo:1.0.0}"

# No-data-loss marker — pushed before scale-down, resolved after. Files are
# shared across test_* functions via fixed paths (each run_test forks a subshell,
# so in-memory state can't cross function boundaries).
TMPDIR="${TMPDIR:-/tmp}"
MARKER_PUSH_FILE="${TMPDIR}/aether-test-03-marker-$$.bin"
MARKER_SHA_FILE="${TMPDIR}/aether-test-03-marker-$$.sha"
MARKER_PATH_FILE="${TMPDIR}/aether-test-03-marker-$$.path"
MARKER_RESOLVE_FILE="${TMPDIR}/aether-test-03-marker-$$.resolved.bin"
MARKER_PUT_BODY_FILE="${TMPDIR}/aether-test-03-marker-$$.put-body"

cleanup_marker() {
    rm -f "$MARKER_PUSH_FILE" "$MARKER_SHA_FILE" "$MARKER_PATH_FILE" "$MARKER_RESOLVE_FILE" "$MARKER_PUT_BODY_FILE"
}
trap cleanup_marker EXIT

test_seed_config() {
    wait_for_cluster_ready 60
    wait_for_leader 60
    seed_cluster_config
    # Wait for generation to quiesce after previous suite's scale-down — ensures
    # leadership is stable before issuing scale operations (avoids "quorum unavailable"
    # on the first scale call during a brief re-election window).
    await_generation_quiesced "${CLUSTER_ENDPOINT}" "current" 60 || true
}

test_seed_marker() {
    # #426 item 6 / #420 disposition: gate the seed write on generation
    # quiescence before pushing — writing the no-data-loss marker while the
    # cluster is still converging (mid re-election, mid CTM churn from the
    # prior suite) seeds into an in-flux ring, which would make a later
    # resolve failure ambiguous (real data loss vs a routing table that moved
    # before the write ever committed). Poll-with-settle + loud-abort, mirroring
    # 71a4aa599: retry across transient misses (await_generation_quiesced
    # returns 1 on a genuine timeout, 2 when the endpoint was merely
    # unreachable — see lib/generation.sh — neither means "give up
    # immediately"), then hard-fail rather than seed against an unsettled
    # cluster.
    #
    # #426 review follow-up (item 5): pass "" (not the pinned CLUSTER_ENDPOINT)
    # so await_generation_quiesced re-resolves a live endpoint via
    # _resolve_live_endpoint on EVERY attempt (its own `${1:-$(_resolve_live_endpoint)}`
    # default). Re-polling a persistently dead pinned endpoint for all 5
    # attempts would surface as "did not quiesce" — the same misdiagnosis class
    # as #126 (an unreachable-endpoint read misreported as a quiescence
    # failure), even though a live core might have quiesced the whole time.
    local quiesce_attempts=5 quiesce_ok=false i
    for i in $(seq 1 "$quiesce_attempts"); do
        if await_generation_quiesced "" "current" 30; then
            quiesce_ok=true
            break
        fi
        log_warn "test_seed_marker: generation not quiesced yet (attempt ${i}/${quiesce_attempts}) — retrying before seeding the no-data-loss marker"
        sleep 2  # sleep-ok: retry pause, generation not quiesced; attempts are bounded
    done
    if [ "$quiesce_ok" != "true" ]; then
        log_fail "test_seed_marker: cluster did not quiesce after ${quiesce_attempts} attempts — refusing to seed the no-data-loss marker into an in-flux ring"
        return 1
    fi

    # Push a unique random artifact through the management API before any
    # scaling happens. The repository path is unique per test process so reruns
    # never collide. Persisting the SHA-256 + path to disk (rather than env
    # vars) is mandatory: each run_test invocation forks a subshell, so test_
    # functions cannot share in-memory state.
    dd if=/dev/urandom of="$MARKER_PUSH_FILE" bs=1024 count=4 2>/dev/null
    local push_sha
    push_sha=$(shasum -a 256 "$MARKER_PUSH_FILE" | awk '{print $1}')
    printf '%s' "$push_sha" > "$MARKER_SHA_FILE"

    # Unique coordinates: PID + epoch encoded as the qualifier suffix
    # (groupId / artifactId / 1.0.0-<pid>-<epoch> / filename). Version requires
    # numeric major.minor.patch; uniqueness lives in the qualifier, which
    # accepts dashes and digits per QUALIFIER_PATTERN.
    local marker_version="1.0.0-$$-$(date +%s)"
    local marker_path="/repository/org/test/scale-down-marker/${marker_version}/marker.bin"
    printf '%s' "$marker_path" > "$MARKER_PATH_FILE"

    # Gate on MEMBERSHIP settled, not only generation quiescence: the previous suite's scale-up nodes depart PHYSICALLY after
    # the voter count has already flipped (S-triple-prime: the marker PUT, 6 s after Restore_to_5 reported 5 nodes, answered
    # 500 while the DHT ring was still dropping a departing replica). Settled = stage STABLE (an absent targetVoters is the
    # settled state) and the member count equals the voter count, on two reads 2 s apart. Bounded; on timeout it warns and seeds anyway (the PUT
    # below records its body and retries once on 503), so a ring that never settles is attributed, not hidden.
    local settle_rc=0
    _seed_membership_settled "${SEED_MEMBERSHIP_SETTLE_S:-90}" || settle_rc=$?
    # rc 2 is a harness parser bug, already a visible counted FAIL; do not seed on top of it.
    [ "$settle_rc" -eq 2 ] && return 1
    [ "$settle_rc" -eq 0 ] \
        || log_run_warning "test_seed_marker: membership not settled within ${SEED_MEMBERSHIP_SETTLE_S:-90}s (installed=[$(_cluster_voters installedVoters | tr '\n' ' ')] target=[$(_cluster_voters targetVoters | tr '\n' ' ')] members=$(cluster_member_count)) — seeding anyway"

    local status
    # Rotate to a live core before the write — the pinned CLUSTER_ENDPOINT may be a
    # node killed/scaled by a prior step (mirrors the read path in No_data_loss).
    _refresh_mgmt_entry_point || true
    # The response body is RECORDED (it used to go to /dev/null, so the 500 was unattributable). ONE retry, on 503 only
    # (the designed transient refusal: not-admitted / retry later). A 500 is a recovered store failure and is NOT retried:
    # retrying it would mask exactly the defect this step can find.
    status=$(put_artifact_retry_503 "$MARKER_PUSH_FILE" "${CLUSTER_ENDPOINT}${marker_path}" "$MARKER_PUT_BODY_FILE")
    # 200 (not 201): a stored artifact PUT returns the deploy JSON ("uploaded"/"already-present"),
    # same as .jar PUTs. The old 201 reflected the now-fixed bug where non-.jar PUTs were discarded.
    assert_eq "$status" "200" "Marker PUT stored, returned 200 (sha=${push_sha:0:12}…)"
}

test_scale_up_to_7() {
    log_info "Scaling up to 7 nodes first"
    scale_cluster 7
    # Fast-poll variant (see lib/cluster.sh:wait_for_node_count_fast) — avoids
    # the CLI/double-curl per-iter cost that pushed scale-up past 300s on
    # Hetzner remote even when the cluster was actually at 7. Budget 300s: the
    # wait now blocks on REAL provisioning (15s reconciler debounce + CTM
    # provision + join), not the config flip — matches test-02-scale-up.
    wait_for_node_count_fast 7 300
    local count
    count=$(cluster_member_count)
    assert_eq "$count" "7" "Scaled to 7 nodes"
}

test_scale_down_under_load() {
    # Production-like load: hit an app-port slice endpoint (test-echo blueprint
    # deployed by suite harness) rather than the synthetic /health/live. Exercises
    # the slice routing table that gets republished on every generation advance
    # during a scale-down — masked by /health/live which is a node-local probe.
    #
    # Point APP_ENDPOINT at the node hosting the ACTIVE echo slice and probe
    # /api/echo/health until routed (positive readiness). Without this the load hits
    # the dead LB port (LB_PORT=9090, LB module removed) and EVERY request fails — a
    # false 100% error rate that has nothing to do with scale-down drain. Mirrors
    # 02-chaos/test-kill-under-load.sh. WHICH nodes the 7->5 scale-down removes is the product's choice at the
    # scale-down pass, NOT fixed to the two CTM-provisioned nodes: S-triple-prime (and 0120Z) removed the SEEDS core-3 and
    # core-4 and kept both CTM nodes, and the retargeted slice owner (core-4) was a victim. So nothing here may assume the
    # pinned owner survives; the load re-resolves the owner after 3 consecutive failures (start_load's 6th argument).
    retarget_app_endpoint_to_active_slice "$ECHO_BLUEPRINT" "/api/echo/health" 90 \
        || log_warn "scale-down-under-load: could not retarget APP_ENDPOINT to echo owner; load will probe ${APP_ENDPOINT}"

    # Record who is in the cluster and who votes BEFORE the scale-down, so the step line below can say whether the
    # load target was a victim. Recording only: nothing here steers the load unless SCALE_LOAD_TARGET_VICTIM=1.
    local members_before voters_before load_target slice_hosts_before
    members_before=$(cloud_running_cores | sort)
    voters_before=$(_cluster_voters installedVoters)
    load_target="${APP_ENDPOINT}"
    slice_hosts_before=$(slice_hosts_for "$ECHO_BLUEPRINT" all) || slice_hosts_before=""

    start_load "$LOAD_RPS" "$LOAD_DURATION" "GET" "/api/echo/health" "" "$ECHO_BLUEPRINT"
    sleep 5  # sleep-ok: load must run for a while before the scale-down (guess)

    # Scale down to 5
    log_info "Scaling down to 5 under load"
    scale_cluster 5
    # Evidence from every voter the scale-down removes, read while it still runs (it halts seconds after demotion and its
    # log was never available afterwards). Background, bounded, and unable to fail this test (see capture.sh).
    ( capture_at_demotion "$voters_before" ) > /dev/null 2>&1 7>&- &
    local demotion_capture_pid=$!
    proc_track "$demotion_capture_pid"
    # Opt-in reproduction aid (default OFF, no-op): re-aim the load at a node that is leaving, preferring one that hosts the
    # load's slice. See lib/cluster.sh.
    scale_load_retarget_to_victim "$voters_before" "" "$ECHO_BLUEPRINT" > /dev/null

    # Wait for scale-down (fast poll — see test-02-scale-up.sh comment)
    wait_for_node_count_fast 5 180
    log_scale_down_step "$members_before" "$(cloud_running_cores | sort)" "$([ -s "/tmp/load_endpoint_override_$$" ] && cat "/tmp/load_endpoint_override_$$" || printf '%s' "$load_target")" "$slice_hosts_before"

    # Wait for load to complete
    for pid in "${LOAD_PIDS[@]}"; do
        wait "$pid" 2>/dev/null || true
    done

    # The background capture is bounded by its own budget and ssh bounds; reap it anyway so no job outlives this test.
    reap_bg_job "$demotion_capture_pid" "${DEMOTION_REAP_S:-15}"

    local result
    result=$(stop_load)
    assert_error_rate_below "$result" "$MAX_ERROR_RATE" "Scale-down error rate < ${MAX_ERROR_RATE}%"
}

test_5_nodes_healthy() {
    local count
    count=$(cluster_member_count)
    assert_eq "$count" "5" "5 nodes present after scale-down"
    assert_cluster_healthy "Cluster healthy at 5 nodes"
}

test_no_data_loss() {
    # Resolve the marker artifact pushed in test_seed_marker (pre-scale-down)
    # and verify byte-for-byte equality via SHA-256. This is the actual
    # no-data-loss contract: the artifact's bytes round-trip through the DHT
    # across the 7 -> 5 topology change. The previous implementation
    # (assert_ne "$(cluster_events)" "") was a tautology — the events stream
    # is always non-empty, so it asserted nothing about persisted data.

    # Pre-conditions: the seed step must have run and persisted state to disk
    # (each test_* runs in its own subshell, so we communicate via files).
    if [ ! -s "$MARKER_PUSH_FILE" ] || [ ! -s "$MARKER_SHA_FILE" ] || [ ! -s "$MARKER_PATH_FILE" ]; then
        log_fail "Marker state missing — test_seed_marker did not run or failed to persist state"
        return 1
    fi

    local expected_sha marker_path
    expected_sha=$(cat "$MARKER_SHA_FILE")
    marker_path=$(cat "$MARKER_PATH_FILE")

    # Refresh the entry-point — the original CLUSTER_ENDPOINT may now be a
    # drained node. _refresh_mgmt_entry_point rotates the exported var to any
    # live core node and returns non-zero only when every probed port is dead.
    _refresh_mgmt_entry_point || true

    # Resolve from the cluster after scale-down. Capture HTTP status separately
    # from body so we can hard-fail on non-2xx (vs silently passing on a 404
    # body that happens to be non-empty — exactly the trap the linter R3 catches).
    local status
    status=$(curl -sk -o "$MARKER_RESOLVE_FILE" -w "%{http_code}" \
        -H "X-API-Key: ${API_KEY}" \
        "${CLUSTER_ENDPOINT}${marker_path}")
    assert_eq "$status" "200" "Marker GET returned 200 after scale-down (path=${marker_path})" || return 1

    # Size sanity (4096 bytes seeded by dd). Catches the case where the cluster
    # returns 200 with an empty/truncated body — not strictly required given
    # the SHA-256 check, but yields a clearer failure mode.
    local resolved_size expected_size
    resolved_size=$(wc -c < "$MARKER_RESOLVE_FILE" | tr -d ' ')
    expected_size=$(wc -c < "$MARKER_PUSH_FILE" | tr -d ' ')
    assert_eq "$resolved_size" "$expected_size" "Resolved size matches pushed size (${expected_size} bytes)" || return 1

    # The non-fakeable assertion: SHA-256 equality. If the DHT lost or corrupted
    # the artifact across the topology change, this check fails.
    local resolve_sha
    resolve_sha=$(shasum -a 256 "$MARKER_RESOLVE_FILE" | awk '{print $1}')
    assert_eq "$resolve_sha" "$expected_sha" "Marker SHA-256 survived 7->5 scale-down"
}

run_test "Seed cluster config" test_seed_config
run_test "Seed no-data-loss marker" test_seed_marker
run_test "Scale up to 7" test_scale_up_to_7
run_test "Scale down 7 -> 5 under load" test_scale_down_under_load
run_test "5 nodes healthy" test_5_nodes_healthy
run_test "No data loss" test_no_data_loss
print_summary
