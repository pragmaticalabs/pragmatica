// SPDX-License-Identifier: BUSL-1.1
// Copyright (c) 2025 Pragmatica Labs - Sergiy Yevtushenko
// Licensed under Business Source License 1.1. Change Date: 2030-01-01. Change License: Apache-2.0.
// See LICENSE in the repository root for full terms.
package org.pragmatica.aether.http;

import org.junit.jupiter.api.Test;
import org.pragmatica.aether.artifact.Artifact;
import org.pragmatica.aether.http.TwoCoreCluster.Fate;
import org.pragmatica.aether.slice.MethodHandle;
import org.pragmatica.aether.slice.SliceInvokerFacade;
import org.pragmatica.aether.slice.kvstore.AetherKey.NodeRoutesKey;
import org.pragmatica.cluster.state.kvstore.IncarnationMismatch;
import org.pragmatica.consensus.NodeId;
import org.pragmatica.consensus.SubmissionRefusal;
import org.pragmatica.lang.Promise;
import org.pragmatica.lang.Result;
import org.pragmatica.lang.Unit;
import org.pragmatica.lang.type.TypeToken;
import org.pragmatica.lang.utils.Causes;
import org.pragmatica.utility.ULID;

import org.junit.jupiter.api.Assertions;

import static org.assertj.core.api.Assertions.assertThat;
import static org.pragmatica.lang.io.TimeSpan.timeSpan;

/// #4333: the attempts of one route publication are one submission. An attempt that timed out and commits late must not
/// overwrite what was written after the retry committed.
class HttpRoutePublisherSubmissionRetryTest {
    private static final NodeId SELF = NodeId.nodeId("self").unwrap();
    private static final Artifact ARTIFACT = Artifact.artifact("org.example:stub:1.0.0").unwrap();
    private static final NodeRoutesKey KEY = NodeRoutesKey.nodeRoutesKey(SELF, ARTIFACT);

    @Test
    void publishRoutes_everyAttemptCarriesTheSameIdAndCommands() {
        var cluster = TwoCoreCluster.oneCore(SELF);
        cluster.script(Fate.STAYS_PENDING, Fate.STAYS_PENDING, Fate.COMMITS);

        assertSucceeds(publish(publisher(cluster)));

        var attempts = cluster.attempts();
        assertThat(attempts).hasSize(3);
        assertThat(attempts).extracting(TwoCoreCluster.Attempt::submissionId).containsOnly(attempts.getFirst().submissionId());
        assertThat(attempts).extracting(TwoCoreCluster.Attempt::commands).containsOnly(attempts.getFirst().commands());
    }

    @Test
    void publishRoutes_twoPublications_areTwoSubmissions() {
        var cluster = TwoCoreCluster.oneCore(SELF);
        var publisher = publisher(cluster);

        assertSucceeds(publish(publisher));
        assertSucceeds(publisher.unpublishRoutes(ARTIFACT));
        assertSucceeds(publish(publisher));

        assertThat(cluster.attempts()).extracting(TwoCoreCluster.Attempt::submissionId).doesNotHaveDuplicates();
        assertThat(cluster.stored(KEY)).as("the second publication is written, not taken for the first").isNotNull();
    }

    @Test
    void publishRoutes_firstAttemptDeliveredAfterALaterWrite_theLaterWriteStands() {
        assertLaterWriteStands(TwoCoreCluster.oneCore(SELF));
    }

    @Test
    void publishRoutes_retryReachesAnotherCore_theLaterWriteStands() {
        var cluster = TwoCoreCluster.alternatingCores(SELF);

        assertLaterWriteStands(cluster);

        assertThat(cluster.attempts().get(1).core()).as("control: the retry went to the other core")
                                                    .isNotEqualTo(cluster.attempts().get(0).core());
    }

    @Test
    void publishRoutes_retryAfterTheCommit_succeedsWithoutASecondSlot() {
        var cluster = TwoCoreCluster.alternatingCores(SELF);
        cluster.script(Fate.COMMITS_UNANSWERED);

        assertSucceeds(publish(publisher(cluster)));

        assertThat(cluster.attempts()).as("the lost answer was retried once").hasSize(2);
        assertThat(cluster.slotCount()).as("the retry took no slot").isEqualTo(1);
    }

    @Test
    void publishRoutes_outcomeUnknown_isNotSuccess() {
        assertIsNotSuccess(Fate.OUTCOME_UNKNOWN);
    }

    @Test
    void publishRoutes_committedButNotReportedApplied_isNotSuccess() {
        assertIsNotSuccess(Fate.COMMITTED_NOT_APPLIED);
    }

    /// #4334: the same submission is refused every time, so the refusal goes to the caller and nothing is sent again.
    @Test
    void publishRoutes_refused_isTheOutcome_andIsNotSentAgain() {
        var cluster = TwoCoreCluster.oneCore(SELF);
        cluster.script(Fate.REFUSED);

        publish(publisher(cluster)).await(timeSpan(10).seconds())
                                   .onSuccess(_ -> Assertions.fail("a refused publication must not succeed"))
                                   .onFailure(cause -> assertThat(cause).isInstanceOf(SubmissionRefusal.class));
        assertThat(cluster.attempts()).as("the refused submission is not sent again").hasSize(1);
        assertThat(cluster.stored(KEY)).as("nothing was applied").isNull();
    }

    /// #4334: a publication decided under another cluster incarnation is not sent again either; the next one is a new submission.
    @Test
    void publishRoutes_decidedUnderAnotherIncarnation_isNotSentAgain_andTheNextPublicationIsANewSubmission() {
        var cluster = TwoCoreCluster.oneCore(SELF);
        cluster.script(Fate.DECIDED_ELSEWHERE);
        var publisher = publisher(cluster);

        publish(publisher).await(timeSpan(10).seconds())
                          .onSuccess(_ -> Assertions.fail("a refused publication must not succeed"))
                          .onFailure(cause -> assertThat(cause).isInstanceOf(IncarnationMismatch.class));
        assertThat(cluster.attempts()).as("the refused submission is not sent again").hasSize(1);

        assertSucceeds(publish(publisher));
        assertThat(cluster.attempts()).extracting(TwoCoreCluster.Attempt::submissionId).doesNotHaveDuplicates().hasSize(2);
    }

    /// #4334: a node that was told of a refusing stamp mints its next publication above it, whatever its own clock says.
    @Test
    void publishRoutes_afterTheNodeWasToldOfARefusingStamp_isSubmittedAboveIt() {
        var cluster = TwoCoreCluster.oneCore(SELF);
        var refusing = ULID.ulidAbove(ULID.NIL, System.currentTimeMillis() + 3_600_000L);
        cluster.submissionIds().raiseTo(refusing);

        assertSucceeds(publish(publisher(cluster)));

        assertThat(cluster.attempts().getFirst().submissionId().stamp().unwrap()).isGreaterThan(refusing);
    }

    private static void assertIsNotSuccess(Fate fate) {
        var cluster = TwoCoreCluster.oneCore(SELF);
        cluster.script(fate, fate, fate);

        assertThat(publish(publisher(cluster)).await(timeSpan(10).seconds()).isFailure()).as("%s must not end the loop as success", fate)
                                                                                         .isTrue();
        assertThat(cluster.attempts()).as("every attempt was used").hasSize(3);
    }

    private static void assertLaterWriteStands(TwoCoreCluster cluster) {
        var publisher = publisher(cluster);
        cluster.script(Fate.STAYS_PENDING, Fate.COMMITS);

        assertSucceeds(publish(publisher));
        assertThat(cluster.stored(KEY)).as("control: the retry committed the routes").isNotNull();
        assertSucceeds(publisher.unpublishRoutes(ARTIFACT));
        cluster.deliverPending();

        assertThat(cluster.stored(KEY)).as("the late first attempt must not bring withdrawn routes back").isNull();
        assertThat(cluster.slotCount()).isEqualTo(2);
    }

    private static HttpRoutePublisher publisher(TwoCoreCluster cluster) {
        return HttpRoutePublisher.httpRoutePublisher(SELF, cluster);
    }

    private static Promise<Unit> publish(HttpRoutePublisher publisher) {
        return publisher.publishRoutes(ARTIFACT, HttpRoutePublisherSubmissionRetryTest.class.getClassLoader(), new StubRouteSlice(), stubInvokerFacade());
    }

    private static void assertSucceeds(Promise<Unit> write) {
        write.await(timeSpan(10).seconds())
             .onFailure(cause -> Assertions.fail("the write must succeed: " + cause.message()));
    }

    private static SliceInvokerFacade stubInvokerFacade() {
        return new SliceInvokerFacade() {
            @Override
            public <R, T> Result<MethodHandle<R, T>> methodHandle(String sliceArtifact,
                                                                  String methodName,
                                                                  TypeToken<T> requestType,
                                                                  TypeToken<R> responseType) {
                return Causes.cause("stub invoker facade").result();
            }
        };
    }
}
