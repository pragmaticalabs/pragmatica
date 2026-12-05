// SPDX-License-Identifier: Apache-2.0
// Copyright (c) 2025 Pragmatica Labs - Sergiy Yevtushenko
// Licensed under the Apache License, Version 2.0. See LICENSE-APACHE-2.0 in the repository root for full terms.
package org.pragmatica.consensus.drain;

/// Read side of the held drain view. Sealed: [DrainViewHolder] is the one source, so a reader never meets a second way
/// of holding the view.
public sealed interface DrainViewSource permits DrainViewHolder {
    /// The view held now; revision [DrainViewHolder#NO_REVISION] before the first accepted offer.
    DrainView current();

    /// Run `listener` after every accepted offer that changed `queue` or `ends`, never after a bare revision bump (r3:193-195, the
    /// fifth reconcile trigger). The listener runs on the offering thread and must not throw. Returns the action that removes it.
    Runnable onContentChange(Runnable listener);
}
