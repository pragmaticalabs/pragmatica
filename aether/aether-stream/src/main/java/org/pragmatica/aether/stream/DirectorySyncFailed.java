// SPDX-License-Identifier: BUSL-1.1
// Copyright (c) 2025 Pragmatica Labs - Sergiy Yevtushenko
// Licensed under Business Source License 1.1. Change Date: 2030-01-01. Change License: Apache-2.0.
// See LICENSE in the repository root for full terms.
package org.pragmatica.aether.stream;

import org.pragmatica.lang.Cause;
import org.pragmatica.lang.Functions.Fn1;
import org.pragmatica.lang.utils.Causes;


/// A directory fsync failed (#4080): the rename that publishes a file was done, but the directory entry could not be forced to
/// disk. `detail` is the JDK's text, which names a path; `message()` keeps it for the log and `clientMessage()` is fixed, so no
/// path or throwable text reaches a client.
record DirectorySyncFailed(String detail, String message) implements Cause {
    static final Fn1<DirectorySyncFailed, String> FACTORY = Causes.forOneValue("directory fsync failed: %s",
                                                                               DirectorySyncFailed::new);

    static DirectorySyncFailed directorySyncFailed(String detail) {
        return FACTORY.apply(detail);
    }

    @Override
    public String clientMessage() {
        return "Directory fsync failed";
    }
}
