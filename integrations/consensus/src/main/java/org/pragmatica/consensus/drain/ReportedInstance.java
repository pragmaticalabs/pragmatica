// SPDX-License-Identifier: Apache-2.0
// Copyright (c) 2025 Pragmatica Labs - Sergiy Yevtushenko
// Licensed under the Apache License, Version 2.0. See LICENSE-APACHE-2.0 in the repository root for full terms.
package org.pragmatica.consensus.drain;

import org.pragmatica.lang.Result;
import org.pragmatica.lang.Verify;
import org.pragmatica.serialization.Codec;


/// The pair a process reports on its pong: the provider kind and the instance id it runs on.
/// Both parts are non-blank; an absent report is an `Option.none()` where this is carried, never a blank pair.
@Codec
public record ReportedInstance(String kind, String id) {
    public static Result<ReportedInstance> reportedInstance(String kind, String id) {
        return Result.all(Verify.ensure(kind, Verify.Is::notBlank),
                          Verify.ensure(id, Verify.Is::notBlank))
                     .map(ReportedInstance::new);
    }
}
