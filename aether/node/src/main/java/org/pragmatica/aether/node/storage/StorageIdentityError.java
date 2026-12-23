// SPDX-License-Identifier: BUSL-1.1
// Copyright (c) 2025 Pragmatica Labs - Sergiy Yevtushenko
// Licensed under Business Source License 1.1. Change Date: 2030-01-01. Change License: Apache-2.0.
// See LICENSE in the repository root for full terms.
package org.pragmatica.aether.node.storage;

import java.nio.file.Path;

import org.pragmatica.lang.Cause;


/// Why [StorageIdentityLock#acquire] refused a volume, other than a claim held by another holder (that one is
/// `MountClaim.Held`) or an I/O failure. Every refusal leaves the volume as it found it: no id is minted, none is rewritten.
public sealed interface StorageIdentityError extends Cause {
    /// The volume's id file exists but does not hold exactly one canonical UUID (not a UUID, empty, trailing garbage, a
    /// torn write). The file is never re-minted or overwritten: an operator who knows the volume's identity repairs it.
    record Malformed(Path file, Cause reason, String message) implements StorageIdentityError {
        @Override
        public String clientMessage() {
            return "Storage id file is not a valid id";
        }

        static Malformed malformed(Path file, Cause reason) {
            return new Malformed(file,
                                 reason,
                                 "Storage id file " + file
                                + " is not a valid id (" + reason.message()
                                + "); it is left as found, never re-minted."
                                + " Restore the volume's id, or remove the file if the volume holds no data");
        }
    }

    /// The volume holds entries but no id file: a new id would silently give existing stream and entity data a second
    /// identity, so none is minted.
    record DataWithoutIdentity(Path volume, String entry, String message) implements StorageIdentityError {
        static DataWithoutIdentity dataWithoutIdentity(Path volume, String entry) {
            return new DataWithoutIdentity(volume,
                                           entry,
                                           "Storage volume " + volume
                                          + " holds '" + entry
                                          + "' but has no id file; an id is minted only on an empty volume."
                                          + " Restore the volume's id file, or use an empty volume");
        }
    }
}
