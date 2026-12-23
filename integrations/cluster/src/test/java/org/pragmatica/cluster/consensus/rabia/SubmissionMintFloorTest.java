// SPDX-License-Identifier: Apache-2.0
// Copyright (c) 2025 Pragmatica Labs - Sergiy Yevtushenko
// Licensed under the Apache License, Version 2.0. See LICENSE-APACHE-2.0 in the repository root for full terms.
package org.pragmatica.cluster.consensus.rabia;

import java.util.List;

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

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import static org.pragmatica.lang.io.TimeSpan.timeSpan;
import static org.awaitility.Awaitility.await;
import static org.assertj.core.api.Assertions.assertThat;
import static org.junit.jupiter.api.Assertions.fail;


/// #4334: a node mints above every stamp it received, in a decision or in a refusal. A node whose clock is behind is therefore admitted at
/// once where it received the newer write, and is refused once where it only holds that write from a snapshot.
class SubmissionMintFloorTest {
    private static final long HOUR_MILLIS = 3_600_000L;
    private static final StringKey KEY = StringKey.key("k");
    private static final StringKey OTHER = StringKey.key("other");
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
    void apply_fromANodeBehindThatReceivedTheNewerStamp_isAdmittedAtOnce() {
        cluster.submitAndWait(onTime, put("first"));
        cluster.awaitAppliedEverywhere(KEY);
        submit("second").onFailure(cause -> fail("refused: " + cause.message()));
        assertThat(cluster.stores().get(behind).snapshot()).containsEntry(KEY, "second");
    }

    /// A snapshot brings the value without its stamp to the mint floor, so the node cannot mint above it until a refusal names it.
    @Test
    void apply_fromANodeBehindThatNeverReceivedTheStamp_isRefusedOnceAndTheNextSubmissionIsAdmitted() {
        cluster.submitAndWait(onTime, put("first"));
        restartBehindFromASnapshot();
        var refusing = refusingStamp(submit("second"));

        assertThat(cluster.engines().get(behind).submissionIds().next().stamp().unwrap()).isGreaterThan(refusing);
        submit("third").onFailure(cause -> fail("refused again: " + cause.message()));
    }

    /// Two writes of different age in one snapshot: the refusal of the older key does not take the node past the newer stamp, so the newer
    /// key refuses it too, and each write lands when it is repeated.
    @Test
    void apply_toTwoKeysFromANodeBehindASnapshot_isRefusedForEachAndTheRepeatsLand() {
        cluster.submitAndWait(onTime, put("first"));
        awaitTheNextMillisecond();
        cluster.submitAndWait(onTime, put(OTHER, "first"));
        cluster.awaitAppliedEverywhere(OTHER);
        restartBehindFromASnapshot();
        assertThat(cluster.stores().get(behind).snapshot()).containsEntry(OTHER, "first");
        var older = refusingStamp(submit("second"));
        var newer = refusingStamp(submit(OTHER, "second"));

        assertThat(newer).isGreaterThan(older);
        submit("second").onFailure(cause -> fail("repeat refused: " + cause.message()));
        submit(OTHER, "second").onFailure(cause -> fail("repeat refused: " + cause.message()));
        assertThat(cluster.stores().get(behind).snapshot()).containsEntry(KEY, "second").containsEntry(OTHER, "second");
    }

    private static void awaitTheNextMillisecond() {
        var written = System.currentTimeMillis();

        await().until(() -> System.currentTimeMillis() > written);
    }

    private static ULID refusingStamp(Result<List<Object>> refused) {
        refused.onSuccessRun(() -> fail("a stamp an hour behind was admitted"))
               .onFailure(cause -> assertThat(cause).isInstanceOf(StaleSubmission.class));

        return ULID.parse(refused.fold(cause -> ((StaleSubmission) cause).refusingStamp(), _ -> "")).unwrap();
    }

    private void restartBehindFromASnapshot() {
        cluster.awaitAppliedEverywhere(KEY);
        cluster.disconnect(behind);
        cluster.engines().get(behind).stop().await(timeSpan(10).seconds());
        cluster.addNewNode(behind, submissionIds(BEHIND));
        cluster.awaitNode(behind);
        assertThat(cluster.stores().get(behind).snapshot()).as("the value came with the snapshot")
                  .containsEntry(KEY, "first");
    }

    private Result<List<Object>> submit(String value) {
        return submit(KEY, value);
    }

    private Result<List<Object>> submit(StringKey key, String value) {
        return cluster.engines()
                      .get(behind)
                      .<Object> apply(List.of(put(key, value)))
                      .await(timeSpan(10).seconds());
    }

    private static SubmissionIds submissionIds(int node) {
        return node == BEHIND
               ? SubmissionIds.submissionIds(() -> System.currentTimeMillis() - HOUR_MILLIS)
               : SubmissionIds.submissionIds();
    }

    private static KVCommand<StringKey> put(String value) {
        return put(KEY, value);
    }

    private static KVCommand<StringKey> put(StringKey key, String value) {
        return new KVCommand.Put<>(key, value);
    }
}
