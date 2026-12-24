// SPDX-License-Identifier: Apache-2.0
// Copyright (c) 2025 Pragmatica Labs - Sergiy Yevtushenko
// Licensed under the Apache License, Version 2.0. See LICENSE-APACHE-2.0 in the repository root for full terms.
package org.pragmatica.cluster.consensus.rabia;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.pragmatica.cluster.state.kvstore.KVCommand;
import org.pragmatica.cluster.state.kvstore.StaleSubmission;
import org.pragmatica.consensus.ConsensusError;
import org.pragmatica.consensus.NodeId;
import org.pragmatica.consensus.rabia.CorrelationId;
import org.pragmatica.consensus.rabia.RabiaEngine;
import org.pragmatica.consensus.rabia.SubmissionIds;
import org.pragmatica.consensus.rabia.infrastructure.TestCluster;
import org.pragmatica.consensus.rabia.infrastructure.TestCluster.StringKey;
import org.pragmatica.lang.Cause;
import org.pragmatica.lang.Promise;
import org.pragmatica.lang.Result;
import org.pragmatica.utility.ULID;

import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;
import static org.junit.jupiter.api.Assertions.fail;
import static org.pragmatica.lang.io.TimeSpan.timeSpan;

/// #4334: a restarted node may mint a submission id before it adopted its first sync, and repeat that id once it is active. A key that a
/// newer submission changed in between keeps its value: the repeated submission is refused, typed. The next submission of the node passes.
class SubmissionMintedBeforeSyncTest {
    private static final StringKey KEY = StringKey.key("k");
    private static final StringKey OTHER = StringKey.key("other");
    private static final long HOUR_MILLIS = 3_600_000L;

    /// Behind, so that the id minted before the sync is below the newer write's even when both are minted in one millisecond.
    private final SubmissionIds restartedIds = SubmissionIds.submissionIds(() -> System.currentTimeMillis() - HOUR_MILLIS);
    private NodeId running;
    private NodeId restarted;
    private TestCluster cluster;

    @BeforeEach
    void setUp() {
        cluster = new TestCluster(3);
        running = cluster.ids().getFirst();
        restarted = cluster.ids().getLast();
        cluster.awaitStart();
        cluster.submitAndWait(running, put("first"));
        restartWithoutPeers();
    }

    @AfterEach
    void tearDown() {
        Promise.allOf(cluster.engines().values().stream().map(RabiaEngine::stop).toList()).await(timeSpan(10).seconds());
    }

    @Test
    void apply_repeatingAnIdMintedBeforeTheFirstSync_isRefusedWhereANewerWriteChangedTheKey_andANewSubmissionPasses() {
        var minted = restartedIds.next();

        assertThat(causeOf(submit(minted, "late"))).isInstanceOf(ConsensusError.NodeInactive.class);
        cluster.submitAndWait(running, put("newer"));
        cluster.network().healPartitions();
        cluster.awaitNode(restarted);

        var refusal = causeOf(submit(minted, "late"));

        assertThat(refusal).isInstanceOf(StaleSubmission.class);
        assertThat(ULID.parse(((StaleSubmission) refusal).refusingStamp()).unwrap()).isGreaterThan(minted.stamp().unwrap());
        assertValueOnBoth("newer");

        submit(restartedIds.next(), "again").onFailure(cause -> fail("a new submission was refused: " + cause.message()));
        assertValueOnBoth("again");
    }

    /// The node comes back under its id with an empty store and engine, and no message passes between it and the others.
    private void restartWithoutPeers() {
        cluster.disconnect(restarted);
        cluster.engines().get(restarted).stop().await(timeSpan(10).seconds());
        cluster.network().createPartition(List.of(restarted), cluster.network().connectedNodes());
        cluster.addNewNode(restarted, restartedIds);
    }

    /// The write to another key is a later slot: once `running` answered it, `running` has applied every slot before it.
    private void assertValueOnBoth(String expected) {
        cluster.submitAndWait(running, new KVCommand.Put<>(OTHER, expected));

        assertThat(cluster.stores().get(running).snapshot()).containsEntry(KEY, expected);
        assertThat(cluster.stores().get(restarted).snapshot()).containsEntry(KEY, expected);
    }

    private Result<List<Object>> submit(CorrelationId submissionId, String value) {
        return cluster.engines().get(restarted).<Object>apply(submissionId, List.of(put(value))).await(timeSpan(10).seconds());
    }

    private static Cause causeOf(Result<List<Object>> result) {
        return result.fold(cause -> cause, applied -> fail("the submission was applied: " + applied));
    }

    private static KVCommand<StringKey> put(String value) {
        return new KVCommand.Put<>(KEY, value);
    }
}
