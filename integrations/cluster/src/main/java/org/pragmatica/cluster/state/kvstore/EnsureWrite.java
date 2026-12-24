// SPDX-License-Identifier: Apache-2.0
// Copyright (c) 2025 Pragmatica Labs - Sergiy Yevtushenko
// Licensed under the Apache License, Version 2.0. See LICENSE-APACHE-2.0 in the repository root for full terms.
package org.pragmatica.cluster.state.kvstore;

import java.util.List;
import java.util.function.Predicate;
import java.util.function.Supplier;

import org.pragmatica.lang.Cause;
import org.pragmatica.lang.Functions.Fn1;
import org.pragmatica.lang.Functions.Fn2;
import org.pragmatica.lang.Option;
import org.pragmatica.lang.Promise;
import org.pragmatica.lang.Result;
import org.pragmatica.lang.utils.Causes;


/// A write whose submitter only wants a value to be under `key` (#4334). The applier refuses a submission that is older than a write already
/// committed under its key ([StaleSubmission]), also when that write put the very value this one carries. Then the key is read again, and what
/// it holds decides: a value that is `wanted` ends the write ([Outcome.AlreadyHeld]); another one is handed back, never written over
/// ([Outcome.Superseded]); with no value there, because a newer removal won, the write is submitted again as a new submission.
///
/// The read is a [KVCommand.Get] through the same `cluster` apply, not a read of this node's store: it takes a slot after the refused one, so
/// its answer holds the write that refused the submission, also on a worker whose mirror does not show that write yet.
///
/// At most [#MAX_SUBMISSIONS] submissions, then the failure is [NotSettled]. Any other failure, of a submission or of the read, is returned as
/// it is. `write` is asked once per submission, so a write that carries an id gets a new one each time.
public record EnsureWrite<K extends StructuredKey, V>(Fn1<Promise<List<Object>>, List<KVCommand<K>>> cluster,
                                                      K key,
                                                      Supplier<KVCommand<K>> write,
                                                      Class<V> valueClass,
                                                      Predicate<V> wanted) {
    /// A submission after a refusal is minted above the refusing stamp, so each further one is needed only when one more newer removal won.
    public static final int MAX_SUBMISSIONS = 3;

    public static <K extends StructuredKey, V> EnsureWrite<K, V> ensureWrite(Fn1<Promise<List<Object>>, List<KVCommand<K>>> cluster,
                                                                             K key,
                                                                             Supplier<KVCommand<K>> write,
                                                                             Class<V> valueClass,
                                                                             Predicate<V> wanted) {
        return new EnsureWrite<>(cluster, key, write, valueClass, wanted);
    }

    /// How the write ended.
    public sealed interface Outcome<V> {
        /// The submission was applied; `results` are the applier's answers, which can still report a refusal by a fence of the key.
        record Applied<V>(List<Object> results) implements Outcome<V> {}

        /// A newer write put a wanted value there first.
        record AlreadyHeld<V>(V value) implements Outcome<V> {}

        /// A newer write put another value there. Nothing of this write was applied, and the submitter decides what follows.
        record Superseded<V>(V value) implements Outcome<V> {}
    }

    /// Every submission was refused as older, and each time the key held no value. Not terminal: a later write can pass.
    public record NotSettled(String key, int submissions, String message) implements Cause {
        static final Fn2<NotSettled, String, Integer> FACTORY = Causes.forTwoValues("The write of %s was refused as older than a removal in each of %d submissions",
                                                                                    NotSettled::new);

        static NotSettled notSettled(StructuredKey key, int submissions) {
            return FACTORY.apply(key.asString(), submissions);
        }
    }

    public Promise<Outcome<V>> submit() {
        return submission(1);
    }

    private Promise<Outcome<V>> submission(int number) {
        return cluster.apply(List.of(write.get()))
                      .fold(result -> result.fold(cause -> afterFailure(cause, number),
                                                  results -> Promise.success(new Outcome.Applied<>(results))));
    }

    private Promise<Outcome<V>> afterFailure(Cause cause, int number) {
        return cause instanceof StaleSubmission
               ? committed().flatMap(held -> held.fold(() -> submissionAfter(number),
                                                       value -> Promise.success(judged(value))))
               : cause.promise();
    }

    private Promise<Outcome<V>> submissionAfter(int number) {
        return number < MAX_SUBMISSIONS
               ? submission(number + 1)
               : NotSettled.notSettled(key, number).promise();
    }

    private Outcome<V> judged(V value) {
        return wanted.test(value)
               ? new Outcome.AlreadyHeld<>(value)
               : new Outcome.Superseded<>(value);
    }

    private Promise<Option<V>> committed() {
        return cluster.apply(List.of(new KVCommand.Get<>(key)))
                      .flatMap(results -> heldValue(results).async());
    }

    /// Exactly the one answer of the `Get`. Anything else is a failed read, never "no value".
    private Result<Option<V>> heldValue(List<Object> results) {
        return results.size() == 1 && results.getFirst() instanceof Option<?> answer
               ? answer.fold(() -> Result.success(Option.none()),
                             value -> typed(value, results))
               : malformed(results).result();
    }

    private Result<Option<V>> typed(Object value, List<Object> results) {
        return valueClass.isInstance(value)
               ? Result.success(Option.some(valueClass.cast(value)))
               : malformed(results).result();
    }

    private Cause malformed(List<Object> results) {
        return Causes.cause("The read of " + key.asString() + " after a refused write returned " + results);
    }
}
