// SPDX-License-Identifier: Apache-2.0
// Copyright (c) 2025 Pragmatica Labs - Sergiy Yevtushenko
// Licensed under the Apache License, Version 2.0. See LICENSE-APACHE-2.0 in the repository root for full terms.
package org.pragmatica.cluster.consensus.rabia;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.pragmatica.consensus.rabia.infrastructure.TestCluster;
import org.pragmatica.consensus.rabia.infrastructure.TestCluster.StringKey;
import org.pragmatica.cluster.state.kvstore.KVCommand;
import org.pragmatica.cluster.state.kvstore.StaleSubmission;
import org.pragmatica.consensus.NodeId;
import org.pragmatica.consensus.rabia.RabiaEngine;
import org.pragmatica.consensus.rabia.SubmissionIds;
import org.pragmatica.lang.Promise;
import org.pragmatica.lang.Result;
import org.pragmatica.utility.ULID;

import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;
import static org.junit.jupiter.api.Assertions.fail;
import static org.pragmatica.lang.io.TimeSpan.timeSpan;

/// #4334: once the refusal that carries stamp S reached a node, every submission it mints is above S. A node whose clock is behind is
/// refused once, and its next submission is admitted.
class SubmissionMintFloorTest {
    private static final long HOUR_MILLIS = 3_600_000L;
    private static final StringKey KEY = StringKey.key("k");

    private static final int BEHIND = 1;

    private NodeId onTime;
    private NodeId behind;
    private TestCluster cluster;

    @BeforeEach
    void setUp() {
        cluster = new TestCluster(3, SubmissionMintFloorTest::submissionIds);
        onTime = cluster.ids().getFirst();
        behind = cluster.ids().get(BEHIND);
        cluster.awaitStart();
    }

    @AfterEach
    void tearDown() {
        Promise.allOf(cluster.engines().values().stream().map(RabiaEngine::stop).toList()).await(timeSpan(10).seconds());
    }

    @Test
    void apply_fromANodeBehind_isRefusedOnceAndTheNextSubmissionIsAdmitted() {
        cluster.submitAndWait(onTime, put("first"));

        var refused = submit("second");

        refused.onSuccessRun(() -> fail("a stamp an hour behind was admitted"))
               .onFailure(cause -> assertThat(cause).isInstanceOf(StaleSubmission.class));

        var refusing = ULID.parse(refused.fold(cause -> ((StaleSubmission) cause).refusingStamp(), _ -> "")).unwrap();

        assertThat(cluster.engines().get(behind).submissionIds().next().stamp().unwrap()).isGreaterThan(refusing);

        submit("third").onFailure(cause -> fail("refused again: " + cause.message()));
    }

    private Result<List<Object>> submit(String value) {
        return cluster.engines().get(behind).<Object>apply(List.of(put(value))).await(timeSpan(10).seconds());
    }

    private static SubmissionIds submissionIds(int node) {
        return node == BEHIND
               ? SubmissionIds.submissionIds(() -> System.currentTimeMillis() - HOUR_MILLIS)
               : SubmissionIds.submissionIds();
    }

    private static KVCommand<StringKey> put(String value) {
        return new KVCommand.Put<>(KEY, value);
    }
}
