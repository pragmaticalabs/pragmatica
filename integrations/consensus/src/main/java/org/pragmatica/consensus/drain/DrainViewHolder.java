// SPDX-License-Identifier: Apache-2.0
// Copyright (c) 2025 Pragmatica Labs - Sergiy Yevtushenko
// Licensed under the Apache License, Version 2.0. See LICENSE-APACHE-2.0 in the repository root for full terms.
package org.pragmatica.consensus.drain;

import java.util.List;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.atomic.AtomicReference;


/// Holds the latest drain view. [#offer] replaces the held view whole iff the offered revision is higher, and reports
/// whether `queue` or `ends` changed: a revision bump with equal content is not a change, so it triggers no re-plan.
public final class DrainViewHolder implements DrainViewSource {
    /// Revision of the initial empty view. [guess: -1, so a first offer at revision 0 is accepted.]
    public static final long NO_REVISION = -1L;

    private final AtomicReference<DrainView> held = new AtomicReference<>(DrainView.drainView(NO_REVISION,
                                                                                              List.of(),
                                                                                              List.of()));

    private final List<Runnable> listeners = new CopyOnWriteArrayList<>();

    private DrainViewHolder() {}

    public static DrainViewHolder drainViewHolder() {
        return new DrainViewHolder();
    }

    @Override
    public DrainView current() {
        return held.get();
    }

    @Override
    public Runnable onContentChange(Runnable listener) {
        listeners.add(listener);

        return () -> listeners.remove(listener);
    }

    /// Replace the held view iff `view.revision()` is higher; true iff the replacement changed `queue` or `ends`, and the
    /// content-change listeners have run before it returns.
    public boolean offer(DrainView view) {
        var current = held.get();

        return view.revision() > current.revision() && replace(current, view);
    }

    private boolean replace(DrainView current, DrainView view) {
        return held.compareAndSet(current, view)
               ? announce(!current.sameContent(view))
               : offer(view);
    }

    private boolean announce(boolean changed) {
        return changed && notifyListeners();
    }

    private boolean notifyListeners() {
        listeners.forEach(Runnable::run);

        return true;
    }
}
