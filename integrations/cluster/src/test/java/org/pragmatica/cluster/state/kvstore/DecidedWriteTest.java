// SPDX-License-Identifier: Apache-2.0
// Copyright (c) 2025 Pragmatica Labs - Sergiy Yevtushenko
// Licensed under the Apache License, Version 2.0. See LICENSE-APACHE-2.0 in the repository root for full terms.
package org.pragmatica.cluster.state.kvstore;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;

import org.junit.jupiter.api.Test;
import org.pragmatica.cluster.state.kvstore.DecidedWrite.Decision;
import org.pragmatica.lang.Cause;
import org.pragmatica.lang.Functions.Fn1;
import org.pragmatica.lang.Option;
import org.pragmatica.lang.Promise;
import org.pragmatica.lang.Result;
import org.pragmatica.lang.utils.Causes;
import org.pragmatica.utility.ULID;

import static org.assertj.core.api.Assertions.assertThat;


/// #4334: a write refused as older is decided again from the committed values of all its keys, at most three times, and never ends as
/// applied when it was not. The single-key form is pinned by [EnsureWriteTest].
class DecidedWriteTest {
    private record Key(String asString) implements StructuredKey {}

    private static final Key A = new Key("a");
    private static final Key B = new Key("b");
    private static final Cause STALE = StaleSubmission.staleSubmission(A, ULID.NIL, 7);
    private static final Cause OTHER_FAILURE = Causes.cause("no quorum");
    private static final Cause WRONG_NOW = Causes.cause("the newer write wins");
    /// Past this many refusals the script lets a write through, so a writer without a bound ends as applied instead of running forever.
    private static final int REFUSALS_BEFORE_GIVING_IN = 20;

    private final Map<String, Object> store = new TreeMap<>();
    private final List<List<KVCommand<Key>>> writes = new ArrayList<>();
    private Cause refusal = STALE;
    private int refusalsLeft = 1;

    @Test
    void submit_decidesFromTheCommittedValueOfEveryKey_andWritesTheNewCommands() {
        store.put("b", 5);

        assertThat(submit(held -> write(List.of(put(A, 10 + held.get(1).or(0)))))).isEqualTo(Result.success("applied"));
        assertThat(writes).containsExactly(first(), List.of(put(A, 15)));
    }

    @Test
    void submit_endsAsDecided_withoutWritingAgain() {
        assertThat(submit(_ -> new Decision.Done<>("already there"))).isEqualTo(Result.success("already there"));
        assertThat(writes).containsExactly(first());
    }

    @Test
    void submit_failsWithTheCauseOfTheDecision_withoutWritingAgain() {
        assertThat(submit(_ -> new Decision.GiveUp<>(WRONG_NOW))).isEqualTo(WRONG_NOW.result());
        assertThat(writes).containsExactly(first());
    }

    @Test
    void submit_failsAsNotSettled_whenEverySubmissionIsRefused() {
        refusalsLeft = REFUSALS_BEFORE_GIVING_IN;

        assertThat(submit(_ -> write(first())).<Object> fold(cause -> cause,
                                                             result -> "succeeded with " + result)).as("a write that was never applied")
                                                                                                   .isInstanceOf(EnsureWrite.NotSettled.class);
        assertThat(writes).hasSize(DecidedWrite.MAX_SUBMISSIONS);
    }

    @Test
    void submit_returnsAnyOtherFailure_withoutADecision() {
        refusal = OTHER_FAILURE;

        assertThat(submit(_ -> new Decision.Done<>("decided"))).isEqualTo(OTHER_FAILURE.result());
        assertThat(writes).containsExactly(first());
    }

    private Result<String> submit(Fn1<Decision<Key, String>, List<Option<Integer>>> decide) {
        return DecidedWrite.<Key, Integer, String> decidedWrite(this::apply, List.of(A, B), Integer.class, decide)
                           .submit(write(first()))
                           .await();
    }

    private Promise<List<Object>> apply(List<KVCommand<Key>> commands) {
        if (commands.getFirst() instanceof KVCommand.Get<?>) {
            return Promise.success(commands.stream()
                                           .map(command -> (Object) Option.option(store.get(command.key().asString())))
                                           .toList());
        }

        writes.add(commands);

        return refusalsLeft-- > 0
               ? refusal.promise()
               : Promise.success(List.of("applied"));
    }

    private static Decision.Write<Key, String> write(List<KVCommand<Key>> commands) {
        return new Decision.Write<>(commands, _ -> "applied");
    }

    private static List<KVCommand<Key>> first() {
        return List.of(put(A, 1), put(B, 1));
    }

    private static KVCommand<Key> put(Key key, int value) {
        return new KVCommand.Put<>(key, value);
    }
}
