// SPDX-License-Identifier: BUSL-1.1
// Copyright (c) 2025 Pragmatica Labs - Sergiy Yevtushenko
// Licensed under Business Source License 1.1. Change Date: 2030-01-01. Change License: Apache-2.0.
// See LICENSE in the repository root for full terms.
package org.pragmatica.aether.stream.storage;

import java.util.regex.Pattern;

import org.pragmatica.aether.slice.stream.OwnerEpoch;
import org.pragmatica.aether.stream.storage.PartitionStorageError.EpochKeyMalformed;
import org.pragmatica.lang.Result;
import org.pragmatica.lang.Verify;
import org.pragmatica.lang.parse.Number;
import org.pragmatica.storage.AppendLog.EpochKey;
import org.pragmatica.storage.AppendLog.EpochOrder;


/// How an [OwnerEpoch] crosses into the append log, which knows only an opaque `EpochKey` and the caller's `EpochOrder`
/// (streams spec 4.2): the token is `t<term>.<seq>`, and one epoch follows another exactly when it is strictly greater
/// under [OwnerEpoch]'s own order, so the log's order rule is the fence's order.
final class OwnerEpochKeys {
    static final EpochOrder ORDER = OwnerEpochKeys::follows;
    private static final String PREFIX = "t";
    private static final String SEPARATOR = ".";
    private static final String SEPARATOR_PATTERN = "\\.";
    private static final Pattern SHAPE = Pattern.compile("t[0-9]+\\.[0-9]+");

    private OwnerEpochKeys() {}

    /// The log key of `epoch`. Cannot fail for a valid epoch: both components are at least 1, so the token always matches the key grammar.
    static Result<EpochKey> keyOf(OwnerEpoch epoch) {
        return EpochKey.epochKey(PREFIX + epoch.term() + SEPARATOR + epoch.seq());
    }

    /// The epoch a log key of this storage names, or the typed refusal for any other key.
    static Result<OwnerEpoch> epochOf(EpochKey key) {
        return Verify.ensure(key.token(),
                             Verify.Is::matches,
                             SHAPE,
                             EpochKeyMalformed.FACTORY)
                     .flatMap(OwnerEpochKeys::fromToken);
    }

    private static Result<OwnerEpoch> fromToken(String token) {
        var parts = token.substring(PREFIX.length()).split(SEPARATOR_PATTERN);

        return Result.all(Number.parseLong(parts[0]),
                          Number.parseLong(parts[1]))
                     .flatMap(OwnerEpoch::ownerEpoch);
    }

    /// A key this storage cannot read follows nothing: the order rule fails closed and the write is refused.
    private static boolean follows(EpochKey later, EpochKey earlier) {
        return epochOf(later).flatMap(next -> epochOf(earlier).map(previous -> next.compareTo(previous) > 0))
                      .or(false);
    }
}
