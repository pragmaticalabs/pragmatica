// SPDX-License-Identifier: Apache-2.0
// Copyright (c) 2025 Pragmatica Labs - Sergiy Yevtushenko
// Licensed under the Apache License, Version 2.0. See LICENSE-APACHE-2.0 in the repository root for full terms.
package org.pragmatica.cluster.state.kvstore;

import java.util.List;
import java.util.stream.IntStream;

import org.pragmatica.lang.Cause;
import org.pragmatica.lang.Functions.Fn1;
import org.pragmatica.lang.Option;
import org.pragmatica.lang.Promise;
import org.pragmatica.lang.Result;
import org.pragmatica.lang.utils.Causes;


/// A write derived from what its submitter read before (#4334). When the applier refuses the submission as older than a newer write of its
/// keys ([StaleSubmission]), nothing of it was applied and the read it came from is old. Then `keys` are read again and `decide` gets their
/// values, in the order of `keys`: the work is done, these commands are to be written, or the writer gives up with a cause.
///
/// The read is one batch of [KVCommand.Get] through the same `cluster` apply, so it is ordered after the refused submission and holds the
/// write that refused it, also on a worker whose mirror is behind.
///
/// At most [#MAX_SUBMISSIONS] submissions, then the failure is [EnsureWrite.NotSettled]. Never sleeps. Any other failure, of a submission or of
/// the read, is returned as it is. A submission that is applied ends the write with `applied`, whose results can still report a refusal by a fence.
public record DecidedWrite<K extends StructuredKey, V, R>(Fn1<Promise<List<Object>>, List<KVCommand<K>>> cluster,
                                                          List<K> keys,
                                                          Class<V> valueClass,
                                                          Fn1<Decision<K, R>, List<Option<V>>> decide,
                                                          Fn1<R, List<Object>> applied) {
    /// A submission after a refusal is minted above the refusing stamp, so each further one is needed only when one more newer write won.
    public static final int MAX_SUBMISSIONS = 3;

    public static <K extends StructuredKey, V, R> DecidedWrite<K, V, R> decidedWrite(Fn1<Promise<List<Object>>, List<KVCommand<K>>> cluster,
                                                                                     List<K> keys,
                                                                                     Class<V> valueClass,
                                                                                     Fn1<Decision<K, R>, List<Option<V>>> decide,
                                                                                     Fn1<R, List<Object>> applied) {
        return new DecidedWrite<>(cluster, List.copyOf(keys), valueClass, decide, applied);
    }

    /// What follows from the committed values after a refusal.
    public sealed interface Decision<K extends StructuredKey, R> {
        /// Nothing is left to write.
        record Done<K extends StructuredKey, R>(R result) implements Decision<K, R> {}

        /// Submit these commands as a new submission.
        record Write<K extends StructuredKey, R>(List<KVCommand<K>> commands) implements Decision<K, R> {}

        /// The newer write makes this one wrong.
        record GiveUp<K extends StructuredKey, R>(Cause cause) implements Decision<K, R> {}
    }

    public Promise<R> submit(List<KVCommand<K>> commands) {
        return submission(commands, 1);
    }

    private Promise<R> submission(List<KVCommand<K>> commands, int number) {
        return cluster.apply(commands)
                      .fold(result -> result.fold(cause -> afterFailure(cause, number),
                                                  results -> Promise.success(applied.apply(results))));
    }

    private Promise<R> afterFailure(Cause cause, int number) {
        return cause instanceof StaleSubmission
               ? committed().flatMap(held -> decided(decide.apply(held), number))
               : cause.promise();
    }

    private Promise<R> decided(Decision<K, R> decision, int number) {
        return switch (decision) {
            case Decision.Done<K, R> done -> Promise.success(done.result());
            case Decision.GiveUp<K, R> giveUp -> giveUp.cause().promise();
            case Decision.Write<K, R> write -> submissionAfter(write.commands(), number);
        };
    }

    private Promise<R> submissionAfter(List<KVCommand<K>> commands, int number) {
        return number < MAX_SUBMISSIONS
               ? submission(commands, number + 1)
               : EnsureWrite.NotSettled.notSettled(keyNames(), number).promise();
    }

    private Promise<List<Option<V>>> committed() {
        return cluster.apply(keys.stream().map(key -> (KVCommand<K>) new KVCommand.Get<>(key)).toList())
                      .flatMap(results -> heldValues(results).async());
    }

    /// Exactly one answer per `Get`. Anything else is a failed read, never "no value".
    private Result<List<Option<V>>> heldValues(List<Object> results) {
        return results.size() == keys.size()
               ? Result.allOf(IntStream.range(0,
                                              keys.size())
                                       .mapToObj(index -> heldValue(keys.get(index),
                                                                    results.get(index)))
                                       .toList())
               : malformed(keyNames(), results).result();
    }

    private Result<Option<V>> heldValue(K key, Object result) {
        return result instanceof Option<?> answer
               ? answer.fold(() -> Result.success(Option.none()),
                             value -> typed(key, value))
               : malformed(key.asString(), result).result();
    }

    private Result<Option<V>> typed(K key, Object value) {
        return valueClass.isInstance(value)
               ? Result.success(Option.some(valueClass.cast(value)))
               : malformed(key.asString(), value).result();
    }

    private String keyNames() {
        return String.join(", ",
                           keys.stream().map(StructuredKey::asString).toList());
    }

    private static Cause malformed(String key, Object result) {
        return Causes.cause("The read of " + key + " after a refused write returned " + result);
    }
}
