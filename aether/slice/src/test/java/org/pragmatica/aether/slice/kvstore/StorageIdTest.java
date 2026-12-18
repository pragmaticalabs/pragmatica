// SPDX-License-Identifier: Apache-2.0
// Copyright (c) 2025 Pragmatica Labs - Sergiy Yevtushenko
// Licensed under the Apache License, Version 2.0. See LICENSE-APACHE-2.0 in the repository root for full terms.
package org.pragmatica.aether.slice.kvstore;

import org.junit.jupiter.api.Assertions;
import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThat;

class StorageIdTest {
    private static final String UUID_TEXT = "3f2b8c1e-5a4d-4e7f-9b0a-1c2d3e4f5a6b";

    @Test
    void storageId_nonUuid_isRefused() {
        assertThat(StorageId.storageId("vol-0001").isFailure()).isTrue();
    }

    @Test
    void storageId_blankOrMalformed_isRefused() {
        assertThat(StorageId.storageId("").isFailure()).isTrue();
        assertThat(StorageId.storageId("3f2b8c1e5a4d4e7f9b0a1c2d3e4f5a6b").isFailure()).isTrue();
        assertThat(StorageId.storageId("1-1-1-1-1").isFailure()).isTrue();
    }

    @Test
    void storageId_uuid_roundTrips() {
        StorageId.storageId(UUID_TEXT)
                 .onFailure(cause -> Assertions.fail(cause.message()))
                 .onSuccess(id -> assertThat(id.value()).isEqualTo(UUID_TEXT));
    }
}
