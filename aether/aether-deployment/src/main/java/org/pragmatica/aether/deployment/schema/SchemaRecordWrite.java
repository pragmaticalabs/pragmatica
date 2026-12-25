// SPDX-License-Identifier: BUSL-1.1
// Copyright (c) 2025 Pragmatica Labs - Sergiy Yevtushenko
// Licensed under Business Source License 1.1. Change Date: 2030-01-01. Change License: Apache-2.0.
// See LICENSE in the repository root for full terms.
package org.pragmatica.aether.deployment.schema;

import java.util.List;

import org.pragmatica.aether.slice.kvstore.AetherKey;
import org.pragmatica.aether.slice.kvstore.AetherKey.SchemaVersionKey;
import org.pragmatica.aether.slice.kvstore.AetherValue;
import org.pragmatica.aether.slice.kvstore.AetherValue.SchemaVersionValue;
import org.pragmatica.aether.slice.kvstore.SliceTargetFence;
import org.pragmatica.cluster.state.kvstore.DecidedWrite;
import org.pragmatica.cluster.state.kvstore.KVCommand;
import org.pragmatica.cluster.state.kvstore.KVCommand.LeaderTransaction;
import org.pragmatica.cluster.state.kvstore.KVCommand.Mutation;
import org.pragmatica.cluster.state.kvstore.KVStore;
import org.pragmatica.cluster.state.kvstore.StaleSubmission;
import org.pragmatica.lang.Cause;
import org.pragmatica.lang.Functions.Fn0;
import org.pragmatica.lang.Functions.Fn1;
import org.pragmatica.lang.Option;
import org.pragmatica.lang.Promise;
import org.pragmatica.lang.Result;
import org.pragmatica.lang.Unit;


/// #1736: the one way a schema record is changed after it was read. The leader transaction expects exactly the stored record, which must
/// be one the writer read or wrote; a record that moved is left as it is.
public sealed interface SchemaRecordWrite {
    record unused() implements SchemaRecordWrite {}

    /// Replaces the schema record with `updated`, provided the stored record is one of `own`. The one retry authority of a schema record
    /// write: a submission refused by the fence, or as older than a newer write (#4334), reads the store again. A record that is one of
    /// `own` is submitted, also when it equals `updated`: a write that changes nothing still publishes. A record that is `updated` and not
    /// one of `own` ends the write (a refused id can have been applied before), and any other fails with
    /// [SchemaError.SchemaRecordMoved] and writes nothing. At most [DecidedWrite#MAX_SUBMISSIONS] submissions, then
    /// [SchemaError.SchemaRecordNotWritten]. A read that is behind costs a submission, never a wrong write: the applier compares the
    /// expected record. `stage` tells the operator how far the operation got.
    static Promise<Unit> replace(KVStore<AetherKey, AetherValue> store,
                                 Fn1<Promise<List<Object>>, List<KVCommand<AetherKey>>> apply,
                                 List<SchemaVersionValue> own,
                                 SchemaVersionValue updated,
                                 String stage) {
        return submit(writeName(updated), apply, () -> nextTransaction(store, own, updated, stage), 1).mapError(cause -> writeFailure(updated.datasourceName(),
                                                                                                                                      stage,
                                                                                                                                      cause));
    }

    private static Promise<Unit> submit(String write,
                                        Fn1<Promise<List<Object>>, List<KVCommand<AetherKey>>> apply,
                                        Fn0<Result<Option<LeaderTransaction<AetherKey, AetherValue>>>> next,
                                        int number) {
        return next.apply()
                   .async()
                   .flatMap(transaction -> transaction.fold(Promise::unitPromise,
                                                            present -> submission(write, apply, next, present, number)));
    }

    private static Promise<Unit> submission(String write,
                                            Fn1<Promise<List<Object>>, List<KVCommand<AetherKey>>> apply,
                                            Fn0<Result<Option<LeaderTransaction<AetherKey, AetherValue>>>> next,
                                            LeaderTransaction<AetherKey, AetherValue> transaction,
                                            int number) {
        return apply.apply(List.of(transaction))
                    .fold(result -> result.fold(cause -> afterFailure(write, apply, next, cause, number),
                                                results -> SliceTargetFence.accepted(results,
                                                                                     transaction.transactionId())
                                                           ? Promise.unitPromise()
                                                           : afterRefusal(write, apply, next, number)));
    }

    private static Promise<Unit> afterFailure(String write,
                                              Fn1<Promise<List<Object>>, List<KVCommand<AetherKey>>> apply,
                                              Fn0<Result<Option<LeaderTransaction<AetherKey, AetherValue>>>> next,
                                              Cause cause,
                                              int number) {
        return cause instanceof StaleSubmission
               ? afterRefusal(write, apply, next, number)
               : cause.promise();
    }

    private static Promise<Unit> afterRefusal(String write,
                                              Fn1<Promise<List<Object>>, List<KVCommand<AetherKey>>> apply,
                                              Fn0<Result<Option<LeaderTransaction<AetherKey, AetherValue>>>> next,
                                              int number) {
        return number < DecidedWrite.MAX_SUBMISSIONS
               ? submit(write, apply, next, number + 1)
               : new SliceTargetFence.SliceTargetFenceError.Contended(write, number).promise();
    }

    static Option<SchemaVersionValue> committedRecord(KVStore<AetherKey, AetherValue> store, String datasourceName) {
        return store.get(SchemaVersionKey.schemaVersionKey(datasourceName))
                    .filter(SchemaVersionValue.class::isInstance)
                    .map(SchemaVersionValue.class::cast);
    }

    static Result<SchemaVersionValue> stillCommitted(KVStore<AetherKey, AetherValue> store,
                                                     List<SchemaVersionValue> own,
                                                     String stage) {
        var datasourceName = own.getFirst().datasourceName();

        return committedRecord(store, datasourceName).filter(own::contains)
                              .toResult(SchemaError.SchemaRecordMoved.schemaRecordMoved(datasourceName, stage));
    }

    /// The fence's own refusals name a slice target; an operator of a schema route reads a schema text.
    private static Cause writeFailure(String datasourceName, String stage, Cause cause) {
        return cause instanceof SliceTargetFence.SliceTargetFenceError
               ? SchemaError.SchemaRecordNotWritten.schemaRecordNotWritten(datasourceName, stage, cause)
               : cause;
    }

    /// None when the stored record already is `updated` and is none of `own`.
    private static Result<Option<LeaderTransaction<AetherKey, AetherValue>>> nextTransaction(KVStore<AetherKey, AetherValue> store,
                                                                                             List<SchemaVersionValue> own,
                                                                                             SchemaVersionValue updated,
                                                                                             String stage) {
        return committedRecord(store,
                               updated.datasourceName()).filter(updated::equals)
                              .filter(recorded -> !own.contains(recorded))
                              .isPresent()
               ? Result.success(Option.none())
               : stillCommitted(store, own, stage).flatMap(current -> transaction(store, current, updated))
                               .map(Option::some);
    }

    private static Result<LeaderTransaction<AetherKey, AetherValue>> transaction(KVStore<AetherKey, AetherValue> store,
                                                                                 SchemaVersionValue expected,
                                                                                 SchemaVersionValue updated) {
        var mutation = new Mutation<AetherKey, AetherValue>(SchemaVersionKey.schemaVersionKey(updated.datasourceName()),
                                                            Option.some(expected),
                                                            Option.some(updated));

        return SliceTargetFence.transaction(store, List.of(), List.of(mutation));
    }

    private static String writeName(SchemaVersionValue updated) {
        return "schema record of '" + updated.datasourceName() + "' to " + updated.status();
    }
}
