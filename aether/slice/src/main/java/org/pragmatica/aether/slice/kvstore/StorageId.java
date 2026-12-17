// SPDX-License-Identifier: Apache-2.0
// Copyright (c) 2025 Pragmatica Labs - Sergiy Yevtushenko
// Licensed under the Apache License, Version 2.0. See LICENSE-APACHE-2.0 in the repository root for full terms.
package org.pragmatica.aether.slice.kvstore;

import java.util.regex.Pattern;

import org.pragmatica.lang.Cause;
import org.pragmatica.lang.Functions.Fn1;
import org.pragmatica.lang.Result;
import org.pragmatica.lang.Verify;
import org.pragmatica.lang.utils.Causes;
import org.pragmatica.serialization.Codec;


/// The stable id of the storage volume a node mounts (membership plan §3 S1; shared with the stream redesign, #3923).
///
/// A UUID in its canonical text form (ruling C-SEAM-2 item 2); membership carries, compares and commits it. Wave 1 commits `Option.none()` in a
/// [AetherValue.NodeRecordValue]; #3923 fills the value, and the stream side adopts this type then.
@Codec
public record StorageId(String value) {
    private static final Pattern CANONICAL_UUID = Pattern.compile("^[0-9a-fA-F]{8}-[0-9a-fA-F]{4}-[0-9a-fA-F]{4}-[0-9a-fA-F]{4}-[0-9a-fA-F]{12}$");

    private static final Fn1<Cause, String> NOT_A_UUID = Causes.forOneValue("Storage id is not a UUID: %s");

    public static Result<StorageId> storageId(String value) {
        return Verify.ensure(value, Verify.Is::matches, CANONICAL_UUID, NOT_A_UUID).map(StorageId::new);
    }
}
