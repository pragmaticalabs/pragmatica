// SPDX-License-Identifier: BUSL-1.1
// Copyright (c) 2025 Pragmatica Labs - Sergiy Yevtushenko
// Licensed under Business Source License 1.1. Change Date: 2030-01-01. Change License: Apache-2.0.
// See LICENSE in the repository root for full terms.
package org.pragmatica.aether.node.storage;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.util.List;
import java.util.Set;
import java.util.UUID;
import java.util.function.Predicate;

import org.pragmatica.aether.node.storage.StorageIdentityError.Unavailable;
import org.pragmatica.aether.slice.kvstore.StorageId;
import org.pragmatica.lang.Cause;
import org.pragmatica.lang.Functions.Fn2;
import org.pragmatica.lang.Option;
import org.pragmatica.lang.Result;
import org.pragmatica.lang.Unit;
import org.pragmatica.lang.io.FileOps;
import org.pragmatica.lang.io.TimeSpan;
import org.pragmatica.lang.utils.Causes;
import org.pragmatica.storage.MountClaim;
import org.pragmatica.storage.WriterGate;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import static org.pragmatica.aether.node.storage.ReleaseUnlessTaken.releaseUnlessTaken;
import static org.pragmatica.aether.node.storage.StorageIdentityError.ConfiguredPathMissing.configuredPathMissing;
import static org.pragmatica.aether.node.storage.StorageIdentityError.DataWithoutIdentity.dataWithoutIdentity;
import static org.pragmatica.aether.node.storage.StorageIdentityError.Malformed.malformed;
import static org.pragmatica.aether.node.storage.StorageIdentityError.Unavailable.unavailable;
import static org.pragmatica.aether.node.storage.StorageIdentityError.Unreadable.unreadable;
import static org.pragmatica.aether.node.storage.StorageIdentityError.VolumeMissing.volumeMissing;
import static org.pragmatica.aether.node.storage.StorageIdentityError.WalDirectoryMissing.walDirectoryMissing;


/// The one stable id of a storage volume (I-2): every stream replica, owner and in-sync set is keyed by it, so a re-minted
/// or shared id is silent and irreversible. [#acquire] is the only place an id is read or minted.
///
/// **What earns the guarantee.** The volume is held through a [MountClaim], an exclusive operating-system lock the kernel
/// releases when the holding process ends, however it ends. A new holder therefore proves the old process is gone (honest
/// nodes); no pid or age is consulted. With the claim held, `<volume>/storage-id` is read, or, on a volume that holds
/// nothing, minted once as a random UUID and made durable ([FileOps#writeBytesDurable]) before the lock is returned.
///
/// **The WAL directory.** With an explicit `wal_path`, `<wal_path>/<id>` is created and forced before the id is written, and
/// must be listable whenever the id is read: it shows that this WAL disk belongs to this volume.
///
/// **Running without an id.** When the volume cannot be created, claimed or written, or the WAL directory cannot be created
/// ([Unavailable]), a node that may do so boots without an id, but only if the id file is certainly absent, the volume and
/// `<wal_path>/<nodeId>` are each absent or listed and empty, and there is no volume sentinel. Links are not followed to decide
/// absence. Whatever cannot be read refuses, and a held claim always refuses.
///
/// **Refusals, each leaving the volume as found.**
/// - Another holder has the volume, or the same one has it in this JVM and does not release it within `restartWait`:
///   `MountClaim.Held`.
/// - The id file is not exactly one canonical UUID (not a UUID, empty, trailing garbage, a torn mint): [Malformed]. The
///   file is never re-minted or overwritten; an operator repairs it.
/// - The id file is a symbolic link, dangling or not: [Malformed]. File-type decisions here are about the entry itself, never
///   a link target; a link named `lost+found` is data, not the filesystem's own directory.
/// - An explicit `disk_path` or `wal_path` does not exist: [StorageIdentityError.ConfiguredPathMissing]. It is never created.
/// - The volume has an id but `<wal_path>/<id>` cannot be listed: [StorageIdentityError.WalDirectoryMissing].
/// - The node's own WAL directory under an explicit `wal_path` holds an entry but the volume has no id: [DataWithoutIdentity].
/// - There is no id file but the volume holds an entry other than the two claim files and a root-level `lost+found`
///   directory (a fresh ext4 mount root is empty): [DataWithoutIdentity]. A fresh id
///   would give existing data a second identity.
///
/// **The mint writes in place.** `writeBytesDurable` is durable, not atomic. A write that fails is deleted again; a
/// crash between open and force can leave a truncated `storage-id`. That is a refusal on the next acquire ([Malformed]), refused forever and visible, never a
/// silently different id. Writing a sibling and publishing it would avoid the tear but leave a stray entry that this
/// volume's own data predicate would then count as data.
///
/// **Claim file kept distinct.** [MountClaim] names its file `.mount-claim` in the directory it claims, and a mount
/// has one claim at a time, the same holder's included. A tier that claims the volume directory would therefore be refused
/// while this lock is held. The lock claims the subdirectory [#CLAIM_DIR] instead, so the two never share a file.
///
/// **What it does not establish.** Advisory and per-host-kernel, exactly as [MountClaim]. Choosing which
/// directory is the volume is the caller's job.
public final class StorageIdentityLock {
    /// Name of the id file inside the volume.
    public static final String ID_FILE = "storage-id";
    /// Subdirectory of the volume whose `.mount-claim` file is this lock's claim.
    public static final String CLAIM_DIR = ".storage-identity";
    /// Entries a volume may hold and still count as empty: the claim file of a tier mounted on the volume itself, and this
    /// lock's claim directory.
    private static final Set<String> NOT_DATA = Set.of(MountClaim.CLAIM_FILE, CLAIM_DIR);
    /// The directory a filesystem such as ext4 creates at its root when it is made. A volume mounted exactly at the data
    /// directory holds nothing else when fresh, so a directory of this name does not make it data.
    private static final String FILESYSTEM_RECOVERY_DIR = "lost+found";
    private static final Logger log = LoggerFactory.getLogger(StorageIdentityLock.class);

    private final StorageId storageId;
    private final WriterGate writerGate;

    private StorageIdentityLock(StorageId storageId, MountClaim claim) {
        this.storageId = storageId;
        this.writerGate = WriterGate.writerGate(claim::release);
    }

    /// Who boots the node, which decides whether it may run without an id and what a refusal tells the operator.
    public enum Mode {
        /// The production entry point: no id, no boot, unless non-durable streams are explicitly allowed.
        REQUIRED,
        /// An embedded node (Ember, Forge, tests): it may run without an id when nothing shows earlier stream data.
        BEST_EFFORT
    }

    /// What one node asks for. `diskPath` and `walPath` are the operator's explicit settings, empty when derived; `sentinel` is
    /// the file outside the volume that says a volume was written here before. `restartWait` is how long the node waits for an earlier
    /// run of itself in this JVM to give the volume up.
    public record Request(Path volume,
                          String nodeId,
                          Option<Path> diskPath,
                          Option<Path> walPath,
                          Option<Path> sentinel,
                          Mode mode,
                          boolean nonDurableAllowed,
                          TimeSpan restartWait) {
        public static Request request(Path volume,
                                      String nodeId,
                                      Option<Path> diskPath,
                                      Option<Path> walPath,
                                      Option<Path> sentinel,
                                      Mode mode,
                                      boolean nonDurableAllowed,
                                      TimeSpan restartWait) {
            return new Request(volume, nodeId, diskPath, walPath, sentinel, mode, nonDurableAllowed, restartWait);
        }

        /// A volume that must have an id, with every path derived, for a node that waits for no earlier run of itself.
        public static Request request(Path volume, String nodeId) {
            return request(volume,
                           nodeId,
                           Option.none(),
                           Option.none(),
                           Option.none(),
                           Mode.REQUIRED,
                           false,
                           TimeSpan.timeSpan(0).millis());
        }

        boolean mayRunWithoutId() {
            return mode == Mode.BEST_EFFORT || nonDurableAllowed;
        }

        Path idFile() {
            return volume.resolve(ID_FILE);
        }

        /// The directory this node's WAL files are in under an explicit `wal_path`.
        Option<Path> ownWal() {
            return walPath.map(wal -> wal.resolve(nodeId));
        }

        /// The directory that ties the WAL disk to the volume with this id.
        Option<Path> walDirectory(StorageId id) {
            return walPath.map(wal -> wal.resolve(id.value()));
        }
    }

    /// What taking the volume gave the node. Assembly and the boot gates use a stream path only with [#lock] present (#3923).
    public sealed interface Outcome {
        /// The lock, present exactly when the node holds the volume and knows its id.
        Option<StorageIdentityLock> lock();

        /// The node holds the volume's claim and knows its id.
        record Identified(StorageIdentityLock held) implements Outcome {
            public static Identified identified(StorageIdentityLock held) {
                return new Identified(held);
            }

            @Override
            public Option<StorageIdentityLock> lock() {
                return Option.some(held);
            }
        }

        /// The node runs without an id and keeps no stream data on disk; `cause` says why, for the operator.
        record WithoutId(Cause cause) implements Outcome {
            public static WithoutId withoutId(Cause cause) {
                return new WithoutId(cause);
            }

            @Override
            public Option<StorageIdentityLock> lock() {
                return Option.none();
            }
        }
    }

    /// Writes the id file durably. A parameter so that a test can fail the write halfway.
    interface IdWriter extends Fn2<Result<Unit>, Path, byte[]> {}

    /// Takes the volume and returns its lock, minting an id on an empty volume; [Outcome.WithoutId] when the node may run without an
    /// id and nothing shows earlier stream data. Without an id the node must keep no stream data on disk.
    public static Result<Outcome> acquire(Request request) {
        return acquire(request, FileOps::writeBytesDurable);
    }

    static Result<Outcome> acquire(Request request, IdWriter idWriter) {
        return take(request, idWriter).fold(cause -> withoutId(request, cause),
                                            lock -> Result.success(Outcome.Identified.identified(lock)));
    }

    /// Takes `volume` for `holder` and returns its id, minting one on an empty volume. Creates the directory when it is missing.
    public static Result<StorageIdentityLock> acquire(Path volume, String holder) {
        return take(Request.request(volume, holder), FileOps::writeBytesDurable);
    }

    /// The volume's id.
    public StorageId storageId() {
        return storageId;
    }

    /// The gate every writer to the volume takes a permit from. The claim is released only when this gate is closed and its last
    /// permit is back, so no writer that holds a permit writes to a volume another process has claimed.
    public WriterGate writerGate() {
        return writerGate;
    }

    /// Gives the volume up: no new writer is admitted, and the claim is released when the last admitted one is done, at once when
    /// there is none. Releasing again changes nothing.
    public Unit release() {
        return writerGate.close();
    }

    private static Result<StorageIdentityLock> take(Request request, IdWriter idWriter) {
        return requireExisting("disk_path",
                               request.diskPath()).flatMap(_ -> requireExisting("wal_path",
                                                                                request.walPath()))
                              .flatMap(_ -> claim(request))
                              .flatMap(claim -> identify(request, claim, idWriter));
    }

    // A missing operator-set path may be an unmounted disk, so it is never created.
    private static Result<Unit> requireExisting(String setting, Option<Path> configured) {
        return configured.filter(path -> !Files.exists(path))
                         .fold(Result::unitResult,
                               path -> configuredPathMissing(setting, path).<Unit> result());
    }

    private static Result<MountClaim> claim(Request request) {
        return MountClaim.claim(request.volume().resolve(CLAIM_DIR),
                                request.nodeId(),
                                request.restartWait())
                         .mapError(cause -> heldOrUnavailable(request.volume(),
                                                              cause));
    }

    private static Cause heldOrUnavailable(Path volume, Cause cause) {
        return switch (cause) {
            case MountClaim.Held held -> logHeld(volume, held);
            default -> unavailable(volume, cause);
        };
    }

    private static Cause logHeld(Path volume, MountClaim.Held held) {
        log.warn("Stream volume {} belongs to another node: one parent directory per node, so give each node's disk_path its own parent",
                 volume);

        return held;
    }

    // BER: the claim taken above is released again when the identity is refused or its check throws, so an acquire without a lock holds nothing.
    private static Result<StorageIdentityLock> identify(Request request, MountClaim claim, IdWriter idWriter) {
        return releaseUnlessTaken(() -> identityOf(request, idWriter).map(id -> new StorageIdentityLock(id, claim)),
                                  claim::release);
    }

    private static Result<StorageId> identityOf(Request request, IdWriter idWriter) {
        return isAbsent(request.idFile())
               ? mint(request, idWriter)
               : read(request.idFile()).flatMap(id -> requireWalDirectory(request, id));
    }

    // Certainly absent: a dangling link exists, and "cannot tell" is not absence.
    private static boolean isAbsent(Path path) {
        return Files.notExists(path, LinkOption.NOFOLLOW_LINKS);
    }

    // Link-following is refused on the entry itself: a link, dangling or not, is neither read through nor minted through.
    private static Result<StorageId> read(Path file) {
        return Files.isSymbolicLink(file)
               ? malformed(file, Causes.cause("it is a symbolic link")).<StorageId> result()
               : FileOps.readBytes(file)
                        .mapError(cause -> unreadable(file, cause))
                        .flatMap(bytes -> parse(file, bytes));
    }

    private static Result<StorageId> parse(Path file, byte[] bytes) {
        return StorageId.storageId(new String(bytes, StandardCharsets.UTF_8)).mapError(reason -> malformed(file, reason));
    }

    private static Result<StorageId> requireWalDirectory(Request request, StorageId id) {
        return request.walDirectory(id)
                      .fold(() -> Result.success(id),
                            directory -> requireListable(request, directory, id));
    }

    private static Result<StorageId> requireListable(Request request, Path directory, StorageId id) {
        return FileOps.list(directory)
                      .mapError(cause -> walDirectoryMissing(request, directory, cause))
                      .map(_ -> id);
    }

    private static Result<StorageId> mint(Request request, IdWriter idWriter) {
        return refuseEarlierData(request).flatMap(_ -> StorageId.storageId(UUID.randomUUID().toString()))
                                .flatMap(id -> createWalDirectory(request, id))
                                .flatMap(id -> persist(request, id, idWriter));
    }

    // Before the id file: a crash in between leaves an unused empty directory, never an id without its directory.
    private static Result<StorageId> createWalDirectory(Request request, StorageId id) {
        return request.walDirectory(id)
                      .fold(() -> Result.success(id),
                            directory -> createForced(directory, id));
    }

    private static Result<StorageId> createForced(Path directory, StorageId id) {
        return FileOps.createDirectoriesDurable(directory)
                      .mapError(cause -> unavailable(directory, cause))
                      .map(_ -> id);
    }

    private static Result<StorageId> persist(Request request, StorageId id, IdWriter idWriter) {
        return idWriter.apply(request.idFile(),
                              id.value().getBytes(StandardCharsets.UTF_8))
                       .onFailure(_ -> deletePartial(request.idFile()))
                       .mapError(cause -> unavailable(request.volume(),
                                                      cause))
                       .map(_ -> id);
    }

    // BER: undoes a failed id write. A delete that fails too leaves the file, and the next acquire refuses it as malformed.
    private static Result<Boolean> deletePartial(Path file) {
        return FileOps.deleteIfExists(file).onFailure(cause -> log.warn("Could not delete the partly written storage id file {}: {}",
                                                                        file,
                                                                        cause.message()));
    }

    // FER: an embedded or explicitly non-durable node degrades to running without an id, only when nothing shows earlier data.
    private static Result<Outcome> withoutId(Request request, Cause cause) {
        return cause instanceof Unavailable unavailable && request.mayRunWithoutId()
               ? refuseAnySign(request, unavailable).onSuccess(_ -> log.warn("The node has no storage id and keeps no stream data on disk: {}",
                                                                             unavailable.message()))
                              .onFailure(_ -> log.warn("The node needs a storage id, there may be earlier stream data: {}",
                                                       unavailable.message()))
                              .map(_ -> Outcome.WithoutId.withoutId(unavailable))
               : cause.result();
    }

    private static Result<Unit> refuseAnySign(Request request, Unavailable unavailable) {
        return refuseExistingId(request, unavailable).flatMap(_ -> refuseEarlierData(request))
                               .flatMap(_ -> refuseSentinel(request));
    }

    private static Result<Unit> refuseExistingId(Request request, Unavailable unavailable) {
        return isAbsent(request.idFile())
               ? Result.unitResult()
               : unavailable.result();
    }

    private static Result<Unit> refuseSentinel(Request request) {
        return request.sentinel()
                      .filter(sentinel -> !isAbsent(sentinel))
                      .fold(Result::unitResult,
                            sentinel -> volumeMissing(request.volume(),
                                                      sentinel).<Unit> result());
    }

    private static Result<Unit> refuseEarlierData(Request request) {
        return refuseEntries(request, request.volume(), StorageIdentityLock::isData).flatMap(_ -> refuseOwnWal(request));
    }

    private static Result<Unit> refuseOwnWal(Request request) {
        return request.ownWal()
                      .fold(Result::unitResult,
                            directory -> refuseEntries(request, directory, _ -> true));
    }

    private static Result<Unit> refuseEntries(Request request, Path directory, Predicate<Path> isData) {
        return entriesOf(directory).map(entries -> firstData(entries, isData))
                        .flatMap(found -> refuseFound(request, directory, found));
    }

    private static Result<Unit> refuseFound(Request request, Path directory, Option<String> found) {
        return found.fold(Result::unitResult, entry -> dataWithoutIdentity(request, directory, entry).<Unit> result());
    }

    private static Result<List<Path>> entriesOf(Path directory) {
        return isAbsent(directory)
               ? Result.success(List.of())
               : FileOps.list(directory).mapError(cause -> unreadable(directory, cause));
    }

    private static Option<String> firstData(List<Path> entries, Predicate<Path> isData) {
        return Option.from(entries.stream().filter(isData).map(StorageIdentityLock::nameOf).sorted().findFirst());
    }

    private static String nameOf(Path entry) {
        return entry.getFileName()
                    .toString();
    }

    private static boolean isData(Path entry) {
        return ! NOT_DATA.contains(nameOf(entry)) && !isFilesystemRecoveryDirectory(entry);
    }

    private static boolean isFilesystemRecoveryDirectory(Path entry) {
        return FILESYSTEM_RECOVERY_DIR.equals(nameOf(entry)) && Files.isDirectory(entry, LinkOption.NOFOLLOW_LINKS);
    }
}
