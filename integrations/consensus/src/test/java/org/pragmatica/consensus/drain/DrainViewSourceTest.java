// SPDX-License-Identifier: Apache-2.0
// Copyright (c) 2025 Pragmatica Labs - Sergiy Yevtushenko
// Licensed under the Apache License, Version 2.0. See LICENSE-APACHE-2.0 in the repository root for full terms.
package org.pragmatica.consensus.drain;

import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThat;

/// The view has one way of being held: a reader never meets a second source (G19 / r3:193-195).
class DrainViewSourceTest {
    @Test
    void drainViewSource_permitsExactlyTheHolder() {
        assertThat(DrainViewSource.class.isSealed()).isTrue();
        assertThat(DrainViewSource.class.getPermittedSubclasses()).hasSize(1);
        assertThat(DrainViewSource.class.getPermittedSubclasses()[0]).isEqualTo(DrainViewHolder.class);
    }

    @Test
    void holder_asASource_returnsTheEmptyViewBeforeTheFirstOffer() {
        DrainViewSource source = DrainViewHolder.drainViewHolder();

        assertThat(source.current().revision()).isEqualTo(DrainViewHolder.NO_REVISION);
    }
}
