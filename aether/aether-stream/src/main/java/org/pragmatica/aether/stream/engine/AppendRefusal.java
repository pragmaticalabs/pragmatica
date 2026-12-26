// SPDX-License-Identifier: BUSL-1.1
// Copyright (c) 2025 Pragmatica Labs - Sergiy Yevtushenko
// Licensed under Business Source License 1.1. Change Date: 2030-01-01. Change License: Apache-2.0.
// See LICENSE in the repository root for full terms.
package org.pragmatica.aether.stream.engine;

import org.pragmatica.lang.Cause;


/// Why an append was not admitted. Nothing was written, so the client may send the same request again.
public enum AppendRefusal implements Cause {
    NO_RECORDS("The append carries no records"),
    FENCED("This owner is fenced by a higher epoch"),
    LEASE_NOT_HELD("This owner does not hold a valid lease"),
    ISR_BELOW_CF("The in-sync set has fewer members than the confirmation factor"),
    NOT_OWNER("This replica does not own the partition"),
    CLOSED("The partition is closed here");
    private final String message;
    AppendRefusal(String message) {
        this.message = message;
    }
    @Override
    public String message() {
        return message;
    }
}
