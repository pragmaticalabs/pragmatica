// SPDX-License-Identifier: BUSL-1.1
// Copyright (c) 2025 Pragmatica Labs - Sergiy Yevtushenko
// Licensed under Business Source License 1.1. Change Date: 2030-01-01. Change License: Apache-2.0.
// See LICENSE in the repository root for full terms.
package org.pragmatica.aether.stream.engine;


/// What the committed epoch starts say about a [StoredPosition]. Every `effectiveOffset` is a next offset: the records below it are the ones the
/// position's history and the committed one share.
public sealed interface PositionVerdict {
    /// No start of the present term is committed yet, so the start that would make the position invalid may be missing. It carries no offset: until
    /// then nothing may be reclaimed, built or read from the position.
    record NotJudged() implements PositionVerdict {
        public static NotJudged notJudged() {
            return new NotJudged();
        }
    }

    /// The position names records of the committed history; `effectiveOffset` is its own next offset.
    record Valid(long effectiveOffset) implements PositionVerdict {
        public static Valid valid(long effectiveOffset) {
            return new Valid(effectiveOffset);
        }
    }

    /// The position covers records that a later epoch replaced; `effectiveOffset` is the lowest offset at which a later epoch started.
    record Invalid(long effectiveOffset) implements PositionVerdict {
        public static Invalid invalid(long effectiveOffset) {
            return new Invalid(effectiveOffset);
        }
    }
}
