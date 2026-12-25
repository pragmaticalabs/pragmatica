// SPDX-License-Identifier: Apache-2.0
// Copyright (c) 2025 Pragmatica Labs - Sergiy Yevtushenko
// Licensed under the Apache License, Version 2.0. See LICENSE-APACHE-2.0 in the repository root for full terms.
package org.pragmatica.cluster.state.kvstore;

import org.junit.jupiter.api.Test;
import org.pragmatica.cluster.state.kvstore.EnsureWrite.NotSettled;
import org.pragmatica.cluster.state.kvstore.EnsureWrite.Outcome;
import org.pragmatica.lang.Cause;
import org.pragmatica.lang.Option;
import org.pragmatica.lang.Promise;
import org.pragmatica.lang.Result;
import org.pragmatica.lang.utils.Causes;
import org.pragmatica.utility.ULID;

import java.util.ArrayList;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;

/// A write that only wants its value to be there (#4334): refused as older than a newer write, it ends by what the key holds, and
/// it is submitted again only when the key holds nothing.
class EnsureWriteTest {
    private record Key(String id) implements StructuredKey {}

    private static final Key KEY = new Key("key");
    private static final Cause STALE = StaleSubmission.staleSubmission(KEY, ULID.NIL, 7);
    private static final Cause OTHER_FAILURE = Causes.cause("no quorum");
    /// Past this many refusals the script lets a write through, so a writer without a bound ends as applied instead of running forever.
    private static final int REFUSALS_BEFORE_GIVING_IN = 20;

    private final List<KVCommand<Key>> submitted = new ArrayList<>();
    private Option<Object> held = Option.none();
    private Cause refusal = STALE;
    private int refusalsLeft;

    @Test
    void submit_returnsTheApplierResults_whenTheWriteIsApplied() {
        assertThat(ensure("mine")).isEqualTo(Result.success(new Outcome.Applied<>(List.<Object> of("applied"))));
        assertThat(submitted).containsExactly(put());
    }

    @Test
    void submit_endsAsHeld_whenTheNewerWritePutTheWantedValue() {
        refusedOver(Option.some("mine"));

        assertThat(ensure("mine")).isEqualTo(Result.success(new Outcome.AlreadyHeld<>("mine")));
        assertThat(submitted).as("one write, then one read ordered after its refusal").containsExactly(put(), get());
    }

    @Test
    void submit_handsTheOtherValueBack_withoutWritingAgain() {
        refusedOver(Option.some("theirs"));

        assertThat(ensure("mine")).isEqualTo(Result.success(new Outcome.Superseded<>("theirs")));
        assertThat(submitted).containsExactly(put(), get());
    }

    @Test
    void submit_writesAgain_whenTheNewerWriteWasARemoval() {
        refusedOver(Option.none());

        assertThat(ensure("mine")).isEqualTo(Result.success(new Outcome.Applied<>(List.<Object> of("applied"))));
        assertThat(submitted).containsExactly(put(), get(), put());
    }

    @Test
    void submit_failsAsNotSettled_whenEverySubmissionLosesToARemoval() {
        refusalsLeft = REFUSALS_BEFORE_GIVING_IN;

        assertThat(ensure("mine").<Object> fold(cause -> cause,
                                                outcome -> "succeeded with " + outcome)).as("the submissions must be bounded")
                                                                                        .isInstanceOf(NotSettled.class);
        assertThat(submitted.stream().filter(put()::equals)).hasSize(DecidedWrite.MAX_SUBMISSIONS);
    }

    @Test
    void submit_returnsAnyOtherFailure_withoutReadingTheKey() {
        refusedOver(Option.some("mine"));
        refusal = OTHER_FAILURE;

        assertThat(ensure("mine")).isEqualTo(OTHER_FAILURE.result());
        assertThat(submitted).containsExactly(put());
    }

    @Test
    void submit_fails_whenTheReadAnswersAValueOfAnotherType() {
        refusedOver(Option.some(42));

        assertThat(ensure("mine").isFailure()).as("a foreign value is neither the wanted one nor an absent one").isTrue();
        assertThat(submitted).containsExactly(put(), get());
    }

    private void refusedOver(Option<Object> committed) {
        held = committed;
        refusalsLeft = 1;
    }

    private Result<Outcome<String>> ensure(String value) {
        return EnsureWrite.<Key, String> ensureWrite(this::apply, KEY, EnsureWriteTest::put, String.class, value::equals)
                          .submit()
                          .await();
    }

    private Promise<List<Object>> apply(List<KVCommand<Key>> commands) {
        submitted.addAll(commands);

        if (commands.getFirst() instanceof KVCommand.Get<?>) {
            return Promise.success(List.of(held));
        }

        return refusalsLeft-- > 0
               ? refusal.promise()
               : Promise.success(List.of("applied"));
    }

    private static KVCommand<Key> put() {
        return new KVCommand.Put<>(KEY, "mine");
    }

    private static KVCommand<Key> get() {
        return new KVCommand.Get<>(KEY);
    }
}
