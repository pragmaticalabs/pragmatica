// SPDX-License-Identifier: Apache-2.0
// Copyright (c) 2025 Pragmatica Labs - Sergiy Yevtushenko
// Licensed under the Apache License, Version 2.0. See LICENSE-APACHE-2.0 in the repository root for full terms.
package org.pragmatica.config.toml.layer;

import java.util.Map;


/// One registry entry: a live value, a live table (its own key table), a free-form map section, a key or section that was
/// removed, or one that belongs to another layer. "Open" never means unchecked: a [LiveTable] always
/// carries the keys it accepts.
sealed interface Entry {
    /// A readable value; `type` names it for diagnostics.
    record Live(String type) implements Entry {
        static Live live(String type) {
            return new Live(type);
        }
    }

    /// A table (section, pattern instance, table-array row, inline table) with its accepted keys.
    record LiveTable(Map<String, Entry> keys) implements Entry {
        static LiveTable liveTable(Map<String, Entry> keys) {
            return new LiveTable(Map.copyOf(keys));
        }
    }

    /// A free-form map section: every key is accepted and none is typed; its values are readable only as
    /// scalars, through [LayerDocument#freeMap]. The one deliberate hole in a registry.
    record FreeMap() implements Entry {
        static FreeMap freeMap() {
            return new FreeMap();
        }
    }

    /// Refused with `removed in rc6: <note>`.
    record Removed(String note) implements Entry {
        static Removed removed(String note) {
            return new Removed(note);
        }
    }

    /// A table removed as a whole, except for the named keys, which carry their own rule (a key that moved to
    /// another layer is refused with where it went, every other key with the removal note). Refused with
    /// `removed in rc6: <note>` unless every key present has its own rule.
    record RemovedExcept(String note, Map<String, Entry> keys) implements Entry {
        static RemovedExcept removedExcept(String note, Map<String, Entry> keys) {
            return new RemovedExcept(note, Map.copyOf(keys));
        }
    }

    /// Refused with `belongs in <layer>`.
    record BelongsIn(String layer) implements Entry {
        static BelongsIn belongsIn(String layer) {
            return new BelongsIn(layer);
        }
    }
}
