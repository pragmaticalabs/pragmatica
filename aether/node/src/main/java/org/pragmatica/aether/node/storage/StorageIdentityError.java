// SPDX-License-Identifier: BUSL-1.1
// Copyright (c) 2025 Pragmatica Labs - Sergiy Yevtushenko
// Licensed under Business Source License 1.1. Change Date: 2030-01-01. Change License: Apache-2.0.
// See LICENSE in the repository root for full terms.
package org.pragmatica.aether.node.storage;

import java.nio.file.Path;

import org.pragmatica.aether.node.storage.StorageIdentityLock.Mode;
import org.pragmatica.aether.node.storage.StorageIdentityLock.Request;
import org.pragmatica.lang.Cause;


/// Why [StorageIdentityLock#acquire] gave no id, other than a claim held by another holder (that one is `MountClaim.Held`).
/// [Unavailable] is the only case a node may boot from without an id; every other case is a refusal, and it leaves the volume's
/// data as it found it: no id is minted, none is rewritten.
public sealed interface StorageIdentityError extends Cause {
    /// `path`, absolute, as one word of a POSIX shell command: inside single quotes only a single quote is special.
    private static String shellWord(Path path) {
        return "'" + path.toAbsolutePath()
                         .toString()
                         .replace("'", "'\\''") + "'";
    }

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

    /// The volume cannot be created, claimed or written, or the WAL directory for a new id cannot be created. Says nothing
    /// about earlier data: the lock looks for that before it lets a node boot without an id.
    record Unavailable(Path path, Cause origin, String message) implements StorageIdentityError, Cause.Wrapped {
        @Override
        public String clientMessage() {
            return "Stream storage is not available";
        }

        static Unavailable unavailable(Path path, Cause origin) {
            return new Unavailable(path,
                                   origin,
                                   "Stream storage at " + path
                                  + " cannot be created, claimed or written (" + origin.message()
                                  + ")");
        }
    }

    /// A path that exists, or may exist, could not be read, so it cannot be ruled out that it holds an id or stream data.
    record Unreadable(Path path, Cause origin, String message) implements StorageIdentityError, Cause.Wrapped {
        @Override
        public String clientMessage() {
            return "Stream storage cannot be read";
        }

        static Unreadable unreadable(Path path, Cause origin) {
            return new Unreadable(path,
                                  origin,
                                  "Cannot read " + path
                                 + " (" + origin.message()
                                 + "), so earlier stream data cannot be ruled out. Make it readable for the node's user");
        }
    }

    /// An explicitly configured path does not exist. The node never creates it, because it may be an unmounted disk.
    record ConfiguredPathMissing(String setting, Path path, String message) implements StorageIdentityError {
        static ConfiguredPathMissing configuredPathMissing(String setting, Path path) {
            return new ConfiguredPathMissing(setting,
                                             path,
                                             "The configured " + setting
                                            + " " + path
                                            + " does not exist, and the node never creates an operator-set path: it may be an"
                                            + " unmounted disk. Mount it, or create the directory");
        }
    }

    /// The volume cannot be used now, but a sentinel outside it says that a volume was written here before.
    record VolumeMissing(Path volume, Path sentinel, String message) implements StorageIdentityError {
        static VolumeMissing volumeMissing(Path volume, Path sentinel) {
            return new VolumeMissing(volume,
                                     sentinel,
                                     "Storage volume " + volume
                                    + " is not available, but " + sentinel
                                    + " says it was used before. Mount the volume, or delete that file if the volume is gone for good");
        }
    }

    /// The volume has an id, but the explicit `wal_path` has no readable directory for it.
    record WalDirectoryMissing(Path directory, Cause origin, String message) implements StorageIdentityError, Cause.Wrapped {
        @Override
        public String clientMessage() {
            return "The WAL directory of the storage volume is missing";
        }

        static WalDirectoryMissing walDirectoryMissing(Request request, Path directory, Cause origin) {
            return new WalDirectoryMissing(directory,
                                           origin,
                                           "Storage volume " + request.volume()
                                          + " has an id, but its WAL directory " + directory
                                          + " is missing or unreadable (" + origin.message()
                                          + "). Either the WAL disk was replaced, is not mounted, or was not mounted when the id was"
                                          + " minted: mount the right disk; records not yet sealed may be lost. Or wal_path was set for"
                                          + " the first time on this volume: create the directory with: mkdir " + shellWord(directory)
                                          + " ; unsealed records in the derived WAL, " + request.volume()
                                                                                                .resolve(request.nodeId())
                                                                                                .resolve("wal")
                                          + ", are not read after this step");
        }
    }

    /// The volume, or the node's own WAL directory, holds entries but the volume has no id file: a new id would silently give
    /// existing stream and entity data a second identity, so none is minted.
    record DataWithoutIdentity(Path directory, String entry, String message) implements StorageIdentityError {
        static DataWithoutIdentity dataWithoutIdentity(Request request, Path directory, String entry) {
            return new DataWithoutIdentity(directory,
                                           entry,
                                           directory
                                          + " holds '" + entry
                                          + "' but storage volume " + request.volume()
                                          + " has no id file; an id is minted only when there is no earlier stream data. " + remedy(request,
                                                                                                                                    directory));
        }

        private static String remedy(Request request, Path directory) {
            return request.mode() == Mode.REQUIRED
                   ? "To keep the data, stop the node and run this on it as the node's user, never copying one id to two nodes: " + mintCommand(request)
                   : "Restore the volume's id file, or delete " + directory.toAbsolutePath()
                    + " if its data is not needed";
        }

        // `set -C` refuses to replace an existing id; the file and its directory are both forced. The paths are absolute: the
        // operator's shell need not start where the node does. They are passed as positional arguments, never spliced into
        // the script, so no character in a path is read as shell syntax.
        private static String mintCommand(Request request) {
            return "sh -c 'set -C; id=$(cat /proc/sys/kernel/random/uuid) && " + request.walPath()
                                                                                        .map(_ -> "mkdir \"$3/$id\" && sync \"$3\" && ")
                                                                                        .or("")
                 + "printf %s \"$id\" > \"$1\" && sync \"$1\" && sync \"$2\"' sh " + shellWord(request.idFile())
                 + " " + shellWord(request.volume()) + request.walPath()
                                                              .map(walPath -> " " + shellWord(walPath))
                                                              .or("");
        }
    }
}
