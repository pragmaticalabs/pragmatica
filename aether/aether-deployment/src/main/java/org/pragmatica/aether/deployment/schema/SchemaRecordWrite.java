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
import org.pragmatica.cluster.state.kvstore.KVCommand;
import org.pragmatica.cluster.state.kvstore.KVCommand.LeaderTransaction;
import org.pragmatica.cluster.state.kvstore.KVCommand.Mutation;
import org.pragmatica.cluster.state.kvstore.KVStore;
import org.pragmatica.lang.Cause;
import org.pragmatica.lang.Functions.Fn1;
import org.pragmatica.lang.Option;
import org.pragmatica.lang.Promise;
import org.pragmatica.lang.Result;
import org.pragmatica.lang.Unit;


/// #1736: the one way a schema record is changed after it was read. The leader transaction expects exactly the stored record, which must
/// be one the writer read or wrote; a record that moved is left as it is.
public sealed interface SchemaRecordWrite {
    record unused() implements SchemaRecordWrite {}

    /// Replaces the schema record with `updated`, provided the stored record is one of `own`. A refused write reads the store again:
    /// under a new leader it is submitted again, and over a record that moved it fails with [SchemaError.SchemaRecordMoved] and writes
    /// nothing. `stage` tells the operator how far the operation got.
    static Promise<Unit> replace(KVStore<AetherKey, AetherValue> store,
                                 Fn1<Promise<List<Object>>, List<KVCommand<AetherKey>>> apply,
                                 List<SchemaVersionValue> own,
                                 SchemaVersionValue updated,
                                 String stage) {
        return SliceTargetFence.submit(writeName(updated),
                                       apply,
                                       () -> stillCommitted(store, own, stage).flatMap(current -> transaction(store,
                                                                                                              current,
                                                                                                              updated)))
                               .mapError(cause -> writeFailure(updated.datasourceName(),
                                                               stage,
                                                               cause));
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
